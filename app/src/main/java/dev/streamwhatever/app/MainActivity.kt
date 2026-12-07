package dev.streamwhatever.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * A full-screen WebView for one site, driven by a TV remote.
 *
 * Remote mapping:
 *   D-pad / Select   focus mode: move between page nodes and activate them;
 *                    hold Select toggles fullscreen for the player on the page
 *                    pointer mode: move a cursor and click
 *   Menu             short press toggles focus <-> pointer, long press opens the menu
 *   Back             leave fullscreen video, else browser back, else exit (press twice);
 *                    long press opens the menu (mode switch + settings) on remotes without Menu
 *   Play/Pause, Rewind, Fast-forward   control the page's video
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var webView: WebView
    private lateinit var fullscreenHolder: FrameLayout
    private lateinit var cursorView: CursorView
    private lateinit var synth: InputSynth
    private lateinit var pointer: PointerController
    private lateinit var focusNav: FocusController
    private lateinit var adBlocker: AdBlocker

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var defaultUserAgent = ""
    private var pointerMode = false
    private var menuDownAt = 0L
    private var menuLongFired = false
    private var backDownAt = 0L
    private var backLongFired = false
    private var selectDownAt = 0L
    private var selectLongFired = false
    private var lastBackAt = 0L
    private var lastMoveAt = 0L
    private var toast: Toast? = null

    /** Site of the top-level page, written on the WebView's network thread as each page load starts. */
    @Volatile
    private var pageSite: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        adBlocker = AdBlocker { assets.open(BLOCKLIST_ASSET) }
        adBlocker.enabled = prefs.adBlock

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        webView = WebView(this)
        fullscreenHolder = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        cursorView = CursorView(this)
        root.addView(webView, match, match)
        root.addView(fullscreenHolder, match, match)
        root.addView(cursorView, match, match)
        setContentView(root)
        hideSystemUi()

        synth = InputSynth { customView ?: webView }
        focusNav = FocusController(
            webView, synth,
            assets.open("tvnav.js").bufferedReader().use { it.readText() },
        )
        pointer = PointerController(cursorView, synth) { x, y -> focusNav.hover(x, y) }

        setUpWebView()
        applyMode(announce = false)
        if (!loadFromIntent(intent)) loadStartPage()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        loadFromIntent(intent)
    }

    /**
     * `am start -n <pkg>/dev.streamwhatever.app.MainActivity -d https://...` opens that URL for this launch
     * without changing the saved start page. Handy for testing and for launcher shortcuts.
     */
    private fun loadFromIntent(intent: Intent?): Boolean {
        if (BuildConfig.DEBUG) debugHoldKey(intent)
        val url = intent?.dataString ?: return false
        if (!isWebUrl(url)) return false
        webView.loadUrl(url)
        return true
    }

    // ------------------------------------------------------------------ web view

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWebView() {
        webView.setBackgroundColor(Color.BLACK)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.requestFocus()

        webView.settings.apply {
            defaultUserAgent = userAgentString
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)   // so new-window requests reach onCreateWindow, where they are filtered
            setSupportZoom(false)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        applyUserAgent()
        applyPopupSetting()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)   // embedded players keep their session in an iframe
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                shouldBlock(request.url.toString()) || (request.isForMainFrame && isAdNavigation(request.url))

            @Deprecated("Needed below API 24")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                shouldBlock(url) || isAdNavigation(Uri.parse(url))

            // Runs on the WebView's network thread for every request the page makes.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (request.isForMainFrame) {
                    // The page the user is going to is never blocked; remember its site for the check below.
                    pageSite = SiteMatcher.site(url.toString())
                    return null
                }
                if (!adBlocker.blocks(url, wait = true)) return null
                if (SiteMatcher.site(url.toString()) == pageSite) return null   // first-party, e.g. the site is itself listed
                if (BuildConfig.DEBUG) Log.i("streamwhatever", "adblock: blocked ${url.host}")
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = applyPageWidth()

            override fun onPageCommitVisible(view: WebView, url: String?) = applyPageWidth()

            override fun onPageFinished(view: WebView, url: String?) {
                applyPageWidth()
                focusNav.onPageLoaded()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                recreate()   // the WebView is unusable once its renderer has died
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                pointer.releaseKeys()
                hideFlash.run()
                customView = view
                customViewCallback = callback
                fullscreenHolder.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                fullscreenHolder.visibility = View.VISIBLE
            }

            override fun onHideCustomView() = exitFullscreen()

            override fun onPermissionRequest(request: PermissionRequest) {
                // Allow DRM (Widevine/EME) playback; refuse camera, microphone and the rest.
                val drm = PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                if (request.resources.contains(drm)) request.grant(arrayOf(drm)) else request.deny()
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // There is only one window, so a new-window request (pop-up, target=_blank, window.open)
                // either opens in place or is ignored. Two filters decide, each with a setting, both on
                // by default: pop-ups (requests the user did not click for) and requests that lead to
                // another site. The target URL is only known once the new window starts loading, so a
                // throwaway WebView receives it; its request is cancelled before anything is fetched.
                if (!isUserGesture && prefs.blockPopups) {
                    if (BuildConfig.DEBUG) Log.i("streamwhatever", "window: ignored pop-up")
                    return false
                }
                val opener = view.url
                val probe = WebView(this@MainActivity)
                var handled = false
                fun take(url: String?) {
                    if (handled) return
                    handled = true
                    val open = url != null && isWebUrl(url) &&
                        (SiteMatcher.sameSite(url, opener) || !prefs.blockOffSiteWindows) &&
                        !isAdNavigation(Uri.parse(url))
                    if (BuildConfig.DEBUG) Log.i("streamwhatever", "window: ${if (open) "opened" else "ignored"} $url")
                    if (open) webView.loadUrl(url!!)
                    probe.post { probe.destroy() }
                }
                probe.webViewClient = object : WebViewClient() {
                    @Deprecated("Needed below API 24")
                    override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean {
                        take(url)
                        return true
                    }

                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        take(request.url.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                        v.stopLoading()
                        take(url)
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = probe
                resultMsg.sendToTarget()
                return true
            }

            // Some vendor WebViews (Fire OS) do not copy the page console to logcat. Debug builds do it here:
            //   adb logcat -s streamwhatever
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (!BuildConfig.DEBUG) return false
                Log.i("streamwhatever", "console: ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                return true
            }

            // Without this, videos show a grey "play" placeholder before the first frame.
            override fun getDefaultVideoPoster(): Bitmap =
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
    }

    private fun isWebUrl(url: String) = url.startsWith("http://") || url.startsWith("https://")

    /** true = do not navigate. Keeps the wrapper on web content and off intent:// and market:// links. */
    private fun shouldBlock(url: String): Boolean {
        if (url.startsWith(SETTINGS_URL)) {
            if (webView.url == WELCOME_URL) openSettings()
            return true
        }
        return !(isWebUrl(url) || url.startsWith("about:") || url.startsWith("blob:") ||
            url.startsWith("data:") || url.startsWith("file:///android_asset/"))
    }

    /**
     * true = the page is being sent (link, script or redirect) to a listed ad host on another site:
     * stay where we are. Pages the user opens themselves (start page, launch intent) do not come here.
     */
    private fun isAdNavigation(url: Uri): Boolean {
        if (!adBlocker.blocks(url, wait = false)) return false
        if (SiteMatcher.sameSite(url.toString(), webView.url)) return false
        if (BuildConfig.DEBUG) Log.i("streamwhatever", "adblock: blocked navigation to ${url.host}")
        say("Ad page blocked")
        return true
    }

    private fun loadStartPage() {
        val url = prefs.startUrl
        webView.loadUrl(if (url.isBlank()) WELCOME_URL else url)
    }

    private fun applyUserAgent() {
        webView.settings.userAgentString = if (prefs.desktopUserAgent) {
            val chrome = Regex("Chrome/([\\d.]+)").find(defaultUserAgent)?.groupValues?.get(1) ?: "120.0.0.0"
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
        } else {
            defaultUserAgent
        }
    }

    /** WebView drops scripted `window.open` calls itself unless this is set, before onCreateWindow sees them. */
    private fun applyPopupSetting() {
        webView.settings.javaScriptCanOpenWindowsAutomatically = !prefs.blockPopups
    }

    /** Force a layout width so sites pick their desktop breakpoints; the WebView scales it to fit. */
    private fun applyPageWidth() {
        val width = prefs.pageWidth
        if (width <= 0 || webView.width == 0) return
        // Zoom out so the forced width exactly fills the screen.
        val scale = webView.width / resources.displayMetrics.density / width
        val content = String.format(Locale.US, "width=%d, initial-scale=%.4f, minimum-scale=%.4f", width, scale, scale)
        webView.evaluateJavascript(
            "(function(){var d=document,m=d.querySelector('meta[name=viewport]');" +
                "if(!m){if(!d.head)return;m=d.createElement('meta');m.name='viewport';d.head.appendChild(m);}" +
                "var c='$content';if(m.getAttribute('content')!==c)m.setAttribute('content',c);})()",
            null,
        )
    }

    private fun exitFullscreen() {
        val view = customView ?: return
        pointer.releaseKeys()
        hideFlash.run()
        fullscreenHolder.removeView(view)
        fullscreenHolder.visibility = View.GONE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.requestFocus()
    }

    /**
     * Debug builds only: `am start -n <pkg>/dev.streamwhatever.app.MainActivity --es hold DPAD_DOWN:1500`
     * holds a remote key for that many ms. `adb shell input keyevent` cannot hold keys on Fire OS,
     * and pointer acceleration and edge scrolling only happen while a key is held.
     */
    private fun debugHoldKey(intent: Intent?) {
        val spec = intent?.getStringExtra("hold") ?: return
        val keyCode = KeyEvent.keyCodeFromString("KEYCODE_" + spec.substringBefore(':'))
        val millis = spec.substringAfter(':', "1000").toLongOrNull() ?: 1000L
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return
        // Optional `--ei device <id>` attributes the key to a real input device (see `dumpsys input`).
        val deviceId = intent.getIntExtra("device", KeyCharacterMap.VIRTUAL_KEYBOARD)
        val start = SystemClock.uptimeMillis()
        fun key(action: Int, repeat: Int) = KeyEvent(
            start, SystemClock.uptimeMillis(), action, keyCode, repeat, 0, deviceId, 0, 0, InputDevice.SOURCE_KEYBOARD,
        )
        dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, 0))
        // Then auto-repeat the way a held remote key does: after 400 ms, every 50 ms, until release.
        var repeat = 0
        val tick = object : Runnable {
            override fun run() {
                if (SystemClock.uptimeMillis() - start >= millis) {
                    dispatchKeyEvent(key(KeyEvent.ACTION_UP, 0))
                } else {
                    dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, ++repeat))
                    webView.postDelayed(this, 50)
                }
            }
        }
        webView.postDelayed(tick, minOf(400L, millis))
    }

    // ------------------------------------------------------------------ keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU -> return onMenuKey(event)

            KeyEvent.KEYCODE_BACK -> return onBackKey(event)

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && event.repeatCount == 0) {
                    focusNav.media("toggle") { sendKeyToPage(KeyEvent.KEYCODE_SPACE) }
                }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (down) focusNav.media("ff") { sendKeyToPage(KeyEvent.KEYCODE_DPAD_RIGHT) }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) focusNav.media("rw") { sendKeyToPage(KeyEvent.KEYCODE_DPAD_LEFT) }
                return true
            }
        }

        if (pointerMode) {
            if (pointer.onKey(enterAsSelect(event))) return true
        } else if (!prefs.siteKeys) {
            if (onFocusKey(enterAsSelect(event))) return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Some Android TV remotes and boxes send Enter for the centre button instead of DPAD_CENTER.
     * Treat that as Select, but leave Enter from a real keyboard or the on-screen keyboard alone
     * so it can still submit forms.
     */
    private fun enterAsSelect(event: KeyEvent): KeyEvent {
        if (event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return event
        if (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) return event
        val device = event.device ?: return event
        if (device.isVirtual || device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) return event
        return KeyEvent(
            event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_DPAD_CENTER, event.repeatCount,
            event.metaState, event.deviceId, event.scanCode, event.flags, event.source,
        )
    }

    /**
     * Short press goes back. Holding opens the menu: most Android TV / Google TV remotes have no
     * Menu button, so this is their way to switch modes and reach settings.
     */
    private fun onBackKey(event: KeyEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                backDownAt = now
                backLongFired = false
            } else if (!backLongFired && backDownAt != 0L && now - backDownAt >= LONG_PRESS_MS) {
                backLongFired = true
                openSettings()
            }
        } else if (backDownAt != 0L) {
            val heldFor = now - backDownAt
            backDownAt = 0L
            if (backLongFired || event.isCanceled) return true
            if (heldFor >= LONG_PRESS_MS) openSettings() else onBack()
        }
        return true
    }

    private fun onFocusKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> "left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
            KeyEvent.KEYCODE_DPAD_UP -> "up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "down"
            else -> null
        }
        if (direction != null) {
            // Held keys repeat faster than a page can re-lay-out; pace them.
            if (down && (event.repeatCount == 0 || event.eventTime - lastMoveAt >= REPEAT_MS)) {
                lastMoveAt = event.eventTime
                val keyCode = event.keyCode
                focusNav.move(direction) { sendKeyToPage(keyCode) }
            }
            return true
        }
        // Only the remote's Select. Enter is left alone so the on-screen keyboard can submit forms.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) return onSelectKey(event)
        return false
    }

    /**
     * Focus mode: a short press clicks the focused node (on release, so a hold can be told apart).
     * Holding toggles fullscreen for the player on the page, the one control of an embedded
     * (iframe) player that everyone needs and the focus ring cannot reach.
     */
    private fun onSelectKey(event: KeyEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                selectDownAt = now
                selectLongFired = false
            } else if (!selectLongFired && selectDownAt != 0L && now - selectDownAt >= LONG_PRESS_MS) {
                selectLongFired = true
                onSelectHeld()
            }
        } else if (selectDownAt != 0L) {
            val heldFor = now - selectDownAt
            selectDownAt = 0L
            if (selectLongFired || event.isCanceled) return true
            if (heldFor >= LONG_PRESS_MS) onSelectHeld() else focusNav.select()
        }
        return true
    }

    /**
     * Hold Select. By default this toggles fullscreen for the player's frame from the outer page,
     * which works for any player. With the corner-tap setting it presses the spot where the
     * player's own fullscreen button usually is instead.
     */
    private fun onSelectHeld() {
        val noPlayer = { say("No player on this page") }
        when {
            prefs.cornerTap -> focusNav.tapPlayerCorner(
                isFullscreen = { customView != null },
                onTarget = { x, y -> flashCursor(x, y) },
                onNoPlayer = noPlayer,
            )
            customView != null -> exitFullscreen()
            else -> focusNav.fullscreenPlayer(noPlayer)
        }
    }

    /** Briefly show the cursor where a synthesised tap is landing, so a miss is visible. */
    private fun flashCursor(x: Float, y: Float) {
        if (pointerMode) return
        cursorView.moveTo(x, y)
        cursorView.setShown(true)
        cursorView.removeCallbacks(hideFlash)
        cursorView.postDelayed(hideFlash, FLASH_MS)
    }

    private val hideFlash = Runnable { if (!pointerMode) cursorView.setShown(false) }

    private fun onMenuKey(event: KeyEvent): Boolean {
        // Wall-clock, not event.eventTime: some remotes and injectors stamp key-up with the key-down time.
        val now = SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                menuDownAt = now
                menuLongFired = false
            } else if (!menuLongFired && menuDownAt != 0L && now - menuDownAt >= LONG_PRESS_MS) {
                menuLongFired = true
                openSettings()
            }
        } else if (menuDownAt != 0L) {
            val heldFor = now - menuDownAt
            menuDownAt = 0L
            if (!menuLongFired) {
                if (heldFor >= LONG_PRESS_MS) openSettings() else toggleMode()
            }
        }
        return true
    }

    private fun onBack() {
        when {
            customView != null -> exitFullscreen()
            webView.canGoBack() -> webView.goBack()
            else -> {
                val now = System.currentTimeMillis()
                if (now - lastBackAt < 2500) {
                    finish()
                } else {
                    lastBackAt = now
                    say("Press Back again to exit")
                }
            }
        }
    }

    /** Deliver a key straight to the page, skipping our own remapping. */
    private fun sendKeyToPage(keyCode: Int) {
        webView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        webView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    // ------------------------------------------------------------------ modes

    private fun toggleMode() {
        pointerMode = !pointerMode
        applyMode(announce = true)
    }

    private fun applyMode(announce: Boolean) {
        if (pointerMode) {
            focusNav.setEnabled(false)
            pointer.start()
            if (announce) say("Pointer mode")
        } else {
            pointer.stop()
            focusNav.setEnabled(!prefs.siteKeys)
            if (announce) say(if (prefs.siteKeys) "Site keys mode" else "Focus mode")
        }
    }

    // ------------------------------------------------------------------ settings

    private fun openSettings() {
        pointer.releaseKeys()
        val url = prefs.startUrl
        val otherMode = when {
            !pointerMode -> "pointer"
            prefs.siteKeys -> "site keys"
            else -> "focus"
        }
        val items = arrayOf(
            "Switch to $otherMode mode",
            "Site URL: " + url.ifBlank { "(not set)" },
            "D-pad without pointer: " + if (prefs.siteKeys) "site's own key handling" else "focus ring",
            "Hold Select: " + if (prefs.cornerTap) "tap the player's fullscreen button" else "fullscreen the player",
            "User agent: " + if (prefs.desktopUserAgent) "desktop" else "device default",
            "Page width: " + if (prefs.pageWidth == 0) "auto" else "${prefs.pageWidth}px",
            "Ad blocker: " + if (prefs.adBlock) "on" else "off",
            "Pop-ups: " + if (prefs.blockPopups) "blocked" else "allowed",
            "New-tab links to other sites: " + if (prefs.blockOffSiteWindows) "blocked" else "allowed",
            "Reload page",
            "Go to start page",
            "Clear cookies and site data",
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.app_name) + " settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleMode()
                    1 -> askForUrl()
                    2 -> {
                        prefs.siteKeys = !prefs.siteKeys
                        applyMode(announce = false)
                        openSettings()
                    }
                    3 -> {
                        prefs.cornerTap = !prefs.cornerTap
                        openSettings()
                    }
                    4 -> {
                        prefs.desktopUserAgent = !prefs.desktopUserAgent
                        applyUserAgent()
                        webView.reload()
                        openSettings()
                    }
                    5 -> {
                        val next = PAGE_WIDTHS[(PAGE_WIDTHS.indexOf(prefs.pageWidth) + 1) % PAGE_WIDTHS.size]
                        prefs.pageWidth = next
                        webView.reload()
                        openSettings()
                    }
                    6 -> {
                        prefs.adBlock = !prefs.adBlock
                        adBlocker.enabled = prefs.adBlock
                        webView.clearCache(false)   // so resources fetched before the switch are requested again
                        webView.reload()
                        openSettings()
                    }
                    7 -> {
                        prefs.blockPopups = !prefs.blockPopups
                        applyPopupSetting()
                        openSettings()
                    }
                    8 -> {
                        prefs.blockOffSiteWindows = !prefs.blockOffSiteWindows
                        openSettings()
                    }
                    9 -> webView.reload()
                    10 -> loadStartPage()
                    11 -> clearSiteData()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun askForUrl() {
        val input = EditText(this).apply {
            setText(prefs.startUrl.ifBlank { "https://" })
            setSelection(text.length)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val frame = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Site URL")
            .setView(frame)
            .setPositiveButton("Open") { _, _ ->
                var url = input.text.toString().trim()
                if (url == "https://" || url == "http://") url = ""
                if (url.isNotEmpty() && !url.contains("://")) url = "https://$url"
                prefs.startUrl = url
                webView.clearHistory()
                loadStartPage()
                webView.post { webView.clearHistory() }
            }
            .setNegativeButton("Cancel", null)
            .show()
        // The keyboard's Done/Enter submits, so there is no need to D-pad over to "Open".
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || enter) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                true
            } else {
                false
            }
        }
        input.requestFocus()
    }

    private fun clearSiteData() {
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearHistory()
        loadStartPage()
        say("Cookies and site data cleared")
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        webView.onResume()
        hideSystemUi()
    }

    override fun onPause() {
        pointer.releaseKeys()
        CookieManager.getInstance().flush()
        webView.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi() else pointer.releaseKeys()
    }

    override fun onDestroy() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    private fun say(message: String) {
        toast?.cancel()
        toast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private companion object {
        const val WELCOME_URL = "file:///android_asset/welcome.html"
        const val SETTINGS_URL = "streamwhatever://settings"
        const val BLOCKLIST_ASSET = "adblock-hosts.txt"
        const val LONG_PRESS_MS = 600L
        const val REPEAT_MS = 110L
        const val FLASH_MS = 1500L
        val PAGE_WIDTHS = listOf(0, 1280, 1920)
    }
}
