package io.archivebox.app.data

import android.annotation.SuppressLint
import android.app.Application
import android.content.res.AssetManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

private const val diskSize = 8L shl 30
private val loopback = InetAddress.getByName("127.0.0.1")

// Keep one WebView across navigation and configuration changes. Only the
// packaged launcher can reach its bridge, never server or archived pages.
class LocalServer(private val app: Application) : AndroidViewModel(app) {
    // The prebooted worker and its Linux disk must use the same release.
    private val pin = JSONObject(app.assets.open("core-image.json").bufferedReader().use { it.readText() })
    private val version = pin.getString("version")
    val imageSize = android.text.format.Formatter.formatShortFileSize(app, pin.getLong("imageSize"))
    private val prefs = app.getSharedPreferences("archivebox", 0)
    private val directory = File(app.noBackupFilesDir, "ArchiveBox")
    private val disk = File(directory, "archivebox.img")
    private val image = File(directory, "$version.erofs")
    private var page: WebView? = null
    private var bridge: GuestBridge? = null
    private var task: Job? = null
    private val downloadLock = Mutex()
    var downloadPercent by mutableStateOf<Int?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    val installed get() = disk.isFile
    // The registry normalizes base URLs with a trailing slash. Keep the
    // same representation when deciding whether to boot a saved server.
    val address get() = "http://127.0.0.1:" + prefs.getInt("localServerPort", 0) + "/"

    private suspend fun download() {
        directory.mkdirs()
        if (image.isFile) return
        // Live rotates its public disk on each deployment. Stream the exact
        // layer used at build time and retain only its verified system image.
        val repository = "archivebox/archivebox-unkernel"
        val client = OkHttpClient()
        val auth = "https://ghcr.io/token?service=ghcr.io&scope=repository:$repository:pull"
        val token = client.newCall(Request.Builder().url(auth).build()).execute().use {
            check(it.isSuccessful) { "Registry authorization failed (HTTP ${it.code})" }
            JSONObject(it.body.string()).getString("token")
        }
        val url = "https://ghcr.io/v2/$repository/blobs/${pin.getString("layerDigest")}"
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        val hash = MessageDigest.getInstance("SHA-256")
        val partial = File(directory, "download.partial")
        try {
            currentCoroutineContext().ensureActive()
            client.newCall(request).execute().use { response ->
                check(response.code == 200) { "Download failed (HTTP ${response.code})" }
                TarArchiveInputStream(GZIPInputStream(response.body.byteStream(), 262144)).use { tar ->
                    val entry = generateSequence { tar.nextEntry }.first { it.name == "guest/archivebox.erofs" }
                    check(entry.isFile && entry.size == pin.getLong("imageSize"))
                    partial.outputStream().use { output ->
                        // copyTo keeps writing after Back. Check cancellation between reads
                        // and measure the extracted disk, since the HTTP layer is compressed.
                        val buffer = ByteArray(262144)
                        var written = 0L
                        while (true) {
                            val count = tar.read(buffer)
                            currentCoroutineContext().ensureActive()
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            written += count
                            downloadPercent = (written * 100 / entry.size).toInt()
                        }
                    }
                }
            }
            check(hash.digest().joinToString("") { "%02x".format(it) } == pin.getString("digest")) {
                "Could not verify the ArchiveBox download."
            }
            check(partial.renameTo(image))
        } finally {
            downloadPercent = null
            partial.delete()
        }
    }

    fun start(repository: ArchiveRepository, password: String) {
        if (status != null) return
        error = null
        status = "Preparing ArchiveBox…"
        task = viewModelScope.launch {
            try {
                var key = ""
                if (!running) {
                    val fresh = !installed
                    if (!image.exists()) status = "Downloading ArchiveBox…"
                    // An immediate restart must wait for the previous stream to close
                    // before opening the same partial file.
                    withContext(Dispatchers.IO) { downloadLock.withLock { download() } }
                    status = "Starting Linux…"
                    val host = withContext(Dispatchers.IO) {
                        GuestBridge(image, disk, prefs.getInt("localServerPort", 0), app.assets)
                    }
                    bridge = host
                    host.start()
                    host.listening.await()
                    check(prefs.edit().putInt("localServerPort", host.http.localPort).commit())
                    key = boot(host, password, fresh)
                }
                status = "Connecting to ArchiveBox…"
                val saved = repository.registry.value.servers.firstOrNull { it.server == address }
                if (key.isEmpty()) key = saved?.token ?: repository.api.signIn(address, "admin", password)
                val connection = saved?.copy(token = key) ?: ServerConfiguration(name = "This device", server = address, token = key)
                repository.api.discover(address)
                repository.api.testToken(connection)
                repository.saveConnection(connection)
                running = true
                status = null
            } catch (failure: Exception) {
                if (isActive) stop(failure.message ?: "Could not start ArchiveBox.")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun boot(host: GuestBridge, password: String, fresh: Boolean): String {
        val result = CompletableDeferred<String>()
        val options = JSONObject().put("origin", address.trimEnd('/')).put("password", password).put("fresh", fresh)
            .put("secret", host.secret).put("endpoint", "ws://127.0.0.1:${host.port}/")
            .put("imageSize", image.length()).put("diskSize", diskSize).put("identity", pin.getString("digest"))
        page = WebView(app).apply {
            settings.javaScriptEnabled = true
            addJavascriptInterface(object {
                @JavascriptInterface fun report(json: String) {
                    viewModelScope.launch {
                        if (bridge !== host) return@launch
                        val message = JSONObject(json)
                        when {
                            message.has("error") -> stop(message.getString("error"))
                            message.has("status") -> status = message.getString("status")
                            message.optBoolean("ready") -> result.complete(message.getString("token"))
                        }
                    }
                }
            }, "ArchiveBox")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun onPageFinished(view: WebView, url: String) {
                    if (url != "file:///android_asset/index.html" || bridge !== host) return
                    // Adapt the shared WebKit message endpoint to Android's string bridge.
                    view.evaluateJavascript("""
                        window.webkit = {messageHandlers:{server:{postMessage:data=>ArchiveBox.report(JSON.stringify(data))}}};
                        try { start($options) } catch (e) { ArchiveBox.report(JSON.stringify({error:String(e)})); }
                    """.trimIndent(), null)
                    options.remove("password")
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (bridge === host) stop("Linux stopped. Start ArchiveBox again.")
                    return true
                }
            }
            loadUrl("file:///android_asset/index.html")
        }
        return result.await()
    }

    fun stop(reason: String? = null) {
        task?.cancel()
        page?.destroy()
        page = null
        bridge?.shutdown()
        bridge = null
        running = false
        status = null
        error = reason
    }

    override fun onCleared() = stop()
}

private class GuestBridge(val image: File, val disk: File, port: Int, private val assets: AssetManager) : WebSocketServer(InetSocketAddress(loopback, 0), 2) {
    val secret = UUID.randomUUID().toString()
    val http = ServerSocket(port, 32, loopback)
    val listening = CompletableDeferred<Unit>()
    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val streams = ConcurrentHashMap<WebSocket, Channel<Any>>()
    private val pending = ConcurrentHashMap<String, Socket>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    override fun onStart() { listening.complete(Unit) }
    override fun onError(ws: WebSocket?, error: Exception) {
        if (ws == null) listening.completeExceptionally(error) else ws.close()
    }
    override fun onClose(ws: WebSocket, code: Int, reason: String, remote: Boolean) { streams.remove(ws)?.close() }
    override fun onMessage(ws: WebSocket, bytes: ByteBuffer) { receive(ws, bytes) }
    override fun onMessage(ws: WebSocket, text: String) { receive(ws, text) }
    private fun receive(ws: WebSocket, frame: Any) {
        if (streams[ws]?.trySend(frame)?.isSuccess != true) ws.close()
    }

    // Separate ordered queues keep disk flushes behind writes without making
    // a slow TCP connection block the VM's filesystem or other connections.
    override fun onOpen(ws: WebSocket, handshake: ClientHandshake) {
        val frames = Channel<Any>(256)
        streams[ws] = frames
        scope.launch {
            try {
                val hello = JSONArray(withTimeout(10000) { frames.receive() } as String)
                require(hello.getString(0) == secret)
                when (hello.getString(1)) {
                    "collection" -> {
                        // Stream the signed template in chunks so the socket queue
                        // doesn't hold a second copy of the VM snapshot.
                        assets.open("collection.bin").use { input ->
                            val chunk = ByteArray(1024 * 1024)
                            while (ws.isOpen) {
                                val count = input.read(chunk)
                                if (count < 0) break
                                while (ws.hasBufferedData() && ws.isOpen) delay(1)
                                ws.send(chunk.copyOf(count))
                            }
                        }
                        ws.send("end")
                        frames.receiveCatching()
                    }
                    "disk" -> diskIO(ws, frames)
                    "ready" -> {
                        ws.send("ready")
                        while (isActive && ws.isOpen) {
                            val socket = http.accept()
                            if (pending.size >= 32) { socket.close(); continue }
                            val id = UUID.randomUUID().toString()
                            pending[id] = socket
                            ws.send(id)
                            launch { delay(10000); pending.remove(id)?.close() }
                        }
                    }
                    "http" -> pending.remove(hello.getString(2))?.let { forward(it, ws, frames, false) }
                    "dns" -> {
                        val ips = InetAddress.getAllByName(hello.getString(2)).filterIsInstance<Inet4Address>().map { it.hostAddress }
                        ws.send(JSONArray(ips).toString())
                    }
                    "tcp" -> {
                        // Only dial the numeric IPv4 address checked here, never re-resolve it.
                        val ip = hello.getString(2)
                        require(ip.matches(Regex("[0-9.]+")))
                        val host = InetAddress.getByName(ip) as Inet4Address
                        val n = ByteBuffer.wrap(host.address).int
                        require(!host.isSiteLocalAddress && !host.isLoopbackAddress && !host.isLinkLocalAddress &&
                            (n ushr 24) in 1..223 && (n ushr 22) != 401 && (n ushr 8) != 0xc00000 && (n ushr 17) != 0x6309)
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(host, hello.getInt(3)), 10000)
                            forward(socket, ws, frames, true)
                        }
                    }
                }
            } catch (_: Exception) {
                // A failed TCP stream only closes that stream. The worker
                // treats loss of the disk or control socket as fatal.
            } finally { ws.close() }
        }
    }

    private suspend fun diskIO(ws: WebSocket, frames: Channel<Any>) {
        val partial = File(disk.parentFile, "archivebox.img.partial")
        val fresh = !disk.exists()
        RandomAccessFile(image, "r").use { root ->
            RandomAccessFile(if (fresh) partial else disk, "rw").use { data ->
                if (fresh) { data.setLength(0); data.setLength(diskSize) }
                check(data.length() == diskSize)
                for (frame in frames) {
                    when (frame) {
                        "flush" -> data.fd.sync()
                        "commit" -> { data.fd.sync(); check(fresh && !disk.exists() && partial.renameTo(disk)) }
                        is ByteBuffer -> {
                            val offset = frame.order(ByteOrder.LITTLE_ENDIAN).long
                            require(offset in 0..(diskSize - frame.remaining()))
                            data.seek(offset)
                            while (frame.hasRemaining()) data.channel.write(frame)
                        }
                        else -> {
                            val (kind, offset, size) = (frame as String).split(' ')
                            val file = if (kind == "image") root else data
                            require(size.toInt() in 1..4194304)
                            file.seek(offset.toLong())
                            ws.send(ByteArray(size.toInt()).also { file.readFully(it) })
                            continue
                        }
                    }
                    ws.send(byteArrayOf(1))
                }
            }
        }
    }

    private suspend fun forward(socket: Socket, ws: WebSocket, frames: Channel<Any>, outbound: Boolean) = coroutineScope {
        clients.add(socket)
        val next = Channel<Unit>(Channel.CONFLATED)
        next.trySend(Unit)
        try {
            socket.tcpNoDelay = true
            if (outbound) ws.send("connected")
            launch {
                val buffer = ByteArray(65536)
                for (item in next) {
                    val count = socket.getInputStream().read(buffer)
                    if (count < 0) { ws.send("end"); break }
                    ws.send(buffer.copyOf(count))
                }
            }
            for (frame in frames) {
                when (frame) {
                    "end" -> { socket.shutdownOutput(); if (!outbound) break }
                    "resume" -> next.trySend(Unit)
                    is ByteBuffer -> {
                        val bytes = ByteArray(frame.remaining())
                        frame.get(bytes)
                        socket.getOutputStream().write(bytes)
                        if (outbound) ws.send(bytes.size.toString())
                    }
                }
            }
        } finally {
            next.close()
            socket.close()
            clients.remove(socket)
        }
    }

    fun shutdown() {
        scope.cancel()
        http.close()
        (clients + pending.values).forEach { it.close() }
        Thread { stop(1000) }.start()
    }
}
