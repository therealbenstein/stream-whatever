package dev.streamwhatever.app

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own error log: crashes with their stack traces, pages that did not load, script
 * errors on pages, and failed updates. It is a text file in the app's private storage, shown from
 * Settings, and it never leaves the device.
 *
 * The file never holds more than [MAX_LINES] lines. When an entry takes it past that, the oldest
 * lines go, down to [KEEP_LINES], so that a full log is not rewritten for every entry.
 *
 * Logging must never be the thing that breaks the app: every failure in here is swallowed.
 */
object ErrorLog {
    const val MAX_LINES = 2000
    private const val KEEP_LINES = 1500
    private const val MAX_LINE_CHARS = 500
    private const val MAX_TRACE_LINES = 80
    private const val FILE_NAME = "error-log.txt"

    private val lock = Any()
    private var file: File? = null
    private var lines = 0
    private var headerWritten = false

    /** Chrome version of the WebView, for the line that starts each run's entries. Set once a WebView exists. */
    @Volatile
    var webViewVersion: String? = null

    /** Opens the log and starts catching crashes. Safe to call again (the activity is recreated at times). */
    fun install(context: Context) {
        synchronized(lock) {
            if (file != null) return
            val log = File(context.applicationContext.filesDir, FILE_NAME)
            file = log
            lines = try {
                if (log.exists()) log.useLines { it.count() } else 0
            } catch (e: Exception) {
                0
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            add("Crash on thread \"${thread.name}\"", error)
            previous?.uncaughtException(thread, error)   // the system's handler ends the process
        }
    }

    /** Adds an entry: one line saying what happened, then the stack trace of [error] if [trace] is set. */
    fun add(what: String, error: Throwable? = null, trace: Boolean = true) {
        try {
            val entry = StringBuilder()
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            entry.append(stamp).append("  ").append(clip(what.replace('\n', ' ')))
            if (error != null && !trace) entry.append(": ").append(clip(error.toString().replace('\n', ' ')))
            entry.append('\n')
            if (error != null && trace) {
                val text = StringWriter().also { error.printStackTrace(PrintWriter(it, true)) }.toString()
                val traceLines = text.trimEnd().split('\n')
                traceLines.take(MAX_TRACE_LINES).forEach { entry.append(clip(it.trimEnd('\r'))).append('\n') }
                if (traceLines.size > MAX_TRACE_LINES) {
                    entry.append("\t... ${traceLines.size - MAX_TRACE_LINES} more lines\n")
                }
            }
            synchronized(lock) {
                val log = file ?: return
                if (!headerWritten) {
                    headerWritten = true
                    entry.insert(0, "---- $stamp  ${header()}\n")
                }
                log.appendText(entry.toString())
                lines += entry.count { it == '\n' }
                if (lines > MAX_LINES) trim(log)
            }
        } catch (e: Throwable) {
            // nothing useful can be done about a log that cannot be written
        }
    }

    fun read(): String = synchronized(lock) {
        try {
            file?.takeIf { it.exists() }?.readText() ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    fun lineCount(): Int = synchronized(lock) { lines }

    fun clear() {
        synchronized(lock) {
            runCatching { file?.delete() }
            lines = 0
            headerWritten = false
        }
    }

    /** What is running, written once per run ahead of that run's first entry. */
    private fun header(): String {
        val webView = webViewVersion?.let { ", WebView $it" } ?: ""
        return "version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) on ${Build.MANUFACTURER} ${Build.MODEL}, " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})$webView"
    }

    private fun trim(log: File) {
        val kept = log.readLines().takeLast(KEEP_LINES)
        val temp = File(log.parentFile, "$FILE_NAME.tmp")
        temp.writeText(kept.joinToString("\n", postfix = "\n"))
        if (!temp.renameTo(log)) {
            log.writeText(temp.readText())
            temp.delete()
        }
        lines = kept.size
    }

    private fun clip(line: String) = if (line.length > MAX_LINE_CHARS) line.substring(0, MAX_LINE_CHARS) + "..." else line
}
