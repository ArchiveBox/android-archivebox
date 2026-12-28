<div align="center">
<img src="docs/assets/icon.png" width="88" height="88" alt="ArchiveBox app icon">
<p><sub>YOUR WEB, PRESERVED.</sub></p>
<h1>ArchiveBox for Android</h1>
<p><strong>Keep the good parts of the web.</strong><br>Share a link. Add your tags. Find it again.<br>A native Android companion for your own ArchiveBox server.</p>
<p><a href="https://github.com/ArchiveBox/android-archivebox/releases/latest/download/ArchiveBox-Android.apk"><img src="https://img.shields.io/badge/Download-Android_beta-9b2854?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="Download the Android beta APK"></a></p>
<p><a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue" alt="MIT license"></a> <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&amp;logoColor=white" alt="Android 9 and later"> <img src="https://img.shields.io/badge/Kotlin-Jetpack_Compose-7F52FF?logo=kotlin&amp;logoColor=white" alt="Kotlin and Jetpack Compose"> <a href="https://github.com/ArchiveBox/android-archivebox/stargazers"><img src="https://img.shields.io/github/stars/ArchiveBox/android-archivebox?label=Star%20on%20GitHub" alt="Star on GitHub"></a></p>
<p><a href="https://github.com/ArchiveBox/android-archivebox/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/ArchiveBox/android-archivebox/ci.yml?branch=main&amp;label=Build%20%26%20release" alt="Live main-branch build and release status"></a> <a href="https://github.com/ArchiveBox/android-archivebox/releases"><img src="https://img.shields.io/github/v/release/ArchiveBox/android-archivebox?label=Latest%20release&amp;color=9b2854" alt="Latest published GitHub release"></a></p>
<p><a href="https://android.archivebox.io/">Website</a> &nbsp; · &nbsp; <a href="#get-started">Get started</a> &nbsp; · &nbsp; <a href="https://android.archivebox.io/screenshots/">Screenshots</a> &nbsp; · &nbsp; <a href="https://github.com/ArchiveBox/android-archivebox/issues">Feedback</a></p>
<sub>Android 9+ · Local server (beta) or remote server · Google Play listing not yet available</sub>
</div>

<br>

<p align="center">
<a href="https://android.archivebox.io/screenshots/#home"><img src="https://android.archivebox.io/screenshots/home.png" width="28%" alt="ArchiveBox for Android: your collection and server tools"></a>
&nbsp;
<a href="https://android.archivebox.io/screenshots/#share"><img src="https://android.archivebox.io/screenshots/share.png" width="28%" alt="ArchiveBox share sheet: save a URL with tags"></a>
&nbsp;
<a href="https://android.archivebox.io/screenshots/#search"><img src="https://android.archivebox.io/screenshots/search.png" width="28%" alt="Search your ArchiveBox collection on Android"></a>
<br><sub>Your collection &nbsp; · &nbsp; Share and tag &nbsp; · &nbsp; Find it again<br>Captured from the Android app. Refreshed twice daily when the app or server changes.</sub>
</p>

**[ArchiveBox](https://archivebox.io/) saves copies of websites so you can revisit them after they change or disappear.** ArchiveBox for Android brings saving, search, and your collection to your phone and tablet. Keep your archive on this device or connect to another computer.

- 📥 **Share it. Keep it.** Send links from browsers, messages, and other apps through Android’s share menu.
- 🏷️ **A place for every link.** Add tags as you save, with suggestions from your server and recent tags.
- 🔎 **Find your way back.** Search saved pages, open archived captures, and share original or archived links.
- 🗂️ **Your whole collection.** Open snapshots, crawls, tags, personas, users, and administration tools in the app.
- 🔑 **Your server, your choice.** Connect by URL and API key; look for nearby servers on port `5797` or check tailnet hostnames.
- 🎨 **At home on Android.** Kotlin, Jetpack Compose, Material 3, light and dark themes, and navigation that adapts to wider screens.

## Get started

1. **Install the beta.** Download [ArchiveBox-Android.apk](https://github.com/ArchiveBox/android-archivebox/releases/latest/download/ArchiveBox-Android.apk) from GitHub Releases. Android may ask you to allow installation from your browser. Release downloads appear after the first successful signed release.
2. **Choose a home for your archive.** Select **This device** to run ArchiveBox locally with Unkernel or **Remote server** to connect to [ArchiveBox Server](https://github.com/ArchiveBox/ArchiveBox/wiki/Quickstart) on another computer.
3. **Connect.** For local setup, choose an administrator password and download the system image. For a remote server, enter its URL and API key in **Connection Settings**.
4. **Save your first link.** In your browser or another app, tap **Share → ArchiveBox** to queue the link immediately. Once the snapshot exists, tap the arrow next to **Undo** to open it in the app.

Local archiving uses Android System WebView with WebAssembly JSPI support. Keep the app open while archiving. A remote server must be awake and reachable for saving, search, and browsing.

## A better share flow

Share one URL or several links as text. ArchiveBox queues them immediately on your default server. Press Space or Enter, type a comma, or tap outside the tag field to save tags. You can also change the crawl depth or persona and send an AI task. Choosing another server shares the links there too and makes it the default for future shares. **Undo** removes this submission only from the selected server.

Android intents support incoming shared text and app links. Long-press the launcher icon for quick actions, or add the ArchiveBox home-screen widget to open Add URLs and Search with one tap. The widget displays no private archive metadata and never submits a link automatically. See the actual [intent filters](app/src/main/AndroidManifest.xml) and [shortcut definitions](app/src/main/res/xml/shortcuts.xml) when integrating another app.

## Connect nearby or over your tailnet

**Connection Settings → Discover servers** checks nearby candidates on port **5797**. Discovery identifies servers; it does not send your API key to discovered addresses. It checks remembered addresses, reports scan progress, and continues listening for Bonjour servers while Connection Settings is open. Select a result, then authenticate with that server.

Verified connections are remembered on this device with encrypted API keys. Select a remembered connection in Connection Settings, or use the server dropdown on the main menu when more than one connection has an API key. Switching the server you browse preserves your default share destination. Use **Forget** to remove a saved connection from this device.

Tap **Search archive** on the main menu to open your server’s search field. Operators, suggestions and results come from the authenticated server. When you tap **Search** while browsing a filtered library view, the app focuses that view’s search field and keeps the current folder, tag, domain, and filters. Older servers open their existing Snapshot search.

For Tailscale, connect your Android device to your tailnet first and enter a server’s MagicDNS name or `100.x.y.z` address as a discovery hint, or paste the output of `tailscale status --json` from a computer on your tailnet. Only reachable candidates can be discovered, and a firewall or VPN policy can block access. You can always enter a server address directly, including a different port.

Prefer HTTPS for servers outside a trusted private network. See [privacy and connection behavior](docs/PRIVACY.md).

## Screenshots from the running app

The [screenshot gallery](https://android.archivebox.io/screenshots/) covers every major flow: setup, connections, discovery, library, search, snapshots, adding URLs, tags, sharing, save confirmation, activity, settings, the home-screen widget, and every collection and administration page.

Twice-daily automation captures the running Android app when its source or the ArchiveBox server has changed, then rebuilds the GitHub Pages gallery from that capture set. Images carry their app version, commit, device, dimensions, and checksums in a downloadable manifest. The site build verifies capture completeness and preserves the original source revision. The README screenshot strip uses the same published images, so it updates alongside the gallery.

## Build from source

Install JDK 17, Node.js 22 or later with npm, the sqlite3 CLI, and the Android SDK components required by [the app build](app/build.gradle.kts). Use Android Studio to import this repository, or:

```sh
git clone https://github.com/ArchiveBox/android-archivebox.git
cd android-archivebox
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
./gradlew :app:installDebug
```

Set `ANDROID_HOME` or create a local `local.properties` with `sdk.dir` pointing to your SDK. Connect an Android 9+ device with USB debugging enabled, or start an emulator before installing. Do not commit API keys, `local.properties`, or signing files.

- [Release and signing setup](docs/RELEASES.md) — automatic main-branch versions, APK/AAB publishing, and Google Play prerequisites.
- [Website and screenshot contract](docs/WEBSITE.md) — preview the site and maintain capture coverage.
- [Privacy](docs/PRIVACY.md) · [Branding credits](docs/BRANDING.md).

## Help & feedback

- 📖 [ArchiveBox documentation](https://github.com/ArchiveBox/ArchiveBox/wiki) — running a server, archiving, and managing your collection.
- 💬 [Community forum](https://zulip.archivebox.io/) — ask questions and share your workflow.
- 🐛 [Report an Android issue](https://github.com/ArchiveBox/android-archivebox/issues) — include Android version, app version, and the steps that failed. Remove credentials from logs and screenshots.

Free and open source under the [MIT License](LICENSE). Copyright © 2026 ArchiveBox contributors.

<p align="center"><a href="https://archivebox.io/">ArchiveBox Server</a> &nbsp; · &nbsp; <a href="https://app.archivebox.io/">Apple apps</a> &nbsp; · &nbsp; <a href="https://electron.archivebox.io/">Desktop app</a> &nbsp; · &nbsp; <a href="https://extension.archivebox.io/">Browser extension</a> &nbsp; · &nbsp; <a href="https://github.com/sponsors/pirate">Support the project ♡</a><br><sub>Your data. Your devices. Your archive.</sub></p>
