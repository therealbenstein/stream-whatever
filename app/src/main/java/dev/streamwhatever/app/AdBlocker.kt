package dev.streamwhatever.app

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.io.InputStream
import kotlin.concurrent.thread

/**
 * Host-based ad blocker: a request is blocked when its host, or any parent domain of it, is on the
 * bundled list (assets/adblock-hosts.txt, refreshed with scripts/update-blocklist.sh). This is what
 * a DNS blocker does. It stops ad and tracker servers; it cannot remove ads a site serves from its
 * own domain, and it hides nothing on the page.
 *
 * Off unless the user turns it on in Settings. The list is only read once it is needed.
 *
 * @param openList opens the list: one domain per line, `#` starts a comment. Hosts-file lines
 *   (`0.0.0.0 ads.example.com`) are accepted too.
 */
class AdBlocker(private val openList: () -> InputStream) {

    @Volatile
    var enabled = false
        set(value) {
            field = value
            if (value) warmUp() else loaded = null   // hand the memory back while it is off
        }

    @Volatile
    private var loaded: Set<String>? = null
    private val lock = Any()

    /** Number of domains on the list, or 0 while it has not been read. */
    val size: Int get() = loaded?.size ?: 0

    /**
     * true when [url] points at a listed host. With [wait] the call blocks until the list has been
     * read (fine on the WebView's network thread); without it an unread list blocks nothing, so the
     * UI thread never stalls on file IO.
     */
    fun blocks(url: Uri?, wait: Boolean): Boolean {
        if (!enabled || url == null) return false
        val scheme = url.scheme ?: return false
        if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") return false
        val host = url.host ?: return false
        val list = (if (wait) hosts() else loaded) ?: return false
        return matches(list, host)
    }

    private fun warmUp() {
        if (loaded == null) thread(name = "adblock-load", isDaemon = true) { hosts() }
    }

    private fun hosts(): Set<String>? {
        loaded?.let { return it }
        synchronized(lock) {
            loaded?.let { return it }
            val startedAt = SystemClock.uptimeMillis()
            val list = try {
                openList().use { parse(it) }
            } catch (e: Exception) {
                ErrorLog.add("The ad block list could not be read", e)
                emptySet()   // a missing or unreadable list must never break page loads
            }
            loaded = list
            if (BuildConfig.DEBUG) {
                Log.i("streamwhatever", "adblock: ${list.size} hosts loaded in ${SystemClock.uptimeMillis() - startedAt} ms")
            }
            return list
        }
    }

    companion object {
        /** "a.b.ads.example.com" matches a list entry for itself, "b.ads.example.com", "ads.example.com" or "example.com". */
        fun matches(list: Set<String>, rawHost: String): Boolean {
            var host = rawHost.lowercase().trimEnd('.')
            while (true) {
                if (host in list) return true
                val dot = host.indexOf('.')
                if (dot < 0) return false
                host = host.substring(dot + 1)
                if (!host.contains('.')) return false   // never match on a bare TLD
            }
        }

        fun parse(input: InputStream): Set<String> {
            val out = HashSet<String>(1 shl 16)
            input.bufferedReader().forEachLine { raw ->
                var line = raw
                val hash = line.indexOf('#')
                if (hash >= 0) line = line.substring(0, hash)
                line = line.trim()
                if (line.isEmpty()) return@forEachLine
                // Hosts-file form: keep the last field ("0.0.0.0 ads.example.com" -> "ads.example.com").
                val space = line.lastIndexOfAny(charArrayOf(' ', '\t'))
                if (space >= 0) line = line.substring(space + 1)
                val host = line.lowercase().trim('.')
                if (host.contains('.') && host.none { it == '/' || it == '*' || it == '|' || it == '^' }) out.add(host)
            }
            return out
        }
    }
}
