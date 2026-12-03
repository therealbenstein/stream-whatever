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
            if (!result.startsWith("tap:")) return@call
            val parts = result.substring(4).split(',')
            val fx = parts.getOrNull(0)?.toFloatOrNull() ?: return@call
            val fy = parts.getOrNull(1)?.toFloatOrNull() ?: return@call
            synth.tap(
                (fx * synth.width).coerceIn(0f, synth.width - 1f),
                (fy * synth.height).coerceIn(0f, synth.height - 1f),
            )
        }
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
    }
}
