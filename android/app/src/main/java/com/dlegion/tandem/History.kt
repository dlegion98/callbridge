package com.dlegion.tandem

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

/**
 * Every iPhone notification seen on the Fold, newest first, kept for as long as you choose.
 *
 * Stored in the app's own files, which Android keeps when the app updates (including in-app
 * updates). The file is also in the phone's backup (see res/xml/data_extraction_rules.xml), and
 * can be exported/imported as JSON from Settings.
 */
object NotificationHistory {
    /** Choices offered in Settings: days to keep (0 = forever) and their labels. */
    val RETENTION = listOf(1 to "1 day", 7 to "1 week", 30 to "30 days", 90 to "3 months", 365 to "1 year", 0 to "Forever")
    const val DEFAULT_DAYS = 30
    private const val CAP = 10_000 // safety limit so the file can't grow forever
    private const val FILE = "notification-history.json"
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private lateinit var appCtx: Context
    private val io = Executors.newSingleThreadExecutor()
    private val _entries = MutableStateFlow<List<IosNotification>>(emptyList())
    val entries: StateFlow<List<IosNotification>> = _entries

    private fun file() = File(appCtx.filesDir, FILE)

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val f = file()
        var list = if (f.exists()) parse(f.readText()) else emptyList()
        // Move history kept by older versions (in SharedPreferences) into the file.
        val old = appCtx.getSharedPreferences("history", Context.MODE_PRIVATE)
        old.getString("items", null)?.let { raw ->
            list = merge(list, parse(raw))
            old.edit().clear().apply()
        }
        _entries.value = prune(list)
        save()
    }

    private fun parse(raw: String): List<IosNotification> = try {
        JSONArray(raw).let { a -> List(a.length()) { IosNotification.from(a.getJSONObject(it)) } }
    } catch (_: Exception) { emptyList() }

    private fun sameAs(a: IosNotification, b: IosNotification) =
        (a.uid == b.uid && a.direct == b.direct && a.time == b.time) ||
            (a.app == b.app && a.title == b.title && a.message == b.message && kotlin.math.abs(a.time - b.time) < 120_000)

    private fun merge(base: List<IosNotification>, extra: List<IosNotification>): List<IosNotification> {
        val out = base.toMutableList()
        for (n in extra) if (out.none { sameAs(it, n) }) out += n
        return out
    }

    private fun prune(list: List<IosNotification>): List<IosNotification> {
        val days = retentionDays()
        val cutoff = if (days > 0) System.currentTimeMillis() - days * DAY_MS else Long.MIN_VALUE
        return list.filter { it.time >= cutoff }.sortedByDescending { it.time }.take(CAP)
    }

    private fun save() {
        val snapshot = _entries.value
        io.execute {
            try {
                val tmp = File(appCtx.filesDir, "$FILE.tmp")
                tmp.writeText(JSONArray(snapshot.map(IosNotification::toJson)).toString())
                tmp.renameTo(file()) // atomic, so a crash mid-write can't lose the history
            } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun record(n: IosNotification) {
        if (n.title.isBlank() && n.message.isBlank()) return
        val current = _entries.value
        // The same notification can arrive again (updated, or via the server and directly).
        if (current.any { (it.uid == n.uid && it.direct == n.direct) || sameAs(it, n) }) return
        _entries.value = prune(listOf(n.copy(positive = "", negative = "")) + current)
        save()
    }

    // ---------------- settings ----------------
    fun retentionDays(): Int =
        appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("history_days", DEFAULT_DAYS)

    fun retentionLabel(): String = RETENTION.firstOrNull { it.first == retentionDays() }?.second ?: "${retentionDays()} days"

    @Synchronized
    fun setRetention(days: Int) {
        appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("history_days", days).apply()
        _entries.value = prune(_entries.value)
        save()
    }

    /** Drops anything older than the chosen period. Called daily by the service. */
    @Synchronized
    fun pruneNow() {
        val before = _entries.value.size
        _entries.value = prune(_entries.value)
        if (_entries.value.size != before) save()
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
        save()
    }

    // ---------------- export / import ----------------
    fun export(ctx: Context, uri: Uri): Int {
        val list = _entries.value
        ctx.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(JSONArray(list.map(IosNotification::toJson)).toString(2).toByteArray())
        } ?: throw IllegalStateException("Couldn't write the file")
        return list.size
    }

    /** Adds notifications from an exported file (skipping ones already here). Returns how many were added. */
    @Synchronized
    fun import(ctx: Context, uri: Uri): Int {
        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw IllegalStateException("Couldn't read the file")
        val incoming = parse(raw)
        if (incoming.isEmpty()) throw IllegalArgumentException("That file has no Tandem notifications in it")
        val before = _entries.value.size
        _entries.value = prune(merge(_entries.value, incoming))
        save()
        return _entries.value.size - before
    }
}
