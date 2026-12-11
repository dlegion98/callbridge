package com.dlegion.callbridge

import android.content.Context
import android.util.Base64
import org.json.JSONObject

data class CallInfo(
    val id: String,
    val number: String,
    val name: String,
    val state: String, // incoming, waiting, dialing, alerting, active, held, disconnected
    val here: Boolean, // audio is on this phone
) {
    val isRinging get() = state == "incoming" || state == "waiting"
    val isOutgoing get() = state == "dialing" || state == "alerting"
    val isLive get() = state == "active" || state == "held"
}

enum class Link { NOT_PAIRED, CONNECTING, CONNECTED }

data class BridgeState(
    val link: Link = Link.NOT_PAIRED,
    val host: String? = null,
    val phone: String? = null, // iPhone name when it is connected to the server over Bluetooth
    val calls: List<CallInfo> = emptyList(),
    val error: String? = null,
)

/** Contents of the pairing code printed by the server. */
data class Pairing(val hosts: List<String>, val port: Int, val token: String, val fingerprint: String) {
    companion object {
        private const val PREFS = "pairing"

        fun parse(code: String): Pairing? = try {
            val body = code.trim().removePrefix("callbridge:")
            val json = JSONObject(String(Base64.decode(body, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)))
            val hosts = json.getJSONArray("hosts").let { a -> List(a.length()) { a.getString(it) } }
            Pairing(hosts, json.getInt("port"), json.getString("token"), json.getString("fp").lowercase())
                .takeIf { it.hosts.isNotEmpty() && it.token.isNotEmpty() }
        } catch (e: Exception) {
            null
        }

        /** The saved code as-is, shown as a QR so the iPhone companion can pair with the same server. */
        fun rawCode(ctx: Context): String? =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", null)

        fun load(ctx: Context): Pairing? =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", null)?.let(::parse)

        fun save(ctx: Context, code: String) =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("code", code.trim()).apply()

        fun clear(ctx: Context) =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
