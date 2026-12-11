package com.dlegion.tandem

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

enum class Link { NOT_PAIRED, CONNECTING, CONNECTED,
    /** Deliberately disconnected to save battery (the iPhone is connected directly instead). */
    PAUSED }

data class BridgeState(
    val link: Link = Link.NOT_PAIRED,
    val host: String? = null,
    val phone: String? = null, // iPhone name when it is connected to the server over Bluetooth
    val calls: List<CallInfo> = emptyList(),
    val notificationsUp: Boolean = false, // iPhone notifications link (Bluetooth LE / ANCS)
    val messagesUp: Boolean = false, // iPhone texts link (Bluetooth MAP)
    val error: String? = null,
)

/** One notification currently showing on the iPhone. */
data class IosNotification(
    val uid: Long,
    val app: String,
    val appName: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val time: Long,
    val category: String,
    val silent: Boolean,
    val preexisting: Boolean,
    val positive: String, // button label, empty if none
    val negative: String,
    val direct: Boolean = false, // came straight from the iPhone over Bluetooth, not via the server
) {
    val isCall get() = category == "incoming_call"

    fun toJson(): JSONObject = JSONObject().put("uid", uid).put("app", app).put("app_name", appName)
        .put("title", title).put("subtitle", subtitle).put("message", message).put("time", time)
        .put("category", category).put("direct", direct)

    companion object {
        fun from(o: JSONObject) = IosNotification(
            uid = o.optLong("uid"),
            app = o.optString("app"),
            appName = o.optString("app_name").ifBlank { o.optString("app").substringAfterLast('.') },
            title = o.optString("title"),
            subtitle = o.optString("subtitle"),
            message = o.optString("message"),
            time = if (o.isNull("time")) System.currentTimeMillis() else o.optLong("time", System.currentTimeMillis()),
            category = o.optString("category"),
            silent = o.optBoolean("silent"),
            preexisting = o.optBoolean("preexisting"),
            positive = o.optString("positive"),
            negative = o.optString("negative"),
            direct = o.optBoolean("direct"),
        )
    }
}

/** A text from or to the iPhone. */
data class TextMessage(
    val id: String,
    val incoming: Boolean,
    val number: String,
    val name: String,
    val text: String,
    val time: Long,
    val read: Boolean,
    val pending: Boolean = false, // sent from the Fold, waiting for the iPhone to confirm
    val failed: Boolean = false,
) {
    val thread get() = Phone.key(number)

    companion object {
        fun from(o: JSONObject) = TextMessage(
            id = o.optString("id"),
            incoming = o.optBoolean("incoming"),
            number = o.optString("number"),
            name = o.optString("name"),
            text = o.optString("text"),
            time = o.optLong("time"),
            read = o.optBoolean("read", true),
        )
    }
}

object Phone {
    /** UK-friendly normalisation so "07700 900123", "+447700900123" and "00447700900123" match. */
    fun normalise(raw: String): String {
        var n = raw.filter { it.isDigit() || it == '+' }
        if (n.startsWith("00")) n = "+" + n.drop(2)
        if (n.startsWith("0") && n.length >= 10) n = "+44" + n.drop(1)
        return n
    }

    fun key(raw: String): String = normalise(raw).ifEmpty { raw.trim().lowercase() }
}

/** Contents of the pairing code printed by the server. */
data class Pairing(val hosts: List<String>, val port: Int, val token: String, val fingerprint: String) {
    companion object {
        private const val PREFS = "pairing"

        fun parse(code: String): Pairing? = try {
            val body = code.trim().removePrefix("tandem:").removePrefix("callbridge:")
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
