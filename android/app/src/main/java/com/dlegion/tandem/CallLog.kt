package com.dlegion.tandem

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Recent iPhone calls seen on the Fold, from the home server (HFP) or direct mode (ANCS). */
data class CallRecord(
    val id: String,
    val number: String,
    val name: String,
    val incoming: Boolean,
    val outcome: String, // answered, answered_iphone, missed, declined, outgoing, ringing
    val time: Long,
    val durationMs: Long = 0,
) {
    val missed get() = outcome == "missed"

    fun toJson(): JSONObject = JSONObject().put("id", id).put("number", number).put("name", name)
        .put("incoming", incoming).put("outcome", outcome).put("time", time).put("duration", durationMs)

    companion object {
        fun from(o: JSONObject) = CallRecord(
            o.getString("id"), o.optString("number"), o.optString("name"), o.optBoolean("incoming"),
            o.optString("outcome"), o.optLong("time"), o.optLong("duration"),
        )
    }
}

object CallLog {
    private const val KEEP = 200
    private lateinit var appCtx: Context
    private val _entries = MutableStateFlow<List<CallRecord>>(emptyList())
    val entries: StateFlow<List<CallRecord>> = _entries

    // Server calls in progress: id -> (record, live since)
    private val live = HashMap<String, Pair<CallRecord, Long>>()
    // Direct-mode ringing calls: ANCS uid -> record id, and what the user did
    private val directCalls = HashMap<Long, String>()
    private val directOutcome = HashMap<Long, String>()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val raw = prefs().getString("log", null) ?: return
        _entries.value = try {
            JSONArray(raw).let { a -> List(a.length()) { CallRecord.from(a.getJSONObject(it)) } }
        } catch (_: Exception) { emptyList() }
    }

    private fun prefs() = appCtx.getSharedPreferences("calllog", Context.MODE_PRIVATE)

    @Synchronized
    private fun upsert(r: CallRecord) {
        val list = (listOf(r) + _entries.value.filter { it.id != r.id }).sortedByDescending { it.time }.take(KEEP)
        _entries.value = list
        prefs().edit().putString("log", JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    fun clear() {
        _entries.value = emptyList()
        prefs().edit().remove("log").apply()
    }

    fun unseenMissed(): Int {
        val seen = prefs().getLong("seen", 0)
        return _entries.value.count { it.missed && it.time > seen }
    }

    fun markSeen() {
        prefs().edit().putLong("seen", System.currentTimeMillis()).apply()
        TandemWidget.update(appCtx)
    }

    // ---------------- home server (HFP) calls ----------------
    /** Feed every call-state update; works out answered/missed/duration as calls come and go. */
    @Synchronized
    fun trackServer(calls: List<CallInfo>) {
        val now = System.currentTimeMillis()
        for (c in calls) {
            val cur = live[c.id]
            if (cur == null) {
                val r = CallRecord(
                    id = "s:${c.id}:$now", number = c.number, name = c.name, incoming = c.isRinging,
                    outcome = if (c.isRinging) "ringing" else "outgoing", time = now,
                )
                live[c.id] = r to (if (c.isLive) now else 0L)
                upsert(r)
            } else if (c.isLive && cur.second == 0L) {
                val r = cur.first.copy(outcome = if (!cur.first.incoming) "outgoing" else if (c.here) "answered" else "answered_iphone")
                live[c.id] = r to now
                upsert(r)
            }
        }
        for (id in live.keys - calls.map { it.id }.toSet()) {
            val (r, since) = live.remove(id) ?: continue
            upsert(
                if (since == 0L) r.copy(outcome = if (r.incoming) "missed" else "outgoing")
                else r.copy(durationMs = now - since)
            )
        }
    }

    // ---------------- direct mode (ANCS) calls ----------------
    @Synchronized
    fun directRinging(uid: Long, title: String) {
        if (directCalls.containsKey(uid)) return
        val r = CallRecord(id = "d:$uid:${System.currentTimeMillis()}", number = "", name = title, incoming = true,
            outcome = "ringing", time = System.currentTimeMillis())
        directCalls[uid] = r.id
        upsert(r)
    }

    @Synchronized
    fun directAction(uid: Long, positive: Boolean) {
        if (directCalls.containsKey(uid)) directOutcome[uid] = if (positive) "answered_iphone" else "declined"
    }

    @Synchronized
    fun directEnded(uid: Long) {
        val id = directCalls.remove(uid) ?: return
        val r = _entries.value.firstOrNull { it.id == id } ?: return
        // No button pressed here: answered on the iPhone or not answered at all; ANCS can't tell, so call it missed
        // only if a "missed call" notification follows. Until then show it as answered on the iPhone.
        upsert(r.copy(outcome = directOutcome.remove(uid) ?: "answered_iphone"))
    }

    /** iOS posts a "Missed call" notification; use it to correct the last direct call from that caller. */
    @Synchronized
    fun directMissed(title: String) {
        val recent = _entries.value.firstOrNull {
            it.id.startsWith("d:") && it.name == title && System.currentTimeMillis() - it.time < 5 * 60_000
        }
        if (recent != null) upsert(recent.copy(outcome = "missed"))
        else upsert(CallRecord("d:missed:${System.currentTimeMillis()}", "", title, true, "missed", System.currentTimeMillis()))
    }
}
