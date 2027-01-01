# Changelog

## 2.0.8

Cloudflare checks can be done with a TV remote.

- **A pointer in the check window.** On a TV the "Verify you are human" box could not be reached: the window only knew taps. Now there is a pointer: the arrows move it, OK clicks, Back cancels. It starts on the box when the page tells where that is, so one press of OK is usually enough. The press stays yours, nothing is clicked by itself. It works for every extension that uses the bridge's check window, and for "Solve now" in Settings. On a phone nothing changes.
- **Lists that follow an extension's settings.** The bridge kept the names of an extension's rows from the first time it asked. An extension whose rows depend on its settings (Clown IPTV+ and its countries) now shows the new ones at once.

## 2.0.7

M4uHD links play.

- **M4uHD's "Abyss" links play.** Every one of them failed with "HTTP 403". These videos have no address of their own: the extension joins them from numbered pieces while they play. CloudStream's player lets the extension do that, and the bridge did not - it asked the site for the address and was refused. Now the extension serves the video here too, on Android and on the desktop, seeking included.
- **With any setting.** Such links go through the bridge in every media server mode, and also when the media server is off, because they play nowhere else.
- **Saved links as well.** They still play after the bridge was restarted.
- Other extensions that serve their videos themselves work the same way.

## 2.0.6

Jio Tv + channels play, and the newest CloudStream library.

- **Jio Tv + plays.** Its "MPD 1080p" links did not open in any player. These channels come with several keys (one for each quality and one for the sound), and the extension hands them all over in one field. The bridge took that for a single key, could not read it and gave the player the encrypted channel. Now every key is read, on Android and on the desktop. Other extensions that pass several keys this way work too.
- **CloudStream library of 29 December 2026:** the new Vidlago extractor, Firestream links with relative addresses, and episode dates without a time zone in the zone of your device.
- **Newer libraries, as in CloudStream:** kotlinx-datetime 0.8, org.json and Activity.

## 2.0.5

Free proxies: found sooner, and faster ones.

- **Many more are tried.** The bridge knocks at a hundred proxies at once and only asks those that answer for the file. After 400 tries it used to look at three at a time, so most of a list of 5,000 was never reached, and the proxies at work left one by one until none was there. The search now begins when a list of links opens.
- **Slow ones are replaced.** Each connection should bring 4 Mbit/s. While the file comes in less than twice as fast as the video needs, other proxies are measured on parts that are needed later anyway, and take the place of the slowest ones.
- **Less waiting.** A host that takes seconds to answer is asked for longer parts.
- **Fast proxies are remembered** for a day instead of six hours.
- **Lists come up to seven seconds sooner.** A list that is already late no longer waits for a second check of links that came in meanwhile; they are there when it is opened again.
- **The log says how fast the proxies are,** and no longer calls a connection slow while the read-ahead is full.

## 2.0.4

Settings do what they say, the right show in the list, and less work for the same video.

- **Read-ahead follows your setting.** Anything under 256 MB was silently raised to 256, and to 768 in a pause. 128 now means 128 (up to three times as much while paused, as the setting now says).
- **"Connections per file" counts all of them.** Connections through free proxies came on top of the direct ones: up to 15 with 12 set, and the host refused some.
- **The connections rest when enough is ready.** The read-ahead is filled in one go and topped up when about half of it is left. All the connections used to stay busy for the last megabyte during the whole video.
- **Quicker start on slow hosts.** The index at the end of the file gets the bandwidth first and is not asked for again and again.
- **The next episode is not searched when you press play.** Many players look at the end of a file first; that counted as "80 % watched".
- **Short titles find the right show.** For "From" the list also had links of the anime "From a stone" and others with that word in the name. A longer name now needs the right year or id when the title is one word of up to four letters.
- **Long lists come sooner.** With 150 links from five extensions the list is sent after 15 seconds instead of 22, the check for late links no longer holds back a list that is already late, and extensions that are still searching are not asked a second time. Links found later join the list when you open it again.
- **A log that adds up:** the time that is ready is worked out from the video's own bitrate where it is known, parts that wait behind a gap are shown, and so is when the connections rest.

## 2.0.3

Faster lists, and streams of slow sites play (above all GoTaku, RaghavAnime and other extensions with a local server).

- **Nothing is preloaded from links you did not pick.** The bridge loaded up to 30 pieces of every quality of every such link while it made the list. That held the list back by seconds, made the sites answer "too many requests", and took bandwidth from the video being watched. Now only the playlists are saved, in the background.
- **No second search for the same list.** A player that asks over Wi-Fi and through the tunnel made these extensions search twice, up to 12 seconds more for the same links.
- **Slow is no longer taken for dead.** An extension's server sends a piece only when all of it has arrived. The bridge gave up after 8 seconds and started again, so a slow site could never deliver. It waits now, asks for fewer pieces at once when a site is slow, and does not look for new links because of it.
- **The link you left stops loading** when you pick another one of the same title.
- **The log says when the player is waiting**, for which piece, and why.

## 2.0.2

Streams that stopped in the middle, and a clearer log.

- **No more link searches while you watch.** Players ask for subtitles when a video opens, and the bridge then also asked every extension with a local server (Pahenime, GoTaku, ReAnime) for new links, without a word in the log. On a site that ends the older link when a new one is made, that stopped the video. Subtitles are now answered from what is known, the links of an extension you are watching are left alone, and requests that come at the same time share one look-up.
- **A stream whose link dies carries on.** The extension is asked for a new link, and the video goes on at the same place, usually before the player notices. Only a link with the same name, resolution and exactly the same pieces is used.
- **Less battery with free proxies on.** When the list of proxies was used up during a video, the bridge could start new threads without a pause (thousands a second, a whole processor core) and did not notice that the option had been switched off.
- **A host that refuses is left in peace.** The read-ahead asked it for the next pieces again every two seconds.
- **The log says more:** which extension a playing link is from, whether free proxies are used for it and if not why, why a piece of a stream could not be loaded, how much of a stream is ready, and when a player asks for subtitles.

## 2.0.1

Better playback from hosts that allow only a few connections or slow down over time (for example the "fsl" workers.dev links).

- **The picture comes sooner.** The index at the end of a file is fetched on a connection of its own, before the player asks for it. On such a host the player could wait more than a minute for that small piece.
- **Fewer refusals (HTTP 403 / 429).** A host that refuses connections is asked far less often, for longer parts; a host the bridge does not know yet gets its connections one group after the other, and what it accepted is remembered for the next video.
- **Connections that have slowed down are replaced early,** while there is still video in stock, not when it has run out.
- **Free proxies come back** when a host that was fast enough without them collapses, instead of staying off for the full ten minutes.
- **The list opens faster the second time:** links whose host does not answer the seek check are no longer waited for each time.

## 2.0.0

Every part of the app was tested with simulations (without a phone, so battery use and pop-ups on a real device are not measured). The most important changes since 1.10.78:

### Faster
- **The list comes sooner.** When only sites that hang are left, the bridge answers instead of waiting for them, and slow sites make room for others after 0.8 seconds (it was 2). With 30 simulated sites and "wait for all" on, the answer came after 18 seconds instead of 29, with every link in it.
- **Music starts much faster.** The links of the first search result and of the next song of an album are ready before they are tapped (can be switched off in Settings > Music), several extensions are asked at once, and a slow song keeps being looked up when the app gives up on it.
- **Installing and updating extensions.** Several are downloaded at once and loaded once at the end, not one full reload for each. Background updates wait until nobody has used the bridge for a minute.
- **Settings opens faster.**

### Bitrates
- **Files:** worked out from the real size and running time of the file itself (MP4, MKV, WebM, MOV, AVI, TS), no longer from the size in the link's name and the usual length of the film. A season pack's size is no longer taken for one episode's.
- **Adaptive streams:** also shown for streams with one quality, with separate sound, and for DASH. Playlists with made-up figures are measured; a value that is not exact has a "~" in front.
- **Music:** the real sound quality is read from the file, so a 128 kbps file named "320kbps", an MP3 named "FLAC" or an unlabelled 30-second sample no longer goes before a better link.
- Sorting by size and the size limits use the real size too.

### TV channels and stream settings
- **Combined TV channels:** the same channel written in different ways ("Star Sports 1 HD", "STAR SPORTS-1 (1080p)") is joined far more often, different channels stay apart, the sharpest source comes first, and one source that hangs no longer holds the list.
- **Always play the highest resolution** now also works for streams with separate sound or subtitles, and avoids formats many devices cannot show when an equal one is there. Wrong resolution labels are put right.
- **Pixeldrain fast mirror:** checked while the search runs, keeps the original link when the mirror fails.
- **Block extension pop-ups:** adverts are closed, windows of Cloudflare checks and logins stay open.

### Fixed
- Encrypted DASH streams: decryption rewritten, more kinds of streams play.
- Website player: a dead link is skipped at once (it could load for ever), links that need headers play, subtitle times are right in every phone language.
- MKV files with very many subtitle tracks list all their audio languages.
- The Extensions screen closed the app when a repository listed the same extension twice.
- Leaving the Extensions tab no longer stops an install, a removal or a repository that is being added.
- "Update all" covered the title and the other buttons on phones.
- The link of a deleted profile went on working, with every extension in it.
- Merged add-ons also answer titles asked for by TMDB or anime id, and one that hangs no longer holds the list.
- Stremio Mode could stay switched on without a tunnel.

### Battery
- Less work while nothing plays: fewer checks, fewer writes, and the Wi-Fi lock is held only while it is needed. The bridge still runs all the time.

## 1.10.65

- **The first links are not held back any more.** When the time to answer a Stremio request comes, it now gets the links found so far instead of an empty list, and the search keeps running in the background, adding the remaining links to the saved results for the next request. A title opened directly from an extension's own catalogue answers the same way after a short window, so a slow extension with many sources cannot hold the player.
## 1.10.64

- **Configure page for the add-on.** Stremio's Configure button now opens a page (/configure) where the stream settings can be edited and extensions can be installed, removed or switched on and off, with the repositories managed there too. It is only reachable from the device running the bridge or from the same local network.
- **Links keep arriving while a video plays (website).** Once a link starts, the search keeps running and every new link is added to the player's Links list instead of being lost until a reload. The FORCE REFRESH entry now says that new links are saved as the extensions answer, and the refresh page explains that reopening the title shows what has been found so far.

## 1.10.63

- **Extensions get their full time to answer.** An extension's link search was cut off after 20 seconds, while the provider around it is allowed 150 seconds. A multi-source extension that runs many scrapers (Eclipsia) was stopped silently and answered with no links at all. The limit is now 120 seconds, and a timeout is written to the log with how many links were kept, instead of passing silently.

## 1.10.62

- **Website: faster, quieter, easier to use.** hls.js is now loaded only when a video actually needs it (it was ~400 KB on every page), Continue-watching cards, title posters, episode stills and cast photos load as they scroll into view, and a broken poster shows the title instead of a broken-image icon. The links panel no longer keeps its hidden buttons in the keyboard tab order.
- **Website: one keyboard-shortcuts list.** Press `?` anywhere (or the *Keyboard shortcuts* button in Settings) to see every player key. The list was described in three different, incomplete places before. Escape now also closes the Settings / shortcuts dialog, and a dialog gives the focus back to the button that opened it.
- **Website: screen-reader announcements and phone fixes.** Link-search progress, player messages and toasts are announced, and on touch screens the "remove from Continue watching", favourite and watched buttons are always visible and bigger.
- **Website: private API answers are never cached.** Every `/web/api/*` JSON answer now carries `Cache-Control: no-store` (only the page itself did before).
- **Anime search and matching: more spellings, fewer misses.** A sequel written as a roman numeral or a number ("… II" / "… 2") and "&" / "and" are now tried both ways, for every known title of the show (variants used to come from the first four names only), and two titles whose words begin the same are scored as a match even when the site writes them in another order ("Kimetsu Yaiba" for "Yaiba Kimetsu"). New tests cover the spellings and the scoring.

## 1.10.58

- **Fixed: music search worked but nothing played in Eclipse when the extension names only the song (Jhoomo).** Eclipse picks the song from the search answer by its title and artist, and plays nothing when none fits. Jhoomo's results have no artist, so the bridge listed every song with the extension's own name ("Sweet Like Candy - Jhoomo") and Eclipse never found "Camila Cabello - Sweet Like Candy" among them (the log showed searches and no "music stream" line after them). When a result has no artist, the bridge now takes it from the search: Eclipse searches "Artist Title", so the words around the song's title are the artist. The same artist is also used when the other music extensions are asked for a better link of the song.

## 1.10.56

- **Went back to the bridge as it was in 1.10.39: the CyanDL and Fantastic Eclipse music addons are removed.** This also removes everything that was added only for them: the bundled Node.js and FFmpeg, the Eclipse Addons settings card and the addon cache. The app is no longer arm64-only, and the minimum is Android 6 again (it was Android 7 for the Node.js runtime). Nothing else from 1.10.40 to 1.10.55 was changed, because those releases only touched the addons.

## 1.10.52

- **Fixed Fantastic playback: the embedded Node.js runtime never actually started.** The node-bridge API was being called by reflection, and every lookup was wrong — `getInstance` was fetched as a static method when Kotlin routes that call through the companion object, `NodeRuntimeOptions` was built from an arbitrary `constructors.first()`, and `start` was looked up without the `Continuation` parameter a suspend function carries. Each failure was swallowed and fell through to a system `node` binary, which does not exist on Android, so playback died with "Cannot run program node: error=2" and the real cause never surfaced. These are now direct, compile-checked calls.
- **Fixed FFmpeg reporting a binary that does not exist.** ffmpeg-kit runs FFmpeg in-process through a Java API and ships no standalone executable, so `FFmpegKitConfig.getFFmpegPath()` does not exist and the code was falling back to the literal string `"ffmpeg"`. The log claimed `ffmpeg (available)` on a device with no runnable ffmpeg at all. The decrypt server is now told to skip remuxing and serve fMP4 directly, which players handle.
- **The JS payload now lives in `filesDir` instead of `cacheDir`**, which is where node-bridge resolves its entry script from, and which the OS cannot evict from underneath a running process.
- **A failed decrypt startup now fails fast with its original cause.** `node::Start` is one-shot per process, so retrying cannot succeed; one earlier session logged 35 identical failed start attempts for a single track.

## 1.10.51

- **The decrypt pipeline now logs to the bridge log.** Output from the Node.js decrypt server was being written with `println()`, which only reaches stdout/logcat — so the entire decrypt path left no trace in the logs you can export from the app. It now goes through the normal logger, with error lines flagged as errors. Also added: which Node and FFmpeg runtimes actually resolved (embedded vs system, and the ffmpeg binary path), cache hit/miss and timing per track, bytes streamed and throughput per request, a warning when a stream ends early, full stack traces on decrypt failure, and ffmpeg's stderr when a remux fails.
- **Caching now covers stream and album lookups, not just search.** Eclipse repeats every request 3–5 times per user action, so album and stream lookups were hitting upstream just as often as search was. Album metadata is cached for 5 minutes; stream lookups for only 60 seconds, since they resolve to signed CDN URLs that carry their own expiry. Stream entries are keyed on the host the request arrived on, so a client reaching the bridge over the Cloudflare tunnel is never handed a LAN-only audio URL.

## 1.10.50

- **The APK is now arm64-v8a only, and much smaller.** The embedded Node.js runtime (`libnode.so`) only exists for arm64-v8a, so the bundled ffmpeg builds for armeabi-v7a, x86 and x86_64 — around 40MB each — could never be paired with a working Node runtime. They are no longer packaged. Note this means the APK will not install on 32-bit ARM or x86 devices.
- **Fixed Fantastic search failing with "Content-Length mismatch"** — the upstream CDN sometimes reports a body length that doesn't match the bytes it delivers, which made Ktor throw and wiped out the whole search result. Search responses are now streamed and read tolerantly, and transient failures retry up to 3 times with backoff.
- **Search results are now cached for 5 minutes, with duplicate requests coalesced** — Eclipse fires the same search 3–5 times for a single user action, and every repeat used to hit the upstream API again. That extra load was what got responses throttled and truncated upstream. Repeats are now served from memory, so searches are faster and the upstream sees one request instead of five. Applies to both CyanDL and Fantastic; failed lookups are never cached.

## 1.10.49

- **Bundled Node.js and FFmpeg into Android APK** — the Fantastic addon no longer requires external Node.js or FFmpeg installations. On Android, the Node.js runtime (arm64) and FFmpeg are embedded in the app via `node-bridge` and `ffmpeg-kit`. Desktop continues to use system-installed Node.js and FFmpeg. Added `NodeRunner` and `FfmpegRunner` platform abstractions for the lifecycle.

## 1.10.48

- **Fixed CyanDL addon returning 403 on all requests** — added the required `x-cyan-request: 1` header to all API calls (search, crypto handshake, encrypted stream/album). Also cleaned up request headers to match what the site actually sends.

## 1.10.46

- **CyanDL & Fantastic debug logging** — added detailed logs (`[CyanDL]` / `[Fantastic]` prefixed) to all addon endpoints (manifest, search, stream, album, audio) and to the ECDH crypto handshake and Node.js decrypt server lifecycle, to help diagnose addon issues.

## 1.10.44

- **Eclipse Addons settings card** — new "Eclipse Addons" section in the bridge settings with copyable manifest URLs for CyanDL and Fantastic (shows both internet and local network links, just like the Music card).

## 1.10.43

- **Manifest URL in addon settings** — both CyanDL and Fantastic addons now show their full manifest URL as a copyable text field in settings, so users can easily find and share the link to install the addon.

## 1.10.42

- **Fantastic addon: full server-side DRM decryption** — streams are now decrypted server-side using a Node.js sidecar with WASM modules (hook.wasm for FairPlay, media.wasm for Widevine). The addon extracts resources, manages the Node.js process lifecycle, and serves decrypted M4A audio to Eclipse. Previously, the addon returned raw DRM-encrypted HLS URLs that players couldn't play.
- **Added audio quality setting** to the Fantastic addon (Best ALAC Lossless or AAC 256kbps).
- **Proper Node.js decrypt server** (`decrypt-server.mjs`) bundled as a resource — handles the full pipeline: master m3u8 → variant selection → segment download → WASM decryption → ffmpeg remux → cached M4A serving.

## 1.10.41

- **New built-in Eclipse addon: Fantastic Music** — lossless Apple Music streaming via music.1412520.xyz. Search, album detail, and HLS stream endpoints at `/fantastic/`. Settings for storefront region and catalog language.
- **Fixed: cyan-dl addon couldn't be installed in Eclipse** — settings used `id` instead of the required `key` field, causing "Required value 'key' missing at $.settings[1]".

## 1.10.40

- **Fixed: cyan-dl Eclipse music addon failed to build** (`inner` modifier not applicable inside a standalone object). Removed `inner` from `CryptoSession`; it accesses the object's members directly which works without it.

## 1.10.39

- **The fixed link is registered again every 5 minutes** (was 10) while the same tunnel runs. This is about 288 light calls a day; your Worker writes only when the link really changed.

## 1.10.38

- **The fixed link is registered again every 10 minutes** (was every 6 hours) while the same tunnel runs, in case the relay lost or forgot it. This is about 144 light calls a day; your Worker writes to its storage only when the link really changed.

## 1.10.37

- **Fixed: after the tablet restarts the bridge started its link but showed 0 extensions.** The part that loads extensions was only created when the app screen was opened, so a start by itself (Start on boot, the keep-alive restart) ran with no extensions loaded ("loader is not initialized" in the log). It is now created as soon as the app process starts.

## 1.10.36

- **Now built with the same Compose, Material 3, Kotlin and Android toolchain as CloudStream** (Compose 1.12, Material 3 1.12, Android Gradle plugin 9, compileSdk 37). AnimePahe's settings (and StreamPlay's) still hit a missing method with Compose 1.9 and were closed with "needs a newer app version"; the extensions' own settings screens are built with these newer versions, so they open now.
- **Needs Android 6 or newer** (it was Android 5). The new Compose / Material 3 needs it, and CloudStream has the same minimum.
- **Libraries brought to CloudStream's versions:** NiceHttp 0.4.18 (the bridge's patch applied again), jsoup 1.22.1, ksoup 0.2.6, ktor 3.5.0, Coil 3.3, Material Components 1.14, AppCompat 1.7.1, AndroidX core 1.18 and lifecycle 2.10.
- The CloudStream and desktop checks on every change now also build the release app, so a build problem shows before a release.

## 1.10.35

- **Fixed: the app froze when opening the settings of AnimePahe or StreamPlay.** Both extensions draw their settings with a newer Compose / Material 3 (1.4) than the bridge had (1.8), so the screen broke half drawn and covered the app, taking every touch. The bridge now uses Compose Multiplatform 1.9.3 (Material 3 1.4), and if a settings screen still fails it is closed within 20 seconds with a short notice instead of leaving the app stuck.
- **Backup now holds everything.** Besides what it had, the file now takes the website password, profiles, the Simkl login, the Cloudflare site settings and "start when the phone starts"; the extensions' own settings and logins and the tunnel token were already in it. Without "Include logins and tokens" the website password and the Simkl login are left out. Downloaded copies of the repository lists are no longer written into the file. Importing reloads the website login and the profiles at once, and no longer runs on the thread that draws the screen. Old backup files still import (what they lack is left as it is, never deleted).
- **Backup import also reads a CloudStream app backup** (Settings › Backup › Import): its repositories are added and the extensions' own settings (logins, switches saved with `setKey`) are restored. CloudStream's own screens, watch history, accounts and downloads are not taken. The bridge's own backup files work as before.
- **CloudStream library updated** (the extension API and its 835 extractors) to CloudStream of 28 Nov 2026, with the bridge's own patches applied again. Kotlin 2.4.0 and kotlinx-serialization 1.11.0, the versions CloudStream uses, were needed to read it.

## 1.10.34

- **Back to the code of 1.10.26.** Versions 1.10.27 to 1.10.33 are rolled back (their later changes - the screen-freeze diagnosis, the Compose 1.9 update and the log throttling - are not part of this version). On top of 1.10.26 only the items below were added, and everything that starts the tunnel or stops the bridge now runs in the background so the screen cannot freeze while they work.
- **Start when the phone starts (Settings › Keep running).** Starts the bridge after the phone is switched on, even if it was stopped before. Off until you turn it on.
- **The Stremio link starts with the bridge, on by default (Settings › Keep running).** Stremio Mode (the Cloudflare tunnel and your fixed link) is turned on every time the bridge starts, also after a phone restart, until you switch it off there. It needs cloudflared to be downloaded once (turn on Stremio Mode by hand the first time).
- **The fixed link is checked every 10 minutes** (it was registered again only every 6 hours). When it does not lead to this bridge any more (the relay still points at an old tunnel, so the player shows "Error 1033"), the current tunnel is registered again at once. After the phone slept, one failed tunnel check is enough to replace a dead tunnel. The ideas come from pencarimovie-server: the link is kept on by a saved setting, the bridge can start at boot, and a watchdog brings a dead tunnel back with a waiting time between tries.
- **Fixed: turning Stremio Mode on or off, saving or removing a tunnel token, and starting or stopping the bridge no longer run on the main thread** (checking cloudflared runs it for up to 10 seconds; stopping the server and tunnel took seconds). Starting the bridge waits for a stop that is still under way.

## 1.10.33

- **Newer Compose / Material 3 (1.9).** Extension settings screens built with the newer library (for example AnimePahe from phisherrepo, which crashed on `darkColorScheme`) can now be drawn instead of being closed.

## 1.10.32

- **Fixed: the screen stuck after opening an extension's settings (AnimePahe from phisherrepo).** The log showed that settings screen was built for a newer Compose version than the bridge has (missing `darkColorScheme`), so it broke while drawing and stayed on top of the app taking every touch. The bridge now closes such a broken settings screen at once and shows a short notice instead of freezing.

## 1.10.31

- **Diagnosis for the screen sticking after opening an extension's settings.** When the screen stops answering for 4 seconds the log now records what the main thread is busy doing, and swallowed screen errors are logged with their stack. Send the log after a freeze and the cause can be fixed.

## 1.10.30

- **Fixed: the screen stuck right after opening the app (the add-on link kept working).** Every log line made the whole app screen redraw on the main thread. While extensions load and the bridge starts, dozens of lines arrive each second, so the screen was redrawn without pause and stopped answering touches. The screen now takes at most about 3 log updates a second; nothing is lost, the Logs tab and the log file still get every line. The extension lists and install states are throttled the same way, since hundreds of them change while the extensions load.

## 1.10.29

- **Fixed: the app screen hung (the add-on link and streaming still worked).** The bridge's service ran its whole start - reading the saved state and settings, starting the web server, the stream cache and the tunnel - and its whole stop on Android's main thread, which is the thread that draws the screen. Every start (also each automatic restart by Keep running) and every stop froze the app for as long as that took. Starting and stopping now run in the background, a start waits for a stop that is still ending. (1.10.28 had moved only the cloudflared check out.)

## 1.10.28

- **Fixed: the app froze with "Start the Stremio link with the bridge" on.** Starting the link checked cloudflared (it runs `cloudflared --version`, up to 10 seconds) and started it on Android's main thread. The app hung at every start of the bridge, including the keep-alive restarts, and screens such as Settings would not open. This now happens in the background. Turning Stremio Mode on or off on the Server screen no longer blocks the screen either.

## 1.10.27

- **The fixed Stremio link heals itself.** Besides the tunnel check every 2 minutes (a tunnel that does not answer twice gets a new trycloudflare link, which is registered with your relay), the **fixed link itself** is now checked every 10 minutes. When it does not lead to this bridge (the relay still points at an old tunnel, so the player gets "Error 1033" although the tunnel is fine), the current tunnel is registered again at once; before, that happened only in the next safety round, up to 6 hours later. About 144 relay calls a day.
- **Start the Stremio link at start-up (Settings › Keep running).** "Start when the phone starts" starts the bridge after the phone is switched on, even if it was stopped before. "Start the Stremio link with the bridge" turns on Stremio Mode (the tunnel and your fixed link) every time the bridge starts, so after a restart the add-on link works again without opening the app. Starting from the background needs battery optimisation off for the app (the button is in the same card).
- **After the phone slept, a dead tunnel is replaced at once**: one failed check is enough (it used to wait for a second one, 2 minutes later), and the fixed link is checked right away too.

## 1.10.26

- **Choose the type name the extensions' catalogs and search results are listed under (Settings › Catalogs).** They were always under "Other" in Stremio / Nuvio. Tap **Cloudstream** to list them under "Cloudstream", or type any name ("Extensions", "Bridge", "Dramas"...; letters, digits, spaces, - and _, up to 24) and refresh or reinstall the add-on in the player. Leave it empty for "other". Live TV stays under "tv". Titles saved in the player's library under "other" still open.

## 1.10.25

- **Remove several extensions at once.** Extensions › **Select**: tick the extensions to remove (tap a card or its box; "All shown" ticks every installed one the current search / repository / Installed filter shows), then **Remove N**. A dialog lists them before anything is deleted. They are all removed with one reload; removing them one by one reloaded every extension after each, so the list kept refreshing and each removal took a while.
- **Report card › Can be removed › Remove all N** (tap twice) removes every extension the card found unneeded, with one reload.

## 1.10.24

- **Series and movies are searched under all their English names.** Their name comes from Cinemeta, which uses IMDb's title. When TMDB knows the show by another name (IMDb "Chilling Romance" = TMDB "Spooky in Love"), that name was never searched, because TMDB does not repeat its own name in its list of other titles. Sites that list it only under TMDB's name gave nothing, so the answer had very few links. TMDB's own name, its original name and its English name in every region (US, UK, India...) are now tried before the other alternative titles, all fetched in one request to TMDB. A show TMDB names differently by region, or that was renamed after it was announced, is found under any of its English names.

## 1.10.23

- **Extensions › Report card: see which extensions you do not need, and remove them there.** Every answer sent now records what each extension added: whether it was the only extension with links (without it nothing would have played), whether its link was first in the list, and how many of its links were sent, dropped as duplicates of another extension's link, or hidden by your stream settings. Each extension gets a verdict with the reason: **Needed**, **Backup**, **Useful**, **New** (too early to judge) or one that can go: **Duplicate** (others always had links too and its link was never first), **Dead**, **Weak**, **No titles** (never had what it was asked for), **Unused** (not asked once in a week or more) and **All hidden**. "Can be removed" lists only those, each with **Switch off** and **Remove** (tap twice) buttons. Music extensions are not judged here. The new counts start from this version, so an extension is called a duplicate only after 5 answers.
- **Report card fixes.**
  - **It now keeps what it learnt.** The numbers were saved only when you pressed Reset or when the app shut down cleanly. Android usually ends the app without that, so after every close the card went back to its old numbers and seemed never to update. They are saved every 30 seconds now.
  - **One request counts as one ask.** An extension was counted once for every path a request took (its own id, the other id, each Kitsu entry). One that found links one way and nothing the other way had "2 asks, 1 with links", so its hit rate and grade came out too low. That also slowed it down, since a D or F extension gets a shorter time limit and is searched later. A request that timed out after its links were already in no longer counts as a failure either.
  - **"Switched off" is shown correctly.** It used the wrong check, so an extension switched off from the Extensions list could still look switched on in the card.

## 1.10.22

- **Music: time limits you can set (Settings › Music › Time limits).** "Search for songs" (2-15 s, default 6) is how long a search waits for the music extensions - all asked at the same time - before answering with what has arrived; "Finding the best link to play" (default 8 s) is how long playing a track waits for the other extensions' links. A slow extension keeps searching in the background either way.

## 1.10.21

- **Music: choose which extension is trusted and the sound you want (Settings › Music).** "All extensions equally trusted" lets only the sound decide; otherwise you set the order of the extensions (Up / Down) and the first one that has the track is played. "Wanted sound at least / at most" (Hi-res FLAC, FLAC, 320, 256, 192, 128 kbps) picks a link inside your range first (the maximum saves data); when none fits, the closest one plays. A link found by searching a song's name still always comes last.
- **Music: of the matching tracks an extension has, the most similar one is used** - the fewest extra words in the title and the fewest extra artists - instead of the first one (a different edition of a song, such as Rockabye, could be played).

## 1.10.20

- **All TV channels (A-Z): the same channel from different sources is one entry more often.** "IN| SONY MAX 2 (UK)", "Sony MAX2" and "Sony MAX2 EPG" were three entries. A channel name is now compared without the country tag in front ("IN|", "UK |"), without "EPG" / "STB" / "HDR" / "H265" and similar words besides the quality ones, and with or without a space before its number ("Max 2" = "Max2"). A merged channel is shown under its clean name ("Sony MAX2") instead of the first source's tag-and-quality name. Different numbers (Ten 1 / Ten 10) and languages (Ten 3 / Ten 3 Hindi) stay separate entries.

## 1.10.19

- **Extensions › an extension its developer removed from the repository can be removed.** An installed extension that is no longer in any repository list had no card, so it could not be uninstalled (it stayed loaded for good). It is listed now ("No longer in its repository"), with the usual Remove button; the list is no longer replaced by the "add a repository" page when the repositories are empty or could not be read while extensions are installed.

## 1.10.18

- **Fixed link: video links no longer go through the relay.** With the fixed link on, links the bridge builds for the player's many requests (DASH / ClearKey streams turned into HLS: the manifest and every segment) used the fixed address, so each request was first redirected by the relay. A Cloudflare Worker allows 100,000 requests a day on the free plan and one stream needs thousands. Those links now use the tunnel's own address.
- **Fixed link: a tunnel address seen twice started a second registration loop** (the tunnel's link is read from two places) and put the temporary address back on screen for a while. Each address is announced once now.
- **Fixed link: the id "index" is no longer accepted** (the relay refuses it, so the link would never have worked).
- **Fixed link: the check after a new tunnel link waits longer** (40 s instead of 20 s): a relay may lead to the previous tunnel for up to about a minute after the change, and the fixed link was dropped as "not answering" before that.
- **Music add-on: the Access-Control-Allow-Origin header was sent twice** ("*, *"), which browsers refuse.

## 1.10.17

- **Music: the add-on no longer sees "0 extensions" while extensions reload.** After an install or an update the extensions are unloaded and loaded again; in those seconds a music search came back empty and a track was "unknown" (the song did not play). Music requests now wait (15 s at most) for the reload to end.
- **Music: a dead link no longer stops the song.** The best link is asked for its first bytes before it is handed out; when the host refuses or does not answer, the next best link of the track is used. A link that only works with the extension's headers is fetched by the bridge with them.
- **Music: a cancelled extension call was taken for a failed one.** A timeout or an answer sent early cancelled the extensions still looking; the cancellation was swallowed as an ordinary error (the "DeferredCoroutine was cancelled" lines in the log) and the call went on. It is passed on now.

## 1.10.16

- **Music: the extension order for playing is now Octave, Arcod, Monochrome, MusicBox.** When several extensions have the track, the first one in that list wins, whatever the others' quality (a link found by searching the song's name still comes last). The answer is sent as soon as no extension earlier in the list is still looking, or 1.5 s after the first exact-track link at the latest.

## 1.10.15

- **Fixed link: two relays - your Cloudflare Worker or pencarimovie-server.** The Vercel Rockon relay is no longer offered (it slept when idle, which delayed requests). "Your Worker" is now the first choice; a bridge that used the Vercel relay moves to it, so set up the Worker (Settings › Fixed link: steps and a Copy Worker code button) and install the add-on again with the new link.

## 1.10.14

- **Fixed link: the Worker code is in the app.** Settings › Fixed link › Relay "Your Worker" now shows the setup steps for the Cloudflare dashboard and a "Copy Worker code" button, so the Worker can be set up from the phone without opening GitHub.
- **Worker code: plainer JavaScript and a clear message.** The relay code avoids newer JavaScript syntax, and when the KV storage is not connected it now says so ("add a KV namespace binding named RELAY") instead of failing.

## 1.10.13

- **Fixed link: your own Cloudflare Worker as the relay.** Settings › Fixed link has a third relay, "Your Worker": the Rockon relay running on your own Cloudflare Worker (worker/rockon-worker.js in the Rockon repo), with the Worker's address typed in once. A Worker answers from a Cloudflare server near you and does not go to sleep like the Vercel function, so every add-on request starts sooner. The fixed link becomes https://<your worker>/<id>.

## 1.10.12

- **Music: a track starts sooner.** Playing a track waited for every music extension (up to 8 s) before answering. It now answers at once when a hi-res link from an extension that plays the exact track is in (nothing can beat it), 1.5 s after the first link from such an extension, and at 8 s at the latest; slower extensions are left out.
- **Music log: how long the bridge took.** The search and "playing" lines now end with the time the bridge itself took (ms), so a delay before the request reaches the bridge (the fixed-link redirect, the tunnel, the network) can be told apart from the bridge's own time.

## 1.10.11

- **Music search sometimes gave no results.** The answer waited for the slowest music extension (up to 8 s plus the tunnel), and the app sometimes gave up first - the log showed "Incoming request ended abruptly" and nothing appeared. A search is now answered after 6 s at most, or 1.2 s after an exact match (every searched word, the title itself) arrived; a slower extension keeps searching in the background and its results are kept for when the track is played.
- **Music: artists with "-" or "/" in their name were not found.** Several music services read "CHEN-K Berang" as "CHEN but not K", so only unrelated songs came back. Such searches now also run with spaces ("CHEN K Berang"), and the results of both are used.

## 1.10.10

- **Music log: what a search sent back.** Each search now logs how many tracks every music extension found and the first five tracks sent to the app (title - artist [extension]). When the app plays nothing after a search, this shows whether the song was among them.

## 1.10.9

- **Music log: what played and why.** Every played track now logs its links and the one picked (also when only one extension had it), says when the link was found by searching the song's name (MusicBox, YouTube converters), and an extension that did not have the track lists the closest titles it did have, so a wrong rejection can be seen.

## 1.10.8

- **Music: the right song before the best quality.** Links are now ordered by how sure they are to be the exact recording, then by quality: the catalogue extensions (Monochrome, Octave...) that play the exact track they list come first; MusicBox, which finds its links by searching the song's name on download services, comes after them; YouTube converters and Spotify downloaders come last.
- **Music: stricter title and artist match.** An instrumental, karaoke, remix, live, acoustic, cover, sped-up/slowed/lofi, extended or reprise version no longer counts as the song (before, "(Instrumental)" in brackets was simply dropped, so an instrumental could play instead of the song). An artist must match by full name ("Matthew Ifield"), not by one shared word. Titles with " - " in them ("Ghalat Fehmi - From \"Superstar\" - Asim Azhar") are split at the last dash, so their artist is read correctly. Search lists such versions below the original unless they were searched for.

## 1.10.7

- **Music: the best link was ranked on the name only.** The quality an extension sets on a link (MusicBox "1411p" = CD FLAC) was ignored, so an unlabelled .mp3 (Arcod) beat lossless links from MusicBox and Monochrome. The link's quality now counts (1000-1999 kbps = lossless, 2000+ = hi-res), and the log lists every link with its rank.
- **Music: a different song with the same title was mixed in.** An extension's result with no artist was accepted on the title alone, and "D'tour" split into "d" + "tour", so the lone "d" matched other artists. Both artists must now be known and share a real word (apostrophes no longer split names); the log names the track each extension matched.

## 1.10.6

- **Music: the best link from every music extension.** With several music extensions installed, playing a track now asks all of them for that track at the same time (8 s at most for the others) and plays the best link: hi-res FLAC > FLAC / lossless > 999 kbps > 320 kbps > ... ; 30-second previews always come last. The log names the extension and link that was picked.
- **Music search: most accurate first, no duplicates.** The same track found by several extensions is listed once, and tracks that match the search best (title and artist) come first.
- **Music links go out without headers.** Audio hosts play without them, so music links are no longer sent through the bridge's media server or relay even when the extension attached headers (only an extension's local 127.0.0.1 link still is).

## 1.10.5

- **Fixed link: the check after a registration skips the relay's cache.** Rockon now lets its CDN answer repeat redirects for a few seconds; the bridge's own "does the fixed link work" check adds a unique query so it never gets a cached answer still leading to the previous tunnel (which made it keep the temporary link).

## 1.10.4

- **Fixed link: far fewer calls to the relay.** The 2-minute tunnel check asked the fixed link (so the relay) for the manifest every time - about 21,600 relay calls a month for a bridge left on. It now checks the tunnel itself.
- **Fixed link: registered when the tunnel link changes, not every 15 minutes.** With Rockon and pencarimovie alike, a new tunnel link is registered at once and the same link again only every 6 hours (a safety round in case the relay lost the entry); a registration that was refused is still retried every 15 minutes. A bridge left on 24/7 now makes a few hundred relay calls a month instead of about 27,000-30,000.

## 1.10.3

- **Fixed link: Rockon relay.** The fixed link for the free temporary tunnel can now use Rockon (`https://rockon-xi.vercel.app/<id>`) instead of the pencarimovie-server relay. Pick the relay in Settings › Fixed link; turning the fixed link on for the first time uses Rockon. Installs that already had it on keep pencarimovie (and their link) until they switch. Changing the relay changes the link, so the Stremio add-on has to be installed again with the new one.

## 1.10.2

- **Music add-on: one link again, and it no longer slows the bridge or the tunnel.** The per-extension links (`/music/e/<name>/manifest.json`) are removed; `/music/manifest.json` serves all music extensions. Music work now runs on its own small thread pool (a search typed letter by letter or a slow extension can no longer use up the threads the main add-on and the tunnel check need), a search is kept for 90 s and asked only once when the same one arrives twice, the limits are shorter, and a plain audio link is handed to the app as it is instead of being downloaded whole by the media server first (only links that need headers or live in an extension's own server are prepared).

## 1.10.1

- **"List every quality separately": the 1080p / 720p / ... entries had no sound.** Each entry pointed straight at one rendition of the master playlist, so when the sound lives in a separate audio playlist (most anime and many embed hosts) the player got a picture with no audio, and lost the subtitle tracks too. Each entry now plays the master playlist with only that resolution kept (served by the relay), so its audio and subtitle groups stay.
- **"Always play the highest resolution": some links played without sound.** A separate audio playlist was only noticed when its attributes were written in one order (TYPE before URI); written the other way round, the link was switched to the bare top rendition, which has no sound. The check now reads the attributes in any order, and a rendition whose codecs name no sound codec is never played on its own.
- **Music: one link per music extension.** Besides the link with all music extensions (`/music/manifest.json`), each music extension has its own: `/music/e/<name>/manifest.json` (listed in Settings > Music), so every user can add only the music extensions they like.

## 1.10.0

- **Music add-on for the Eclipse app.** A separate link, `http://<bridge>:8080/music/manifest.json` (shown in Settings > Music), serves the music extensions (Monochrome, MusicBox: extensions of the "Music" type) with Eclipse's add-on protocol: search for songs, albums and artists, album and artist pages, and playback (lossless first; links that need headers go through the media server / relay). Music extensions are no longer part of the main add-on, the profiles or the NSFW link, so their catalogs no longer show in the other manifests. The website's Music page keeps working.

## 1.9.9

- **AniPM (media.settlar.io): a Cloudflare block page ("HTTP 403") even with the right headers.** The log of v1.9.8 showed the host's Cloudflare refusing the bridge while CloudStream's own player plays the same link. The bridge talks HTTP/1.1 only (so that parallel connections are real ones); a refused request is now asked again over HTTP/2 - what a browser and CloudStream's player use - and that is kept for the host when it works. The log line for a refusal also names the Cloudflare error code when there is one.

## 1.9.8

- **AniPM (media.settlar.io) playlists still refused with "HTTP 403".** Their player host wants the headers its own embed page sends. An extension build that leaves them out still plays in CloudStream's player, but not through the bridge. The relay, the media server and the quality check now add `Origin: https://embed.settlar.io` and `Referer: https://embed.settlar.io/` to requests for that host when the extension did not send them. (Hard-sub links also need the extension to send the `X-Settlar-Key-Proof` header; the bridge forwards it when present.)
- **The log says why a link was refused.** A 401 / 403 from a playlist now names which of Origin / Referer / Key-Proof / Cookie were sent and the first part of the host's answer (for example a Cloudflare block page).

## 1.9.7

- **AniPM (media.settlar.io) links were refused with "HTTP 403" through the relay and the media server.** Their links are signed for the public address of whoever asked for them. The extensions connect IPv6-first, the relay and media server went out over IPv4 - and on mobile networks such as Jio the two leave from different public addresses, so the host refused the bridge. The relay, the media server and the quality / header checks now connect the way the extensions do; a request still refused is asked again over IPv6 only and IPv4 only, and the kind that works is kept for that host.

## 1.9.6

- **Signed playlist links that are good for one read** (or a very short time) were read by the quality check while the list was prepared, then refused when the player asked for them ("HTTP 502 Bad Gateway"). The player's first request now gets the copy that was just read.
- **Tunnel: a changed address is said plainly.** A free temporary tunnel gets a new address every time it starts again - also after the tunnel check restarts it - and the player keeps calling the old one ("Error 1033"). The log now says when the address changed, with the new add-on address to install (or turn on Stable Link for one address that stays).
- **Tunnel check: time the app was held by the system is noted.** When the phone was asleep or battery saving held the app, nothing checked the tunnel; the log now says so and the check runs at once.

## 1.9.5

- **A playlist that starts with a byte-order mark was refused** as "not a playlist" by the relay and the media server (players skip the mark); it is read normally now.
- **The log says why a relayed link did not play.** When a host refuses the playlist, a segment or a file, or answers with something that is not a playlist, the reason (HTTP code, or the start of what came back) is written to the log - the player only shows "loading failed".

## 1.9.4

- **HLS links whose address has no ".m3u8" did not play in the player** (AniPM's hard-sub links, `https://media.settlar.io/v1/object/…`). The bridge knew they were playlists (the extension marks them so), but unless they needed headers it handed them to the player as they were - and a Stremio player, which is not told the type, took them for a video file. Such links now always go out through the relay, under an address that ends in ".m3u8".

## 1.9.3

- **Links found by the search went missing from lists read from the cache, with no reason given.** A site link that runs out within a few minutes (Vedu, Netflix and others hand out such links) was never kept in the saved list, so the "Refresh" entry counted it ("Vedu: 6") but the list - answered from the cache - had none of them and the search report said nothing. Such links are kept now until their own end time, and links a saved list has lost are shown in the search report as found and dropped, with the reason ("the site's link expired after it was found").
- **The search report names extensions the way the "Refresh" entry does** ("Vedu", "Cwunchyroll"), not by their plugin file ("StreamHubOne"), so the two can be compared.

## 1.9.2

- **Live channels through the media server started slowly and fetched what nobody watched.** When a live playlist was opened, fetching ahead began at its top - the oldest part of the broadcast, up to 30 segments - in front of the segments the player actually asked for, and on a channel with a long rewind window one more old segment was downloaded for every new one. It starts at the live edge now.
- **Stream lists with many subtitles are built faster:** the subtitle list, the same for every link of a title, was converted again for each link.

## 1.9.1

- **Media server: connections no longer wasted after a jump.** An extra connection kept fetching the part the player had left behind (to the end of its 64 MB request, up to sixteen at once) while the new position waited; it now lets go and takes a piece ahead. Bytes written into a part already deleted behind the player are no longer counted as stored (a later jump back there cut the stream). A paused player's open connection is what marks the playing position, not the last short read elsewhere in the file.
- **Media server: one connection per piece when the buffer was thin.** Connections sitting side by side asked for a long span, used 512 KB of it and dropped the answer - a new connection and handshake for every piece. A connection that cannot go past its piece asks for exactly that piece now, and is reused.
- **HLS segments are sent from disk in steps** instead of being read into memory whole for every request; byte-range pieces are capped when the host gives no length.
- **Relay: a fast HLS host was judged too slow** when its first segment did not finish inside the 2 s measurement; what arrives in that time is measured now.
- **Website:** hardcoded subtitles stopped being redrawn after the player is closed; opening two titles quickly no longer shows the first one.
- **Links from extensions were collected in lists that are not safe for several threads.** Extensions hand over their links and subtitles from many threads at once; the bridge put them into ordinary lists and sets. Links could be lost without any message, an extension's whole answer could be thrown away by an error, and a set could be damaged so that a thread kept spinning on it. The collections are thread-safe now and are copied before they are read (an extension that ran out of time may still be adding).
- **A failed download can no longer replace a working extension.** The answer's status was not checked, and for repositories without a file hash whatever came back was saved as the extension - an error or rate-limit page, or a Wi-Fi login page. An error status is refused now, and anything that is not an extension file (a zip archive) is dropped and the installed one kept.
- **Website player:** a subtitle made in the page (an uploaded file, or after changing the subtitle delay) left its copy in the browser's memory each time; it is released when the track is removed.
- **Desktop:** the browser opened to solve a Cloudflare check could freeze, because nothing read its log output and the pipe filled up. Its output is discarded now.
- **Code audit of the bridge, the Android app and the desktop app (fixes below).**
  - **Security.** A Cloudflare tunnel stopped while it was still starting was started anyway afterwards and never stopped: the bridge stayed reachable from the internet with the tunnel shown as off. The website's limit of 5 wrong passwords a minute did not hold for guesses sent at the same moment. A saved Cloudflare clearance was sent to unrelated sites sharing an address (`*.workers.dev`, `*.pages.dev`, `*.github.io` ...). The DASH manifest parsers allowed external entities.
  - **Android: memory and speed after extension reloads.** Every reload (install, automatic update, watchdog) left the old extensions, their extractors and their JSON type notes in CloudStream's app-wide lists, so memory grew until Android closed the app; the bridge's network steps were also added to the extensions' HTTP client again on every reload. Both are cleaned up / added once now.
  - **Android: extension settings.** Saving one setting wiped the whole settings store and wrote back only the text values known at start-up - anything an extension saved through Android's own preferences was lost. Only the changed entry is written now.
  - **Extensions list.** Installing or updating several extensions at once could drop one from the installed list (and save it like that). "Update all" reloaded every extension once per update; it reloads once now. "Update available" marks no longer disappear after a reload. A second start while the first is still running is ignored (Android service and desktop).
  - **Stream lists.** One subtitle file name that is not valid URL-encoding failed the whole list. The HLS quality check, the file-size check and the Pixeldrain check could hold a list for twice their time limit, and a failed quality check was remembered for 30 minutes. Links on `workers.dev` and Google download hosts were cached for 12 hours though they expire within the hour. A request that joined a search in the instant it was cancelled got no list. The phone's network address was worked out again for every subtitle track. An extension's instant answer to a paged search was never delivered (the search hung).
  - **Extension-local playlists** (extensions that run their own local server) sent the TV to its own address for segments; such links are relative now.
  - **Anime.** A network failure was remembered as "not an anime" / "no Kitsu entry" for hours; a half-read franchise was cached; a year-only title lost its name; an entry without an episode list answered for every episode.
  - **DASH / DRM.** Live channels with duration-only templates asked for segments from the start of the broadcast; fragments with one default sample size stayed encrypted; some index boxes failed decryption; codec boxes of AC-3 / E-AC-3 / AV1 / VP9 / Dolby Vision entries could be dropped; a box of size 0 cut the segment short.
  - **App update.** The update was read into memory whole (60 - 120 MB) before being saved, which could end the app on a small device; it is streamed to a file now, a download cut short is rejected, earlier downloads are removed, and the app's own DNS is used.
  - **DNS over HTTPS.** With the resolver unreachable every lookup waited for two time-outs before the normal DNS was asked; it is skipped for 30 seconds now and the fallback answer kept for a minute.
  - **Cloudflare.** A clearance was thrown away when a request that never carried it was challenged; one saved under the main domain was never removed by a sub-domain's refusal; a compressed TMDB answer could be kept and handed out as unreadable bytes.
  - **Files.** Settings and state files are written to the side and swapped in, so a crash in the middle of a write no longer leaves an empty or half-written file (installed list with a backup copy, repositories on desktop, converted subtitles, extension jars on desktop).
  - **Smaller leaks and waste.** DNS caches, the live-DASH sequence table, unused seek-check jobs, a per-tunnel HTTP client, patterns compiled again for every link / subtitle / audio track, the TMDB lookups blocking past their time limit, the home-page cache keeping removed catalogs, UTF-16 subtitles read as gibberish, the Simkl library failing as a whole on one network error.

## 1.8.53

- **App screens.**
  - **Settings froze when opened.** The Media server card counted the whole cache folder (thousands of files once a few GB are cached) on the thread that draws the screen; "Clear cache" deleted gigabytes on it too. Both run in the background now.
  - **The closed screen stayed in memory while the server ran (Android).** Two app-wide hooks (save / open a backup file) pointed back into the main screen and were never cleared, so the whole closed interface stayed in memory for as long as the server kept the app alive.

## 1.8.52

- **Fifth round of fixes.**
  - **Signed DASH and subtitle links: the address was decoded twice.** `/decrypt`, `/init_decrypt`, `/proxy/mpd` and `/proxy/subtitle` URL-decoded the address again after the server had already done it, turning the `%2B` / `%2F` / `%3D` of a signature into `+`, `/`, `=` and a real `+` into a space - the host then answered 403.
  - **Decrypt cache could hand out the wrong segment** for hosts that number their segments in the query (`/segment?n=5`): all of them shared one cache entry. The query is only left out of the cache key when the path names a file.
  - **DASH look-ahead asked for files that do not exist**: the next segment's name was made by replacing text, which also changed the `4` of `.m4s` and dropped leading zeros.
  - **Start-up crash from an oversized saved-results file.** The file is read into memory whole; one written by an older version could be bigger than the app's memory, so the app died at every start. Such a file is dropped, and what is loaded respects the memory budget.
  - **Logs screen lost lines** when several things logged at the same moment (two writers overwrote each other); adding a line is now one atomic step, and the screen keeps 300 lines instead of 100. The log file was never affected.
  - **A site that no longer exists was looked up over and over** (system DNS, then five resolvers, up to 8 s each, for every request). "No such host" is remembered for 60 seconds - only when a resolver really answered, never while the device is offline.

## 1.8.51

- **Fourth round of fixes.**
  - **A folder and a file per link, written while the list was answered.** Every link of every list got its own folder in the media cache (500 links = 500 folders and file writes before the player had its answer), and the cache-size check then walked all of them about once a second during playback. Now it is one small file per link in one folder, written in the background; folders are only made for links that are played, and the size check reuses its answer for 4 seconds.
  - **The playing video's session cookies were thrown away** when 200 per-link connection settings had built up (all were wiped at once). Only the ones unused for longest go now.
  - **Pixeldrain links:** all of a list's links were resolved at the same instant (30+ requests to one host at once), and when the 5-second limit ran out the answers that had arrived were discarded too. At most 8 at a time now, and finished answers are kept.
  - **Extension-local links** (media server off, no fixed address) were built on the bridge's default address instead of the one the player used, so a TV could get a link to 127.0.0.1.
  - **Low memory:** the big caches (kept result lists, live lists of finished searches, saved results) are now freed too when the system reports low memory.
  - **Next-episode preparing** no longer searches every extension for an episode after the season's last one (when the episode count is known).
  - **Search cache:** expired entries are removed instead of staying until the same search is made again.

## 1.8.50

- **Third round of fixes.**
  - **The quality check could turn a signed HLS link into a dead one.** Reading a master playlist to label the resolution used the old way of combining addresses: on a signed address with unusual characters the top rendition stayed a bare relative name, and that name replaced the link's address.
  - **DASH segments signed after a `?`.** For segment paths starting with `/` the `?` was encoded as `%3F`, so the token became part of the file name (404).
  - **Cloudflare browser left in memory (Android).** The hidden browser that solves a check was only closed from the page's own answers; when the page stopped answering, it stayed for good. It is now always closed when its time is up.
  - **Tunnel start could hang** on the cloudflared version check (its output was read before the 10-second limit applied); the process's output reader is closed when it restarts.
  - **Styled subtitles:** the "already converted" check never matched, so every track was queued again on each reload; and only the first 60 tracks of a list are now fetched ahead (the rest when a player asks), instead of possibly thousands per search.
  - **Website login:** the limit on wrong passwords used an address taken from a header any visitor can set, so it could be bypassed. The real connecting address is used; Cloudflare's header is only believed for requests that come in through the tunnel.

## 1.8.49

- **More memory and stability fixes.**
  - **Every search kept its full link list in memory for ever.** The live list a search fills while it runs (every link found, with subtitles: often 1-3 MB) was never removed afterwards - one per title and episode ever searched. Only running searches and the last few finished ones are kept now. This was the biggest leak.
  - **Saved results are limited by size, not only by number.** 3,000 entries could be several hundred MB when many were big lists; the budget now follows the memory the app may use.
  - **A segment could be saved damaged.** After a failed download, two requests for the same HLS segment could write the same temporary file at once.
  - **Less CPU while buffering.** While a player waited for data the media server checked about 330 times a second per connection; it now slows down when nothing has arrived for a moment.
  - **The watchdog no longer restarts the web server while a video is being served** (a failed health check then only means the server is busy).
  - **Extension auto-updates wait while a video is playing** (reloading extensions stops their local servers, and the video with them); they are installed at the next 30-minute check.

## 1.8.48

- **Built-in cyan-dl Eclipse music addon.**
  - Adds a new Eclipse Music addon at `/cyan/` that serves lossless music from Amazon Music via cyan-dl.
  - Search, album detail, and streaming endpoints following the Eclipse addon protocol.
  - ECDH (P-256) + HKDF-SHA256 + AES-GCM crypto session for authenticated API requests (album, track, stream).
  - Region and codec settings (FLAC/AAC/MP3) exposed as Eclipse addon settings.
  - Completely separate from any other Eclipse addon in the bridge.

- **Memory leaks and crash risks fixed.**
  - **Media server: every link ever listed stayed in memory.** Each link of each result list is registered (address + headers), hundreds per search, and nothing was ever dropped. The list is now emptied when it passes 3,000 entries (each one is also saved on disk and read back when needed).
  - **Decrypted DASH segments stayed in RAM after playback stopped.** Cleaning only ran when the next segment was asked for, so the last minute of video (tens to hundreds of MB) stayed until something else was played. It is now cleaned on a timer, and limited to 96 MB in total instead of 150 segments of any size.
  - **Old result lists were kept.** The "earlier bigger list" kept for 30 minutes per title was never removed after that, until 300 had piled up. Expired ones are removed on every write and at most 60 are kept.
  - **A link labelled HLS that is really a video file was read into memory whole** (by the relay and by the media server), which can end in an out-of-memory crash. Playlists are now read up to 16 MB and segments up to 128 MB; a bigger "segment" is passed straight through.
  - **Subtitle / manifest proxy** refuses an answer over 32 MB instead of reading it into memory.
  - **Cloudflare probe** built a new network client (own threads and connections) on every probe; it now reuses one.
  - **Short-link resolver** left its client open whenever the request failed.
  - **Website login** kept one counter per visitor address for ever; **public-address check** kept every host name for ever. Both are bounded now.

## 1.8.47

- **Relay and media server: fixes for HLS links with several audio / video tracks and for signed HLS links.**
  - **Signed links with unusual characters.** A playlist address containing characters like `|`, `{`, `}`, `^` or a space could not be combined with the relative links inside it, so the player was sent to this bridge for a segment that did not exist (404). Links starting with `?` and hosts without a path were combined wrongly too. Both the relay and the media server now use the same resolver the download itself uses.
  - **Playlists that redirect.** The media server resolved relative links from the address it asked for, not the one the playlist really came from after a redirect (signed links often redirect). It now uses the final address, as the relay already did.
  - **Expired segment links.** When a segment of a finished (VOD) playlist answers 403 / 404 / 410, the media server loads that playlist again and uses the new link of the same segment, for it and all later ones. The log says `the segment links had expired - the playlist was loaded again`. If the playlist's own link has expired too, this cannot help.
  - **Audio and subtitle playlists.** `#EXT-X-MEDIA` and I-frame lists are now always treated as playlists by the media server, whatever their name ends in (before, one without `.m3u8` was saved on disk like a segment and never loaded again). Keys given as `data:` or `skd:` are left alone.
  - **Separate audio and video.** Read-ahead while paused now works per playlist, so audio and video are both fetched ahead (it followed only whichever was asked for last). The default audio playlists are loaded ahead with the video's when the master is opened.
  - **Smart switch.** An audio or subtitle playlist no longer decides relay / media server for the whole link: when the player opened it before the video's, the link was judged on the audio's bitrate and always went to the relay.
  - **One file cut into byte ranges (`#EXT-X-BYTERANGE`).** The media server downloaded the whole file into memory for each piece; it now fetches and keeps only the pieces (with read-ahead), and passes through any piece over 64 MB. The smart switch measures only the first piece.
  - **Best quality only.** When the same resolution is listed once per audio group (AAC, Dolby…), one entry per group is kept, so the player can still pick audio its device can decode.

## 1.8.45

- **Media server: a pause now banks much more video, so playback does not run dry soon after it carries on.**
  - **Deeper read-ahead while paused.** When the player has not read for 15 s (you paused, or the player filled its own buffer - Nuvio's is small), the read-ahead window grows to 3 times the *Read-ahead* setting (always inside the cache limit, leaving room for the part kept behind the player), and all the connections keep filling it. It stays grown for 10 minutes after the last read, then goes back to the normal size. A player that is waiting for data is not treated as paused.
  - **HLS the same way.** While no segment has been asked for for 15 s, up to 3 times the *Prefetch segments* setting (at most 120) are fetched ahead, for up to 10 minutes (it was 3).
  - **Old data behind the player is deleted by the 2-second check too**, not only when the main download happens to write: a window filled by the extra connections could otherwise leave more and more behind the player.
  - The 15-second health line in the log now also shows the size of the window (`window 1536 MB`).
  - If the host is slower than the video for a long time, no read-ahead can stop the buffering for ever: it only delays it by the time banked. For a high-bitrate file, raise *Read-ahead* in the settings (the window counts bytes, not seconds).

## 1.8.44

- **Extension-local links (GoTaku, ReAnime…) are saved in the media server and stay in the list after the search ends.** A link like `http://127.0.0.1:37341/…/master.m3u8` is now copied (playlists and the first segments) the moment a search finds it, even when *Cache HLS* is off, and played from that copy; the link is kept in the cached list for 10 minutes (the extension's token) instead of 3, and a saved copy stops it being treated as dead when the extension's server forgets it. Later segments still need the extension's server and an unexpired token.

## 1.8.35

- **Media server: a refusing host is probed again instead of being capped for 2 minutes.** One HTTP 200 answer to an extra connection (seen on pixeldrain mirrors) capped the whole host at 3 connections for 2 minutes, so raising the setting from 8 to 16 changed nothing. Now a refusal takes away one connection (never below 2), the allowance grows by one every 15 s while the host stays quiet until the setting is reached again, a 200 to a range that starts at the beginning of the file is used instead of counted as a refusal, and the log says `using N connections to it for now, trying more later`.

## 1.8.34

- **Media server: a host that refuses downloads no longer gets hammered.** When a host answered an extra download connection with anything but a part of the file (429 too many requests, 503, 403…), that connection asked for the same piece again at once, without waiting and without a word in the log - which made a host that limits connections or requests refuse more and buffer more. Now each refusal makes the connection wait longer (up to 10 refusals in a row, then it leaves and is started again later), the host gets at most 3 connections for 2 minutes, and the log says so once: `[MediaServer] <host> answered HTTP 429 to a download request - using at most 3 connections to it for 2 minutes`.

## 1.8.33

- **Anime link order:** resolution first, then hardsub, then sub before dub (dub first when *Anime audio* is set to dub; unlabelled links in between), then the preferred audio languages.
## 1.8.32

- **Reloads of a finished search answer in about a second.**
  - When the links found and the stream / formatter / media-server settings are the same as last time (within 10 minutes), the list prepared then goes out at once. The quality and seek checks, sorting and formatting are not run again. Changing a setting or new links arriving prepares it again.
  - Extensions that serve links from their own local server (ReAnime, GoTaku…) now get 2.5 s to hand out fresh links on a reload instead of up to 12 s. If they're slower, their search finishes in the background and the next reload uses those links.
## 1.8.31

- **Media server: smoother playback of high-bitrate files**, tuned for TV players such as Nuvio TV, which buffer up to 45 s / 200 MB themselves:
  - **Real parallel connections.** Downloads now use HTTP/1.1. Over HTTP/2, all 8 "connections" of a file were multiplexed on one TCP connection, so they were no faster than one.
  - **Small pieces next to the player.** The 48 MB after the reading position is fetched in 2 MB pieces shared by all connections, and 8 MB pieces further on. One connection no longer holds the player up with a big piece.
  - **No duplicate downloads.** Connections claim their parts, and the main download skips parts another connection is on. The main download is only moved when the player is really low (under 24 MB or about 10 s), nobody is fetching that spot, and at most every 15 s. Before, it was moved every 5 s while the window refilled and fetched the same parts as the extra connections.
  - **Room for the TV's own buffer.** The read-ahead is at least 256 MB, and 320 MB is kept behind the reading position (was 128 MB), so a short seek back doesn't download again what the TV already had.
  - **Health in the log every 15 s:** MB ready ahead (≈ seconds), the host's speed and connection count, and how fast the player reads (≈ the video's bitrate). A warning shows when the host is slower than the video.
## 1.8.30

- **Relay: no more stopping mid-video.** The relay now reads the host ahead through a small 4 MB pipe, so the host keeps sending while the player is busy. When the host drops or stalls the connection (15 s without data), the relay asks again from the byte it reached, up to 6 times with growing waits, and the player never sees the answer cut short. Before, a dropped connection ended the answer early and the player had to buffer and reconnect. Every pick-up is logged (`[Relay] … picked up again`).
- **Better keep-alive on Android** (Settings → *Keep running*):
  - The bridge starts again by itself after a phone restart and after an app update, if it was running before.
  - A check every 15 minutes, and a few seconds after the app is swiped away or the service is closed, starts it again if Android closed it.
  - The web server is tested every minute with a request to itself. If it stops answering twice in a row, it's restarted on the same port without reloading the extensions.
  - Pressing **Stop** turns all of this off until you start the bridge again.
  - The new card shows whether battery optimisation is off for the app, with a button to allow running in the background, and opens the phone maker's auto-start screen (Xiaomi, Oppo/Realme, Vivo, OnePlus, Huawei/Honor, Samsung…) or the app's settings.
## 1.8.29

- **Website player: brightness on a 0–100% scale**, like a phone's slider. 50% is the normal picture, 100% the brightest (twice as bright) and 0% half as bright. A level set before is carried over.

## 1.8.28

- **Website player: brightness.** Player → ⋯ → *Brightness* (presets or ±10% steps), the keys `b` / `Shift+B`, or on a phone or tablet a swipe up or down on the left half of the picture. It's remembered in that browser.

## 1.8.27

- **Website: what you already watched on Simkl is marked watched.** With Simkl linked, the site marks the movies and episodes you watched on Simkl (completed shows: every episode). It checks again every 10 minutes while the site is open. The bridge follows Simkl's sync rule: it asks `/sync/activities` first, reads the library only when something changed, and after the first read fetches only the changes (`date_from`), at most once every 5 minutes. An episode you unmark on the site by hand stays unmarked. Anime series use Simkl's season numbers.
## 1.8.26

- **Simkl works without making your own app.** A Client ID is built in, so linking is just *Link my Simkl account* and the code. Every Simkl call now names the app (`app-name` / `app-version`), as Simkl asks. Your own Client ID can still be saved in Settings; leaving it empty uses the built-in one.
## 1.8.25

- **Simkl on the website.** Settings has a new Simkl section: paste the Client ID of a free Simkl app (made at simkl.com/settings/developer), press *Link my Simkl account* and enter the shown code at simkl.com/pin. Then a **Simkl** tab appears with your library (Watching, Plan to watch, Completed, On hold, Dropped; titles open like any other), and a movie or episode is **marked watched on Simkl when 85% of it has played** (also marked watched on the site, and sent once per title). The Client ID and the account's token stay on the bridge (`simkl.json`), not in the browser. Titles Simkl has no TMDB id for are not shown in the library.

## 1.8.24

- **The log is saved to a file** (`logs/bridge.log` in the app's data folder), so it survives a crash or the app being killed. Each start is marked with an "app started" line, and a crash writes its error and every queued line before the app closes. The **share** button on the Logs tab sends the file to any app (on desktop it opens the folder). The file is cut at 2 MB, with the previous part kept as `bridge.1.log`. Lines are queued and written in batches by one low-priority thread, so logging never waits for the disk.
## 1.8.23

- **The relay follows "Which links"** (Only links that need headers / Those + all HLS / Every link), like the media server. With both on, every link the mode picks starts on the relay and the smart switch hands it to the media server only when the host is slower than the video's bitrate. A fast FSL / Pixeldrain / workers link in "Every link" mode now plays through the relay instead of being downloaded to the device. With the relay alone, the mode decides which links pass through it.
## 1.8.22

- **Fixed: links out of resolution order with "Preferred audio languages" set.** The language preference was sorted before resolution, so the list came in blocks (links with the first language, then the second, then unknown audio), each going 4K → 720p again. Resolution is the first key again; the preferred languages now come first among links of the same resolution.
## 1.8.21

- **Smart switch between the relay and the media server** (when both are on). When a header link starts playing, the bridge compares the host's speed with the video's bitrate, in 4 seconds or less:
  - Files: the first answer is read for up to 4 s, and those bytes still go to the player, so nothing is downloaded twice. The bitrate is the file size over its running time, read from the MKV header or else the usual length of a movie (120 min), an episode (45) or an anime episode (24).
  - HLS: the first segment of the playlist is fetched (4 s at most). Its size over its length gives the bitrate. A master playlist's BANDWIDTH is used when it is known.
  - If the host is faster than the bitrate × 1.25, the relay passes the link through. If it is slower, stalls or doesn't answer in time, the media server takes it over and downloads ahead. A host's speed is remembered for 15 minutes, so its next link is decided at once.
  - The log says how each link plays: `[Play] host / file: playing via relay` or `via media server`, with the speeds and how long the decision took.

## 1.8.20

- **Relay (Settings → Media server → Relay, off by default).** Links that need a Referer, cookies or a solved Cloudflare check pass through the bridge with those headers, straight to the player. Nothing is downloaded ahead or written to disk, and range requests (seeking) are passed on.
  - HLS: only the playlists are fetched and rewritten. Segments are checked once per host: if they play without the headers they keep their real address and go from the host to the player directly. Otherwise they, and encryption keys, pass through the relay. The website's player gets every segment through the relay, because it needs CORS.
  - Links whose host plays them without the headers (checked like "Only links that need headers") are not relayed at all.
  - With the relay on, it takes header links before the media server. The media server still handles the other links its mode picks. The switch saves at once and shows how many requests were relayed.

## 1.8.19

- **NSFW extensions (Settings → NSFW).** An extension counts as NSFW when its repo entry lists the "NSFW" type (like the CXXX repo's), decided per extension, so a repo can mix both. NSFW extensions are never part of the main add-on, the website or the profiles.
  - **Show NSFW extensions** (off by default): lists them in the Extensions and Server tabs and the report card, to install them and switch them on or off.
  - **NSFW add-on** (off by default): a separate add-on link, `/u/nsfw/manifest.json`, with only the NSFW extensions that are switched on. It is shown in the card once one is installed. While it's off, the link answers "not found".

## 1.8.17

Bug fixes from a review of the bridge:

- **Slow extensions are no longer cut off at 120 s.** The search cache stopped any search after 120 seconds, while each extension may take 150 s and the whole search 250 s. Slow extensions were killed while still within their time ("Timed out waiting for 120000 ms"), counted as failures on the report card, and the complete list was never cached. The cap is now 270 s.
- **Fresh ReAnime / GoTaku links for anime opened from TMDB** use the Kitsu episode (strict matching), not the TMDB numbering.
- **History:** keeps up to 200 results per request (was 120), and links up to 2,500 characters (was 700). The media server's longer addresses were saved without their link.
- **Memory on a device that runs for days:** request start times, TMDB season counts, header checks, Pixeldrain links, AniList season chains, host timings and MKV checks now have upper limits; some grew without end.
- The audio-language ordering works out each link's language once instead of on every comparison.

## 1.8.18

Ported from the original CNCVerse Bridge (v1.2.0), adapted to this fork:

- **Matching:**
  - Accents and German umlauts no longer matter ("Pokémon" = "Pokemon", "Türkisch für Anfänger" = "Tuerkisch fuer Anfaenger").
  - Episode names like "2x03", "Folge 3" and season names like "Staffel 3" are understood.
  - Sites that list each episode as its own entry ("VisionQuest S01E02") get that entry used as the episode.
  - Non-English extensions are also searched with TMDB's title in their language ("Haus des Geldes" for "Money Heist").
  - TMDB's other titles are tried India and UK first ("Philosopher's Stone").
  - Results of another title are scored against that title itself, not only against the TMDB title.
- **Audio languages:**
  - HLS links' audio tracks are read from their playlist, and direct MKV files' from their track list (the first 256 KB, 8 at a time, kept for 6 hours; switch: *Read audio tracks of MKV files*). The audio line shows them first, at most 5 ("+N more").
  - New setting *Audio languages (best first)*: links in the first language lead the list at any quality, then the next. *Only these audio languages* drops the rest, optionally also links whose language is unknown.
- **Hide non-seekable:**
  - "Instant Download" links are hidden.
  - A host whose links turn out to be download pages is remembered for 6 hours.
  - A check still running when the list goes out finishes in the background and counts next time.
- **ReAnime / GoTaku:** links into an extension's own local server are cached for 3 minutes at most, and a list served from the cache gets fresh ones from those extensions. GoTaku's streams play through the relay (the path is forwarded exactly as sent).
- **Extensions:** two extensions whose names differ only in case or symbols ("Reanime" / "ReAnime") get their own files instead of sharing one.
- **Fewer requests, less waiting:**
  - TMDB calls from all extensions go through one HTTP/1.1 client with a shared answer cache (1 hour, 16 MB).
  - Cinemeta, TVmaze, IMDb, Kitsu and ani.zip answers are shared between extensions for 30 minutes (16 MB).
  - Both caches are emptied when the phone is short of memory.
  - Extension connections send HTTP/2 pings, so a silently dead connection is dropped.
  - A broken catalog refresh no longer replaces a good catalog.
  - A catalog of an extension that isn't loaded yet is no longer filled from another extension.
- **Desktop:** extensions' console output can no longer freeze the app.
- The repos dialog scrolls, so the "add repo" field stays on screen.

## 1.8.16

Two ideas from StreamPlay's matching:

- **Movies and series: search by IMDb id.** When the TMDB title finds no fitting page in an extension, the extension's search is also asked for the IMDb id (`tt1234567`). Many WordPress-style sites (MoviesDrive, VegaMovies, Bollyflix...) index it, and StreamPlay finds them that way. Results still have to fit the title loosely, and the page is checked as usual (its own IMDb / TMDB id, the year, the episode). At most 2 pages are opened for it. TMDB movie ids get their IMDb id from TMDB.
- **Anime: MALSync pages.** In the strict Kitsu mode, the anime's MyAnimeList id is looked up and MALSync is asked where the anime is on streaming sites (HiAnime / Zoro, AnimePahe, KickAssAnime, AnimeKai...). When one of those pages is on an extension's own site, it is opened directly, with no search, and Kitsu's episode number is taken from it. When the extension cannot open that address, Kitsu's exact names are searched as before.

## 1.8.15

- **"All TV channels (A-Z)": channels with the same name are merged.** "Star Plus", "STAR PLUS HD" and "Star-Plus (1080p)" from different extensions now show as one channel in the catalog. Opening it asks all of its sources at the same time and lists every link of that channel together. Channels with different names (Star Sports 1 and 2) stay separate. The website's Live TV tab already grouped channels this way and is unchanged.

## 1.8.14

- **Search time limit is now 250 s** (it was 240 s): extensions still running when the first answer goes out keep searching for up to 250 seconds and add their links to the saved list for the next reload.

- **Search load setting + no long waits for dead extensions.** Settings > Streams > "Search load": Gentle searches 4 extensions at a time (light on a tablet), Balanced 8 (as before), Fast 12, Super Fast 16 (most memory and battery). Extensions graded D or F in the report card now get 30 seconds per title instead of 150, so a dead extension no longer holds one of the places for minutes while the good ones wait behind it.

## 1.8.13

- **History keeps every request again.** A search was only written to History when the answer was being sent. When the player hung up before that (the first answer can take 30+ s with many extensions) nothing was recorded, so the tab stayed empty for those. Such a request now gets an entry too (what was found so far, and a line saying no answer was sent). The start-up also no longer skips History when another add-on file fails to load first.

## 1.8.12

- **Search time limit raised to 240 s** (it was 170 s). With many extensions installed, the ones at the end of the queue now get time to finish before the search is stopped.
- **Report card shows the time of each step.** Every extension line has its average and last time for the three steps - searching the site, opening the title's page, getting the links - and the top of the card shows the average of each step over all extensions, so you can see which step is slow. Only real calls count (an answer taken from the cache is not timed). Reset clears these times too.

## 1.8.10

- **Smoother HLS playback.** A video segment whose connection went silent used to hold playback for up to 45 s before it was retried (the "buffers for about 20 s" stop). Segment downloads now drop a connection that sends nothing for 8 s and retry on a fresh one (up to 5 tries). The read-ahead also no longer queues the same segment again and again, which used up download slots and slowed the ones the player was waiting for.

## 1.8.9

- **Buffering no longer stops after a while.** When the read-ahead window was full (your player had plenty buffered and stopped reading for a bit), the download gave up after 3 minutes and the extra connections left too, so playback stalled once the player used up its own buffer. They now only give up when nobody is watching the file any more, and the extra connections are brought back as soon as the player reads again.

## 1.8.8

- **Searches follow the report card, 8 extensions at a time.** A link search now starts with the extensions that give links most often and fastest (report card order: A, B, C, not yet graded, then D and F), so the answer fills with good links first and the dead ones come last. Only 8 extensions are searched at the same time (it was 20), which uses much less memory and leaves the tablet responsive. The quality, seek and size checks of the links also run fewer at a time (8 / 8 / 16 instead of 16 / 16 / 32), and the pool of threads for extension work is halved (32).

## 1.8.7

- **Wrong-episode links dropped (series).** A link whose own file name names another episode than the one asked for is no longer shown. MoviesDrive handed out "VisionQuest.S01E03…" files for S1E5 while its page only had episodes 1-4. The file name, the release name and the link's address are checked for "S01E03", "S1 E3", "1x03" and the like. Links that name no episode, season packs ("S01"), ranges that hold the episode ("S01E01-E08") and double episodes ("S01E04E05") are kept, as is a show's running number (One Piece "S01E153"). Anime are left alone (their files often use the entry's own numbers).

## 1.8.6

- **CloudStream library updated** to CloudStream's current code (28 Oct 2026; it was from mid-July). It now has:
  - **New video-host handlers:** Playmate, hubu.cloud, Vixeo and Hexload.
  - **Fixed handlers:** the Vidara mirrors and file-code links, firestream.site with a choice of mirror, Vidsonic.
  - **Better HLS quality reading**, a faster subtitle-language check, and the handlers moved from Gson / Jackson to kotlinx.serialization.
  - **Newer extensions:** extensions built against the current library (its new locale and context functions) now run.
  - The bridge's two patches still apply (faster host matching, quiet error logs).
- **Cloudflare / WebView context.** CloudStream changed how the app hands its context to the library. The bridge calls the new function, otherwise extensions that open a WebView for Cloudflare would have had none.

## 1.8.5

- **CineStream rules only as a fallback.** Movies and series are matched by the TMDB title first, the strict way: the TMDB title and its other spellings and original title, with the page's own IMDb / TMDB id confirming it. Only when that finds no page in an extension are CineStream's looser rules tried, over all the results the searches already returned (no extra searches): same letters without spaces, the title inside a longer post name, a shorter name with the same year, and season packs. At most 3 more pages are opened for that.

## 1.8.4

- **Movies and series: CineStream's matching rules.** More extensions find the title (anime are not affected).
  - **Spelling:** names that differ only in spaces and punctuation match ("Spiderman" / "Spider-Man", "Wall E" / "WALL·E"), like CineStream's slug comparison.
  - **Longer post names:** a post whose name contains the whole title counts ("Watch The Boys Online Free").
  - **Shorter post names:** a shorter name that is part of the title counts when the year agrees too ("No Way Home (2021)").
  - **Season packs:** a post with several seasons ("S01-S04", "Seasons 1 to 5", "Season 1 & 2") counts for every season in its range, instead of being dropped as "season 1".
  - **Episode names:** an episode named "S02E05" counts as season 2 when the site leaves the season empty.
  - **More tries:** TMDB's original and other titles are always tried when the first search finds no fitting page (they were only tried when the first search was empty). Up to 5 pages are opened (was 4) and 3 other spellings searched (was 2).

## 1.8.3

- **Strict anime matching by Kitsu.** When an anime has a Kitsu entry (a Kitsu / MAL / AniList id, or the Kitsu episode found for a TMDB / IMDb one), every extension now only searches the names Kitsu stores for that entry, takes only results named exactly like one of them, and Kitsu's episode number in them. An extension without such an entry gives nothing for it. There is no TMDB, similar-name or late "anime names" search any more, which is where another season's episodes came from. Movies and series (not anime) still go by their TMDB / IMDb id as before.
- **Old answers are not served again.** Saved stream lists, and the earlier lists added back to a short answer, from before this change could still hold the first season's episodes for a later season; they are no longer used.

## 1.8.2

- **Anime found by Kitsu's own names and episode number.** For an anime with a Kitsu id (also the Kitsu id found for a TMDB / IMDb episode), every extension now first searches the names Kitsu stores for that entry: English, romaji, canonical and abbreviated. Only results named exactly like one of them count (case, punctuation and "(Dub)" / "(Sub)" ignored), and the episode is Kitsu's own number in that entry:
  - Farming Life in Another World S2E6 → kitsu:50117:6 → "Farming Life in Another World Season 2" / "Isekai Nonbiri Nouka 2", episode 6.
  - One Piece → kitsu:12:153 → "One Piece", episode 153.
  - A site that keeps counting from the season before (13, 14, … for a second season) is handled too.
  - The TMDB / similar-name search runs only for extensions where this finds nothing.
- **No more first-season episodes for a later season.** When an extension only had the first season's page, a season 2 request took that page's episode with the same number (S2E6 played S1E6). A later-season Kitsu / MAL / AniList entry now only takes a page that is that season, or that lists that season.

## 1.8.1

- **Less memory, so other apps are no longer closed.** Opened extension pages were kept for half an hour, up to 500 of them. A long anime's page holds 1000+ episodes (One Piece on AnimePahe, with every episode's title, picture and summary), so this could take hundreds of MB. Pages are now kept by size (12,000 episodes in all, the oldest go first). When Android says the phone is short of memory, the bridge drops its cached pages, older searches and the Kitsu episode lists; they are loaded again when needed. The extensions' thread pool is 96 threads (was 192). A wrong-sized anime entry now tries at most 3 other entries instead of opening every result's page.
- **AnimePahe-style episode lists.** AnimePahe gives One Piece's episodes no numbers, only their titles, and a date that is when the site uploaded the episode, not when it aired. The bridge used to re-sort such lists by that date, which could shuffle the order, and skipped lists where only some episodes carried a number. The site's own order is now kept (turned around only when it runs newest first), and an episode is also found by its place in the list, so kitsu:12:153 / TMDB S9E10 is the 153rd episode.

## 1.8.0

- **Kitsu anime searches find streams again (One Piece).** A Kitsu request uses its own episode number directly: `kitsu:12:153` is episode 153, searched under the anime names. The second search now goes by TMDB's numbering, worked out from the Kitsu episode and TMDB's season sizes (kitsu:12:153 → TMDB S9E10), instead of the IMDb season / episode, which splits One Piece differently and missed. Sites that number the whole show 1, 2, … 1000+ get episode 153 on both sides.
- **An extension's links show up as soon as one side is done.** With the Kitsu side and the TMDB side searched one after the other, an extension's links were only added once both had finished, often after the answer had already gone out with nothing. Each side's links now join the answer the moment that side finishes, and one side failing no longer drops the other.

## 1.7.53

- **Lighter anime searches.** The two ids of an anime are no longer searched at the same time: each extension searches the Kitsu side first and, when that is done, the TMDB / IMDb side, so every site gets half the requests at once and the device half the work. 20 extensions search at the same time again (was 32).
- **"Prepare the next episode" waits for the current one.** The next episode's links are only searched once the current episode's search has completely finished (the extensions keep adding links in the background after the first answer), at most 4 minutes later.

## 1.7.52

- **Searches no longer time out across the board.** The extensions' own calls (search, page, links, home pages) ran on the app's shared pool of 64 threads. With 32 extensions searching at once, anime searched under two ids, two pages opened at a time and the home pages loading alongside, the calls queued behind each other and most extensions hit the 120 s cap ("Timed out waiting for 120000 ms"). They now have their own, larger pool. The home-page pre-warm (the "🔥 Pre-warmed" lines) also holds back while a stream search is running (at most 3 minutes per refresh), so it no longer competes with the search.

## 1.7.51

- **Anime: the right episode between TMDB / IMDb and Kitsu.** The anime entry and episode for a TMDB / IMDb season and episode now come from the mapping Stremio's own Kitsu add-on keeps (each Kitsu episode lists its IMDb season and episode - the same data CineStream uses), with arm.haglund.dev for the ids. Adding up TMDB season sizes is only used when that mapping has no answer, since it gave the wrong episode whenever Kitsu / AniList split a show into cours, parts or specials differently from TMDB. This applies three ways: a TMDB / IMDb request is also searched as `kitsu:<entry>:<episode>`, the entry and episode handed to anime extensions come from the same mapping, and a Kitsu / MAL / AniList request is also searched as the matching IMDb `tt…:season:episode`.

## 1.7.49

- **Fixed link (pencarimovie relay) is set more reliably.** The relay is slow at times, and a single registration attempt with short time limits often failed ("the relay did not accept the registration"), so the fixed link kept leading to an old tunnel. Now each registration gets more time and is tried up to 4 times (after 5, 15 and 30 s), and while the tunnel runs the relay is told again every 15 minutes, so a link refused at start-up still gets fixed.

## 1.7.48

- **Faster searches, without losing any results.** The extensions start searching sooner; every wait that decides how many links you get is unchanged:
  - a series is no longer checked against AniList before every request (the "not an anime" answer is remembered for 12 hours, a failed check is asked again);
  - the second id of an anime (TMDB / Kitsu side) is worked out while the extensions already search, instead of holding all of them back for up to 8 s;
  - 32 extensions search at the same time instead of 20 (the rest no longer queue);
  - an extension's title page is reused for 30 minutes (was 10), so the next episode opens faster.

## 1.7.47

- **Better matching in extensions with their own catalog (movies and series).** Search results are scored instead of taking the first that looks right, and up to 4 title pages are opened (two at a time): a page without the episode moves on to the next one. IMDb / TMDB ids on an extension's page confirm or reject a match; a movie page with a wrong year (more than 1 off) or a whole series is rejected. When a page's episodes carry no season, the season comes from its title ("Season 2", "S02", "2nd Season"). If nothing fits, up to 2 more searches try the title without punctuation that breaks some sites (& # ? : '), the title without its subtitle, TMDB alternative titles and title + year. Each page's numbering (per TMDB season, one running number, per entry) is detected, episodes named "Episode 12" / "Ep 12" / "#12" are numbered from their name, lists that count down are turned round, and a confirmed page is remembered for 5 days. The log and the History search report say which search and page matched and why an extension found nothing.

## 1.7.46

- **Better matching in extensions with their own catalog (no TMDB).** Movies and series are no longer matched by the first search result that looks right: every result is scored (title without language / quality tags, year, season), and up to 4 pages are opened, two at a time, until one fits. An extension's own IMDb / TMDB id on its page confirms a match exactly (and rules out another title); without one a movie page must have about the same year and not be a series, and a series page must have the episode. Sites that list each season on its own get the season from the entry's title ("Season 2", "S02"), episodes named only "Episode 12" are found by that number (also on lists that count down), and a show numbered in one running list gets the running episode number. When nothing fits, up to two other spellings are searched (no punctuation that breaks a site's search, no subtitle, other TMDB titles, title + year). A confirmed page is remembered per extension for 5 days, so the next episode opens it straight away. Anime pages in TMDB's own season numbering, or one running list, now get TMDB's numbers / the running number instead of the AniList entry's.
- **cloudflared 2026.10.4 (Cloudflare security notice).** Cloudflare asked every tunnel to run cloudflared 2026.10.2 or later because certificates it trusted were compromised. The Android app now bundles cloudflared 2026.10.4 (it had 2026.2.0). The desktop app checks the version of its downloaded copy and downloads the current one when it is older than 2026.10.2. The log shows the cloudflared version each time the tunnel starts.
- **Anime: the episode under both ids.** A request with an anime id (Kitsu / MyAnimeList / AniList) is also searched as the TMDB series with TMDB's season and episode, and a TMDB / IMDb request for an anime also as the anime entry with the running episode number; the links of both are merged. Sites that number a long show in one list (One Piece 1, 2, ... 1100) now get the running episode number worked out from TMDB's season sizes (season 9 episode 10 is episode 273), also when the anime lookup is slow.
- **Results no longer drop from 45 to 3.** When a new search finds far fewer links than the same title gave in the last 30 minutes (sites slow or rate-limiting, extensions reloading, saved results cleared), the earlier links are kept and the log says why the new search was short. A failed title lookup (Kitsu / AniList / TMDB slow or down, also right after the app restarted) is tried again and then uses the names saved on the device from an earlier lookup, instead of searching nothing.
- **DNS over HTTPS: it now covers more, and you can see it work.** Found and fixed: TMDB, Cinemeta, repository and extension downloads went through Ktor's CIO engine, which cannot use DNS over HTTPS (they now go through the DoH resolver); on Android, extensions that make their own NiceHttp `Requests()` did not get it either; and a setting read before the settings store was ready was remembered as "off" until the next save. The log now says "DNS over HTTPS is ON: every lookup goes to ..." and "DoH (Cloudflare) resolved host -> ip" once per host, and Settings > DNS over HTTPS has a **Test DoH** button that asks the chosen resolver for example.com and shows the answer and the time. Still not covered: the Cloudflare tunnel program, WebView pages, the app's update check and the cloudflared download.
- **Bitrate on every link, whatever the layout.** The bitrate only showed with the current built-in layout; a custom layout, a preset saved before the bitrate existed or an older saved copy showed the size without it. Now the bitrate is added after the size (or on its own line) whenever the layout has none.
- **Styled subtitles are now SSA.** The first 10 English subtitles are sent as SSA (SubStation Alpha v4.00, `.ssa` links) instead of ASS, with the same look: white bold text, black outline, bottom centre. Links handed out earlier keep working.

## 1.7.45

- **Profiles.** Settings > Profiles. Off by default: the bridge is one main profile (the extensions switched on in the Extensions screen, link `/manifest.json`). Switch "Use several profiles" on to make more: each profile has a name, its own add-on link (`/u/<id>/manifest.json`, shown for the internet address and for this network, with a Copy button) and its own set of extensions, picked from the installed ones. A new profile starts with the extensions that are on now. Stremio / Nuvio see each profile as a separate add-on, with its own catalogs, streams and subtitles.

## 1.7.44

- **Manage Repos: the Add button is always reachable.** With many repositories the list pushed the address field and the Add / Cancel buttons off the screen, so no more could be added. The list now scrolls by itself and the field and buttons stay at the bottom.
- **Bitrate on many more results.** A link whose name gives no size now gets its size from its server (a one-byte range request, remembered per link), and when no running time can be found the usual one is used (movie about 110 min, series episode about 42 min, anime about 24 min) and the bitrate is shown with a "~" (for example "~3.7 Mbps").

## 1.7.43

- **Search report in History.** Every request in the History tab has a "Search report" button that opens a dialog: for each extension how many links it found and how many were sent, how many were dropped and for which setting or reason (hide HLS, minimum resolution, CAM, size, non-seekable ...), and how many were the same link as another and merged. The total line shows found, sent, dropped and merged for the whole search.

## 1.7.42

- **Choose which TV extensions go into the combined TV catalog.** Settings > Catalogs > "Which extensions go into the TV catalog": tap an extension to leave it out of "All TV channels (A-Z)" (with All in / All out buttons). An extension left out keeps its own TV catalogs listed separately. The website's Live TV follows the same choice.
- **Report card: Reset button.** Starts the counting over (asks, hits, speed, last links) so the grades only show how the extensions do from now on. Asks for a second tap to confirm.

## 1.7.41

- **Report card shows the real numbers.** On Android the answers were counted under the extension's source name while the card looked under the extension's own name, which only held an empty entry, so every extension said "Not asked yet". The card (and the green/amber health marks) now find the numbers wherever they were counted, and add up the sources of an extension that has several.

## 1.7.40

- **Report card is fairer and more exact.** A title that is not in an extension's catalog (or an episode it does not list) is no longer counted against it, so anime-only or regional extensions are not graded F for movies they never had. The speed now covers the whole answer (search, open title, links) instead of only the last step, the card refreshes by itself while open, and extensions that are switched off are listed last and marked.

## 1.7.39

- **Bitrate in the results.** Every link with a known size now shows its bitrate next to it ("💾 338 MB • 📶 3.7 Mbps"), worked out from the file size and the episode's or movie's running time (TMDB, or Kitsu / AniList for anime). HLS links with no size show an estimated size and bitrate from their playlist ("💾 ~620 MB (est.) • 📶 6.8 Mbps"). All four built-in formatter layouts show it; a saved copy of the default layout moves to the new one.
- **README updated** with the features added since 1.7.27.

## 1.7.38

- **No more popups.** The bridge's donation popup now follows the "Show support the project entry" switch (off by default), so it no longer appears every time the server starts. Popups that extensions open on their own when they load (donation, Telegram, "premium plugins" ads such as AllForU's) are closed straight away. Extension settings opened from the Extensions screen and the Cloudflare check still show. Switch: Settings > Streams > "Block extension popups" (on by default).

## 1.7.37

- **Hide HLS links / Hide direct files.** Two new switches in Settings > Streams remove every HLS (m3u8) link or every direct video file (mp4, mkv...) from movie and series results. Both are off by default; live TV always keeps its links.

## 1.7.36

- **Website: Short dramas and Music now list their titles.** Both pages stayed empty (search too): catalog items name their extension by a short form of its name, which the pages did not recognise, so every item was dropped.

## 1.7.35

- **Website: "Short dramas" and "Music" pages.** Two new headings in the website's top bar. Short dramas shows the combined short-drama catalog (all short-drama extensions, a chip per extension, search across all of them). Music shows the Monochrome extension (Watchuu repository) with its home-page sections and its search. Titles open with the extension's own episodes / tracks and links.
- **One TV catalog and one short-drama catalog.** Stremio / Nuvio now get a single "📺 All TV channels (A-Z)" catalog instead of every TV extension's own catalogs, and a single "🎬 Short dramas" catalog that takes turns between all short-drama extensions (pick one extension as its genre; search covers all of them). Short-drama extensions are found from their name and description (short drama, vertical, reels...) and can be changed by hand. The per-catalog switches now choose what goes into the combined catalogs. Settings > Catalogs: "One combined TV catalog", "One combined short-drama catalog", "Which extensions are short-drama".

## 1.7.34

- **Nuvio mobile: the "· Nuvio mobile" subtitle copies are now bold SRT files.** The ASS file at a link without ".ass" still did not show in Nuvio mobile. The copy is now plain SRT with every line in bold, which Nuvio draws with its own subtitle style (set it to white text with a black outline for the same look). Every styled subtitle request is now written to the bridge log (format, player, served or failed).

## 1.7.33

- **Styled subtitles on Nuvio mobile.** Nuvio mobile does not load ".ass" subtitle links from add-ons (its libass path fails on them), while the same file at a link without ".ass" loads through its normal subtitle reader. Each styled English track is now also offered as "… · Nuvio mobile". Settings > Streams > "Styled subtitle links": Both (default), .ass only (TV / Stremio), Nuvio mobile only.

## 1.7.32

- **Styled subtitles keep loading after a pause.** Converted subtitles were only kept in memory: when Android stopped the app during a long pause, or the extension's subtitle link had expired, they no longer loaded on resume. They are now also saved on the device (up to 400 files / 14 days), a failed download is retried once, and players that check the file first (HEAD) get an answer.

## 1.7.31

- **DNS over HTTPS setting.** Settings > DNS over HTTPS: one switch sends every lookup of the app (extensions, streams, subtitles, media server, tunnel checks) through an encrypted resolver. 16 resolvers to pick from (Cloudflare incl. security/family, Google, Quad9, AdGuard incl. unfiltered/family, OpenDNS, NextDNS, CleanBrowsing, Mullvad, DNS.SB, Control D, LibreDNS) or your own https address, optional fallback to normal DNS. Not covered: the tunnel program itself and WebView pages.
- **Styled English subtitles for Stremio / Nuvio.** The bridge now downloads the first 10 English subtitles of a title, converts them to ASS in one look (white bold text, black outline, bottom centre) and hands those to the add-on. Other languages are unchanged. Switch: Settings > Streams > "Styled English subtitles (ASS)".
- **Subtitle names that tell the tracks apart.** Each track is named like "#2 English · CC · ASS styled · Show.S01E01.1080p.BluRay" (CC/SDH is detected from the name).
- **Anime: CC subtitles first.** For anime titles, closed-caption (CC / SDH) tracks go to the top of the subtitle list.
- **Watchuu extensions in the default repositories.** The Watchuu repository (khalsatorrent-droid/Watchuu) is added for new installs, and once to existing installs (remove it and it stays removed).
- **NetNaija and other extensions: settings are kept after saving (Android).** Extensions read their settings back as JSON, but a saved list (for example the switched-off sources) was stored as plain text and could never be read again, so the switches went back to their old values every time. Lists and objects are now stored the way the extensions expect.

## 1.7.30

- **Tunnel check every 2 minutes (was 30 seconds).** The check that keeps Stremio Mode's tunnel alive now asks every 2 minutes instead of every 30 seconds, so it sends far fewer requests. A dead tunnel is still restarted automatically, after two failed checks in a row (about 4 minutes).
- **Extension settings save and open again (Android).** Since extensions started loading several at a time, two of them could read the saved settings at the same moment, end up with two separate copies and overwrite each other's values, or crash while loading before their Settings button was set up (NetNaija, RaghavAnime, PlayFyProvider and others). The settings now live in one shared copy that is written safely.

## 1.7.29

- **Website player: hardcode the subtitles into the picture (optional).** New switch "Hardcode subtitles into the picture" in the player's More menu and in Subtitles > Look of the subtitles. When it is on, the subtitle text is painted onto the video itself in the classic movie style: white bold letters with a black outline at the bottom centre (size, colour and background still follow your Look settings). Off by default.
- **Website player: English subtitles by default, closed captions for dubs.** English is picked on its own (as before, unless you chose another language or Off). When an anime plays with its English dub (the link says dub, or the English track is playing in a file that also has Japanese), the player prefers the English closed-caption / SDH file, which also describes the sounds; with the original audio it prefers the normal English subtitles. Switching the audio switches the pick too, unless you chose a subtitle by hand.

## 1.7.28

- **Website player: switch the audio inside MKV and MP4 files.** A file with two or more audio tracks (Hindi / English, ...) now plays through the player's own engine, which opens the file in pieces and gives the browser the picture plus the audio track you pick. The Audio menu lists every track by language, switching keeps your place, and seeking, the 30 second buffer and resume still work. It needs the browser to support the codecs (H.264, HEVC, VP9, AV1 with AAC, Opus, MP3, FLAC; Dolby Digital only where the browser has it). Files with one track play as before.

## 1.7.27

- **Media server in "Every link" mode serves more.** The clear-key DASH channels (the `/proxy/mpd/manifest.m3u8` links) and the links of Stremio add-ons now go through the media server too; the media server reads the converted playlists from this device, never through the internet tunnel.
- **Website player: clearer errors, better DASH-to-HLS lists.** When a link does not play, the message now ends with the exact reason (for example `manifestParsingError` or `HTTP 403`), and the converted playlists also name the audio codec, which browsers need.
- **Extension report card.** A "Report card" button on the Extensions screen grades every loaded extension A to F from how often it gave links, how many, how fast it answered and when it last worked, so you can see which ones to keep and which to switch off. A "Switch off N dead" button in the card turns off, in one tap, every extension graded D or F after at least 3 asks.

## 1.7.23

- **Server starts at once:** the web server no longer waits for the extensions to load (that took up to a minute). It starts first, the extensions load in the background and the plugin count and home pages fill in as they finish; a search that arrives meanwhile waits for them. The DNS warm-up of every extension's site no longer holds the loading back either (it runs in the background, 8 at a time), and 6 extensions load at once instead of 4.
- **History tab:** it stays light with long result lists: a request keeps at most 120 results, only the 12 newest keep their links, the list in an open card shows 30 at a time ("Show more"), and the history file is written in the background (before, every request wrote the whole file while answering).
- **Website player: links without sound or picture switch by themselves.** When the player finds that a movie / episode link has no sound or no picture in this browser (AC3, EAC3, DTS, HEVC ...), or HLS reports a format it cannot play, it takes the same title from another link that this browser can play (same language and resolution if there is one), keeps your place and shows "Switched to another link" with an Undo button. It can be turned off in Settings. A plain file still plays only one audio track in most browsers, so other languages are other links (Audio menu).
- **Website player: live TV is sturdier.** A live link is tried as HLS, MPEG-TS and plain file in turn (for links without a file ending), a picture that freezes for 15 seconds or ends is reopened up to three times before the next link of the channel is tried.
- **Website: Browse page.** New "Browse" tab with Movies / Series, genre, year and sort (most popular, newest, top rated) filters, "Show more", and a "Surprise me" button that opens a random well-rated title for the filters you set.
- **Website: recent searches.** The search box suggests your last 8 searches.
- **Website: watched marks.** Every episode has a tick (hover, or always on touch screens) to mark it watched or not, and each season has "Mark season watched / not watched".
- **Website player: sleep timer** (15 / 30 / 45 / 60 minutes or end of the episode), **Skip intro** button for the first 5 minutes of an episode (+85 s, also the S key and in the More menu) and **Cast to a TV or speaker** in the More menu where the browser supports it (Chrome / Edge).

## 1.7.22

- **Website: a new video player.** Its own control bar with a seek bar that shows what is buffered, a time preview, +/-10 s buttons (double-tap the sides of the picture on a phone), volume, speed, quality, audio, subtitles, picture in picture, full screen, a "Stats for nerds" box, lock-screen / media-key controls and many keyboard keys. Streams (HLS / DASH / live) keep only about 30 seconds buffered ahead. Where you stopped is remembered and offered next time ("Resumed at ...", "Start over").
- **Website: subtitles from all extensions for every video.** The subtitle menu lists every language any extension found for the title (versions of the same language can be tried one after another), with delay, size, colour and background settings, your last language is chosen automatically, and you can load your own .srt / .vtt file. ASS / SSA subtitles (used by many anime releases) are converted so they show too.
- **Website: audio and codecs.** The Audio menu switches the audio tracks inside HLS / DASH streams and, for plain files (where a browser can only play one track), lists the other links of the same title by language (Hindi, English, Tamil ...) and switches to one while keeping your place. Links that mention formats this browser cannot play (HEVC, DTS, Dolby Digital Plus, AV1) are tagged "May not play here" and listed after the others of the same resolution (a switch in Settings); if a file still has no sound or no picture, the player says why and offers VLC. Live .ts / .flv streams are played with mpegts.js and .mpd with dash.js (both loaded only when needed).
- **Website: live TV.** A LIVE badge, a "Go live" button and a 90 second rewind window, a channel list inside the player, and links that stall are skipped for the next one.
- **Website: library.** "Continue watching" and "My list" rows, Resume / Continue buttons, watched marks and progress bars on episodes, the next episode starts by itself after a 10 second countdown (Settings), a trailer button, cast, "More like this", more home shelves (genres, anime, Hindi cinema, new releases) and a Settings window.
- **Stremio Mode fixes itself.** A watchdog checks the Cloudflare tunnel every 30 seconds. If it dies, never gets a link or stops answering, Stremio Mode is switched off and on again (with longer waits after repeated failures).
- **Extensions load faster and no longer stay at 0.** On Android four extensions load at a time instead of one by one, and the app no longer waits forever for a screen when it runs in the background (that wait was what left it at 0 extensions).

## 1.7.21

- **Warm-up is now optional:** the bridge no longer opens the first 2 links of every result list on its own. It only does so when the new "Warm up the first links" switch (Settings, Media server) is on, which it is not by default.

## 1.7.20

- **Stays working overnight:** a watchdog now checks every 2 minutes. If extensions are installed but none is loaded (which left a tablet running overnight with a working website but dead extensions), it reloads them by itself, and it restarts the web server if that ever stops. A failed plugin load no longer leaves things half-way, and the "N plugins" count on the Server screen now follows what is really loaded.

## 1.7.19

- **Website player: "no sound" notice:** some Cloudflare R2 and Pixeldrain files carry audio the browser cannot decode (AC3, EAC3, DTS), so they played silently. The player now notices this a few seconds in and shows a notice with Open in VLC and Copy link buttons, so you can play the file with sound in a media player.
- **Switch link while playing:** the player now has a Links button for movies and episodes too. Pick another link and it carries on from the same point.

## 1.7.18

- **Website player upgrade:** new Quality menu (Auto or a fixed resolution such as 1080p / 720p, remembered), Captions menu with English subtitles switched on automatically when the link has them (or your last choice; `C` toggles them), Audio menu as before, and a Speed menu. Volume is remembered. Buffering is faster to start and reads further ahead (up to 90 s, retries on slow segments) and plain video files preload.

## 1.7.17

- **History tab fixed:** the History entry is now always written, even when the player hangs up before the answer. The first answer is back to waiting at most 38 s (the longer wait of 1.7.16 made players give up first, so nothing was recorded); extensions still search up to 150 s and keep loading in the background.

## 1.7.16

- **Anime: many more names searched:** an anime is now looked up under all its names - more AniList synonyms, the best few AniList matches (not just the first), TMDB's alternative titles, and the usual respellings ("Lv999" / "Lv 999" / "Level 999", without a leading "The"). Titles known by many spellings (e.g. The Villager of Level 999) now find far more links.
- **Extensions get more time to search:** each extension may now search up to 150 s (was 80 s) and finishes on its own; the first answer waits a little longer (up to 45 s, at least 20 s for the extensions), and slower extensions keep loading in the background for up to 170 s so their links show on the next refresh.

## 1.7.15

- **Default repository eclipsia/cloudstream: working address:** the Gitea address added in 1.7.14 did not work. The default is now `https://cs.eclipsia.dpdns.org/repo.json`; an install that got the old address has it replaced once at the next start (new installs just have the new one).

## 1.7.14

- **New default repository: eclipsia/cloudstream** (`https://gitea.com/eclipsia/cloudstream/raw/branch/main/repo.json`). New installs have it from the start; an existing install gets it once when it is updated (if you remove it later it stays removed).

## 1.7.13

- **Your own id for the fixed free-tunnel link:** in Settings, under the fixed link switch, type an id of your choice (4-12 lowercase letters or digits, e.g. `merimarzi`) and press "Use this id": the link becomes `https://merimarzi-tunnel.pencarimovie.com`. The relay is shared by everyone, so pick an id nobody can guess. The random id and the "New fixed link" button still work.

## 1.7.12

- **Media server, "only links that need headers": the headers are now tested, not assumed:** almost every extension attaches a Referer / User-Agent to its links whether or not the host checks it, so most of a list still went through the media server (150 of 244 links in one list). The bridge now asks the host: it requests the link the way a plain player does, without the extension's headers - for a stream the playlist, the variant playlist and the first segment, for a file a one-byte range - and links of hosts that answer are left to play directly. Hosts that refuse (403, a login page, a refused segment) or do not answer within 3.5 s are still served by the media server, so a check can only cost speed, never a working link. The answer is remembered per host (2 hours when no headers are needed, 20 minutes when they are) and shows in the log as `[Headers] host: no headers needed` or `headers needed`. In "HLS" mode the same test applies to the direct files. The first list after a start may still send more links through the media server while the hosts are being tested.

## 1.7.11

- **Self-hosted add-on on the same device now goes through the media server:** a link to another service on this device's own address (the Telegram-backed PencariMovie server at 192.168.x.x:8088 next to the bridge on :8080) was taken for the bridge itself and left untouched, so the media server settings never applied to it. Links are now compared by address and port. The seek check, the quality check and the host label in the link list had the same mistake.
- **Media server: links with brackets or spaces in the file name were skipped:** a link such as `…/[Fibwatch.Com]VisionQuest.S01E01.1080p.mkv` or `…/VisionQuest S01E01 [Hindi DDP 5.1] x265.mkv` (FibWatch, UHDMovies / Driveseed workers) made Java's strict URL parser fail, so the bridge could not read its host and left it out of the media server even with "every link" set. Hosts are now read with the same parser the downloads use. Not affected by design: DASH (.mpd) links (they use the bridge's own DASH proxy) and links whose address is a placeholder like `hdstream4u.*`.

## 1.7.10

- **Media server: slow streams start sooner:** when a list of links is shown, the first two direct-file links are opened in the background and their first 8 MB are saved (then the connection is let go, and a video that is already playing is never disturbed). By the time a link is chosen, the slow part of its start - a source that first has to fetch the file (a Telegram-backed server), redirects, the TLS handshake - is already over, and playback begins from disk.
- **Media server: a cold file gets time to answer:** the first request of a file now waits up to 100 s for the source's first byte (it was 45 s), so a self-hosted server that has to resolve a cold Telegram file first no longer ends in "The source did not answer in time". For a slow ("heavy") source the extra connections also wait up to 10 s for the main one, so a cold file is not asked for by several connections at once.
- **Media server log:** a line like `[MediaServer] host answered HTTP 206 after 3.2 s: 1158 MB, seekable, heavy source` shows how fast and how seekable each source is.

## 1.7.9

- **Website: Live TV no longer loads for ever:** a link that does not start within 8 seconds, fails, or freezes for 12 seconds while playing is skipped for the channel's next link (and when no other link has answered yet it moves on as soon as one does). If none of them work, the player says so instead of showing the loading note.

## 1.7.8

- **Media server: playback starts before the read-ahead is filled:** at the start of a video (and after a seek) the extra download connections used to share the bandwidth with the main one while filling the whole read-ahead window, so the first piece the player needed arrived slowly. Now the main connection gets all the bandwidth until about 6 MB are ready (the others wait at most 3 seconds), playback begins, and the extra connections then fill the read-ahead window while it plays.

## 1.7.7

- **Media server: the 30-minute home page refresh waits while you watch:** it asks every extension's site for its catalogs at once (35 home pages, many timing out after 15 s), which took bandwidth and CPU from the video. It now waits until nothing has been streamed for 20 seconds (at most 15 minutes).
- **Media server: no more wrongly slowed hosts:** since 1.7.1 a host whose requests took over 1.5 s to start answering was treated as a "heavy" source and limited to 3 connections with long requests. That time included DNS and TLS set-up (eight new connections at once on a phone), so ordinary fast hosts were slowed down, and the flag hardly ever went away. The first requests to a host are no longer counted, at least 4 real answers are needed before a host is judged, one slow answer counts for little, and the judgement is forgotten after 5 minutes without requests. Hosts on the local network are still always treated as heavy.

## 1.7.6

- **Website, search on a phone:** the search box now has a Search button (and the keyboard's search key works), and the header wraps on a narrow screen: logo, Movies & series, Live TV and Log out on the first row, the search box on its own row below, so nothing is pushed off the screen.
- **Website, Live TV keeps loading:** HLS channels are now always served through this bridge for the website's player. A browser only lets the player read a playlist from a server that sends CORS headers, which almost no channel host does, so the player waited for ever on direct links (media server mode "headers" / "hls" or HLS caching off made it worse). The player also retries a stalled network or media error before giving up on a link, and says "Buffering" when a stream stays empty for 4 seconds.

## 1.7.5

- **Website, Live TV starts much faster:** a channel starts playing as soon as its first source answers (the other sources keep loading as fallbacks, no more waiting for the slowest one); the quality and seek checks are skipped for live channels; links are looked up in advance while you hover over a channel; a link that has not started after 9 seconds is skipped for the next one; the player buffers less for live streams.
- **Website: links appear as the extensions find them:** opening a movie or episode on the website now shows the first links as soon as one extension answers and keeps adding more while the search runs, with a line like "Still searching: 12 of 30 sources answered, 9 links so far" that turns into "Search complete" at the end. Only the website works this way; Stremio and Nuvio get the same answer as before.

## 1.7.4

- **Website, Live TV:** channels with the same name from several sources are one tile (with a "2 sources" tag); landscape logo tiles; a star on each tile adds it to Favourites; "Recently watched" and Favourites rows on top; clicking a channel starts it straight away (no list first) and falls back to the next link on its own if one does not play; Prev / Next buttons (keys P and N) switch channels without leaving the player; "Links" opens the full link list.
- **Website, audio language:** a new "Audio" button in the player lists the audio languages of HLS streams (and of files whose audio tracks the browser can list); the pick is remembered for next time (key A opens it). A plain MP4 / MKV file with two audio tracks cannot be switched by Chrome or Edge: use its HLS link, or the link labelled with the language you want.

## 1.7.3

- **Live TV tab in the website version (/home):** a "Live TV" button next to the logo opens every channel of the "All TV channels (A-Z)" catalog in alphabetical order, with a channel search, A-Z / # letter filters and a "Show more" button; click a channel to play it (a choice of links appears when it has several). "Movies & series" goes back to the TMDB catalog.

## 1.7.2

- **"📺 All TV channels (A-Z)" catalog:** one catalog that merges the channels of every TV catalog in the manifest (the ones you have not switched off) into a single list in alphabetical order, leading symbols and emoji ignored, so Stremio (web too) shows all live channels in one place and search works across all of them. It sits in front of the other TV catalogs and can be switched off in Settings -> Catalogs like any other.

## 1.7.1

- **Website redesign:** new look for /home with a featured title on top, rows you scroll with arrows, a "Recently opened" row, season tabs and episode cards, a side panel for links with resolution filters, a player with auto-hiding controls and keyboard keys (space, arrows, F, M, Esc), and a back button that works through the browser history. Works on phone width too.

## 1.7.0

- **Website version (/home):** a new "Website version" card in Settings switches on a small website served by the bridge on this device: open `your-tunnel-address/home`, enter the password you set, and you get the TMDB catalog (trending, popular, top rated), search, title pages with seasons and episodes, the same link list the add-on gives, and a built-in player (MP4 and HLS, subtitles shown bold white with an outline). Off by default; five wrong passwords lock that address out for a minute. Links that need a header or cookie play best with the media server on.

## 1.6.3

- **"Clean subtitle look" removed:** Nuvio and most players draw subtitles in their own style, so the option did nothing useful. Subtitles are only re-served by the bridge when a delay is set; set the look in the player's own subtitle settings.

## 1.6.2

- **Clean subtitle look now works in more players:** with "Clean subtitle look" on, subtitles are handed to the player as ASS files (bold off-white text, thin dark outline and soft shadow, bottom centre, no box) instead of WebVTT with a `::cue` style, which Nuvio and other players ignore. Timing offset and language filters still apply.
- **FORCE REFRESH entry:** "20 with none" now reads "20 found nothing" (that many of the sources answered but had no result for the title).

## 1.6.1

- **Subtitles:** set your subtitle languages (Settings > Streams, e.g. `English, Hindi`) and they come first in every list; "Only those subtitle languages" drops the rest (kept when none match). Copies of the same subtitle file from different extensions are removed. A subtitle delay in milliseconds (negative = earlier) moves every cue: the bridge fetches the file, shifts it and serves it as WebVTT (SRT is converted; ASS files are left as they are). "Clean subtitle look" (on by default) serves subtitles as WebVTT with bold white text, a black outline and no box, in players that follow WebVTT styling; if the file cannot be read here the player gets the original link.

## 1.5.37

- **The real resolution is shown instead of "Auto":** a link whose own label carries no resolution (HubCloud / Driveseed style `[WEB-DL] [392.69MB]`) now takes it from the file name in its address (`...480P.Web-Dl...mkv`), so the title, sorting and the resolution filters see 480p / 720p.
- **No more subtitle spam:** a result with more than three subtitle languages says `Subs: 63 languages` instead of listing three and "+60 more".

## 1.5.36

- **"FORCE REFRESH" entry shows the state of the search:** the first entry of every list now says how many results were found (and how many are shown), whether the search is complete or still running (`⏳ 15/22 source(s) done - reload the list`), and how many results each extension / upstream add-on found.
- **Heavy sources no longer buffer (self-hosted PencariMovie / Telegram, NAS...):** a source on your home network, or one whose requests take over 1.5 s to start, gets at most 3 connections instead of 8, requests that end by themselves (64 MB, extra connections take 4 segments = 32 MB in one request) and is restarted for a refill only when the player is about to run dry. Eight parallel requests plus restarts used up the few workers of such a server (each request also starts a Telegram download), so the playback stalled.

## 1.5.35

- **Media server refills earlier:** when half of the read-ahead window (it was an eighth) or less is ready after the player's position, every extra connection is brought back and the main download is pointed at the first missing piece after the ready data, so the window is full again long before the player reaches it. Checked every 5 seconds.
## 1.5.34

- **Media server checks the player every 5 seconds** (was 20) and, when less than an eighth of the read-ahead window is ready right after the playback position, points the download at the hole under the player and brings every extra connection back ("catching up" in the log), so playback does not wait for the sequential download to reach it. HLS segments after the current one are queued on the same beat.
- **Cloudflare checks use the Raghav Nepu extension's logic:** a challenge is recognised by the `cf-mitigated` header, or by a 403 / 503 / 429 whose page says "Just a moment" / challenge-platform (not only by the Server header), the old challenge cookies (`cf_chl_rc_ni`, `cf_chl_prog`) are wiped before a new check, and a saved clearance is sent on every request to the site.
- **Saved Cloudflare cookies reach more requests:** one clearance now serves every host of the same site (`cdn.`, `api.`, `www.`), and the link-quality and seek probes send it too.
- **README** now says this is a personal fork, credits the original developer, lists what this fork adds, and carries the license and "made with AI, no responsibility" notes; the original project's community and donation links are gone.
## 1.5.33

- **Links that arrive JSON-escaped now play.** Some extensions (Anizone) hand back a link like `https:\/\/host\/path\/master.m3u8` with backslashes. It was neither recognised as an m3u8 nor opened by players; the backslashes are removed as soon as the result comes in, so such links go through the media server like any other.
## 1.5.32

- **Sort: FSL links written in fancy letters are grouped too.** HubCloud names such as "𝗙𝗦𝗟 𝗦𝗲𝗿𝘃𝗲𝗿" (mathematical bold letters) were not recognised as FSL and fell into the workers group; the letters are folded to plain ones before matching, and Cloudflare R2 links in a `/hub/` or `/hub2/` bucket count as FSL.

## 1.5.31

- **Upstream add-on results keep their full details.** The `description` text of an upstream stream (file name, size, languages... the multi-line part newer add-ons send) and its `filename` / `videoSize` hints were dropped, leaving only a short name like "telegram • PencariMovie 1080p". They are kept and shown now.
- **Upstream add-ons on your home network now play away from home.** A self-hosted add-on that answers with links like `http://192.168.x.x:8088/...` used to hand those links to the player unchanged, which only works on the home Wi-Fi. Links to a private address (10.x, 172.16-31.x, 192.168.x, *.local) are now served by this bridge through the media server, so they play through the tunnel / relay link too.

## 1.5.30


- **Default sort: fast links first inside each resolution.** fsl, then pixeldrain, then workers, then adaptive m3u8 (fast but lower quality), then other direct links; similar links stay together. The resolution order is unchanged.
- **Cloudflare cookies are actually used now.** The saved cookie (and the User-Agent it was solved with) is sent on every request of every extension to that site, not only for extensions that bring their own Cloudflare handling. A challenge on any site now lands in Settings -> Cloudflare checks so it can be solved ahead of time, and a refused cookie is dropped and the site marked expired.
- **Links of sites with a saved Cloudflare cookie go through the media server** in every mode, since only it can send the cookie to the site (a player cannot).

## 1.5.29

- **Sort grouping: fsl links are found by their name too.** Links whose address says nothing (`r2.dev`, `r2.cloudflarestorage.com`) but whose name says FSL ("Hub-Cloud[FSL Server]", "FSLv2 1080p") now go into the fsl group; other r2.dev / cloudflarestorage links join the workers group.

## 1.5.28

- **History: long press on a request copies the whole list** (title, then every result with its link) as text; a long press on a single result still copies just that one.

## 1.5.27

- **Default sort: quality, then similar links together.** Inside each resolution the links are now grouped by kind: all fsl links, then all Pixeldrain, then all workers.dev, then other direct files (grouped by site), then Telegram / the bridge's own relay, then adaptive m3u8 links (grouped by site), then torrents. Inside a group the size and extension-priority settings still apply. Settings → Streams → Sort: "Quality, then similar links together" (default) and "Quality, link type, biggest file"; "By extension" is unchanged.

## 1.5.26

- **Android: the bridge no longer crashes after running for hours:** its background service was declared as "data sync", and since Android 15 the system stops such a service after about 6 hours and crashes the app if it does not stop in time. It is now declared as a "special use" service (no time limit). The app also asks for a larger memory heap (long lists of 500+ links from 20+ extensions are heavy), writes an uncaught error to the log on the next start and logs why Android ended the previous run (crash, out of memory, ...), so a remaining crash can be traced.

## 1.5.25

- **"FORCE REFRESH" button:** the first entry of every stream list (not a video: tapping it clears the saved results of that title and starts a complete new search that saves the fresh results; then reload the list). Gets rid of stale results. Can be hidden in Settings → streams ("Show refresh results button").

## 1.5.24

- **Gotaku hardsub (extension-local) links no longer make every request search again:** a result list containing a `127.0.0.1` link used to be left out of the stream cache completely, so each request started a new full search (and the problem came back each time). Those links are now cached in memory for up to 45 minutes together with the rest of the list, never saved to disk, left out when they no longer answer and have no copy on this device, and removed one by one (not the whole list) when the cache is loaded after a restart.

## 1.5.23

- **New fixed link (Settings → tunnel):** a button gives this device a new random id for the pencarimovie fixed link, so the address changes (use it when the old link got out). The old address stops leading here; install the Stremio add-on again with the new one.

## 1.5.22

- **Media server fixes after a review:** extra download connections that ended after an error are now replaced one by one (before, they were restarted only when all of them were gone, so playback could fall back to a single slow connection and buffer); a failed segment no longer ends an extra connection; a probe connection further on in the file (a player reading the end of the file) can no longer pull the download away from the playing part; the cache-size check no longer walks every piece file for each 8 MB downloaded (less CPU on a TV box).

## 1.5.21

- **Extension-local m3u8 links are cached on the device (gotaku hardsub and similar `http://127.0.0.1:port/.../master.m3u8`):** the playlist is downloaded the moment the result is made, while the extension's own server is running, saved on the device and served by the media server (kept in memory for hours, with a copy on disk), together with the rendition playlists and the first segments. The link no longer depends on the extension's proxy staying reachable. When it can't be cached it still goes out through the plain relay (Logs tab shows why).
- **Media server checks the playback position every 20 seconds** (files: the position of the player's connections; HLS: the last segment asked for) and tops up the read-ahead after it: a stopped downloader is started again, extra connections are restored, the next segments are queued.

## 1.5.20

- **Media server: no more endless buffering on a TV:** a TV player reads a file over several connections at once (the video, plus the end of the file for the index). The server kept one "last read" position that these connections overwrote in turn, so it deleted the data behind the wrong position and downloaded it again and again - playback stalled at some point and kept buffering. It now tracks every connection and keeps the data around the lowest recently active one. The file is still downloaded only within the read-ahead window, never as a whole.
- **Media server limits:** the cache can now be set up to 5 GB (default stays 2 GB); read-ahead defaults to 512 MB and can be set up to 2 GB. A saved 1 GB read-ahead from 1.5.16 / 1.5.17 moves to 512 MB once.
- **History shows the links:** every result in an opened history entry now lists its link, and a long press on a result copies it as text (name, description and link). "Copy list" includes the links. Links are kept for the newest 40 entries.
- **Links into an extension's own server no longer "stop working" after a restart (gotaku hardsub and similar):** those links (127.0.0.1:port) die when the app or extension restarts, but they were saved in the stream cache and shown again. Lists that contain them are no longer cached (and old ones are dropped), so they are fetched fresh. The relay now writes what went wrong into the log (Logs tab).
- **Sub / Dub / Hardsub only for anime:** movies and ordinary series no longer get a Sub / Dub / Hardsub label in the link description.
- **Download-only links are hidden by "Hide non-seekable / non-playable files":** Google Drive download addresses (video-downloads.googleusercontent.com, drive.google.com/uc?export=download) are recognised from the address, without a network check that Google often refuses.
- **New switch "Hide links that need headers":** with the media server off, links that play only with a Referer / cookie / custom header are removed (your player cannot send them). With the media server on they stay, since it sends the headers itself.

## 1.5.18

- **Cloudflare checks: a stale cookie is no longer taken for a solved check:** the in-app browser keeps its cookies between checks, so when a site refused the saved cookie and the check was solved again, the old `cf_clearance` (e.g. issued 23 h ago) was found at once and saved as the "new" answer - the site showed "Solved" and "challenged" at the same time and the loop repeated. Now the old cookie is removed before the check starts, a cookie that is the same as before or was issued long before the check is ignored, and a fresh cookie that the site still refuses is not marked "Solved" (it stays in the queue and the log says so). The log now also says when a check was solved, and the card shows "Solved 5 min ago" once and warns when the cookie is older than the check.
- **Defaults follow the settings you use:** "Load the next episode in advance" is off by default; the media server read-ahead default is 128 MB again (an installed 1 GB value from 1.5.16 / 1.5.17 moves back to 128 MB once). Connections stay at 8.

## 1.5.17

- **Faster media server downloads:** the extra connections now fetch 8 MB at a time instead of 2 MB (each request costs a round trip, so small pieces left connections idle part of the time). Together with the changes since 1.5.16: up to 8 parallel connections per file (new "Connections" setting, 1-20; Pixeldrain bypass sites suggest 4-20 / 8 or 16 for download managers), 2 MB pieces on disk so watched parts are freed sooner, and a 1 GB read-ahead window by default.

## 1.5.14

- **Fixed link id is unique to each install:** new ids are "cb" + 10 random characters from a secure random source (was cb + 6), so two devices can never end up with the same fixed link; existing ids stay as they are.
- README states that this is a personal fork whose new features were added with AI.

## 1.5.13

- **Fixed link for the free temporary tunnel (optional):** Settings → Cloudflare Tunnel has a new switch. When on, the temporary `….trycloudflare.com` link is registered with the pencarimovie-server relay and you get a permanent address `https://<your id>-tunnel.pencarimovie.com` that redirects to it - the Stremio add-on URL no longer changes between runs. The fixed address is only shown once it really answers; otherwise the temporary link stays. The relay's owner allows this for personal use only (no monetising), so it is off by default.

- **Media server: many more links now seek instead of being downloaded whole:** when a link answers the open-ended range with the whole file, the media server now also tries (in order) the file its redirects end at (a CDN node with its own address), and a range in the middle of the file (some servers only ignore ranges starting at 0). Where the server honours closed ranges only, downloads and seeks ask for "bytes=N-(size-1)" instead. Only if none of this works is the link downloaded in order, and the log now says `NOT SEEKABLE` with the full link.

- **"Hide non-seekable / non-playable files" no longer hides links that do seek:** the check ran on the address the extension gave, *before* Pixeldrain links were switched to the fast mirror. A `pixeldrain.com/u/ID` address is a web page, so it was judged "not a file" and hidden, although the mirror it becomes (`cdn.pixeldrain.eu.cc/ID`, which redirects to a changing `cdnNN.pixeldrain.eu.cc/api/file/ID`) is a seekable file. The mirror is now applied first and the check follows the redirect to the file it leads to. Also, a server that answers the one-byte test with the whole file but says `Accept-Ranges: bytes` is kept (the media server checks again when it plays); only a server that gives no sign of seeking is hidden.

## 1.5.12

- **Episode shown with the file name:** the "File" line of every result now starts with the episode the extension used for that link - its number and name as the extension lists it, e.g. `Ep S2E8 · The Demon King • File: Clevatess.S02E08.1080p.mkv` - so you can see at a glance whether the right episode was picked. All four built-in layouts carry it; a saved copy of the previous default layout moves to the new one automatically. New variables for your own layouts: `{stream.fileline}` (episode and file) and `{stream.matchepisode}` (the episode alone).
- **Seeking in Pixeldrain links (media server):** the media server asked for the file with an open-ended range ("bytes=0-"), and a server may answer that with the whole file (allowed) and still seek fine - such a link was wrongly downloaded in order, so jumping ahead had to wait for the download. Now a plain answer is checked with a two-byte range request first. If the fast mirror (cdn.pixeldrain.eu.cc) really cannot seek, the media server switches to Pixeldrain's own address of the same file (pixeldrain.com / .dev / .net `/api/file/ID`), which can: seeking works and only the part that is watched is downloaded. A source that cannot seek at all is still downloaded in order (the log says so).

## 1.5.11

- **Each link shows its file name:** next to the matched extension entry, the link description now has the name of the video file the link plays ("📄 File: Clevatess.S02E08.1080p.WEB-DL.mkv"), so you can check that it is the right file. It is read from the end of the link, from a `file=` / `filename=` part of the link, or from the link's own name when that is a file name; adaptive streams (HLS) and links without a file name get no file line. Built into all four layouts, and a new formatter variable `{stream.file}` for your own layouts. A saved copy of the 1.5.10 built-in layout is moved to the new one; custom layouts are left as they are.

## 1.5.10

- **More results from anime-specific extensions:** the anime name lookup (AniList, Kitsu, MyAnimeList, TMDB) is no longer cut off after 8 s - in the log that showed this it needed about 37 s, so extensions that search by title (and do not use TMDB) were only searched with the plain title and found less. Now: (1) the lookup is faster - the prequel and sequel walk of a franchise and the Kitsu / MyAnimeList name requests run side by side instead of one after the other; (2) it gets 25 s before the extensions are started with the plain title; (3) if it still finishes later, every extension is searched again with all the anime names and the exact season entry, and the new links are added to the answer (if it is still open) or to the cache, so reloading shows them.
- **Each link shows where it came from:** the name of the entry the extension matched is now part of the link description ("🔎 Matched: Clevatess Season 2" in the CNCVerse layout, "Matched: ..." / "Match: ..." in the Torrentio, Essentials and MediaFusion layouts), so you can see at a glance whether the extension found the right title. New formatter variable `{stream.match}` for your own layouts. A saved copy of the previous built-in layout is moved to the new one; custom layouts are left as they are.
- **Faster media server:** a file now downloads over six connections at once (was four) in 8 MB parts (was 16 MB), so the first seconds of playback and seeks fill up sooner; connections to a site are kept open and reused (before, all but five were closed after each part, costing a new connection handshake every time); the player and the downloader notice new data after 10-15 ms (was 40-50 ms); up to 12 HLS segments are fetched ahead at once (was 8); a failed or repeated HLS segment download no longer leaves an entry behind in the segment lock list.
- **Faster list for HLS links:** the quality check of adaptive HLS links reads 32 playlists at once (was 8). With 40+ such links the answer used to wait for several rounds (3.6 s in the log); now it waits for one.

- **Update dialog (follows the khalsatorrent-droid fork):** when a newer release of the fork is published, the app (Android and desktop) now shows "Update available" with the release notes and three choices: **Update** (downloads the installer for your platform and starts it), **Later** (asks again at the next start) and **Skip this version** (never asks for that version again; a newer one is still offered). Only real version releases count - the rolling "latest" build can no longer hide them. The app now knows its real version (it was stuck at 1.1.0 in the code); it is generated from `version.properties`.
- **Every release gets a new version:** the *Release* workflow (Actions -> Release -> Run workflow) raises the version by one patch step (1.5.9 -> 1.5.10, versionCode +1; or minor / major), commits it, tags it and publishes the APK, MSI/EXE and DEB. The release notes are this changelog's section of the version plus the commit list. `scripts/bump-version.sh` does the bump, `scripts/release-notes.sh` the notes.
- **Check workflow:** pull requests now compile both apps and run the unit tests.

- **"0 links" although the extensions found links - cause found:** the anime name / episode lookups (AniList, Kitsu, MyAnimeList, TMDB) that run before the extensions are started had no time limit. When one was slow (32 s in the log that showed this) it used up the whole 32 s answer time, so the extensions had no waiting time left and the request was answered with 0 links at once, while the 235 links they found a moment later only reached the cache. Now: (1) these lookups get 8 s, after that the search goes on with the plain title (the lookup keeps running in the background and is cached for the next try); (2) the extensions are always given at least 12 s before the answer cap can end the wait, and the wait ends 2 s before the 38 s hard limit so a late answer is still sent.

## 1.5.9

- **Faster media downloads:** a file now downloads over four connections at once (the main one and three extra ones, each taking the next missing 16 MB part inside the read-ahead window, starting at the playing position). Pieces on disk are 128 MB each, and pieces more than 128 MB behind the position are deleted. Only for sources that can seek; others still use one connection.

## 1.5.8

- **Media server keeps only what is needed:** a downloaded video is now stored in 8 MB pieces. Only a window around the playing position stays on disk: pieces more than 128 MB behind the position are deleted while you watch, and the download runs only as far ahead as "Read-ahead MB" (default now 256 MB, was 1 GB). A file bigger than the whole cache no longer has to fit - it plays from the moving window (only a source that cannot seek still needs the full file to fit). Seeking back into a deleted part simply fetches it again.
- **Old partial downloads are deleted by time:** entries not used for the "Delete unused after (hours)" setting (default 24) are removed, checked every 10 minutes (before, only after a download finished or the app started). The 2 GB cap still applies, oldest unused first.

## 1.5.7

- **Movies showed no results - cause found:** one link's name contained a cut-off emoji (half of a character), which cannot be written as text, so the whole list failed with "MalformedInputException". Such broken characters are now removed from every link before the list is sent (and the movie list is no longer lost).

## 1.5.6

- **Movies showed no results:** the list was found (hundreds of links) but never sent. Preparing and sending the list is now fail-safe: a link that cannot be prepared goes out as it is, a failed send is retried without subtitles, and any error is written to the log with its cause ("[Request] ... failed").
- **Pixeldrain:** `pixeldrain.com / .dev / .net` file links (`/u/ID`, `/api/file/ID?download`) are sent as `https://cdn.pixeldrain.eu.cc/ID` (Settings -> Streams -> "Pixeldrain fast mirror", on by default).

## 1.5.5

- **Cloudflare blocks (themoviesflix.forum and similar):** many of these have no check box at all - the site just refuses requests that do not look like a browser, and a "cf_clearance" cookie never appears. Now: (1) the request is first repeated with the full header set of a Chrome page load (as Raghav's TheMoviesFlix does); (2) if that is still refused, a WebView loads the page and the check counts as solved as soon as the page is a real page (not just when a cookie shows up); (3) if the site only lets the WebView in, the extension gets the page the WebView loaded. The tap-the-box window still appears after 15 s for real checks.

## 1.5.4

- **Empty answers fixed:** 1.5.3 gave up after 24 s counted from the request, but looking up the title took the first seconds and the extensions were slow (Cloudflare checks), so the player got 0 links although 176 were found a little later. Now: the answer goes out as soon as the first links are found (waiting 4 s more so quick ones join), and otherwise keeps waiting up to 32 s from the request (hard limit 38 s) instead of answering empty. Anything found later is added to the cache; reloading shows the full list.

## 1.5.3

- **Slow / missing answers in Nuvio (LAN):** the stream search now runs on its own, so a player that gives up (or the new 24 s limit) no longer cancels it - it finishes into the cache and the next try is instant. A request is never held longer than 24 s. The quality check of HLS links is limited to 4 s. The log shows where the time went for each request ("search ..s, quality probe ..s, seek check ..s").
- **Maximum results:** the first answer still goes out early (as soon as something is found, at most 18 s), but slow extensions keep working in the background for up to 90 s (was 45 s) and add their links to the cache as they finish. Reloading the title in the player shows the longer list at once.

## 1.5.2

- **Free tunnel:** no longer tries to keep the same link. Free quick tunnels cannot keep one, and reusing the old one made the second start fail. Every start now makes a fresh tunnel (retried once if Cloudflare is slow); the new link is shown in the app. For a fixed link use your own tunnel token and domain.
- **Nuvio over Wi-Fi:** the first answer is now sent after at most 18 s (was 26 s) in case Nuvio gives up earlier; the late results are in the cache for the next try.
- **Request log:** every manifest and stream request now shows in the log ("[Request] streams for series/tt...: from <address>" and "sent N link(s)") so it is clear whether the player's request reaches the bridge and what it got back.

## 1.5.1

- **Real DNS-over-HTTPS:** the "DoH fallback" only asked the phone's own DNS again. It now really asks Cloudflare (1.1.1.1 / 1.0.0.1), Google (8.8.8.8 / 8.8.4.4) and Quad9 over HTTPS by IP when the phone's DNS fails or answers 0.0.0.0 / 127.0.0.1 (DNS-blocked sites like desicinemas.to), IPv4 first. Applies to extensions, the media server and the tunnel.
- **Cloudflare challenges (as in Raghav's extensions):** the check is first tried in a hidden WebView; if it does not pass in 15 s (a "tap the box" check), the same WebView is shown in a window over the app so you can finish it. The clearance cookie is saved with the WebView's exact User-Agent and reused for every later request to that site (6 h). The window is shown at most once per site every 5 minutes.

## 1.5.0

- **Sorting fixed at the root (Android):** the quality of each link was never passed on, so every link looked like "unknown quality" and was sorted alphabetically. Quality, link type and server are now passed on, so the list goes from the highest resolution to the lowest. Links are also read for their resolution from the name when nothing else says.
- **Minimum resolution setting:** links known to be below the chosen resolution are hidden (default 720p, still the minimum of 1.4.3) (Settings -> Streams -> "Hide links below": show all / 480p / 720p / 1080p). Links of unknown quality stay and are listed after the known ones. The list is never emptied by this filter.
- **Season checks (anime):** for a later season, the names tried include "Title Season 2", "Title 2nd Season", "Title II" and "Title 2", and the season is checked against the name. The entry found on a site must also have the right number of episodes (from TMDB for the season, or from the AniList / Kitsu entry) and, when the extension reports it, the same AniList / MyAnimeList id. A wrong-season entry is skipped and the next best entry is tried; if none fits, that extension shows nothing rather than the wrong season.
- **TMDB numbers -> AniList numbers (anime):** a TMDB season/episode (tt / tmdb ids) is translated to the AniList entry and the episode number inside it, by reading the franchise's TV entries (prequels / sequels) and comparing them with TMDB's season sizes. When both split the show the same way, season N is entry N; otherwise the running episode number decides (for example TMDB season 2 episode 14 = episode 2 of the second AniList part). The names and AniList / MyAnimeList ids of that exact entry are used to find it on each site, and a site that lists the episodes as one running list is read by running number. If the translated number is not found, TMDB's own numbers and the running number are tried.
- **Better names:** `{stream.host}` (the site a link comes from) tells apart links that looked identical; the name line shows resolution, extension and Sub / Dub / Hardsub; the default layout was reworked (an old saved default is upgraded automatically). Links from Upstream add-ons keep their own names and are no longer reformatted.
- **Free tunnel link:** the quick tunnel of the last run is reused on the next start, so the link stays the same for as long as Cloudflare keeps it alive. A new link is only made when the old one is gone. Cloudflare does not promise a fixed link for free tunnels without an account; for a link that never changes use your own tunnel token and domain (Settings -> Cloudflare Tunnel).

- **History tab:** every answered request is listed (title, season / episode, how many links were found and shown, the count per extension, how long it took). Tap one to see the exact list the player received (name and description of each link); "Copy list" copies it.
- **Results that did not show up:** a request that arrives while the extensions are still loading now waits for them (up to 20 s) instead of answering with 0 links, and the first answer is never held longer than 18 s (clients give up around 30 s); links that arrive later are still put into the cache for the next try.
- **Free tunnel, second start:** the saved link's credentials were overwritten by a new tunnel request before the saved link had been tried, so the second start always failed. The new tunnel is now only requested if the saved one did not connect.
- **AnimePahe and other extensions:** the ksoup HTML library (needed by AnimePahe, "NoClassDefFoundError ... Ksoup") is now included.

## 1.4.3

- **Free Cloudflare tunnel:** cloudflared is now started the way pencarimovie-server starts it - transport auto (QUIC, falling back to HTTP/2), a writable HOME, the system CA store (`/system/etc/security/cacerts`) on Android, an ingress config file, loopback origin (`127.0.0.1`) and many retries. The free link is read from cloudflared's local metrics endpoint (`/quicktunnel`) instead of only scraping the log. The app-created quick tunnel is still tried first, the metrics-based start is the fallback; each attempt is given up after 40 s.
- **Sorting:** whatever the settings, the list sent to Stremio / Nuvio is now ordered by resolution (highest first) as the very last step, so grouping, provider order, hardsub-first and anime-audio no longer break it. Inside one resolution the order from those settings is kept. Links with a known resolution below 720p are never shown; links whose resolution cannot be found are listed after the known ones.

## 1.4.2

- **Anime search no longer gives up:** when an extension's search errors on the first spelling of a title (AnimePahe breaks on some punctuation), the other names of the show are still tried.
- **Free tunnel on Android:** (the old link shown "api.trycloudflare.com" was an error, not a tunnel) the quick tunnel is now created by the app itself (cloudflared cannot look up Cloudflare's address on Android), then run with those credentials; if that does not connect in 50 s, cloudflared's own quick tunnel is tried. The log shows each step.
- **AnimePahe:** its subbed links are recognised as hardsub (burned-in subtitles) and listed first. Episode lists without episode numbers (as in AnimePahe) are picked by position.
- **Free https link now reachable:** "Enable Stremio Mode" on the Server screen no longer demands a tunnel token and domain first. Turn it on (the app downloads cloudflared once) and the free https link appears as the Stremio URL; add your own token in Settings -> Cloudflare Tunnel only for a fixed link.

## 1.4.1

- **Anime search (AnimePahe and others):** every known name of the show (romaji, English, synonyms from AniList / Kitsu / MyAnimeList) is searched, also without season words, without the subtitle and by its first words. The results of all spellings are pooled and the best fit wins, with the season checked against the name ("2nd Season", "S2", "II").
- **Fuzzy search for movies and series:** when no result matches the exact title, a close spelling is accepted (same year, same season), and the title is retried without a subtitle / leading "The".
- **Hardsub first (anime):** links with the subtitles burned in are listed on top; inside each group the best quality stays first.
- **Formatter:** anime episodes (kitsu / MAL / AniList ids, any type) now fill the season/episode fields, new fields `{stream.audiokind}` (Sub / Dub) and `{stream.subtype}` (Hardsub / Softsub), and a "Sub / Dub / Hardsub" line in the default layout. A saved copy of the old default layout is upgraded automatically.
- **Media server:** links that cannot seek are always downloaded completely instead of pausing the download. Headers (Referer, User-Agent, Cookie) from the extension are sent on every request of the media server - verified end to end. Sites whose Cloudflare check was solved are sent their saved cookie and the matching User-Agent.
- **Cloudflare:** a solved check is saved on the device (6 hours) and reused for later requests instead of solving again; one solver per site at a time; longer wait for the check to finish.
- **Free https link:** with no tunnel token set, Stremio Mode starts a free Cloudflare quick tunnel (random https://...trycloudflare.com link, no account). Your own token and domain still work as before.
- Streams from Upstream add-ons now read their quality from the add-on's names, so they sort properly.

## 1.4.0

- **Always the best resolution:** adaptive (auto-resolution) streams are now looked into and replaced by their highest-resolution rendition when the audio is inside the video, so they are labelled with the real maximum (e.g. 1080p) and play at it every time instead of starting low. Streams that keep audio in a separate track are left adaptive so sound is never lost. Through the media server, master playlists are narrowed to the best rendition too. Setting: Streams -> best HLS quality.
- **Telegram / pencarimovie streaming:** new "Upstream add-ons" card in Settings. Paste the link of your pencarimovie server (or any Stremio add-on) and its streams are merged into every result list. Its Telegram files already stream with seeking, so they are passed through untouched. Included in settings backups.
- AnimePahe: the earlier settings fix (1.3.0) is the intended fix; the older AnimePahe copy in the reference repository was not adopted because the installed extension is newer.

## 1.3.0

- **AnimePahe and other extensions with saved settings:** plain-text settings (domain, user agent, Cloudflare cookie, provider lists) were handed to extensions in a form they could not read, so AnimePahe found nothing and logged JSON errors. They now read correctly.
- **Media server:** new default mode "Those + all HLS", more segments fetched ahead (30), 8 downloads in parallel, retries on failed downloads, playlists behind plain links (no ".m3u8") are recognised, and the renditions of a master playlist are loaded as soon as it is opened. Aimed at hard-sub / slow-host streams that kept buffering.
- **Results shown once:** by default the full list is shown after all extensions have answered (up to 45 s) instead of an early partial list. Setting: Streams -> "Show results once, after all extensions answered".
- **Next episode in advance:** after an episode's links are loaded, the next episode's links are loaded in the background. Setting: Streams -> "Load the next episode in advance".
- **Sorting:** links of equal quality no longer change places between loads (ties are broken by provider, name and link); adaptive streams get a longer time to have their quality detected so they are not ranked last at random.
- **Anime names:** for kitsu / MAL / AniList / AniDB ids the titles of AniList, Kitsu and MyAnimeList are all collected; for tt / tmdb / tvdb ids of anime the title is looked up on AniList and all its other names are tried too.
- **Log warnings:** fixed "No virtual method authUser()", "Failed resolution of AniListApi$CoverImage" and "No base context in WebViewResolver".

## 1.2.3

- Streams whose link is exactly the same as another result are listed once (the best ranked one is kept). Links that differ in any way are never merged.

## 1.2.2

- Six repositories are added by default: CNC, phisher98, SaurabhKaperwan (CSX), KSHITIJ8473 (raghav), RVRBEAST76 (allforu) and Faisal0786 (Desi). A fresh install starts with all of them; an existing install gets the missing ones added once (a repository you remove afterwards stays removed).
- Releases and the README now carry a notice that the app is vibe coded and provided as is, with no responsibility taken by the developer.

## 1.2.1

- The app no longer shows update dialogs (update checks are switched off).
- Android: wake locks, a one-time battery-optimisation exemption request and a restart after swiping the app away, so the system stops closing the server.
- Release workflow signs with the sideload key when no signing secrets exist, and can create its own tag when started by hand.

## 1.2.0

### Anime
- Kitsu, MAL, AniList and AniDB ids are resolved to every title a show is known by (English, romaji, synonyms), so extensions such as AniPM and Anidap find more shows.
- Fuzzy title matching with season handling (e.g. "Season 2", "2nd Season") and flexible episode numbering, so the right episode is picked, including absolute numbering.
- New setting, Settings -> Streams -> *Anime audio*: subbed first, dubbed first, or hide the other kind.

### Stream quality
- Adaptive HLS links get their real resolution by reading the master playlist, instead of being listed as "Auto" at the bottom.
- Optional one-entry-per-resolution listing for adaptive links (1080p / 720p / 480p ...), with the adaptive original kept last.
- New resolution cap ("Best quality for this device"): links above it are listed last.
- New option to hide streams of unknown quality.
- Resolution tiers are detected from width and height, so letterboxed films (e.g. 1920x800) count as 1080p; playlists without a resolution fall back to their bitrate.

### Backup and import
- Settings -> Backup & import saves everything to one JSON file and restores it, also on another device: stream filters and sorting, quality and anime options, catalogs, formatter templates, stream-cache and media-server settings, repositories, enabled / disabled extensions, extension settings and the list of installed extensions.
- Option to leave logins, tokens and cookies out of the backup.
- After an import, missing extensions are reinstalled automatically.
- Android uses the system file picker; other platforms can copy and paste.

### Media server (new)
- Settings -> Media server. Links that need a Referer, cookies or other headers are downloaded by this device with those headers, kept on disk, and served to the player from there, so videos that would not play directly now work.
- Seeking works while the download is still running; the download does not run far ahead of what is being watched.
- HLS playlists and segments are cached and fetched ahead; cookies set by the source are kept per source.
- Stream links are signed, so other devices cannot use the server to fetch arbitrary URLs.
- Cache limit: never above 2 GB (adjustable between 256 MB and 2048 MB). When space is needed, previously cached items are deleted, least recently used first; items older than the "keep hours" setting are also removed. The item being played is never deleted; a file too big for the cache is relayed live instead.
- Modes: only links that need headers, or all links.

### Build
- New GitHub Actions workflow (`.github/workflows/build-apk.yml`) builds an installable APK. It uses your signing secrets if set, otherwise the sideload key in `ci/`.
- Version raised to 1.2.0 (Android version code 10).

### Notes
- This release has not been compiled by its author; the first CI run is its first build.
