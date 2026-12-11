# stream-whatever

A TV app for Fire TV and Android TV / Google TV that wraps one website in a full-screen WebView and makes it usable with the remote. Point it at any streaming site; nothing in it is site-specific.

Two ways to drive a page, switched with the Menu button (or hold Back on remotes without one):

- **Focus mode** (default). The D-pad moves a highlight ring between the page's links, buttons, inputs and other click targets, the way Tab walks them in a desktop browser, but directionally. Left/Right fall back to document (tab) order when nothing lies in that direction, so every node is reachable. Select clicks the highlighted node.
- **Pointer mode**. The D-pad moves a mouse cursor. Hold a direction to accelerate, push against a screen edge to scroll, Select to click, hold Select and move to drag (seek bars).

If you enjoy it, consider a tip! [buymeacoffee.com/therealmrben](https://www.buymeacoffee.com/therealmrben)

## Screenshots

| | |
|---|---|
| ![Logo on a black screen](screenshots/01-loading.png)<br>The launch screen, shown until the first page appears | ![Welcome page listing the remote's buttons](screenshots/02-welcome.png)<br>The first-run page, shown until a site is set |
| ![Wikipedia article with a highlight ring around a link](screenshots/03-focus-mode.png)<br>Focus mode: the ring moves between links and controls | ![Mouse cursor over a video on the same article](screenshots/04-pointer-mode.png)<br>Pointer mode: the D-pad moves a cursor |
| ![Video playing in a dialog on the page](screenshots/05-player.png)<br>A video playing in the site's own player | ![The same video filling the screen](screenshots/06-fullscreen.png)<br>Hold Select: the player fills the screen |
| ![Settings menu over the welcome page](screenshots/07-settings.png)<br>Settings, opened by holding Menu or Back | |

The site shown is Wikipedia's article on *Big Buck Bunny*. The film is (c) copyright 2008, Blender Foundation / www.bigbuckbunny.org, licensed under Creative Commons Attribution.

## Remote

| Button | Action |
|---|---|
| Menu | Toggle focus mode / pointer mode |
| Hold Menu, or hold Back | Open the menu: switch mode (first item) and settings |
| D-pad, Select | Navigate and click (per mode) |
| Hold Select (focus mode) | Fullscreen the player on the page; hold again to leave |
| Back | Leave fullscreen video, else page back, else exit (press twice) |
| Play/Pause, Rewind, Fast-forward | Play/pause the page's video, seek 10 s |

Most Android TV / Google TV remotes have no Menu or media buttons. Hold Back for about a second instead: the menu opens with the mode switch already highlighted, so hold Back then Select toggles the mode. Without media buttons, use the page's own player controls.

A centre button that sends Enter instead of DPAD_CENTER (some Android TV boxes) is treated as Select. Enter from a real keyboard or the on-screen keyboard is left alone so it still submits forms.

## Build and install

Needs JDK 17 and the Android SDK (platform 35). `local.properties` must point at the SDK (`sdk.dir=...`).

```bash
./gradlew assembleDebug
```

```bash
adb connect <tv-ip>:5555
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

ADB debugging is under Settings > My Fire TV > Developer options on Fire TV, and under Settings > System > Developer options on Android TV / Google TV (enable Developer options first by pressing Select on the build number seven times). The same APK runs on both.

### Per-site builds

With no URL baked in, first launch shows a welcome page and you set the site in Settings. To stamp out an app for a specific site:

```bash
./gradlew assembleDebug -PstartUrl=https://example.com -PappName="Example" -PappId=dev.streamwhatever.example
```

Different `appId`s install side by side. The artwork says "stream whatever"; for your own, replace these in `app/src/main/res/drawable/`: `banner.xml` (320x180 launcher tile on TVs), `ic_launcher.xml` (icon) and `logo.xml` (launch screen). A PNG of the same name works too.

### Open a URL without saving it

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity -d https://example.com
```

## Settings (hold Menu or hold Back)

- **Switch to pointer / focus mode**: same as a short Menu press.
- **Site URL**: the page opened on launch.
- **D-pad without pointer**: `focus ring`, or `site's own key handling` for sites that are already built for TV remotes (keys pass straight through).
- **Hold Select**: `fullscreen the player` (default) or `tap the player's fullscreen button`. See "Embedded players" below.
- **User agent**: `desktop` (default) or the device's own mobile UA.
- **Page width**: `auto`, `1280px` or `1920px`. Forces a desktop layout width and scales it to fit.
- **Ad blocker**: `off` (default) or `on`. See "Ad blocker" below.
- **Pop-ups**: `blocked` (default) or `allowed`. See "Pop-ups and new tabs" below.
- **New-tab links to other sites**: `blocked` (default) or `allowed`.
- **Updates**: `check when the app starts` (default) or `only when asked`. See "Updates" below.
- **Check for updates now**: also shows the installed version.
- **Error log**: shows what has gone wrong, with the number of lines it holds. See "Error log" below.
- **Reload**, **Go to start page**, **Clear cookies and site data**.

## Behaviour worth knowing

- **Launch screen.** The logo shows while the app starts and stays up until the first page has something to draw (15 seconds at most), instead of a black screen.
- **Pop-ups and new tabs.** There is one window, so a new-window request (`window.open`, `target=_blank`) either opens in place or is ignored. By default it is ignored unless it came from a click *and* stays on the current site. Those are two separate filters, each with a setting:
  - **Pop-ups** `blocked` ignores new windows you did not click for (a script calling `window.open` on its own). `allowed` lets them through.
  - **New-tab links to other sites** `blocked` ignores new windows that lead to another site, clicked or not. `allowed` opens them in place; Back returns to where you were. Many ad pop-ups fire on a click, so this is the setting that lets those in.

  A new window opens only if it passes every filter that is on. With the ad blocker on, one that leads to a listed ad host is still ignored. "Same site" is the registrable domain, so `www.example.com` and `player.example.com` match. Same-window navigation to other sites is never blocked by these.
- **Updates.** A release build looks at this repository's [latest GitHub release](https://github.com/therealbenstein/stream-whatever/releases/latest) when it starts, at most once a day, and asks before doing anything if that release has a higher version number: `Update`, `Later` (ask again next time) or `Skip this version` (stay quiet until a newer one). `Update` downloads the release's APK, checks it against the checksum GitHub publishes, and hands it to the system installer, which asks once more. The app closes while it is replaced; open it again afterwards. Settings and site data are kept.
  - The first time, the TV asks you to allow this app to install apps: follow the installer's Settings button, or look under Settings > My Fire TV > Developer options > Install unknown apps (Fire TV) or Settings > Apps > Security & restrictions > Unknown sources (Android TV).
  - An update can only replace an install signed with the same key, so this works for the APKs from the Releases page, not for a debug build you installed over ADB (debug builds do not check at all). To switch, uninstall and install the release once.
  - Nothing is sent but the request itself. The check is one unauthenticated call to `api.github.com`.
  - A per-site build with its own `appId` follows no releases unless you name a repository whose releases carry that app: `-PupdateRepo=owner/name`. `-PupdateRepo=` turns the updater off. The release workflow passes the repository it runs in, so a fork's releases update from the fork.
- **Pages that fail to load** show an error page with the address, the reason and the technical code, plus `Try again` and `Settings`, instead of a black screen. Back skips over it to the page before. The usual reasons:
  - The address is wrong, or the network (ISP, router, DNS filter) blocks the site.
  - The device does not trust the site's certificate. Devices older than Android 7.1, which includes Fire OS 5, do not know the certificate authorities that Let's Encrypt and others now use, so many HTTPS sites fail there. The app never loads a page past a certificate error.
- **Cloudflare's "Verify you are human" box.** Focus mode can reach it (it lives in a closed shadow root that page script cannot see into, so it is found through the hidden form field next to it) and Select taps its checkbox. If Cloudflare keeps asking, set **User agent** to the device's own: the `desktop` user agent says desktop Linux while the WebView's client hints, which Cloudflare asks for, still say Android.
- **Error log.** The app keeps a log of what goes wrong and shows it under Settings, opened at the newest entry (Up scrolls back; `Clear` empties it). It records:
  - crashes, with the full stack trace
  - pages that did not load, with the address and the reason
  - script errors on pages (at most 20 per page, with the script's address and line), which is often what is behind a page that stays blank on an old WebView
  - a renderer that died, failed updates and update checks, and an ad block list that could not be read

  Each run's entries start with a line giving the app version, device, Android version and WebView version. The log is a text file in the app's private storage (`files/error-log.txt`); nothing in it is sent anywhere. It holds 2,000 lines at most: when an entry takes it past that, the oldest lines are dropped, down to the newest 1,500. It contains the addresses of pages that failed, so read it before sharing a photo of it.
- **Non-web links** (`intent://`, `market://`, ...) are ignored.
- **Clicks are native taps**, not JS `click()`, so they count as user gestures and work inside cross-origin iframes.
- **Focus mode cannot see inside cross-origin iframes.** An embedded player is one focusable box: Select taps its centre (usually play/pause). Use pointer mode for other controls inside it. When an iframe is fullscreen, D-pad keys are passed to it.
- **Embedded players: hold Select for fullscreen.** Holding Select for about a second in focus mode targets the player: the focused iframe or video, else the biggest one on the page (it is scrolled into view if needed). There are two ways it can act, chosen in Settings:
  - `fullscreen the player` (default) makes the outer page fullscreen the iframe or video element itself. Nothing inside the player is clicked, so it works with any player, and a player that fills its frame fills the screen. Hold again, or press Back, to leave. If the embed has other things around the video (chat, a header), those come along.
  - `tap the player's fullscreen button` presses 24 px in from the right and 22 px up from the bottom of the player, where the last button of the control bar sits in most web players (video.js, JW Player, Plyr, YouTube). It nudges the mouse there first to wake hidden controls, and taps a second time if the first tap did not change fullscreen state. The cursor flashes where it pressed. It is a blind tap: Chrome's built-in `<video controls>` puts fullscreen second from the right and above the timeline, so on those players this lands on the end of the seek bar and jumps to the end of the video. Use the default there.
- **Ad blocker (off by default).** Turn it on in Settings. It works on hostnames, like a DNS blocker: any request the page makes to a host on the bundled list (or a subdomain of one) gets an empty response, and a link, script or redirect that tries to send the page to a listed host on another site is cancelled with an "Ad page blocked" toast. The site you open yourself is never blocked, nor is anything it loads from its own domain. Limits: ads served from the site's own domain get through, nothing is hidden on the page (empty ad boxes stay), and a site that detects blockers may refuse to play, in which case turn it off. The list is [oisd small](https://oisd.nl) (about 65,000 domains) in `app/src/main/assets/adblock-hosts.txt`. It is a snapshot from when it was last committed; refresh it with `scripts/update-blocklist.sh`, then rebuild. It is only read into memory while the blocker is on.
- **Click targets without semantics** (a `div` with a JS listener) are picked up when they set `cursor: pointer`.
- **Hover.** Pointer mode sends real mouse-hover events. Fire OS's WebView drops them, so the page script synthesises `mousemove`/`mouseover` instead (enough for "show controls on mouse move"; CSS `:hover` does not trigger there).
- **DRM.** Widevine/EME permission requests are granted; whether a given site plays depends on the site and the device's WebView.
- Cleartext HTTP is allowed, mixed content is in compatibility mode, third-party cookies are on (embedded players need them).

## Layout

| File | Role |
|---|---|
| `app/src/main/java/dev/streamwhatever/app/MainActivity.kt` | WebView setup, key routing, pop-up filter, settings |
| `.../PointerController.kt`, `CursorView.kt` | Pointer mode: cursor motion, edge scroll, drag |
| `.../FocusController.kt` + `assets/tvnav.js` | Focus mode: node search runs in the page, activation is a native tap |
| `.../InputSynth.kt` | Synthesised touch, hover and wheel events |
| `.../SiteMatcher.kt` | Same-site check for the pop-up filter and the ad blocker |
| `.../AdBlocker.kt` + `assets/adblock-hosts.txt` | Ad blocker: host list and matcher |
| `scripts/update-blocklist.sh` | Refreshes `adblock-hosts.txt` from oisd small |
| `.../ErrorLog.kt` | The error log: crash handler, the log file and its 2,000-line limit |
| `.../Updater.kt` | Self-update: reads the latest GitHub release, downloads and checks its APK, hands it to the system installer |
| `.github/workflows/release.yml` | Builds and signs the APK; a `v*` tag publishes it as a GitHub Release |
| `assets/welcome.html` | First-run page; also a test fixture for both modes |
| `assets/error.html` | Shown when a page fails to load; `MainActivity` passes the reason in the URL fragment |
| `res/drawable/ic_launcher.xml`, `banner.xml` | Launcher icon and TV banner |
| `res/drawable/logo.xml`, `launch_screen.xml` | Logo and the launch screen built from it (`drawable-v23` centres it on any screen) |
| `screenshots/` | The images in the Screenshots section above |

## Debugging

Debug builds copy the page console to logcat (Fire OS does not):

```bash
adb logcat -s streamwhatever
```

`adb shell input keyevent` cannot hold a key on Fire OS or Android TV 14, and pointer acceleration, edge scrolling, the hold-Back menu and hold-Select fullscreen only happen while a key is held. Debug builds accept a hold request, which also emits key repeats like a real remote:

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity --es hold DPAD_DOWN:1500
```

Add `--ei device <id>` to attribute the key to a real input device (ids are in `adb shell dumpsys input`), for example to simulate a remote whose centre button sends Enter.

Fire OS plays fullscreen video on a surface that its WebView misplaces when the page was scrolled; the app moves it back into place. Other WebViews have no such surface, so debug builds can fake one to exercise that: add `--ei overlay <px>` to a launch and the next fullscreen gets a stand-in surface offset by that many pixels. `adb logcat -s streamwhatever` shows where it was and what was done.

Debug builds follow no releases. To exercise the updater, point one at a stand-in for GitHub's "latest release" JSON (`tag_name`, and `assets` with `name`, `browser_download_url`, `size` and optionally `digest`); it checks as soon as it starts. The APK it links to must be a debug build with a higher `-PversionCode`:

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity --es updateFeed http://localhost:8765/latest.json
```

To put a crash with a stack trace in the error log, ask a debug build for one:

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity --ez crash true
```

## License

Copyright (C) 2026 Benjamin Stein

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

The full text is in [LICENSE](LICENSE). The Gradle wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) are from the Gradle project and stay under the Apache License 2.0. The bundled host list (`app/src/main/assets/adblock-hosts.txt`) is [oisd small](https://oisd.nl) by Stephan van Ruth, under the GPL-3.0.
