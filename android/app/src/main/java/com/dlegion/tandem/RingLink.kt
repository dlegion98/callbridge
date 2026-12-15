package com.dlegion.tandem

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * A short ring-sync connection to the home server, separate from the main one, so ring sync still
 * works while the main connection is paused (iPhone nearby, direct mode). Same pairing code and the
 * same pinned certificate. The server treats it as ring-only: no calls, texts or notifications.
 */
class RingLink private constructor(
    private val ws: WebSocket,
    private val inbox: Channel<JSONObject>,
    /** The address that answered: home Wi-Fi or Tailscale. */
    val host: String,
) {
    private var nextReq = 1

    /** Sends a message and waits for the reply with the same "req" id. */
    suspend fun request(msg: JSONObject, timeoutMs: Long = 30_000): JSONObject {
        val id = nextReq++
        if (!ws.send(msg.put("req", id).toString())) throw IOException("Lost the connection to the home server")
        return try {
            withTimeout(timeoutMs) {
                while (true) {
                    val reply = inbox.receive()
                    if (reply.optInt("req", -1) != id) continue
                    if (reply.optString("type") == "error") throw IOException(reply.optString("message"))
                    return@withTimeout reply
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
        } catch (e: TimeoutCancellationException) {
            throw IOException("The home server didn't answer in time")
        }
    }

    fun close() = ws.close(1000, null)

    companion object {
        /** Opens a link (home address first, then Tailscale), runs [body], then closes it. */
        suspend fun <T> use(ctx: Context, body: suspend (RingLink) -> T): T {
            val p = Pairing.load(ctx) ?: throw IOException("Pair Tandem with your home server first")
            val http = pinnedClient(p.fingerprint)
            var last: Exception? = null
            for (host in p.hosts) {
                val link = try { open(http, host, p) } catch (e: Exception) { last = e; continue }
                try {
                    return body(link)
                } finally {
                    link.close()
                }
            }
            throw IOException("Can't reach your home server (${last?.message ?: "no address"})")
        }

        private suspend fun open(http: OkHttpClient, host: String, p: Pairing): RingLink {
            val inbox = Channel<JSONObject>(Channel.UNLIMITED)
            val opened = CompletableDeferred<Unit>()
            val hostPart = if (host.contains(':')) "[$host]" else host
            val ws = http.newWebSocket(Request.Builder().url("wss://$hostPart:${p.port}/").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(JSONObject().put("type", "auth").put("token", p.token).put("ring", "fold").toString())
                    opened.complete(Unit)
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { inbox.trySend(JSONObject(text)) }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    inbox.close(IOException("Home server closed the connection ($reason)"))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    opened.completeExceptionally(t)
                    inbox.close(IOException(t.message ?: "Connection failed"))
                }
            })
            try {
                withTimeout(8_000) { opened.await() }
                val link = RingLink(ws, inbox, host)
                link.request(JSONObject().put("type", "ping"), 8_000)   // also proves the token was accepted
                return link
            } catch (e: Exception) {
                ws.cancel()
                throw if (e is TimeoutCancellationException) IOException("timed out") else e
            }
        }

        private fun pinnedClient(fingerprint: String): OkHttpClient {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    val fp = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString("") { "%02x".format(it) }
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
                .build()
        }
    }
}
