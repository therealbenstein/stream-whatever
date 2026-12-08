package dev.streamwhatever.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Self-update from GitHub Releases: read the latest release, download its APK, check it is an
 * update for this very install, and hand it to the system installer, which asks the user.
 *
 * [feedUrl] answers with GitHub's "latest release" JSON. Only `tag_name` and the assets' `name`,
 * `browser_download_url`, `size` and `digest` are read. [downloadPrefix], when set, is what an
 * asset's URL must start with to be considered.
 *
 * [latest] and [download] do network I/O and [install] copies the file: call them off the main thread.
 */
class Updater(private val activity: Activity, private val feedUrl: String, private val downloadPrefix: String?) {

    class Release(val version: String, val apkUrl: String, val size: Long, val sha256: String?)

    /** Something the user can be told as is. */
    class UpdateException(message: String) : Exception(message)

    @Volatile
    private var statusReceiver: BroadcastReceiver? = null

    /** The newest published release that carries an APK, whether or not it is newer than this install. */
    fun latest(): Release {
        val connection = open(feedUrl)
        val json = try {
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
        val version = json.optString("tag_name").removePrefix("v")
        val assets = json.optJSONArray("assets")
        for (i in 0 until (assets?.length() ?: 0)) {
            val asset = assets!!.optJSONObject(i) ?: continue
            val url = asset.optString("browser_download_url")
            if (!asset.optString("name").endsWith(".apk", ignoreCase = true)) continue
            if (downloadPrefix != null && !url.startsWith(downloadPrefix)) continue
            val digest = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.substring(7)?.lowercase(Locale.US)
            return Release(version, url, asset.optLong("size", -1), digest)
        }
        throw UpdateException("The latest release ($version) has no APK attached.")
    }

    /**
     * Fetches the release's APK into the cache directory. [onProgress] gets 0..100 on the calling
     * thread. Returns null if [cancelled] turned true along the way.
     */
    fun download(release: Release, onProgress: (Int) -> Unit, cancelled: () -> Boolean): File? {
        val dir = File(activity.cacheDir, CACHE_DIR)
        dir.deleteRecursively()   // one update at a time; anything here is left over
        dir.mkdirs()
        val file = File(dir, "update.apk")
        val connection = open(release.apkUrl)
        var complete = false
        try {
            val total = if (release.size > 0) release.size else connection.contentLength.toLong()
            val hash = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var shown = -1
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) return null
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > MAX_APK_BYTES) throw UpdateException("The download is far too big to be this app.")
                        output.write(buffer, 0, read)
                        hash.update(buffer, 0, read)
                        val percent = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                        if (percent != shown) {
                            shown = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            val sha256 = hash.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && release.sha256 != sha256) {
                throw UpdateException("The download does not match the release (checksum differs). Try again.")
            }
            complete = true
            return file
        } finally {
            connection.disconnect()
            if (!complete) file.delete()
        }
    }

    /**
     * Refuses anything the installer would either reject with a vague error (an older build, another
     * signing key) or, worse, accept as a separate app (another application id).
     */
    @Suppress("DEPRECATION")   // GET_SIGNATURES is the one flag that works for APK files on every API level
    fun check(file: File) {
        val packages = activity.packageManager
        val mine = packages.getPackageInfo(activity.packageName, PackageManager.GET_SIGNATURES)
        val theirs = packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)
            ?: throw UpdateException("The download is not a valid APK.")
        if (theirs.packageName != activity.packageName) {
            throw UpdateException("The release is a different app (${theirs.packageName}), not an update for this one.")
        }
        if (versionCode(theirs) <= versionCode(mine)) {
            throw UpdateException("The release (build ${versionCode(theirs)}) is not newer than this install (build ${versionCode(mine)}).")
        }
        val myKeys = mine.signatures.orEmpty().map { it.toCharsString() }.toSet()
        val theirKeys = theirs.signatures.orEmpty().map { it.toCharsString() }.toSet()
        if (myKeys.isNotEmpty() && theirKeys.isNotEmpty() && myKeys != theirKeys) {
            throw UpdateException(
                "The release is signed with a different key than this install, so it cannot replace it. " +
                    "To switch to it, uninstall this app and install the release by hand.",
            )
        }
    }

    /**
     * Hands the APK to the system installer, which shows its own confirmation. [onEnd] runs on the
     * main thread when the install does not happen, with what to tell the user (null: they said
     * no). It never runs for a successful install: the system stops the app to replace it.
     */
    fun install(file: File, onEnd: (String?) -> Unit) {
        val installer = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(activity.packageName)
            setSize(file.length())
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("update.apk", 0, file.length()).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                listenForStatus(onEnd)   // before the commit, so the first status cannot be missed
                // Explicit to this package, and mutable so the installer can add the result to it.
                val status = Intent(ACTION_STATUS).setPackage(activity.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                session.commit(PendingIntent.getBroadcast(activity, id, status, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    /** Registered from the worker thread; the system still delivers to it on the main thread. */
    private fun listenForStatus(onEnd: (String?) -> Unit) {
        close()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (BuildConfig.DEBUG) {
                    android.util.Log.i("streamwhatever", "update: installer status $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                }
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    // The system's "do you want to update this app?" screen. Its answer comes back here too.
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null && runCatching { activity.startActivity(confirm) }.isSuccess) return
                    close()
                    onEnd("The system installer could not be opened.")
                    return
                }
                close()
                when (status) {
                    PackageInstaller.STATUS_SUCCESS -> Unit
                    PackageInstaller.STATUS_FAILURE_ABORTED -> onEnd(null)
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> onEnd(
                        "This device does not let the app install updates. Allow it under " +
                            "Settings > My Fire TV > Developer options > Install unknown apps (Fire TV) or " +
                            "Settings > Apps > Security & restrictions > Unknown sources (Android TV), then try again.",
                    )
                    else -> onEnd(
                        "The installer refused the update: " +
                            (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"),
                    )
                }
            }
        }
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
        statusReceiver = receiver
    }

    /** Stop listening for an install result. Safe to call at any time. */
    fun close() {
        statusReceiver?.let { runCatching { activity.unregisterReceiver(it) } }
        statusReceiver = null
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        connection.setRequestProperty("User-Agent", "stream-whatever")   // GitHub's API refuses requests without one
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect()
            throw UpdateException(
                when (code) {
                    HttpURLConnection.HTTP_NOT_FOUND -> "Nothing has been released yet."
                    HttpURLConnection.HTTP_FORBIDDEN, 429 -> "GitHub is limiting requests from this network. Try again in an hour."
                    else -> "The server answered $code."
                },
            )
        }
        return connection
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    companion object {
        private const val ACTION_STATUS = "dev.streamwhatever.app.UPDATE_STATUS"
        private const val CACHE_DIR = "update"
        private const val MAX_APK_BYTES = 100L * 1024 * 1024

        /** The updater for this build, or null if it has no releases to follow (see `updateRepo` in app/build.gradle.kts). */
        fun forBuild(activity: Activity): Updater? {
            val repo = BuildConfig.UPDATE_REPO
            // Debug builds are signed with a throwaway key, so a release could never replace one.
            if (BuildConfig.DEBUG || repo.isBlank()) return null
            return Updater(
                activity,
                feedUrl = "https://api.github.com/repos/$repo/releases/latest",
                downloadPrefix = "https://github.com/$repo/releases/download/",
            )
        }

        /** Removes a downloaded APK left behind by an earlier update. */
        fun clearCache(context: Context) {
            File(context.cacheDir, CACHE_DIR).deleteRecursively()
        }

        /**
         * true if version [candidate] is higher than [installed]. Both are dotted numbers with an
         * optional leading `v`; anything after the numbers is ignored. Unreadable versions are never newer.
         */
        fun isNewer(candidate: String, installed: String): Boolean {
            val a = numbers(candidate) ?: return false
            val b = numbers(installed) ?: return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0L }
                val y = b.getOrElse(i) { 0L }
                if (x != y) return x > y
            }
            return false
        }

        private fun numbers(version: String): List<Long>? {
            val digits = Regex("^v?(\\d+(?:\\.\\d+)*)").find(version.trim())?.groupValues?.get(1) ?: return null
            return digits.split('.').map { it.toLongOrNull() ?: return null }
        }
    }
}
