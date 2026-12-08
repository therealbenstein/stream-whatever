package dev.streamwhatever.app

import android.content.Context

/** Runtime settings. Build-time defaults come from BuildConfig (see app/build.gradle.kts). */
class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("stream_whatever", Context.MODE_PRIVATE)

    /** Site the wrapper opens on launch. Blank means "show the built-in welcome page". */
    var startUrl: String
        get() = sp.getString(KEY_URL, null) ?: BuildConfig.START_URL
        set(value) = sp.edit().putString(KEY_URL, value).apply()

    /** true: D-pad keys go straight to the page (for sites that already handle arrow keys). */
    var siteKeys: Boolean
        get() = sp.getBoolean(KEY_SITE_KEYS, false)
        set(value) = sp.edit().putBoolean(KEY_SITE_KEYS, value).apply()

    /** true: send a desktop Chrome user agent instead of the device's mobile WebView one. */
    var desktopUserAgent: Boolean
        get() = sp.getBoolean(KEY_DESKTOP_UA, true)
        set(value) = sp.edit().putBoolean(KEY_DESKTOP_UA, value).apply()

    /** Forced layout width in CSS px. 0 = whatever the page asks for. */
    var pageWidth: Int
        get() = sp.getInt(KEY_PAGE_WIDTH, 0)
        set(value) = sp.edit().putInt(KEY_PAGE_WIDTH, value).apply()

    /**
     * What holding Select does in focus mode. false: fullscreen the player's frame from the outer
     * page. true: tap the spot where the player's own fullscreen button usually is.
     */
    var cornerTap: Boolean
        get() = sp.getBoolean(KEY_CORNER_TAP, false)
        set(value) = sp.edit().putBoolean(KEY_CORNER_TAP, value).apply()

    /** true: drop requests to ad and tracker hosts on the bundled list. Off unless the user turns it on. */
    var adBlock: Boolean
        get() = sp.getBoolean(KEY_AD_BLOCK, false)
        set(value) = sp.edit().putBoolean(KEY_AD_BLOCK, value).apply()

    /**
     * true: a new-window request the user did not click for (a scripted `window.open`) is ignored.
     * false: it is let through, subject to [blockOffSiteWindows]. On unless the user turns it off.
     */
    var blockPopups: Boolean
        get() = sp.getBoolean(KEY_BLOCK_POPUPS, true)
        set(value) = sp.edit().putBoolean(KEY_BLOCK_POPUPS, value).apply()

    /**
     * true: a new-window request (target=_blank link, `window.open`) that leads to another site is
     * ignored. false: it opens in place like a same-site one. On unless the user turns it off.
     */
    var blockOffSiteWindows: Boolean
        get() = sp.getBoolean(KEY_BLOCK_OFF_SITE, true)
        set(value) = sp.edit().putBoolean(KEY_BLOCK_OFF_SITE, value).apply()

    /** true: look for a newer release when the app starts (at most once a day) and offer it. */
    var updateCheck: Boolean
        get() = sp.getBoolean(KEY_UPDATE_CHECK, true)
        set(value) = sp.edit().putBoolean(KEY_UPDATE_CHECK, value).apply()

    /** When the app last looked for a release on its own, in ms since the epoch. */
    var lastUpdateCheck: Long
        get() = sp.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()

    /** A release the user chose not to be asked about again. Newer ones are still offered. */
    var skippedVersion: String
        get() = sp.getString(KEY_SKIPPED_VERSION, null) ?: ""
        set(value) = sp.edit().putString(KEY_SKIPPED_VERSION, value).apply()

    private companion object {
        const val KEY_AD_BLOCK = "ad_block"
        const val KEY_BLOCK_POPUPS = "block_popups"
        const val KEY_BLOCK_OFF_SITE = "block_off_site_windows"
        const val KEY_CORNER_TAP = "corner_tap"
        const val KEY_URL = "start_url"
        const val KEY_SITE_KEYS = "site_keys"
        const val KEY_DESKTOP_UA = "desktop_ua"
        const val KEY_PAGE_WIDTH = "page_width"
        const val KEY_UPDATE_CHECK = "update_check"
        const val KEY_LAST_UPDATE_CHECK = "last_update_check"
        const val KEY_SKIPPED_VERSION = "skipped_version"
    }
}
