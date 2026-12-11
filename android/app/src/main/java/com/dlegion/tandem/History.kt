package com.dlegion.tandem

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Every iPhone notification seen on the Fold, newest first, so you can look back after clearing them. */
object NotificationHistory {
    private const val KEEP = 300
    private lateinit var appCtx: Context
    private val _entries = MutableStateFlow<List<IosNotification>>(emptyList())
    val entries: StateFlow<List<IosNotification>> = _entries

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val raw = prefs().getString("items", null) ?: return
        _entries.value = try {
            JSONArray(raw).let { a -> List(a.length()) { IosNotification.from(a.getJSONObject(it)) } }
        } catch (_: Exception) { emptyList() }
    }

    private fun prefs() = appCtx.getSharedPreferences("history", Context.MODE_PRIVATE)

    @Synchronized
    fun record(n: IosNotification) {
        if (n.title.isBlank() && n.message.isBlank()) return
        // The same notification can arrive again (updated, or via the server and directly).
        val dup = _entries.value.any {
            (it.uid == n.uid && it.direct == n.direct) ||
                (it.app == n.app && it.title == n.title && it.message == n.message && kotlin.math.abs(it.time - n.time) < 120_000)
        }
        if (dup) return
        val list = (listOf(n.copy(positive = "", negative = "")) + _entries.value).sortedByDescending { it.time }.take(KEEP)
        _entries.value = list
        prefs().edit().putString("items", JSONArray(list.map(IosNotification::toJson)).toString()).apply()
    }

    fun clear() {
        _entries.value = emptyList()
        prefs().edit().remove("items").apply()
    }

    @Suppress("unused")
    private fun JSONObject.str(k: String) = optString(k)
}
