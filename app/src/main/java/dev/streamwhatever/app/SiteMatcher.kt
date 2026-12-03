package dev.streamwhatever.app

import android.net.Uri

/** Decides whether two URLs belong to the same site (registrable domain), ignoring subdomains. */
object SiteMatcher {

    // Second-level labels that act as part of the public suffix under two-letter TLDs (example.co.uk).
    private val secondLevel = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go")

    fun sameSite(a: String?, b: String?): Boolean {
        val siteA = site(a) ?: return false
        val siteB = site(b) ?: return false
        return siteA == siteB
    }

    /** "https://www.video.example.co.uk/x" -> "example.co.uk". IPs and single-label hosts are returned whole. */
    fun site(url: String?): String? {
        if (url == null) return null
        val host = try {
            Uri.parse(url).host
        } catch (e: Exception) {
            null
        }?.lowercase()?.trimEnd('.') ?: return null
        if (host.isEmpty()) return null
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) return host   // IPv6 / IPv4 literal
        val labels = host.split('.')
        if (labels.size <= 2) return host
        val tld = labels[labels.size - 1]
        val sld = labels[labels.size - 2]
        val keep = if (tld.length == 2 && sld in secondLevel) 3 else 2
        return labels.takeLast(keep).joinToString(".")
    }
}
