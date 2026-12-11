package com.dlegion.tandem

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves crash details on the phone so they can be shared (Settings › Help & diagnostics), and
 * keeps background errors from taking the whole app down.
 */
object CrashReporter {
    private const val TAG = "Tandem"
    private lateinit var appCtx: Context
    private fun crashFile() = File(appCtx.filesDir, "last-crash.txt")
    private fun errorsFile() = File(appCtx.filesDir, "recent-errors.txt")

    /** For coroutines: log and record instead of crashing. */
    val handler = CoroutineExceptionHandler { _, e -> record(e, fatal = false) }

    fun install(ctx: Context) {
        appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { record(e, fatal = true, thread = t.name) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    private fun stamp() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.UK).format(Date())

    private fun trace(e: Throwable) = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()

    fun record(e: Throwable, fatal: Boolean, thread: String = Thread.currentThread().name) {
        Log.e(TAG, if (fatal) "crash" else "background error (handled)", e)
        if (!::appCtx.isInitialized) return
        val text = "${stamp()} [$thread] ${if (fatal) "CRASH" else "handled"}\n${trace(e)}\n"
        try {
            if (fatal) crashFile().writeText(text)
            val f = errorsFile()
            val old = if (f.exists()) f.readText() else ""
            f.writeText((text + old).take(60_000)) // newest first, capped
        } catch (_: Exception) {}
    }

    /** Runs [block]; on error records it and returns null instead of crashing. */
    inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        record(e, fatal = false)
        null
    }

    /** Same as [safe] for code that returns nothing, e.g. `override fun onX(...): Unit = CrashReporter.guard { ... }`. */
    inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            record(e, fatal = false)
        }
    }

    fun lastCrash(): String? = try { crashFile().takeIf { it.exists() }?.readText() } catch (_: Exception) { null }

    fun dismissCrash() { try { crashFile().delete() } catch (_: Exception) {} }

    private fun logcat(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "1500", "--pid=${Process.myPid()}")
            .redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().takeLast(120_000)
    } catch (e: Exception) { "(logcat unavailable: $e)" }

    /** Everything useful for fixing a problem: versions, the last crash, recent errors and the app's log. */
    fun report(ctx: Context): String = buildString {
        appendLine("Tandem ${Updater.currentName(ctx)} (${Updater.currentCode(ctx)})")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Direct mode: ${Prefs.directMode(ctx)} / ${Hub.direct.status.value}; server: ${Hub.client.state.value.link}; battery mode: ${Power.mode()}")
        appendLine()
        appendLine("=== Last crash ===")
        appendLine(lastCrash() ?: "none")
        appendLine("=== Recent handled errors ===")
        appendLine(try { errorsFile().takeIf { it.exists() }?.readText()?.take(20_000) } catch (_: Exception) { null } ?: "none")
        appendLine("=== App log ===")
        appendLine(logcat())
    }

    /** Collects the report off the main thread (reading the log takes a moment), then opens the share sheet. */
    fun share(ctx: Context) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val text = try { report(ctx) } catch (e: Exception) { "Couldn't build the report: $e" }
            main.post {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Tandem diagnostics")
                    .putExtra(Intent.EXTRA_TEXT, text.take(400_000))
                ctx.startSafely(Intent.createChooser(send, "Share Tandem diagnostics"))
            }
        }.start()
    }
}

/** startActivity that can't crash the app when the phone has no screen for that intent (e.g. some Samsung settings pages). */
fun Context.startSafely(intent: Intent): Boolean = try {
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: Exception) {
    CrashReporter.record(e, fatal = false)
    android.widget.Toast.makeText(this, "Couldn't open that screen on this phone", android.widget.Toast.LENGTH_SHORT).show()
    false
}
