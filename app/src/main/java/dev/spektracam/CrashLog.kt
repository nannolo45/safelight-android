package dev.spektracam

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash reports (1.2.5). When the app closes on an error, the error is written to `last-crash.txt` before Android's own
 * handler runs; Settings shows it the next time it opens, with a button to copy it. Screens that catch an error while
 * building ([record]) leave a report the same way, without closing.
 */
object CrashLog {
    private const val FILE = "last-crash.txt"
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { write(app, report(app, e, "Closed on thread ${t.name}")) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    /** An error caught by a screen (it stays open): kept as the last report too. */
    fun record(context: Context, e: Throwable, where: String): String {
        val r = report(context.applicationContext, e, where)
        try { write(context.applicationContext, r) } catch (_: Throwable) {}
        return r
    }

    fun read(context: Context): String? = try {
        File(context.filesDir, FILE).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) { null }

    fun clear(context: Context) { try { File(context.filesDir, FILE).delete() } catch (_: Throwable) {} }

    private fun write(context: Context, text: String) = File(context.filesDir, FILE).writeText(text)

    fun report(context: Context, e: Throwable, where: String): String {
        val version = try {
            val p = context.packageManager.getPackageInfo(context.packageName, 0)
            "${p.versionName} (${p.longVersionCode})"
        } catch (_: Throwable) { "?" }
        val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
        val trace = sw.toString().lineSequence().take(80).joinToString("\n")
        return "Safelight $version · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())} · $where\n\n$trace"
    }
}
