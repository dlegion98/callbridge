package com.dlegion.callbridge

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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

    @Volatile var onAudio: ((ByteArray) -> Unit)? = null

    private var pairing: Pairing? = null
    private var http: OkHttpClient? = null
    @Volatile private var ws: WebSocket? = null

    // Request/reply messages (ring sync) matched by "req" id.
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val reqIds = AtomicInteger(1)
    private var hostIndex = 0
    private var backoffMs = 2000L
    private var running = false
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

    private fun reconnectNow() {
        if (!running || pairing == null) return
        if (_state.value.link == Link.CONNECTED) {
            // Network changed: the current route (LAN vs Tailscale) may be dead. Reconnect quietly.
            close()
        }
        hostIndex = 0
        backoffMs = 2000L
        connect()
    }

    private fun close() {
        failPending("Connection to the home server was reset")
        generation++
        ws?.cancel()
        ws = null
        main.removeCallbacksAndMessages(RETRY)
    }

    private fun connect() {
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
                webSocket.send(JSONObject().put("type", "auth").put("token", p.token).put("device", "fold").toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                handleText(text, host)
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
        failPending("Connection to the home server dropped")
        val wasConnected = _state.value.link == Link.CONNECTED
        _state.update { it.copy(link = Link.CONNECTING, phone = null, calls = emptyList(), error = why) }
        val p = pairing ?: return@post
        hostIndex++
        val delay = if (!wasConnected && hostIndex % p.hosts.size != 0) 0L else backoffMs.also {
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
        main.postAtTime({ connect() }, RETRY, android.os.SystemClock.uptimeMillis() + delay)
    }.let { }

    private fun handleText(text: String, host: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        if (msg.has("req") && !msg.isNull("req")) {
            pending.remove(msg.optInt("req"))?.let { d ->
                if (msg.optString("type") == "error") d.completeExceptionally(IOException(msg.optString("message")))
                else d.complete(msg)
            }
            return
        }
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
                )
            }
            "error" -> _state.update { it.copy(error = msg.optString("message")) }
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
    fun sendAudio(frame: ByteArray) {
        ws?.send(frame.toByteString())
    }

    fun clearError() = _state.update { it.copy(error = null) }

    /** Sends a message and waits for the server's reply with the same "req" id. */
    suspend fun request(msg: JSONObject, timeoutMs: Long = 30_000): JSONObject {
        val id = reqIds.getAndIncrement()
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        try {
            val socket = ws
            if (_state.value.link != Link.CONNECTED || socket == null || !socket.send(msg.put("req", id).toString())) {
                throw IOException("Not connected to the home server")
            }
            return withTimeout(timeoutMs) { reply.await() }
        } catch (e: TimeoutCancellationException) {
            throw IOException("The home server didn't answer in time")
        } finally {
            pending.remove(id)
        }
    }

    private fun failPending(why: String) {
        pending.values.forEach { it.completeExceptionally(IOException(why)) }
        pending.clear()
    }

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
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        private val RETRY = Any()
    }
}
