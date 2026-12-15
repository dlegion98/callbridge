package com.dlegion.tandem

import org.json.JSONArray
import org.json.JSONObject

/** What one ring sync did, for the Ring sync card and its history. */
data class SyncReport(
    val time: Long = System.currentTimeMillis(),
    val route: String? = null,
    val sent: Map<String, Int> = emptyMap(),
    val received: Map<String, Int> = emptyMap(),
    val ringHere: Boolean = false,
    val error: String? = null,
) {
    val ok get() = error == null
    val sentTotal get() = sent.values.sum()
    val receivedTotal get() = received.values.sum()

    /** One line, e.g. "Sent 412, received 0 via home Wi-Fi". */
    val summary: String
        get() = error ?: ("Sent $sentTotal, received $receivedTotal" + (route?.let { " via $it" } ?: ""))

    fun toJson(): JSONObject = JSONObject().put("time", time).put("route", route).put("ringHere", ringHere)
        .put("error", error).put("sent", JSONObject(sent as Map<*, *>)).put("received", JSONObject(received as Map<*, *>))

    companion object {
        val NAMES = mapOf(
            "heart_rate" to "Heart rate", "resting_heart_rate" to "Resting heart rate", "spo2" to "Blood oxygen",
            "respiratory_rate" to "Breathing rate", "steps" to "Steps", "active_energy" to "Active calories",
            "sleep_stage" to "Sleep stages", "hrv_rmssd" to "HRV", "hrv_sdnn" to "HRV",
        )

        private fun counts(o: JSONObject?): Map<String, Int> =
            o?.keys()?.asSequence()?.associateWith { o.getInt(it) } ?: emptyMap()

        fun fromJson(o: JSONObject) = SyncReport(
            time = o.optLong("time"),
            route = o.optString("route").takeIf { it.isNotEmpty() && !o.isNull("route") },
            sent = counts(o.optJSONObject("sent")),
            received = counts(o.optJSONObject("received")),
            ringHere = o.optBoolean("ringHere"),
            error = o.optString("error").takeIf { it.isNotEmpty() && !o.isNull("error") },
        )

        fun listFrom(s: String?): List<SyncReport> = runCatching {
            val a = JSONArray(s ?: return emptyList())
            List(a.length()) { fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())

        fun listTo(l: List<SyncReport>): String = JSONArray(l.map { it.toJson() }).toString()
    }
}

/** "home Wi-Fi", "Tailscale" or the address itself. */
fun routeName(host: String): String {
    val p = host.split('.').mapNotNull { it.toIntOrNull() }
    if (p.size != 4) return host
    return when {
        p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) -> "home Wi-Fi"
        p[0] == 100 && p[1] in 64..127 -> "Tailscale"
        else -> host
    }
}
