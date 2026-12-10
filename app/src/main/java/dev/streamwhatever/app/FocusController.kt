package dev.streamwhatever.app

import android.webkit.WebView
import org.json.JSONTokener
import java.util.Locale

/**
 * Focus mode: the D-pad moves a highlight ring between the page's interactive nodes, the way Tab
 * walks them in a desktop browser, but directionally. The node search runs in the page
 * (assets/tvnav.js); activating a node is a native tap at its position.
 */
class FocusController(
    private val webView: WebView,
    private val synth: InputSynth,
    private val script: String,
) {
    private var enabled = false

    fun setEnabled(value: Boolean) {
        enabled = value
        call("setEnabled($value)") {}
    }

    /** Re-inject after every navigation; the script is a no-op if it is already present. */
    fun onPageLoaded() {
        webView.evaluateJavascript(script) { call("setEnabled($enabled)", retry = false) {} }
    }

    /** @param onPassThrough called when the page wants the raw key (fullscreen iframe player). */
    fun move(direction: String, onPassThrough: () -> Unit) {
        call("move('$direction')") { result ->
            when (result) {
                "none" -> wheelFallback(direction)
                "keys" -> onPassThrough()
            }
        }
    }

    fun select() {
        call("activate()") { result ->
            val (x, y) = tapPoint(result) ?: return@call
            synth.tap(x, y)
        }
    }

    /**
     * Fullscreen the player (the focused iframe/video, else the biggest one on the page) from the
     * outer document. The page arms a one-shot catcher and the tap fires it as a real user gesture.
     * Nothing inside the player is touched, so it works whatever the player's controls look like.
     */
    fun fullscreenPlayer(onNoPlayer: () -> Unit) {
        call("fullscreenPlayer()") { result ->
            val point = tapPoint(result)
            if (point == null) onNoPlayer() else synth.tap(point.first, point.second)
        }
    }

    /**
     * Tap where a web player's fullscreen button nearly always is: just inside the bottom-right
     * corner of the player (the focused iframe/video, else the biggest one on screen). This reaches
     * players inside cross-origin iframes without switching to pointer mode.
     *
     * Player controls are usually hidden until the player sees input, and then the first tap only
     * reveals them. So: nudge the mouse there, tap, and if that did not change the fullscreen state,
     * tap once more now that the controls are up.
     *
     * @param isFullscreen current fullscreen state, used to tell whether the first tap did the job
     * @param onTarget called with the view coordinates about to be tapped
     * @param onNoPlayer called when there is no iframe or video on screen to aim at
     */
    fun tapPlayerCorner(
        isFullscreen: () -> Boolean,
        onTarget: (x: Float, y: Float) -> Unit,
        onNoPlayer: () -> Unit,
        scrolled: Boolean = false,
    ) {
        call("corner()") { result ->
            if (result == "wait" && !scrolled) {
                // The corner was off screen and the page is scrolling the player into view.
                webView.postDelayed({ tapPlayerCorner(isFullscreen, onTarget, onNoPlayer, scrolled = true) }, SCROLL_SETTLE_MS)
                return@call
            }
            val point = tapPoint(result)
            if (point == null) {
                onNoPlayer()
                return@call
            }
            val (x, y) = point
            val before = isFullscreen()
            onTarget(x, y)
            synth.hover(x, y)   // native mouse move; reaches into iframes where the WebView delivers hover
            hover(x, y)         // in-page fallback for same-document players where it does not (Fire OS)
            webView.postDelayed({ synth.tap(x, y) }, CORNER_WAKE_MS)
            webView.postDelayed({ if (isFullscreen() == before) synth.tap(x, y) }, CORNER_WAKE_MS + CORNER_RETRY_MS)
        }
    }

    /** Parses the page's `tap:<xFraction>,<yFraction>` into view coordinates. */
    private fun tapPoint(result: String): Pair<Float, Float>? {
        if (!result.startsWith("tap:")) return null
        val parts = result.substring(4).split(',')
        val fx = parts.getOrNull(0)?.toFloatOrNull() ?: return null
        val fy = parts.getOrNull(1)?.toFloatOrNull() ?: return null
        return Pair(
            (fx * synth.width).coerceIn(0f, synth.width - 1f),
            (fy * synth.height).coerceIn(0f, synth.height - 1f),
        )
    }

    /** @param action "toggle", "ff" or "rw". [onNoVideo] runs when the page has no reachable video. */
    fun media(action: String, onNoVideo: () -> Unit) {
        call("media('$action')") { result -> if (result != "ok") onNoVideo() }
    }

    /** Pointer-mode hover at view coordinates; the page ignores it while native hover is arriving. */
    fun hover(x: Float, y: Float) {
        val w = synth.width
        val h = synth.height
        if (w == 0 || h == 0) return
        call(String.format(Locale.US, "hover(%.5f,%.5f)", x / w, y / h)) {}
    }

    /**
     * Nothing to focus and nothing the script could scroll: usually the content lives in a
     * cross-origin iframe. A wheel event at screen centre scrolls it natively.
     */
    private fun wheelFallback(direction: String) {
        val x = synth.width / 2f
        val y = synth.height / 2f
        when (direction) {
            "up" -> synth.wheel(x, y, 0f, WHEEL_TICKS)
            "down" -> synth.wheel(x, y, 0f, -WHEEL_TICKS)
            "left" -> synth.wheel(x, y, -WHEEL_TICKS, 0f)
            "right" -> synth.wheel(x, y, WHEEL_TICKS, 0f)
        }
    }

    private fun call(expression: String, retry: Boolean = true, callback: (String) -> Unit) {
        val js = "(function(){try{var n=window.__tvnav;if(!n)return '__missing';" +
            "return String(n.$expression);}catch(e){return '__err:'+e;}})()"
        webView.evaluateJavascript(js) { raw ->
            val result = decode(raw)
            if (result == "__missing" && retry) {
                webView.evaluateJavascript(script) {
                    call("setEnabled($enabled)", retry = false) { call(expression, retry = false, callback) }
                }
            } else {
                if (result.startsWith("__err:")) ErrorLog.add("Focus script error in $expression: ${result.removePrefix("__err:")}")
                callback(result)
            }
        }
    }

    private fun decode(raw: String?): String {
        if (raw == null) return ""
        return try {
            JSONTokener(raw).nextValue()?.toString() ?: ""
        } catch (e: Exception) {
            raw
        }
    }

    private companion object {
        const val WHEEL_TICKS = 3f
        const val SCROLL_SETTLE_MS = 450L
        const val CORNER_WAKE_MS = 150L
        const val CORNER_RETRY_MS = 900L
    }
}
