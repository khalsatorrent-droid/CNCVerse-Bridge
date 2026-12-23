<div align="center">

<img src="logo.png" alt="CNCVerse Bridge logo" width="110"/>

# 🌉 CNCVerse Bridge

### Your extensions, inside Stremio and Nuvio. 🍿

[![Download](https://img.shields.io/github/v/release/khalsatorrent-droid/CNCVerse-Bridge?label=%E2%AC%87%EF%B8%8F%20Download&style=for-the-badge&color=brightgreen)](https://github.com/khalsatorrent-droid/CNCVerse-Bridge/releases)
![Android, Windows, Linux](https://img.shields.io/badge/Android%20%7C%20Windows%20%7C%20Linux-blue?style=for-the-badge)

</div>

> 🙏 **This is a personal fork.** The original app was made by **[NivinCNC](https://github.com/NivinCNC/CNCVerse-Bridge)**, and all credit for it goes to him. None of this would exist without his work.

---

## 🤔 What is this?

**Stremio** and **Nuvio** are apps for watching movies and shows. **CloudStream extensions** are small helpers that look for videos on different websites. Normally the two can't talk to each other. This app is the **bridge** between them. 🌉

Think of it as a **waiter** 🧑‍🍳:

1. 🙋 You pick a movie in Stremio or Nuvio.
2. 🏃 The waiter sends your extensions off to look for it.
3. 🧹 It throws away broken links and puts the best ones on top.
4. 📋 You get a tidy menu. Tap a link and it plays.

It runs on your own phone, tablet or computer.

---

## 🚀 Quick start

### 📲 Step 1: Install it

Open the **[Releases page](https://github.com/khalsatorrent-droid/CNCVerse-Bridge/releases)** and download the file for your device from the newest version:

| Your device | File to pick |
|---|---|
| 📱 Android phone or tablet | the one ending in **`.apk`** |
| 🪟 Windows | **`setup.exe`** or **`.msi`** |
| 🐧 Linux (Debian, Ubuntu) | **`.deb`** |

Open the file to install it. If Android asks, allow installs from your browser.

> 💡 An old Android tablet that stays plugged in makes a great bridge. 🔌

### ▶️ Step 2: Start it

Open the app and tap **Start Server** on the **Server** tab.

### 🧩 Step 3: Add some extensions

Open the **Extensions** tab, pick a repository (a list of extensions) and install what you like. Eight repositories are already there for you.

### 🔗 Step 4: Connect your app

The **Server** tab shows your **Connection URLs**. Copy the right one and add it in your app's **Add-ons** screen:

| You use | Copy this |
|---|---|
| 🟣 **Nuvio** on the same device | **LOCAL HTTP** |
| 📺 **Nuvio** on a TV or another phone, same Wi-Fi | **LAN HTTP** |
| 🔵 **Stremio** | Turn on **Enable Stremio Mode**, then copy **CLOUDFLARE HTTPS** |

🎉 Done! Open a movie and wait for the links to appear.

> 🔁 The first line in the list is **FORCE REFRESH**. Tap it to search again.

---

## 🌍 Want to use it away from home?

**Stremio Mode** also works outside your home. But its free link **changes every time it starts**, so you'd have to add it again. To keep one link for good, choose one of these in **Settings → Cloudflare Tunnel**:

| Choice | What you need |
|---|---|
| ⭐ **Fixed link** with **Your Worker** | A free Cloudflare account. The app shows the steps and has a **Copy Worker code** button |
| 🤝 **Fixed link** with **pencarimovie** | Nothing. It's someone else's shared service, for personal use only |
| 🏷️ **Your own domain** | A domain name on Cloudflare |

After setting it up, add the new link to Stremio once.

> 🤫 Treat your link like a house key. Choose a name nobody can guess, and don't post it publicly.

---

## 🔋 Keep it running all day

The app must stay open in the background to answer. On Android, go to **Settings → Keep running** and:

- ✅ tap **Allow running in the background**
- ✅ turn on **Start when the phone starts**

---

## 🧭 The five tabs

| Tab | In plain words |
|---|---|
| ▶️ **Server** | Start, stop and copy your links |
| 🧩 **Extensions** | Add, update or switch off your helpers |
| 🕘 **History** | What was searched and what was found |
| 📜 **Logs** | The app's diary, useful when something breaks |
| ⚙️ **Settings** | Everything else |

---

## ✨ What this fork adds

- 🥇 **Better lists:** best quality first, broken links hidden
- 🎯 **Right title, right episode:** smarter matching for movies, series and anime
- ⚡ **Smoother playback:** a media server that loads videos ahead for you
- 💻 **A website:** watch in your browser, with a password
- 📺 **Tidy catalogs:** all TV channels in one A to Z list, all short dramas in another
- 💬 **Nicer subtitles:** your languages first, without duplicates
- 🎵 **Music:** a separate link for the Eclipse music app
- 👥 **Profiles:** separate links, for example one for family and one for you
- 💾 **Backup:** save all your settings in one file

Want every detail? Open **All features** near the bottom, or read the [changelog](CHANGELOG.md).

---

## ⚙️ Settings worth trying

You don't *have* to change anything. If you're curious:

| You want | Go to **Settings →** |
|---|---|
| 🐢 Less buffering | **Media server** (choose links that need headers) |
| 🚫 No low-quality links | **Streams → Hide links below** |
| 🗣️ Your language first | **Streams → Audio languages** and **Subtitle languages** |
| 💻 To watch in a browser | **Website version**: turn it on and set a password |
| 🪶 Less work for a weak device | **Streams → Search load → Gentle** |

---

## 🆘 Something's not working?

| Problem | Try this |
|---|---|
| 📭 The list is empty or short | Wait a little, since some sites are slow, then tap **FORCE REFRESH** |
| 🧩 One extension finds nothing | Update it, then look in **Logs** for errors |
| 🔒 Stremio refuses the link | It must start with `https`. Use the **Stremio Mode** link |
| 📺 The TV can't connect | Check that both devices are on the same Wi-Fi, and use **LAN HTTP** |
| 🔗 The link stopped working | The free link changes at each start. Copy the new one or set up a fixed link |
| 😴 It stops after a while | Follow [Keep it running all day](#-keep-it-running-all-day) |
| 🐌 A video starts slowly or stops | Turn on the **Media server**, or pick another link |
| 💻 A login or check fails on a computer | Try the Android app, which handles these better |

Still stuck? Copy the lines from **Logs** when you ask for help. Remove your private links first. 🤫

---

## 📖 Tiny dictionary

- **Extension** 🧩: a helper that looks for videos on a website
- **Repository** 🛒: a list of extensions
- **Add-on** 🔌: something you connect to Stremio or Nuvio to give it more to play
- **Server** 🖥️: the part of the app that answers your other apps
- **Tunnel** 🚇: a private road from the internet to your device
- **LAN** 🏠: your home network

---

## 🤓 For developers and curious people

<details>
<summary><b>All features</b></summary>

### 🍿 Better link lists
- 🥇 **Sorted by real quality**: the best resolution first, and inside each, the fast kinds of links first. Links that only *claim* to be HD are checked and shown with their real resolution.
- 🗑️ **Dead links hidden**: broken, download-only and non-seekable files can be hidden, and a "hide links below 720p" setting keeps junk out.
- 🎚️ **Only the kind of link you want**: "Hide HLS links" and "Hide direct files" remove every m3u8 link or every plain video file from movie and series results (both off by default; live TV keeps its links).
- 🏷️ **Every link says where it came from**: the extension, the matched title, the file name and the episode, so you can tell similar links apart.
- 🧹 **No clutter**: the same link is listed once, and giant subtitle lists become a short "63 languages".
- 🔄 **FORCE REFRESH entry**: the first item of every list shows how many results were found, how many *each* extension found, and whether the search is still running. Tap it to clear that title and search again.
- 🎛️ **Stream formatter**: choose how every line looks, with presets and a live preview.
- ⏭️ **Next episode ready in advance** (optional) and **"show results once"** when you prefer one complete list.

### 🎯 Finding the right title and episode
- 🎬 **Movies and series go by TMDB**: each extension is searched with the TMDB title (then its other spellings and original title), the result pages are scored, and a page whose own IMDb / TMDB id is the one asked for is confirmed. A page of another year (movies) or without the episode (series) is skipped.
- 🧩 **CineStream's rules as a fallback**: only when that finds nothing, the looser rules CineStream uses are tried on the same results: the same letters without spaces ("Spiderman" / "Spider-Man"), the title inside a longer post name, a shorter name with the same year, and season packs ("S01-S04", "Seasons 1 to 5").
- 🚫 **Wrong episodes dropped**: a series link whose own file name says another episode ("S01E03" when you asked for S1E5) is removed. Season packs, ranges ("S01E01-E08") and double episodes are kept.
- 🧠 Pages that had the episode are remembered for 5 days, so the next episode is found without searching again.

### ⚡ The media server: smooth playback
Many links only play with special "headers" or cookies, and many websites are slow. The Bridge can fetch the video **for** your player:
- 💾 It downloads ahead (a "read-ahead" buffer) and keeps only what is needed on disk, so seeking and skipping work.
- 🚦 **Playback starts after the first few MB**, then the buffer keeps filling while you watch.
- 🔌 Several connections download at once, and it speeds up by itself when the buffer runs low.
- 🧪 **It tests whether a link really needs headers.** Most extensions attach headers to everything, so the Bridge now asks the website with a plain request; only links that really need help go through the media server.
- 🏠 Slow self-hosted sources (a Telegram server, a NAS at home) get gentler settings so they don't choke.
- 🔥 Optional (off by default): the first couple of links in a list are "warmed up" in the background so they start sooner (switch: *Warm up the first links*).
- 🧅 Optional (off by default): **free proxies for slow hosts**. When a host limits each address (fsl, pixeldrain...), the read-ahead goes through a different free public proxy for each connection, while one connection always stays direct. Only for `https` files that play without headers. It starts with the video, and goes back to direct connections when those turn out faster. The proxies come from [iplocate/free-proxy-list](https://github.com/iplocate/free-proxy-list); their owners see your IP address and the host's name, not the link or the video.
- 🔐 Links are signed, so it is not an open proxy for strangers.
- 🔓 In **"Every link"** mode it also serves the bridge's clear-key DASH channels and the links of other Stremio add-ons.

### 🔁 The relay: playing without downloading
A lighter option for links that need headers (Settings → Media server → **Relay**, off by default):
- ➡️ The Bridge passes the video through with the right headers as your player asks for it. Nothing is downloaded ahead or saved, and seeking works.
- 📺 For HLS, only the playlists go through the Bridge. Segments that play without headers come straight from the website; only the ones that need them are relayed.
- ⚡ It starts faster and uses less memory and data than the media server. It handles header links before the media server does. Turn it off when a host is slow or unstable, so the media server can download ahead.
- 🎛️ It uses the same **"Which links"** choice as the media server (only links that need headers, plus all HLS, or every link).
- 🔐 Relay links are signed too.
- 🧠 **Smart switch** with the media server also on: when playback starts, the Bridge checks within 4 seconds whether the host is faster than the video's bitrate. Fast hosts go through the relay; slow ones go to the media server. The log shows which one plays each link.

### 🌐 The website version (`/home`)
Don't want an app on the laptop? The Bridge can host its **own website** 💻:
- 🔑 Switch it on in **Settings → Website version** and set a password.
- 🎬 Browse a TMDB catalogue, search, open a title and play it in the browser.
- ⏱️ **Links appear as each extension answers**, with a "Still searching: 12 of 30 sources" line.
- 📺 **Live TV tab**: every TV channel from all your catalogues in one A-Z list, with favourites, recently watched, letters, search, channel up / down, and quick start. If a link is stuck, it moves on to the next by itself.
- 🎞️ **Short dramas page**: every short-drama extension in one list, a chip per extension, and one search across all of them.
- 🎵 **Music page**: lossless music from the Monochrome extension (Watchuu repository), with song, album and artist search.
- 🧩 **Search inside every extension**: switch the search box to "In: Extensions" to see each extension's own results, open a title and get its links from that extension only.
- 🔊 **Audio switching**: picks the audio track inside HLS / DASH streams and inside MKV / MP4 files with several audio tracks (its own engine plays those files when the browser supports their codecs).
- 🎛️ **Its own player**: seek bar with buffer and preview, quality menu, subtitles from every extension, sleep timer, skip intro, link switching while playing, tap to show or hide the controls.
- 📚 **Library**: Browse page with filters, Continue watching, My list, watched marks and recent searches.
- 📱 Works on phones too (with a proper search button).
- 🎨 A cleaner look: featured title, rows you scroll, "recently opened", season tabs and episode cards.
- ⌨️ Keys: space, arrows, F (full screen), M (mute), A (audio), N / P (next / previous channel), Esc.

### 📺 Tidier catalogues in the add-on
- 📺 **"All TV channels (A-Z)"**: one catalogue that merges the channels of every TV catalogue. The separate TV catalogues are no longer listed (switch: *One combined TV catalog*). Pick which TV extensions go into it, and the ones you leave out keep their own catalogues (**Settings → Catalogs → Which extensions go into the TV catalog**); the website's Live TV follows the same choice.
- 🎞️ **"Short dramas"**: one catalogue that takes turns between all short-drama extensions (pick one as its genre). Short-drama extensions are found from their name and description and can be changed by hand in **Settings → Catalogs**.

### 💬 Subtitles
- 🌍 Pick your languages (e.g. `English, Hindi`): they come first, or are the *only* ones.
- 🧽 Duplicates removed.
- ⏲️ Optional **delay** if subtitles are out of sync.
- ✍️ **Styled English subtitles**: the first 10 English subtitles are downloaded by the bridge and sent as SSA files with one look (white bold text, black outline, bottom centre). They are also kept on the device, so they still load after a long pause.
- 📱 **Nuvio mobile**: it cannot show SSA / ASS from add-ons, so each styled track also comes as a bold SRT copy ("· Nuvio mobile") that Nuvio draws with its own style.
- 🏷️ **Readable names** like `#2 English · CC · SSA styled · Show.S01E01.1080p`, and for anime the CC tracks come first.

### 🎌 Anime made easier
- 🎯 **Strict Kitsu matching**: when an anime has a Kitsu entry (a Kitsu / MAL / AniList id, or the one found for a TMDB / IMDb episode through the Kitsu add-on's own mapping), every extension only searches the names Kitsu stores for that entry, takes only results named exactly like one of them, and Kitsu's own episode number in it. *Farming Life in Another World* S2E6 is episode 6 of "Isekai Nonbiri Nouka 2"; One Piece TMDB S9E10 is episode 153 of "One Piece". An extension without such an entry gives nothing, instead of another season's episode.
- 🔎 Without a Kitsu entry, every known name of the show (AniList, Kitsu, MyAnimeList, TMDB) is searched, with fuzzy matching and season checks, and a later season never takes the first season's page.
- 🔢 Long shows numbered in one run (One Piece 1…1100) and sites that keep counting from the season before are handled, and lists without episode numbers (AnimePahe) are read in their own order.
- 🏷️ **Sub / Dub / Hardsub** labels (only for anime), hardsub first, and an *Anime audio* setting.

### 🛡️ Cloudflare and network
- 🧩 Cloudflare "checking your browser" pages are solved once in a hidden web view, and the cookie is reused for later requests (also across a site's other hosts).
- 🌐 A real **DNS-over-HTTPS** fallback (Cloudflare, Google, Quad9) when your network's DNS fails.
- 🔒 **DNS over HTTPS for every request** (Settings → DNS over HTTPS): 16 resolvers to pick from (Cloudflare, Google, Quad9, AdGuard, OpenDNS, NextDNS, CleanBrowsing, Mullvad, DNS.SB, Control D, LibreDNS and their filtered versions) or your own address, with an optional fallback to normal DNS. It covers the extensions, the media server, subtitles and the bridge's own lookups.
- 🐢 **Gentle on sites and the device**: 20 extensions search at a time, on their own thread pool; the home pages wait while a search runs; the next episode is only prepared after the current search is done.

### 🔗 Other add-ons and special hosts
- ➕ **Upstream add-ons**: merge another Stremio add-on (like your own Telegram server). Links to a home-network address are served through the Bridge so they also play away from home.
- 💧 **Pixeldrain** links use the fast mirror and are made seekable.

### 🎵 Music for the Eclipse app
- A separate add-on link (**Settings → Music**) serves the installed music extensions to the Eclipse music app: search, albums, artists and playback, with lossless links first. Music extensions are never mixed into the main add-on.

### 🧰 Handy extras
- 🗂️ **Backup & import**: all settings, repositories and extensions in one file.
- 🔞 **NSFW extensions** (*Settings → NSFW*, off by default): extensions their repo marks NSFW are hidden in the app and never in the main add-on; switch on "Show NSFW extensions" to see them and "NSFW add-on" for a separate add-on link with only them.
- 👥 **Profiles** (optional, *Settings → Profiles*): one bridge, several add-on links. Each profile has its own link and its own set of extensions (for example one for the family, one for you). Off by default.
- 📊 **Extension report card** (Extensions screen): grades every extension A to F from how often it gave links, how many, how fast it answered (search to links) and when it last worked. Titles an extension simply does not have are not held against it. One tap switches off the dead ones (D or F), and *Reset* starts the counting over.
- 📶 **Bitrate in the results**: each link with a known size shows its bitrate in Mbps (size / running time), in every layout.
- 🔤 **Active extensions in A-Z order** on the Server tab.
- 🧠 **Light on memory**: opened extension pages are kept by size (not by count), and when Android says the phone is short of memory they are dropped, so other apps are not closed.
- 🚫 **No popups**: the donation popup follows the "support the project" switch (off by default), and popups that extensions open on their own (donation / Telegram ads) are closed at once (switch: *Block extension popups*).
- 🩺 **Stays up 24/7**: a watchdog restarts the Stremio Mode tunnel when it dies, extensions load several at a time and never stay at 0, and the notification shows the live status.
- 🔔 **In-app updates**: a dialog shows the release notes with *Update / Later / Skip*.
- 🕘 **History tab** with a long-press "copy as text".
- 🔋 Android: the server is kept alive (wake locks, battery-optimisation exemption, restarts after swipe-away).
- 🤖 One-click release workflow and automatic checks for every change (for the maintainer).

</details>

<details>
<summary><b>Set up your own Cloudflare Tunnel (with a domain)</b></summary>

1. Add your domain to Cloudflare (the free plan is enough).
2. In the Cloudflare dashboard open **Zero Trust → Networks → Tunnels → Create a tunnel** (Cloudflared).
3. Copy the token from the install command (the long text after `--token`).
4. Under **Public Hostname** add e.g. `bridge.yourdomain.com` → service **HTTP**, URL `localhost:8080`.
5. In the app open **Settings → Cloudflare Tunnel**, paste the token and the hostname, and save.
6. Turn on **Stremio Mode** on the Server tab. Your add-on address is `https://bridge.yourdomain.com/manifest.json`.

If `cloudflared` isn't available on your device, the app offers to download it the first time you turn on Stremio Mode. A fixed link is registered again every 5 minutes while the tunnel runs.

</details>

<details>
<summary><b>Build and release</b></summary>

Upload the project to a GitHub repository (branch `main`). The *Build APK* workflow (`.github/workflows/build-apk.yml`) builds an installable APK; get it from the run's *Artifacts* or from the *latest* release. To sign with your own key, add the repository secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`; without them the sideload key in `ci/` is used.

### Building from source

```bash
./gradlew :androidApp:assembleRelease                        # Android apk (signed when a keystore is configured)
./gradlew :desktopApp:packageReleaseDistributionForCurrentOS # Windows .msi/.exe or Linux .deb
./gradlew :desktopApp:createDistributable                    # desktop portable folder
```

### The CloudStream library

Extensions run on CloudStream's extension library, which the bridge carries as `shared/libs/cloudstream-api.jar` (with two small patches: faster video-host matching and quieter error logs). It is currently CloudStream's code of 28 Oct 2026. To refresh it, run **Actions → CloudStream library → Run workflow** (any CloudStream branch or commit): it builds the library, applies the patches and puts both jars on the `cloudstream-lib` branch to copy into `shared/libs/`. Details in [shared/libs/README.md](shared/libs/README.md).

### Releases

Every release gets a new version number. Start **Actions -> Release -> Run workflow**: it raises the version by one patch step (`1.6.0` -> `1.6.1`, the Android `versionCode` +1; choose *minor* or *major* for a bigger step), turns `## Unreleased` in `CHANGELOG.md` into `## 1.6.1`, commits that, tags `v1.6.1`, builds everything with GitHub Actions (`.github/workflows/release.yml`) and publishes it. The release notes are the changelog section plus the commit list, so **write what changed under `## Unreleased` in `CHANGELOG.md` before releasing**.

You can also bump by hand and push the tag yourself - the tag must match `version.properties`:

```bash
scripts/bump-version.sh           # patch step; or: minor / major
git commit -am "Release v1.6.1" && git tag v1.6.1 && git push origin main v1.6.1
```

### Updates inside the app

On start the app looks at the releases of this repository. If a newer version with a file for your platform exists, a dialog shows its release notes and offers **Update**, **Later** or **Skip this version**. The rolling *latest* build is not a version and is never offered.

</details>

---

## 🤖 Made with AI

The changes in this fork were written with AI (Claude) and come **as they are**, with no warranty. Expect a bug here and there. The maintainer isn't responsible for damage, lost data or account problems, or for what extensions, add-ons and websites provide. Only use it for content you have the right to access.

---

## 📄 License

This app is **not open source**. You can read the code here, but that doesn't give you permission to reuse it. In plain words:

| | |
|:-:|---|
| 🔒 | **The original code is "all rights reserved"** and belongs to its original author |
| ✋ | **Ask him first** before you copy, change, share or reuse it |
| 🍴 | **This fork changes nothing about that** and can't give you extra rights |
| 🧩 | **CloudStream files and other libraries** keep their own licenses |

<sub>This is just a friendly summary. The [LICENSE](LICENSE) file is what counts.</sub>
