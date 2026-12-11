package com.dlegion.tandem

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Keeps one TLS WebSocket open to the home server. Tries each host from the pairing code
 * in order (home LAN first, then Tailscale) and reconnects when the network changes.
 * The server's self-signed certificate is pinned by its SHA-256 fingerprint.
 */
class BridgeClient(private val ctx: Context) {
    private val tag = "BridgeClient"
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = _state
    private val _notifications = MutableStateFlow<List<IosNotification>>(emptyList())
    /** Notifications currently on the iPhone, newest first. */
    val notifications: StateFlow<List<IosNotification>> = _notifications
    private val _messages = MutableStateFlow<List<TextMessage>>(emptyList())
    /** Recent texts, newest first. */
    val messages: StateFlow<List<TextMessage>> = _messages

    /** Gets told about iPhone notifications and texts so they can be shown as Android notifications. */
    interface Listener {
        fun onNotification(n: IosNotification)
        fun onNotificationRemoved(uid: Long)
        fun onNotificationsReset(all: List<IosNotification>)
        fun onMessage(m: TextMessage, alert: Boolean)
    }

    @Volatile var listener: Listener? = null

    @Volatile var onAudio: ((ByteArray) -> Unit)? = null

    private var pairing: Pairing? = null
    private var http: OkHttpClient? = null
    private var ws: WebSocket? = null
    private var hostIndex = 0
    private var backoffMs = 2000L
    private var running = false
    private var paused = false
    private var generation = 0

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = main.post { reconnectNow() }.let { }
        override fun onLost(network: Network) = main.post { reconnectNow() }.let { }
    }

    fun start() = main.post {
        if (running) return@post
        running = true
        ctx.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
        reload()
    }

    fun stop() = main.post {
        running = false
        try {
            ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback)
        } catch (_: Exception) {}
        close()
    }

    /** Call after the pairing code changes. */
    fun reload() = main.post {
        pairing = Pairing.load(ctx)
        val p = pairing
        if (p == null) {
            close()
            _state.value = BridgeState(link = Link.NOT_PAIRED)
            return@post
        }
        http = buildClient(p.fingerprint)
        hostIndex = 0
        backoffMs = 2000L
        connect()
    }

    /** Stops/starts the server connection without forgetting the pairing (battery saving). */
    fun setPaused(p: Boolean) = main.post {
        if (paused == p) return@post
        paused = p
        if (p) {
            if (_state.value.calls.isNotEmpty()) { paused = false; return@post } // never drop a call
            close()
            _state.value = BridgeState(link = if (pairing == null) Link.NOT_PAIRED else Link.PAUSED, host = _state.value.host)
        } else {
            reconnectNow()
        }
    }.let { }

    /** Battery mode changed: use the new keep-alive interval (reconnects if no call is in progress). */
    fun applyPower() = main.post {
        val p = pairing ?: return@post
        http = buildClient(p.fingerprint)
        if (!paused && _state.value.calls.isEmpty() && _state.value.link == Link.CONNECTED) {
            close()
            connect()
        }
    }.let { }

    private fun reconnectNow() {
        if (!running || pairing == null || paused) return
        if (_state.value.link == Link.CONNECTED) {
            // Network changed: the current route (LAN vs Tailscale) may be dead. Reconnect quietly.
            close()
        }
        hostIndex = 0
        backoffMs = 2000L
        connect()
    }

    private fun close() {
        generation++
        ws?.cancel()
        ws = null
        main.removeCallbacksAndMessages(RETRY)
    }

    private fun connect() {
        if (paused) return
        val p = pairing ?: return
        val client = http ?: return
        close()
        val gen = generation
        val host = p.hosts[hostIndex % p.hosts.size]
        _state.update { it.copy(link = Link.CONNECTING, host = host) }
        val hostPart = if (host.contains(':')) "[$host]" else host
        val req = Request.Builder().url("wss://$hostPart:${p.port}/").build()
        Log.i(tag, "connecting to $host")
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "auth").put("token", p.token).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                CrashReporter.guard { handleText(text, host) } // a bad message mustn't drop the connection
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (gen != generation) return
                onAudio?.invoke(bytes.toByteArray())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = failed(gen, "closed: $reason")
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                failed(gen, t.message ?: t.javaClass.simpleName)
        })
    }

    private fun failed(gen: Int, why: String) = main.post {
        if (gen != generation || !running) return@post
        Log.w(tag, "connection lost: $why")
        val wasConnected = _state.value.link == Link.CONNECTED
        _state.update { it.copy(link = Link.CONNECTING, phone = null, calls = emptyList(), notificationsUp = false, messagesUp = false, error = why) }
        val p = pairing ?: return@post
        hostIndex++
        val delay = if (!wasConnected && hostIndex % p.hosts.size != 0) 0L else backoffMs.also {
            backoffMs = (backoffMs * 2).coerceAtMost(Power.maxRetryMs)
        }
        main.postAtTime({ connect() }, RETRY, android.os.SystemClock.uptimeMillis() + delay)
    }.let { }

    private fun handleText(text: String, host: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        when (msg.optString("type")) {
            "state" -> {
                val arr = msg.optJSONArray("calls")
                val calls = (0 until (arr?.length() ?: 0)).map { i ->
                    val c = arr!!.getJSONObject(i)
                    CallInfo(
                        id = c.getString("id"),
                        number = c.optString("number"),
                        name = c.optString("name"),
                        state = c.optString("state"),
                        here = c.optBoolean("here"),
                    )
                }
                backoffMs = 2000L
                _state.value = BridgeState(
                    link = Link.CONNECTED,
                    host = host,
                    phone = if (msg.isNull("phone")) null else msg.optString("phone"),
                    calls = calls,
                    notificationsUp = msg.optBoolean("notifications"),
                    messagesUp = msg.optBoolean("messages"),
                )
            }
            "error" -> _state.update { it.copy(error = msg.optString("message")) }

            // ----- iPhone notifications -----
            "notifs" -> {
                val arr = msg.optJSONArray("items")
                val all = (0 until (arr?.length() ?: 0)).map { IosNotification.from(arr!!.getJSONObject(it)) }
                    .filter { it.title.isNotEmpty() || it.message.isNotEmpty() || it.appName.isNotEmpty() }
                    .distinctBy { it.uid }
                    .sortedByDescending { it.time }
                _notifications.value = all
                listener?.onNotificationsReset(all)
            }
            "notif" -> {
                val n = IosNotification.from(msg)
                _notifications.update { list -> (listOf(n) + list.filter { it.uid != n.uid }).sortedByDescending { it.time } }
                listener?.onNotification(n)
            }
            "notif_removed" -> {
                val uid = msg.optLong("uid")
                _notifications.update { list -> list.filter { it.uid != uid } }
                listener?.onNotificationRemoved(uid)
            }

            // ----- texts -----
            "messages" -> {
                val arr = msg.optJSONArray("items")
                val fromServer = (0 until (arr?.length() ?: 0)).map { TextMessage.from(arr!!.getJSONObject(it)) }
                val pending = _messages.value.filter { it.pending || it.failed }
                _messages.value = (fromServer + pending).distinctBy { it.id }.sortedByDescending { it.time }
            }
            "message" -> {
                val m = TextMessage.from(msg)
                _messages.update { list -> (listOf(m) + list.filter { it.id != m.id }).sortedByDescending { it.time } }
                listener?.onMessage(m, msg.optBoolean("alert"))
            }
            "message_removed" -> {
                val id = msg.optString("id")
                _messages.update { list -> list.filter { it.id != id } }
            }
            "sent" -> {
                val ref = msg.optString("ref")
                _messages.update { list -> list.filter { it.id != "pending:$ref" } }
            }
            "send_failed" -> {
                val ref = msg.optString("ref")
                _messages.update { list -> list.map { if (it.id == "pending:$ref") it.copy(pending = false, failed = true) else it } }
                _state.update { it.copy(error = "Text not sent: ${msg.optString("message")}") }
            }
        }
    }

    // ---------------- commands ----------------
    private fun send(json: JSONObject) {
        ws?.send(json.toString())
    }

    fun answer(id: String) = send(JSONObject().put("type", "answer").put("id", id))
    fun hangup(id: String) = send(JSONObject().put("type", "hangup").put("id", id))
    fun dial(number: String) = send(JSONObject().put("type", "dial").put("number", number))
    fun dtmf(digit: String) = send(JSONObject().put("type", "dtmf").put("digits", digit))
    fun take(id: String) = send(JSONObject().put("type", "take").put("id", id))
    fun give(id: String) = send(JSONObject().put("type", "give").put("id", id))
    fun notificationAction(uid: Long, positive: Boolean) =
        send(JSONObject().put("type", "notif_action").put("uid", uid).put("positive", positive))

    /** Sends a text from the iPhone. Shows up straight away as "sending…". Returns false if offline. */
    fun sendText(to: String, text: String): Boolean {
        val ref = System.nanoTime().toString()
        val ok = ws?.send(JSONObject().put("type", "send_text").put("to", to).put("text", text).put("ref", ref).toString()) == true
        val m = TextMessage(
            id = "pending:$ref", incoming = false, number = to, name = "", text = text,
            time = System.currentTimeMillis(), read = true, pending = ok, failed = !ok,
        )
        _messages.update { list -> listOf(m) + list }
        return ok
    }

    fun markRead(id: String) {
        _messages.update { list -> list.map { if (it.id == id) it.copy(read = true) else it } }
        send(JSONObject().put("type", "read").put("id", id))
    }

    fun refreshMessages() = send(JSONObject().put("type", "refresh_messages"))

    fun sendAudio(frame: ByteArray) {
        ws?.send(frame.toByteString())
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun buildClient(fingerprint: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                val fp = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                    .joinToString("") { "%02x".format(it) }
                if (fp != fingerprint) throw CertificateException("Server certificate does not match pairing code")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true } // identity is checked by the pinned fingerprint
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(Power.keepAliveSeconds, TimeUnit.SECONDS) // the only idle traffic; longer = less battery
            .build()
    }

    companion object {
        private val RETRY = Any()
    }
}
