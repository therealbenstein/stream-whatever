# stream-whatever

A Fire TV app that wraps one website in a full-screen WebView and makes it usable with the remote. Point it at any streaming site; nothing in it is site-specific.

Two ways to drive a page, switched with the Menu button:

- **Focus mode** (default). The D-pad moves a highlight ring between the page's links, buttons, inputs and other click targets, the way Tab walks them in a desktop browser, but directionally. Left/Right fall back to document (tab) order when nothing lies in that direction, so every node is reachable. Select clicks the highlighted node.
- **Pointer mode**. The D-pad moves a mouse cursor. Hold a direction to accelerate, push against a screen edge to scroll, Select to click, hold Select and move to drag (seek bars).

## Remote

| Button | Action |
|---|---|
| Menu | Toggle focus mode / pointer mode |
| Hold Menu | Settings |
| D-pad, Select | Navigate and click (per mode) |
| Back | Leave fullscreen video, else page back, else exit (press twice) |
| Play/Pause, Rewind, Fast-forward | Play/pause the page's video, seek 10 s |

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

On the TV, ADB debugging is under Settings > My Fire TV > Developer options.

### Per-site builds

With no URL baked in, first launch shows a welcome page and you set the site in Settings. To stamp out an app for a specific site:

```bash
./gradlew assembleDebug -PstartUrl=https://example.com -PappName="Example" -PappId=dev.streamwhatever.example
```

Different `appId`s install side by side. Replace `app/src/main/res/drawable/banner.xml` (320x180) for a custom launcher tile.

### Open a URL without saving it

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity -d https://example.com
```

## Settings (hold Menu)

- **Site URL**: the page opened on launch.
- **D-pad without pointer**: `focus ring`, or `site's own key handling` for sites that are already built for TV remotes (keys pass straight through).
- **User agent**: `desktop` (default) or the device's own mobile UA.
- **Page width**: `auto`, `1280px` or `1920px`. Forces a desktop layout width and scales it to fit.
- **Reload**, **Go to start page**, **Clear cookies and site data**.

## Behaviour worth knowing

- **Pop-ups and new tabs.** There is one window. A new-window request (`window.open`, `target=_blank`) is ignored unless it came from a click *and* stays on the current site, in which case it opens in place. "Same site" is the registrable domain, so `www.example.com` and `player.example.com` match. Same-window navigation to other sites is not blocked.
- **Non-web links** (`intent://`, `market://`, ...) are ignored.
- **Clicks are native taps**, not JS `click()`, so they count as user gestures and work inside cross-origin iframes.
- **Focus mode cannot see inside cross-origin iframes.** An embedded player is one focusable box: Select taps its centre. Use pointer mode for controls inside it. When an iframe is fullscreen, D-pad keys are passed to it.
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

`adb shell input keyevent` cannot hold a key on Fire OS, and pointer acceleration and edge scrolling only happen while a key is held. Debug builds accept a hold request:

```bash
adb shell am start -n dev.streamwhatever.app/.MainActivity --es hold DPAD_DOWN:1500
```

`assembleRelease` has no signing config; add one before distributing outside ADB sideloading.
