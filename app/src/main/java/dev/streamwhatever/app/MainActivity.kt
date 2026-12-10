package dev.streamwhatever.app

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AbsoluteLayout
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
    private var launchScreen: View? = null
    private lateinit var cursorView: CursorView
    private lateinit var synth: InputSynth
    private lateinit var pointer: PointerController
    private lateinit var focusNav: FocusController
    private lateinit var adBlocker: AdBlocker

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var scrollBeforeFullscreen: Pair<Int, Int>? = null
    private var overlayNudges = 0
    private var overlayNote = ""
    private var debugOverlay: View? = null
    private var debugOverlayShift = 0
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
    private var updater: Updater? = null
    private var updateBusy = false
    private var updateDialog: AlertDialog? = null

    /** Script errors logged for the page on screen; a page that throws in a loop must not fill the log. */
    private var scriptErrorsLogged = 0
    private var lastScriptError = ""

    /** Site of the top-level page, written on the WebView's network thread as each page load starts. */
    @Volatile
    private var pageSite: String? = null

    /** true from the request for a new page until that page has something to show. */
    @Volatile
    private var pageLoading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ErrorLog.install(this)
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
        // The same drawable as the window background, so the logo stays put from launch to first page.
        val logo = View(this).apply { setBackgroundResource(R.drawable.launch_screen) }
        launchScreen = logo
        root.addView(webView, match, match)
        root.addView(logo, match, match)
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
        updater = Updater.forBuild(this)
        Updater.clearCache(this)
        if (!loadFromIntent(intent)) loadStartPage()
        webView.postDelayed({ hideLaunchScreen() }, LAUNCH_SCREEN_MAX_MS)   // never leave a slow site stuck behind it
        checkForUpdateOnLaunch()
    }

    /** The launch screen covers the WebView, which is plain black until the first page has something to show. */
    private fun hideLaunchScreen() {
        val view = launchScreen ?: return
        launchScreen = null
        view.animate().alpha(0f).setDuration(LAUNCH_SCREEN_FADE_MS).withEndAction {
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        loadFromIntent(intent)
        if (BuildConfig.DEBUG && intent.hasExtra("updateFeed")) checkForUpdateOnLaunch()
    }

    /**
     * `am start -n <pkg>/dev.streamwhatever.app.MainActivity -d https://...` opens that URL for this launch
     * without changing the saved start page. Handy for testing and for launcher shortcuts.
     */
    private fun loadFromIntent(intent: Intent?): Boolean {
        if (BuildConfig.DEBUG) {
            debugHoldKey(intent)
            debugOverlayShift = intent?.getIntExtra("overlay", debugOverlayShift) ?: debugOverlayShift
            debugUpdateFeed(intent)
            if (intent?.getBooleanExtra("crash", false) == true) {
                webView.post { throw IllegalStateException("Crash requested with --ez crash true") }
            }
        }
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
            ErrorLog.webViewVersion = Regex("Chrome/([\\d.]+)").find(defaultUserAgent)?.groupValues?.get(1)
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
                    pageLoading = true
                    return null
                }
                if (!adBlocker.blocks(url, wait = true)) return null
                if (SiteMatcher.site(url.toString()) == pageSite) return null   // first-party, e.g. the site is itself listed
                if (BuildConfig.DEBUG) Log.i("streamwhatever", "adblock: blocked ${url.host}")
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                scriptErrorsLogged = 0
                lastScriptError = ""
                applyPageWidth()
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                pageLoading = false
                applyPageWidth()
                hideLaunchScreen()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                pageLoading = false
                applyPageWidth()
                hideLaunchScreen()   // Android 5 has no onPageCommitVisible
                focusNav.onPageLoaded()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                val how = if (Build.VERSION.SDK_INT >= 26 && detail?.didCrash() == false) "was killed by the system" else "crashed"
                ErrorLog.add("The page renderer $how at ${view.url}")
                recreate()   // the WebView is unusable once its renderer has died
                return true
            }

            // A page that fails to load would otherwise leave the screen black: WebView's own error
            // page has dark text, and a refused certificate shows nothing at all.
            @TargetApi(Build.VERSION_CODES.M)
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    showLoadError(request.url.toString(), error.errorCode, error.description?.toString())
                }
            }

            @Deprecated("Only called below API 23, and only for the page itself")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) =
                showLoadError(failingUrl, errorCode, description)

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                // The callback does not say whether this is the page or something on it. Nothing on
                // a page is fetched before the page itself has arrived, so until then it is the page.
                if (pageLoading) showCertificateError(error)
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
                watchVideoOverlay()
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
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) logScriptError(message)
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
            if (webView.url == WELCOME_URL || isErrorPage(webView.url)) openSettings()
            return true
        }
        if (url.startsWith(RETRY_URL)) {
            failedUrl(webView.url)?.let { webView.loadUrl(it) }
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

    // ------------------------------------------------------------------ load errors

    private fun showLoadError(url: String?, code: Int, description: String?) {
        if (BuildConfig.DEBUG) Log.i("streamwhatever", "load error $code $description")
        ErrorLog.add("Page did not load: $description ($code) at $url")
        val reason = when (code) {
            WebViewClient.ERROR_HOST_LOOKUP ->
                "The address was not found. Check the spelling and the network connection. Some networks block sites this way."
            WebViewClient.ERROR_CONNECT ->
                "Could not connect to the site. It may be down, or blocked on this network."
            WebViewClient.ERROR_TIMEOUT -> "The site took too long to answer."
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE ->
                "A secure connection to the site could not be set up. The network may be blocking it, " +
                    "or the site may need a newer system than this device has."
            WebViewClient.ERROR_REDIRECT_LOOP -> "The site keeps redirecting to itself."
            else -> "The site could not be loaded."
        }
        showErrorPage(url, reason, description)
    }

    private fun showCertificateError(error: SslError) {
        if (BuildConfig.DEBUG) Log.i("streamwhatever", "certificate error ${error.primaryError}")
        val reason = when (error.primaryError) {
            SslError.SSL_UNTRUSTED ->
                "This device does not trust the site's security certificate." +
                    // Android 7.1 is the first with the roots that Let's Encrypt certificates now need.
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
                        " Devices this old (before Android 7.1, which includes Fire OS 5) do not know the certificate " +
                            "authorities that many sites now use, and the app cannot add them."
                    } else {
                        ""
                    }
            SslError.SSL_EXPIRED, SslError.SSL_NOTYETVALID, SslError.SSL_DATE_INVALID ->
                "The site's security certificate is not valid today. Check the date and time on this device."
            SslError.SSL_IDMISMATCH -> "The site's security certificate belongs to a different address."
            else -> "The site's security certificate is not valid."
        }
        val issuer = error.certificate?.issuedBy?.dName
        val detail = "certificate error ${error.primaryError}" + if (issuer != null) ", issued by $issuer" else ""
        ErrorLog.add("Page did not load: $detail at ${error.url}")
        showErrorPage(error.url, reason, detail)
    }

    /** At most [MAX_SCRIPT_ERRORS_PER_PAGE] per page, and not the same one twice in a row. */
    private fun logScriptError(message: ConsoleMessage) {
        val text = "${message.message()} (${message.sourceId()}:${message.lineNumber()})"
        if (text == lastScriptError || scriptErrorsLogged >= MAX_SCRIPT_ERRORS_PER_PAGE) return
        lastScriptError = text
        scriptErrorsLogged++
        ErrorLog.add("Script error: $text")
        if (scriptErrorsLogged == MAX_SCRIPT_ERRORS_PER_PAGE) ErrorLog.add("Further script errors on this page are not logged")
    }

    /** `assets/error.html` reads what to show from its fragment; "Try again" comes back through [shouldBlock]. */
    private fun showErrorPage(url: String?, reason: String, detail: String?) {
        if (url == null || !isWebUrl(url)) return
        val page = "$ERROR_URL#u=${Uri.encode(url)}&r=${Uri.encode(reason)}&d=${Uri.encode(detail ?: "")}"
        // Not from inside the callback: the failed load is still being torn down there.
        webView.post { webView.loadUrl(page) }
    }

    private fun isErrorPage(url: String?) = url != null && url.startsWith(ERROR_URL)

    /** The address an error page is about. */
    private fun failedUrl(errorPage: String?): String? {
        if (!isErrorPage(errorPage)) return null
        val encoded = errorPage!!.substringAfter("#u=", "").substringBefore('&')
        return Uri.decode(encoded).takeIf { isWebUrl(it) }
    }

    /**
     * How far Back goes: over error pages, and over the failed load an error page sits on, which
     * would only fail again and bring the error page straight back. 0 = there is nothing before.
     */
    private fun backSteps(): Int {
        val history = webView.copyBackForwardList()
        val current = history.currentIndex
        for (i in current - 1 downTo 0) {
            val url = history.getItemAtIndex(i).url
            val next = history.getItemAtIndex(i + 1).url
            if (isErrorPage(url) || url == failedUrl(next)) continue
            return current - i
        }
        return 0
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

    /**
     * Amazon's WebView on Fire OS plays fullscreen video on a SurfaceView that it adds to the
     * WebView, while the rest of the fullscreen page is drawn into the custom view on top. The
     * WebView underneath is idle but still scrolled, as an Android view, to where the page was,
     * and the SurfaceView moves with that scroll. Amazon offsets it to compensate, but by the
     * scroll in dp instead of pixels, so on a 2x screen the picture ends up half the scroll
     * distance too high: a black bar at the bottom and the top cut off.
     *
     * Rather than redo their arithmetic, look at where the surface actually is and scroll the idle
     * WebView until it sits on the fullscreen area. The page is not attached to the WebView in the
     * meantime, so this moves nothing but the view. WebViews without such a surface are left alone.
     */
    private fun watchVideoOverlay() {
        scrollBeforeFullscreen = Pair(webView.scrollX, webView.scrollY)
        overlayNudges = 0
        overlayNote = ""
        if (BuildConfig.DEBUG) addDebugOverlay()
        webView.viewTreeObserver.addOnPreDrawListener(alignOnPreDraw)
        webView.postDelayed(alignTick, ALIGN_MS)   // the surface can turn up without anything else redrawing
    }

    private val alignOnPreDraw = ViewTreeObserver.OnPreDrawListener {
        alignVideoOverlay()
        true
    }

    private val alignTick = object : Runnable {
        override fun run() {
            if (customView == null) return
            alignVideoOverlay()
            webView.postDelayed(this, ALIGN_MS)
        }
    }

    private fun alignVideoOverlay() {
        if (customView == null) return
        val overlay = (0 until webView.childCount).map { webView.getChildAt(it) }
            .firstOrNull { it is SurfaceView && it.visibility == View.VISIBLE } ?: return
        val at = IntArray(2).also { overlay.getLocationInWindow(it) }
        val want = IntArray(2).also { fullscreenHolder.getLocationInWindow(it) }
        val dx = at[0] - want[0]
        val dy = at[1] - want[1]
        // Only a surface that covers the whole fullscreen area has an obvious right place.
        val fills = overlay.width == fullscreenHolder.width && overlay.height == fullscreenHolder.height
        val nudge = fills && (dx != 0 || dy != 0) && overlayNudges < MAX_OVERLAY_NUDGES
        if (BuildConfig.DEBUG) {
            val lp = overlay.layoutParams
            val note = "fullscreen: video surface ${overlay.width}x${overlay.height} in window at ${at[0]},${at[1]}" +
                " (layout ${overlay.left},${overlay.top} translation ${overlay.translationX},${overlay.translationY}" +
                " params ${if (lp is AbsoluteLayout.LayoutParams) "${lp.x},${lp.y}" else lp?.javaClass?.simpleName})," +
                " view scroll ${webView.scrollX},${webView.scrollY}" +
                if (nudge) ", scrolling by $dx,$dy" else if (dx != 0 || dy != 0) ", left alone" else ", in place"
            if (note != overlayNote) Log.i("streamwhatever", note)
            overlayNote = note
        }
        if (!nudge) return
        overlayNudges++   // capped: if scrolling does not move it, do not chase it forever
        webView.scrollBy(dx, dy)
    }

    private fun unwatchVideoOverlay() {
        webView.viewTreeObserver.removeOnPreDrawListener(alignOnPreDraw)
        webView.removeCallbacks(alignTick)
        debugOverlay?.let { webView.removeView(it) }
        debugOverlay = null
        val (x, y) = scrollBeforeFullscreen ?: return
        scrollBeforeFullscreen = null
        // Back where the WebView had it, as it expects when the page is attached to it again.
        if (overlayNudges > 0) webView.scrollTo(x, y)
        if (BuildConfig.DEBUG) Log.i("streamwhatever", "fullscreen: view scroll on exit ${webView.scrollX},${webView.scrollY}")
    }

    /**
     * Debug builds only: `--ei overlay <px>` stands in for the Fire OS video surface on other
     * WebViews, offset by that many pixels the way Amazon's is, so the correction can be exercised.
     */
    private fun addDebugOverlay() {
        if (debugOverlayShift == 0) return
        val view = SurfaceView(this).apply { translationY = debugOverlayShift.toFloat() }
        @Suppress("DEPRECATION")
        webView.addView(view, AbsoluteLayout.LayoutParams(webView.width, webView.height, 0, 0))
        debugOverlay = view
    }

    private fun exitFullscreen() {
        val view = customView ?: return
        pointer.releaseKeys()
        hideFlash.run()
        fullscreenHolder.removeView(view)
        fullscreenHolder.visibility = View.GONE
        customView = null
        unwatchVideoOverlay()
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
            backSteps() > 0 -> webView.goBackOrForward(-backSteps())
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
        // A row that changes a setting reopens the menu so the new value shows.
        val rows = mutableListOf<Pair<String, () -> Unit>>()
        fun row(label: String, reopen: Boolean = false, action: () -> Unit) {
            rows += label to { action(); if (reopen) openSettings() }
        }
        row("Switch to $otherMode mode") { toggleMode() }
        row("Site URL: " + url.ifBlank { "(not set)" }) { askForUrl() }
        row("D-pad without pointer: " + if (prefs.siteKeys) "site's own key handling" else "focus ring", reopen = true) {
            prefs.siteKeys = !prefs.siteKeys
            applyMode(announce = false)
        }
        row("Hold Select: " + if (prefs.cornerTap) "tap the player's fullscreen button" else "fullscreen the player", reopen = true) {
            prefs.cornerTap = !prefs.cornerTap
        }
        row("User agent: " + if (prefs.desktopUserAgent) "desktop" else "device default", reopen = true) {
            prefs.desktopUserAgent = !prefs.desktopUserAgent
            applyUserAgent()
            webView.reload()
        }
        row("Page width: " + if (prefs.pageWidth == 0) "auto" else "${prefs.pageWidth}px", reopen = true) {
            prefs.pageWidth = PAGE_WIDTHS[(PAGE_WIDTHS.indexOf(prefs.pageWidth) + 1) % PAGE_WIDTHS.size]
            webView.reload()
        }
        row("Ad blocker: " + if (prefs.adBlock) "on" else "off", reopen = true) {
            prefs.adBlock = !prefs.adBlock
            adBlocker.enabled = prefs.adBlock
            webView.clearCache(false)   // so resources fetched before the switch are requested again
            webView.reload()
        }
        row("Pop-ups: " + if (prefs.blockPopups) "blocked" else "allowed", reopen = true) {
            prefs.blockPopups = !prefs.blockPopups
            applyPopupSetting()
        }
        row("New-tab links to other sites: " + if (prefs.blockOffSiteWindows) "blocked" else "allowed", reopen = true) {
            prefs.blockOffSiteWindows = !prefs.blockOffSiteWindows
        }
        if (updater != null) {   // builds with no releases to follow have nothing to offer here
            row("Updates: " + if (prefs.updateCheck) "check when the app starts" else "only when asked", reopen = true) {
                prefs.updateCheck = !prefs.updateCheck
            }
            row("Check for updates now (this is version ${BuildConfig.VERSION_NAME})") { checkForUpdate(asked = true) }
        }
        val logLines = ErrorLog.lineCount()
        row("Error log (" + if (logLines == 0) "empty)" else "$logLines lines)") { showErrorLog() }
        row("Reload page") { webView.reload() }
        row("Go to start page") { loadStartPage() }
        row("Clear cookies and site data") { clearSiteData() }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.app_name) + " settings")
            .setItems(rows.map { it.first }.toTypedArray()) { _, which -> rows[which].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** The log as it is on disk, oldest first, opened at the newest end. Up scrolls back; Down at the end reaches the buttons. */
    private fun showErrorLog() {
        val text = ErrorLog.read()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            this.text = text.ifEmpty { "Nothing has been logged." }
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val scroll = ScrollView(this).apply {
            addView(body)
            isFocusable = true
            isFocusableInTouchMode = true
            nextFocusDownId = android.R.id.button1   // Close, not Clear, when Down runs off the end of the log
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Error log")
            .setView(scroll)
            .setPositiveButton("Close", null)
        if (text.isNotEmpty()) {
            builder.setNeutralButton("Clear") { _, _ ->
                ErrorLog.clear()
                say("Error log cleared")
            }
        }
        val dialog = builder.show()
        if (text.isNotEmpty()) {
            // Stack traces are wide: use most of the screen instead of the narrow default.
            val screen = resources.displayMetrics
            dialog.window?.setLayout((screen.widthPixels * 0.9).toInt(), (screen.heightPixels * 0.9).toInt())
        }
        scroll.post {
            scroll.scrollTo(0, body.height)
            scroll.requestFocus()
        }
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

    // ------------------------------------------------------------------ updates

    /** On its own the app looks for a release when it starts, at most once a day. */
    private fun checkForUpdateOnLaunch() {
        if (updater == null || !prefs.updateCheck) return
        if (System.currentTimeMillis() - prefs.lastUpdateCheck in 0 until UPDATE_CHECK_EVERY_MS) return
        checkForUpdate(asked = false)
    }

    /**
     * Looks up the latest release and offers it if it is newer than this build. [asked] is a check
     * from the settings menu: it reports every outcome and ignores "skip this version". A check the
     * app makes by itself stays silent unless there is something to offer.
     */
    private fun checkForUpdate(asked: Boolean) {
        val updater = updater ?: return
        if (updateBusy) return
        updateBusy = true
        if (asked) say("Checking for updates")
        Thread {
            val result = runCatching { updater.latest() }
            runOnUiThread {
                updateBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val release = result.getOrNull()
                // Only an answer counts as having checked: with no network at launch, try again next launch.
                if (release != null && !asked) prefs.lastUpdateCheck = System.currentTimeMillis()
                if (BuildConfig.DEBUG) Log.i("streamwhatever", "update: latest ${release?.version} ${result.exceptionOrNull()}")
                // A check nobody asked for fails quietly; with no network that is every launch, so one line is enough.
                if (!asked) result.exceptionOrNull()?.let { ErrorLog.add("Update check failed", it, trace = false) }
                when {
                    release == null -> if (asked) updateFailed("Could not check for updates", result.exceptionOrNull())
                    !Updater.isNewer(release.version, BuildConfig.VERSION_NAME) ->
                        if (asked) say("Up to date (version ${BuildConfig.VERSION_NAME})")
                    !asked && release.version == prefs.skippedVersion -> Unit
                    else -> offerUpdate(updater, release)
                }
            }
        }.start()
    }

    private fun offerUpdate(updater: Updater, release: Updater.Release) {
        pointer.releaseKeys()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Update available")
            .setMessage(
                "Version ${release.version} of ${getString(R.string.app_name)} is out. This is version ${BuildConfig.VERSION_NAME}.\n\n" +
                    "The app closes while the update installs. Open it again afterwards.",
            )
            .setPositiveButton("Update") { _, _ -> downloadUpdate(updater, release) }
            .setNeutralButton("Skip this version") { _, _ -> prefs.skippedVersion = release.version }
            .setNegativeButton("Later", null)
            .show()
        updateDialog = dialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
    }

    /** Download, check that it really is an update for this install, then let the system installer ask. */
    private fun downloadUpdate(updater: Updater, release: Updater.Release) {
        updateBusy = true
        val cancelled = AtomicBoolean(false)
        val progress = AlertDialog.Builder(this)
            .setTitle("Updating to version ${release.version}")
            .setMessage("Downloading")
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }
            .show()
        updateDialog = progress
        fun end(title: String?, error: Throwable?) = runOnUiThread {
            updateBusy = false
            if (progress.isShowing) progress.dismiss()
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (title != null) updateFailed(title, error) else if (error == null) say("Update cancelled")
        }
        Thread {
            try {
                val file = updater.download(release, { percent -> runOnUiThread { progress.setMessage("Downloading $percent%") } }, cancelled::get)
                if (file == null) {
                    end(null, null)
                    return@Thread
                }
                updater.check(file)
                runOnUiThread {
                    progress.setMessage("Waiting for the system installer")
                    progress.getButton(AlertDialog.BUTTON_NEGATIVE).visibility = View.GONE   // past the point of cancelling here
                }
                updater.install(file) { problem -> end(if (problem == null) null else "Update not installed", problem?.let(::Exception)) }
            } catch (e: Exception) {
                end("Update failed", e)
            }
        }.start()
    }

    private fun updateFailed(title: String, error: Throwable?) {
        if (BuildConfig.DEBUG) Log.i("streamwhatever", "update: $title: $error")
        ErrorLog.add(title, error)
        val reason = when (error) {
            null -> "Unknown error."
            is Updater.UpdateException -> error.message
            is java.io.IOException -> "No connection to the update server (${error.message ?: error.javaClass.simpleName})."
            else -> error.message ?: error.javaClass.simpleName
        }
        updateDialog = AlertDialog.Builder(this).setTitle(title).setMessage(reason).setPositiveButton("OK", null).show()
    }

    /**
     * Debug builds only: `--es updateFeed <url>` follows that feed instead of GitHub (debug builds
     * follow none otherwise) and checks it now. The feed is GitHub's "latest release" JSON.
     */
    private fun debugUpdateFeed(intent: Intent?) {
        val feed = intent?.getStringExtra("updateFeed") ?: return
        updater?.close()
        updater = Updater(this, feed, downloadPrefix = null)
        prefs.lastUpdateCheck = 0L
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
        updateDialog?.let { if (it.isShowing) it.dismiss() }
        updater?.close()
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
        const val ERROR_URL = "file:///android_asset/error.html"
        const val SETTINGS_URL = "streamwhatever://settings"
        const val RETRY_URL = "streamwhatever://retry"
        const val BLOCKLIST_ASSET = "adblock-hosts.txt"
        const val LONG_PRESS_MS = 600L
        const val REPEAT_MS = 110L
        const val FLASH_MS = 1500L
        const val ALIGN_MS = 500L
        const val LAUNCH_SCREEN_FADE_MS = 200L
        const val LAUNCH_SCREEN_MAX_MS = 15_000L
        const val MAX_OVERLAY_NUDGES = 4
        const val UPDATE_CHECK_EVERY_MS = 24 * 60 * 60 * 1000L
        const val MAX_SCRIPT_ERRORS_PER_PAGE = 20
        val PAGE_WIDTHS = listOf(0, 1280, 1920)
    }
}
