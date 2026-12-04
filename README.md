# stream-whatever

A TV app for Fire TV and Android TV / Google TV that wraps one website in a full-screen WebView and makes it usable with the remote. Point it at any streaming site; nothing in it is site-specific.

Two ways to drive a page, switched with the Menu button (or hold Back on remotes without one):

- **Focus mode** (default). The D-pad moves a highlight ring between the page's links, buttons, inputs and other click targets, the way Tab walks them in a desktop browser, but directionally. Left/Right fall back to document (tab) order when nothing lies in that direction, so every node is reachable. Select clicks the highlighted node.
- **Pointer mode**. The D-pad moves a mouse cursor. Hold a direction to accelerate, push against a screen edge to scroll, Select to click, hold Select and move to drag (seek bars).

If you enjoy it, consider a tip! buymeacoffee.com/therealmrben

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

Different `appId`s install side by side. Replace `app/src/main/res/drawable/banner.xml` (320x180) for a custom launcher tile.

### Release builds (GitHub Actions)

`.github/workflows/release.yml` builds a signed release APK on a GitHub-hosted runner.

- **Push a tag** `v1.2.0`: builds version 1.2.0 and attaches `stream-whatever-1.2.0.apk` (plus a `.sha256`) to a GitHub Release for that tag.
- **Run workflow** (Actions tab, manual): builds the chosen branch and leaves the APK as a workflow artifact. The inputs `start_url`, `app_name` and `app_id` stamp out a per-site app, same as the `-P` flags above.

`versionCode` is the workflow run number, so each CI build installs over the previous one.

One-time setup: create a keystore and store it as repository secrets. Keep the keystore file somewhere safe outside the repo; an update only installs over an app signed with the same key.

```bash
keytool -genkeypair -v -keystore ~/stream-whatever-release.keystore -storetype PKCS12 -alias stream-whatever -keyalg RSA -keysize 4096 -validity 10000
```

```bash
base64 -i ~/stream-whatever-release.keystore | gh secret set RELEASE_KEYSTORE_BASE64
```

```bash
gh secret set RELEASE_KEYSTORE_PASSWORD
```

```bash
gh secret set RELEASE_KEY_ALIAS --body stream-whatever
```

`RELEASE_KEY_PASSWORD` is optional and defaults to the keystore password (a PKCS12 keystore uses one password for both). Optional repository *variables* `START_URL`, `APP_NAME` and `APP_ID` bake a site into tag builds.

Debug and release builds are signed with different keys, so switching between them on a TV needs an uninstall first (`adb uninstall dev.streamwhatever.app`), which also clears the saved site URL and cookies.

To build a signed release locally, put `releaseKeystoreFile`, `releaseKeystorePassword` and `releaseKeyAlias` in `~/.gradle/gradle.properties` (not the repo) and run `./gradlew assembleRelease`. Without them the build produces `app-release-unsigned.apk`, which cannot be installed.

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
- **Reload**, **Go to start page**, **Clear cookies and site data**.

## Behaviour worth knowing

- **Pop-ups and new tabs.** There is one window. A new-window request (`window.open`, `target=_blank`) is ignored unless it came from a click *and* stays on the current site, in which case it opens in place. "Same site" is the registrable domain, so `www.example.com` and `player.example.com` match. Same-window navigation to other sites is not blocked.
- **Non-web links** (`intent://`, `market://`, ...) are ignored.
- **Clicks are native taps**, not JS `click()`, so they count as user gestures and work inside cross-origin iframes.
- **Focus mode cannot see inside cross-origin iframes.** An embedded player is one focusable box: Select taps its centre (usually play/pause). Use pointer mode for other controls inside it. When an iframe is fullscreen, D-pad keys are passed to it.
- **Embedded players: hold Select for fullscreen.** Holding Select for about a second in focus mode targets the player: the focused iframe or video, else the biggest one on the page (it is scrolled into view if needed). There are two ways it can act, chosen in Settings:
  - `fullscreen the player` (default) makes the outer page fullscreen the iframe or video element itself. Nothing inside the player is clicked, so it works with any player, and a player that fills its frame fills the screen. Hold again, or press Back, to leave. If the embed has other things around the video (chat, a header), those come along.
  - `tap the player's fullscreen button` presses 24 px in from the right and 22 px up from the bottom of the player, where the last button of the control bar sits in most web players (video.js, JW Player, Plyr, YouTube). It nudges the mouse there first to wake hidden controls, and taps a second time if the first tap did not change fullscreen state. The cursor flashes where it pressed. It is a blind tap: Chrome's built-in `<video controls>` puts fullscreen second from the right and above the timeline, so on those players this lands on the end of the seek bar and jumps to the end of the video. Use the default there.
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
| `.../SiteMatcher.kt` | Same-site check for the pop-up filter |
| `assets/welcome.html` | First-run page; also a test fixture for both modes |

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
