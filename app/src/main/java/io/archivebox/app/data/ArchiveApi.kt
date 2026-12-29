package io.archivebox.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class SubmissionReceipt(
    val server_id: String, val crawl_id: String, val queued_urls: List<String>, val snapshot_id: String?,
    val supportsCrawlEdits: Boolean = false,
)
data class ServerPersona(val id: String, val name: String, val siteCookieCount: Int? = null, val syncedAt: String? = null)

internal fun isAnonymousPersona(name: String) =
    name.equals("Anonymous", true) || name.startsWith("Anonymous ", true)

internal fun syncAge(timestamp: String?, now: Instant = Instant.now()): String? {
    val synced = timestamp?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val age = Duration.between(synced, now)
    return when {
        age.toDays() > 0 -> "${age.toDays()}d old"
        age.toHours() > 0 -> "${age.toHours()}h old"
        age.toMinutes() > 0 -> "${age.toMinutes()}m old"
        else -> "Just now"
    }
}
data class BrowserSession(val admin_url: String, val cookie: Cookie) {
    data class Cookie(val name: String, val value: String, val expires: Double, val secure: Boolean)
}
internal class HomeProgressSessionRejected : IOException("Progress session rejected.")
internal class HomeProgressScopeDenied : IOException("Progress requires an administrator session.")
internal class HomeProgressUnavailable : IOException("Progress is not available for this server or account.")
internal data class HomeProgress(val activeCrawls: Int, val latestCrawl: String?, val snapshots: Long?, val archiveBytes: Long?)

internal fun parseHomeProgress(result: JSONObject): HomeProgress {
    val active = (result.opt("crawls_active") as? Number)?.toInt()
    if (active == null || active < 0 || result.has("error")) throw HomeProgressUnavailable()
    val latest = result.optJSONArray("active_crawls")?.objects().orEmpty()
        .filter { it.optString("status").equals("started", ignoreCase = true) }
        .maxByOrNull { it.optString("started") }?.optString("label")?.takeIf { it.isNotBlank() }
    val collection = result.optJSONObject("collection")
    fun count(key: String) = (collection?.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
    return HomeProgress(active, latest, count("snapshots"), count("bytes"))
}

data class DiscoveredServer(val url: String, val label: String)

fun normalizeServer(input: String): String {
    val text = input.trim()
    require(text.isNotEmpty()) { "Enter your server address." }
    val explicit = "://" in text
    val url = (if (explicit) text else "http://$text").toHttpUrl()
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
        "Enter a server address without credentials, a query, or a fragment."
    }
    val builder = url.newBuilder()
    // A bare hostname is the common companion-server address; explicit URLs retain their ports.
    if (!explicit && url.port == 80 && !text.substringBefore('/').contains(':')) builder.port(5797)
    builder.encodedPath(url.encodedPath.trimEnd('/') + "/")
    return builder.build().toString()
}

fun extractUrls(text: String): List<String> = Regex("https?://[^\\s<>\\\"]+", RegexOption.IGNORE_CASE)
    .findAll(text).map { match ->
        var url = match.value.trimEnd('.', ',', ';')
        for ((open, close) in listOf('(' to ')', '[' to ']', '{' to '}')) {
            while (url.endsWith(close) && url.count { it == close } > url.count { it == open }) url = url.dropLast(1)
        }
        url
    }
    .filter { value -> runCatching { value.toHttpUrl().let { it.username.isEmpty() && it.password.isEmpty() } }.getOrDefault(false) }
    .distinct().toList()

fun normalizeTags(tags: List<String>): List<String> = tags.flatMap { it.split(',', '\n') }
    .map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }

fun normalizeTags(text: String): List<String> = normalizeTags(listOf(text))

fun sameOrigin(a: String, b: String): Boolean = runCatching {
    val left = a.toHttpUrl(); val right = b.toHttpUrl()
    left.scheme == right.scheme && left.host == right.host && left.port == right.port
}.getOrDefault(false)

/** Only the token-check endpoint's explicit rejection may start credential recovery. */
class ApiKeyRejectedException : IllegalArgumentException("This API key is invalid or expired.")

internal fun validateTokenResponse(result: JSONObject) {
    if (result.opt("success") == false && result.has("user_id") && result.isNull("user_id") &&
        // Older ArchiveBox servers explicitly return null user_id and omit username.
        (!result.has("username") || result.isNull("username"))) throw ApiKeyRejectedException()
    require(result.opt("success") == true && result.opt("user_id") is String && result.getString("user_id").isNotBlank()) {
        "Server returned an invalid token-check response."
    }
}

fun keyRecoveryUrl(server: String): String = normalizeServer(server).trimEnd('/') + "/admin/api/apitoken/"

fun supportsPasswordSignIn(server: String): Boolean = runCatching {
    val url = normalizeServer(server).toHttpUrl()
    // Check the spelling before HttpUrl canonicalizes IPv4-mapped IPv6.
    val address = server.trim().let { if ("://" in it) it else "http://$it" }
    val literalHost = java.net.URI(address).host?.lowercase()?.removeSurrounding("[", "]")
    url.isHttps || literalHost in setOf("localhost", "127.0.0.1", "::1")
}.getOrDefault(false)

class ArchiveApi(timeoutSeconds: Long = 20) {
    private class CrawlNotFound : IllegalStateException("This crawl no longer exists.")
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        // A server can close an idle socket before OkHttp's 10s health-check window.
        // Do not retain idle connections: retrying an uncertain POST could submit twice.
        .connectionPool(ConnectionPool(0, 5, TimeUnit.MINUTES))
        .connectTimeout(minOf(timeoutSeconds, 5), TimeUnit.SECONDS)
        .callTimeout(timeoutSeconds, TimeUnit.SECONDS).build()

    private suspend fun request(
        server: String, path: String, token: String? = null,
        body: JSONObject? = null, method: String = if (body == null) "GET" else "POST",
        query: Map<String, String> = emptyMap(),
        sessionCookie: BrowserSession.Cookie? = null,
        homeSessionBootstrap: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = normalizeServer(server).toHttpUrl().newBuilder().addPathSegments(path)
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val builder = Request.Builder().url(url.build()).header("Accept", "application/json")
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (sessionCookie != null) builder.header("Cookie", "${sessionCookie.name}=${sessionCookie.value}")
        builder.method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
        val call = client.newCall(builder.build())
        val data = suspendCancellableCoroutine<String> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(IOException("Cannot reach the server. Check its address and your Wi-Fi or VPN.", e))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        try {
                            if (homeSessionBootstrap && response.code == 403) throw HomeProgressScopeDenied()
                            if (sessionCookie != null) when (response.code) {
                                401, 403 -> throw HomeProgressSessionRejected()
                                in 300..399, 404 -> throw HomeProgressUnavailable()
                            }
                            if (response.code == 404 && path.startsWith("api/v1/crawls/crawl/") &&
                                response.peekBody(1024).string().contains("DoesNotExist: Crawl matching query does not exist.")) {
                                throw CrawlNotFound()
                            }
                            check(response.isSuccessful) {
                                when (response.code) {
                                    in 300..399 -> "Server redirected the API request. Use its direct API address."
                                    401, 403 -> "Access denied. Check your administrator API key."
                                    404 -> "ArchiveBox API not found at this address."
                                    else -> "Server returned HTTP ${response.code}."
                                }
                            }
                            val source = response.body?.source() ?: error("Server returned no response.")
                            // Do not load an unbounded response supplied by a discovered host.
                            require(!source.request(8L * 1024 * 1024 + 1)) { "Server response exceeded 8 MB." }
                            val value = source.readUtf8()
                            if (continuation.isActive) continuation.resume(value)
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        }
                    }
                }
            })
        }
        JSONObject(data)
    }

    // A health check never carries credentials. The server identifies the
    // collection independently of the address and of the current login.
    private val probe = client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()

    private suspend fun probeServer(url: String): String? = suspendCancellableCoroutine { pending ->
        val request = Request.Builder().url(normalizeServer(url) + "health/").head().build()
        val call = probe.newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = pending.resume(null)
            override fun onResponse(call: Call, response: Response) = response.use {
                val healthy = it.isSuccessful && it.header("X-ArchiveBox-Health") == "OK"
                val id = it.header("X-ArchiveBox-Collection")?.takeIf { value -> value.matches(Regex("[a-f0-9]{32}")) }
                // A legacy server can still be selected before login. An
                // empty identity must never authorize another address.
                pending.resume(if (healthy) id.orEmpty() else null)
            }
        })
    }

    internal suspend fun collectionId(url: String) = probeServer(url)?.ifEmpty { null }

    suspend fun route(connection: ServerConfiguration): ServerConfiguration {
        val urls = connection.endpoints
        // Older records contain a short CSRF cookie suffix, which was
        // shared by some Docker installs. Keep those keys on the original
        // address until the user verifies the server or adds an alias.
        val expected = connection.collectionId?.takeIf { it.length == 32 }
        if (expected == null && (urls.size == 1 || connection.token.isNotBlank())) return connection
        return coroutineScope {
            val answers = Channel<Pair<String, String>?>(urls.size)
            val jobs = urls.map { url ->
                launch { answers.send(probeServer(url)?.let { url to it }) }
            }
            try {
                repeat(urls.size) {
                    val (url, id) = answers.receive() ?: return@repeat
                    if (expected != null && id != expected) return@repeat
                    if (connection.server.startsWith("https:") && !url.startsWith("https:")) return@repeat
                    return@coroutineScope connection.copy(server = url, addresses = urls - url, collectionId = id.ifEmpty { null })
                }
                throw IOException("Could not reach this archive at any saved address.")
            } finally {
                jobs.forEach { it.cancel() }
            }
        }
    }

    suspend fun discover(input: String): String {
        val server = normalizeServer(input)
        val schema = request(server, "api/v1/openapi.json")
        val paths = schema.getJSONObject("paths").keys().asSequence().toList()
        require(schema.getJSONObject("info").getString("title").contains("archivebox", true) &&
            paths.any { it.endsWith("/cli/add") } && paths.any { it.endsWith("/auth/check_api_token") }) {
            "This address does not expose the ArchiveBox API."
        }
        return server
    }

    suspend fun testToken(connection: ServerConfiguration) {
        require(connection.token.isNotBlank()) { "Enter your API key." }
        val result = request(route(connection).server, "api/v1/auth/check_api_token", body = JSONObject().put("token", connection.token))
        validateTokenResponse(result)
    }

    suspend fun tagSuggestions(connection: ServerConfiguration, query: String): List<String> {
        val result = request(route(connection).server, "api/v1/core/tags/autocomplete/", connection.token, query = mapOf("q" to query))
        return normalizeTags(result.getJSONArray("tags").objects().map { it.getString("name") })
    }

    suspend fun personas(connection: ServerConfiguration, site: String? = null): List<ServerPersona> {
        val result = mutableListOf<ServerPersona>()
        while (true) {
            val page = request(route(connection).server, "api/v1/personas/personas", connection.token, query = buildMap {
                put("offset", result.size.toString())
                site?.let { put("site", it) }
            })
            val items = page.getJSONArray("items").objects()
            result += items.map {
                ServerPersona(it.getString("id"), it.getString("name"),
                    (it.opt("site_cookie_count") as? Number)?.toInt(),
                    it.optJSONObject("config")?.optString("BROWSER_EXTENSION_SYNCED_AT"))
            }
            if (result.size >= page.getInt("total_items")) return result
            check(items.isNotEmpty()) { "Server returned an incomplete persona list." }
        }
    }

    suspend fun submit(
        connection: ServerConfiguration, urls: List<String>, depth: Int = 0,
        tags: List<String> = emptyList(), onlyNew: Boolean? = null, available: List<ServerPersona>? = null,
    ): SubmissionReceipt {
        require(urls.isNotEmpty() && urls.all { extractUrls(it) == listOf(it) }) { "Add at least one HTTP or HTTPS URL." }
        require(depth in 0..4)
        // The first add creates Default. Keep checking explicit choices so a deleted
        // login profile isn't silently recreated without its browser data.
        val persona = connection.persona ?: "Default"
        require(persona == "Default" || persona == "Anonymous" || (available ?: personas(connection)).any { it.name == persona }) { "The selected persona is unavailable. Choose one in Add URLs." }
        val result = request(route(connection).server, "api/v1/cli/add", connection.token,
            JSONObject().put("urls", JSONArray(urls)).put("persona", persona).put("depth", depth)
                .put("tag", normalizeTags(tags).joinToString(",")).apply { onlyNew?.let { put("only_new", it) } })
        require(result.optBoolean("success") && (result.optJSONArray("errors")?.length() ?: 0) == 0) { "Server did not confirm submission. Check your archive before trying again." }
        val receipt = result.getJSONObject("result")
        val id = receipt.getString("crawl_id")
        val queued = receipt.getJSONArray("queued_urls").strings()
        require(validId(id) && queued.containsAll(urls)) { "Server did not confirm the queued URLs." }
        // Subsequent metadata requests must only use URLs the user shared.
        val snapshotId = receipt.optJSONArray("snapshot_ids")?.optString(0)?.takeIf(::validId)
        return SubmissionReceipt(connection.id, id, urls, snapshotId, receipt.opt("supports_crawl_edits") == true)
    }

    suspend fun firstSnapshotId(connection: ServerConfiguration, receipt: SubmissionReceipt): String? {
        require(receipt.server_id == connection.id && validId(receipt.crawl_id))
        // A deeper crawl can also contain linked pages. Only offer the
        // original link from this share, never an older capture of the URL.
        val url = receipt.queued_urls.first()
        val result = request(route(connection).server, "api/v1/core/snapshots", connection.token,
            query = mapOf("crawl_id" to receipt.crawl_id, "url" to url, "limit" to "1"))
        val snapshot = result.getJSONArray("items").objects().firstOrNull() ?: return null
        val id = snapshot.getString("id")
        require(validId(id) && snapshot.getString("crawl_id") == receipt.crawl_id && snapshot.getString("url") == url) {
            "Server did not confirm this capture."
        }
        return id
    }

    suspend fun submitAgentTask(connection: ServerConfiguration, receipt: SubmissionReceipt, url: String, task: String): String {
        require(receipt.server_id == connection.id && validId(receipt.crawl_id) && url in receipt.queued_urls)
        val prompt = task.trim()
        require(prompt.codePointCount(0, prompt.length) in 1..8000) { "Enter a task of 1–8000 characters." }
        val server = route(connection).server
        // The runner skips initial URL expansion once any snapshot exists.
        // Resolve every shared URL before sending a task so an early metadata
        // POST cannot leave the rest of a multi-link share uncaptured. The
        // endpoint is idempotent and also resolves ONLY_NEW matches.
        val ids = receipt.queued_urls.associateWith { sharedUrl ->
            val snapshot = request(server, "api/v1/core/snapshots", connection.token,
                JSONObject().put("url", sharedUrl).put("crawl_id", receipt.crawl_id))
            val id = snapshot.getString("id")
            require(validId(id) && snapshot.getString("url") == sharedUrl) { "Server did not confirm this capture." }
            id
        }
        val id = ids.getValue(url)
        val result = request(server, "api/v1/agent/tasks/", connection.token,
            JSONObject().put("snapshot_id", id).put("task", prompt))
        val session = result.getString("session_id")
        // Open the session on the authenticated admin origin, never a host
        // supplied in a task response (API and admin hosts can differ).
        require(result.getString("snapshot_id").replace("-", "") == id.replace("-", "") &&
            session.matches(Regex("ses_[A-Za-z0-9]+"))) { "Invalid AI task response from server." }
        return "admin/agent/?session=$session"
    }

    private fun shareEdit() = JSONObject()
        .put("delete_existing_snapshots", JSONObject.NULL)
        .put("update_existing_snapshots", true)
        .put("status", "started")

    suspend fun restartCrawl(connection: ServerConfiguration, receipt: SubmissionReceipt, depth: Int, persona: String?): Boolean {
        require(receipt.server_id == connection.id && validId(receipt.crawl_id) && depth in 0..4)
        val body = shareEdit().put("max_depth", depth)
        if (persona != null) body.put("persona", persona)
        val result = request(route(connection).server, "api/v1/crawls/crawl/${receipt.crawl_id}", connection.token, body, "PATCH")
        require(result.getString("id") == receipt.crawl_id && result.getInt("max_depth") == depth &&
            result.getBoolean("update_existing_snapshots") && result.getString("status") in setOf("queued", "started") && (persona == null || result.getString("persona_name") == persona)) {
            "Server did not confirm the crawl update."
        }
        return result.getBoolean("delete_existing_snapshots")
    }

    suspend fun updateTags(connection: ServerConfiguration, receipt: SubmissionReceipt, tags: List<String>) {
        require(receipt.server_id == connection.id && validId(receipt.crawl_id))
        val normalized = normalizeTags(tags)
        if (!receipt.supportsCrawlEdits) return updateLegacyTags(connection, receipt.crawl_id, normalized)
        val result = request(route(connection).server, "api/v1/crawls/crawl/${receipt.crawl_id}", connection.token,
            shareEdit().put("tags", JSONArray(normalized)), "PATCH")
        require(result.getString("id") == receipt.crawl_id && result.getString("status") in setOf("queued", "started") && result.getBoolean("update_existing_snapshots") &&
            normalizeTags(listOf(result.getString("tags_str"))).map(String::lowercase).toSet() == normalized.map(String::lowercase).toSet()) { "Server did not confirm the tag update." }
    }

    // 0.9.77 and rc113–rc115 only update future tags. Remove after ArchiveBox >=1.0.0
    // has been released for more than one year. Never send raw status to those servers.
    private suspend fun updateLegacyTags(connection: ServerConfiguration, crawl: String, tags: List<String>) {
        val server = route(connection).server
        val body = JSONObject().put("tags", JSONArray(tags))
        val result = request(server, "api/v1/crawls/crawl/$crawl", connection.token, body, "PATCH")
        val expected = tags.map(String::lowercase).toSet()
        require(result.getString("id") == crawl && normalizeTags(listOf(result.getString("tags_str"))).map(String::lowercase).toSet() == expected)
        var offset = 0
        do {
            val page = request(server, "api/v1/core/snapshots", connection.token,
                query = mapOf("crawl_id" to crawl, "offset" to offset.toString(), "limit" to "100"))
            val items = page.getJSONArray("items").objects()
            for (snapshot in items) {
                val id = snapshot.getString("id")
                require(validId(id) && snapshot.getString("crawl_id") == crawl)
                if (snapshot.getJSONArray("tags").strings().map(String::lowercase).toSet() == expected) continue
                val saved = request(server, "api/v1/core/snapshot/$id", connection.token, body, "PATCH")
                require(saved.getString("id") == id && saved.getString("crawl_id") == crawl &&
                    saved.getJSONArray("tags").strings().map(String::lowercase).toSet() == expected)
            }
            offset += items.size
            check(items.isNotEmpty() || offset >= page.getInt("total_items"))
        } while (offset < page.getInt("total_items"))
    }

    suspend fun removeSubmission(connection: ServerConfiguration, receipt: SubmissionReceipt) {
        require(receipt.server_id == connection.id && validId(receipt.crawl_id))
        val server = route(connection).server
        val path = "api/v1/crawls/crawl/${receipt.crawl_id}"
        try {
            val result = request(server, path, connection.token, method = "DELETE")
            require(result.optBoolean("success") && result.getString("crawl_id") == receipt.crawl_id) { "Server did not confirm removal." }
        } catch (_: CrawlNotFound) {
            // A prior Undo can already have removed this exact crawl.
        } catch (failure: IOException) {
            // DELETE marks active snapshots as deleting, then waits for the
            // runner to stop writing files. If the response was lost, observe
            // that transition without ever issuing another DELETE.
            val query = mapOf("crawl_id" to receipt.crawl_id, "limit" to "100")
            // A stalled runner must not hold the sheet open indefinitely.
            withTimeoutOrNull(client.callTimeoutMillis.toLong()) {
                do {
                    val page = request(server, "api/v1/core/snapshots", connection.token, query = query)
                    val deleting = page.getJSONArray("items").objects().any {
                        it.getString("crawl_id") == receipt.crawl_id && it.getString("status") == "deleting"
                    }
                    if (deleting) delay(1_000)
                } while (deleting)
            } ?: error("Removal is still pending on the server.")
            // A sealed crawl or an empty snapshot list alone is not proof
            // of deletion. Require the server's specific missing-crawl response.
            try { request(server, path, connection.token) }
            catch (_: CrawlNotFound) { return }
            throw failure
        }
    }

    suspend fun signIn(server: String, username: String, password: String): String {
        require(supportsPasswordSignIn(server)) { "Password sign-in requires HTTPS or a literal loopback address. Use browser Get Key instead." }
        val result = request(server, "api/v1/auth/get_api_token", body = JSONObject().put("username", username).put("password", password))
        require(result.opt("success") == true) { "Sign-in failed. Check your administrator credentials, or use browser sign-in." }
        require(result.opt("token") is String && result.getString("token").isNotBlank()) { "Server did not return a valid API key." }
        return result.getString("token")
    }

    internal suspend fun homeProgress(session: BrowserSession): HomeProgress {
        // browserSession validates this admin address. Keep its cookie scoped here,
        // separate from WebView cookies, and never forward it through redirects.
        val admin = session.admin_url.toHttpUrl()
        val root = admin.newBuilder().encodedPath(admin.encodedPath.removeSuffix("admin/"))
            .build().toString()
        val result = request(root, "progress.json", query = mapOf("collection" to "1"), sessionCookie = session.cookie)
        return parseHomeProgress(result)
    }

    suspend fun browserSession(connection: ServerConfiguration): BrowserSession = browserSession(connection, homeSessionBootstrap = false)

    internal suspend fun homeBrowserSession(connection: ServerConfiguration): BrowserSession =
        browserSession(connection, homeSessionBootstrap = true)

    private suspend fun browserSession(connection: ServerConfiguration, homeSessionBootstrap: Boolean): BrowserSession {
        val destination = route(connection)
        val result = request(destination.server, "api/v1/auth/browser_session", connection.token, JSONObject(),
            homeSessionBootstrap = homeSessionBootstrap)
        val admin = result.getString("admin_url")
        val source = destination.server.toHttpUrl()
        val target = admin.toHttpUrl()
        require(target.username.isEmpty() && target.password.isEmpty() && target.query == null && target.fragment == null &&
            target.encodedPath.endsWith("/admin/")) { "Server returned an invalid administrator address." }
        // ArchiveBox may separate web and admin subdomains, but cannot send session credentials to an arbitrary host.
        val baseHost = source.host.replace(Regex("^(web|admin|api)\\."), "")
        require(target.scheme == source.scheme && target.port == source.port &&
            target.host in setOf(source.host, "admin.$baseHost")) { "Server returned a browser session for an unrelated address." }
        val cookie = result.getJSONObject("cookie")
        require(cookie.getDouble("expires") > System.currentTimeMillis() / 1000) { "Server returned an expired browser session." }
        val name = cookie.getString("name"); val value = cookie.getString("value")
        require(name.matches(Regex("[A-Za-z0-9_-]+")) && value.matches(Regex("[A-Za-z0-9._~+/=-]+"))) { "Invalid browser session cookie." }
        val secure = cookie.getBoolean("secure")
        require(!secure || target.isHttps) { "This browser session requires HTTPS." }
        return BrowserSession(admin, BrowserSession.Cookie(name, value, cookie.getDouble("expires"), secure))
    }

    companion object { fun validId(value: String) = value.matches(Regex("[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) }
}

private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
private fun JSONArray.strings() = (0 until length()).map(::getString)
