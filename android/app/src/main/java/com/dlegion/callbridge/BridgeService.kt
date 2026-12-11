package com.dlegion.callbridge

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.provider.ContactsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the server connection alive, rings for incoming iPhone calls
 * and runs call audio while a call is on this phone.
 */
class BridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private var ringingId: String? = null
    private var inCallFg = false
    private var lastStatus: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground(STATUS_ID, statusNotification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        Hub.client.start()
        scope.launch { Hub.client.state.collect { onState(it) } }
        scope.launch { RingSync.loop(this@BridgeService) }
    }

    private var wasConnected = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) Hub.client.reload()
        return START_STICKY
    }

    override fun onDestroy() {
        Hub.audio.stop()
        Hub.client.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun onState(s: BridgeState) {
        // ----- ring sync catches up whenever the server connection comes back -----
        val connected = s.link == Link.CONNECTED
        if (connected && !wasConnected) RingSync.syncNow()
        wasConnected = connected

        // ----- ringing -----
        val ringing = s.calls.firstOrNull { it.isRinging }
        if (ringing != null && ringing.id != ringingId) {
            ringingId = ringing.id
            nm.notify(RING_ID, incomingNotification(ringing))
        } else if (ringing == null && ringingId != null) {
            ringingId = null
            nm.cancel(RING_ID)
        }

        // ----- call audio on this phone -----
        val mine = s.calls.firstOrNull { it.here && (it.isLive || it.isOutgoing) }
        if (mine != null) {
            if (!inCallFg) {
                inCallFg = goForeground(
                    CALL_ID, ongoingNotification(mine),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                )
            } else {
                nm.notify(CALL_ID, ongoingNotification(mine))
            }
            if (mine.isLive && !Hub.audio.isRunning) Hub.audio.start()
        } else {
            if (Hub.audio.isRunning) Hub.audio.stop()
            if (inCallFg) {
                inCallFg = false
                lastStatus = null
            }
        }

        // ----- status notification -----
        if (!inCallFg) {
            val text = when (s.link) {
                Link.NOT_PAIRED -> "Not paired with your server"
                Link.CONNECTING -> "Connecting to home server…"
                Link.CONNECTED -> s.phone?.let { "Ready – $it connected" } ?: "Server connected – iPhone not in range"
            }
            if (text != lastStatus) {
                lastStatus = text
                goForeground(STATUS_ID, statusNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                nm.cancel(CALL_ID)
            }
        }
    }

    private fun goForeground(id: Int, n: Notification, type: Int): Boolean = try {
        startForeground(id, n, type)
        true
    } catch (e: Exception) {
        // Microphone foreground start is refused if the app is fully in the background.
        Log.w("BridgeService", "startForeground($type) refused: $e")
        if (type != ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) {
            nm.notify(id, n)
        }
        false
    }

    // ---------------- notifications ----------------
    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun callScreen(action: String?, id: String?): PendingIntent = PendingIntent.getActivity(
        this, (action ?: "open").hashCode(),
        Intent(this, CallActivity::class.java).apply {
            this.action = action
            putExtra(CallActivity.EXTRA_ID, id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun broadcast(action: String, id: String): PendingIntent = PendingIntent.getBroadcast(
        this, action.hashCode(),
        Intent(this, ActionReceiver::class.java).setAction(action).putExtra(CallActivity.EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun statusNotification(text: String) = NotificationCompat.Builder(this, App.CH_STATUS)
        .setSmallIcon(R.drawable.ic_call)
        .setContentTitle("CallBridge")
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(openApp())
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()

    private fun person(c: CallInfo) = Person.Builder()
        .setName(displayName(this, c))
        .setImportant(true)
        .build()

    private fun incomingNotification(c: CallInfo): Notification {
        val n = NotificationCompat.Builder(this, App.CH_RING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayName(this, c))
            .setContentText("iPhone call")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(callScreen(null, c.id), true)
            .setContentIntent(callScreen(null, c.id))
            .setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    person(c), broadcast(ActionReceiver.DECLINE, c.id), callScreen(CallActivity.ACTION_ANSWER, c.id)
                )
            )
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT // keep ringing until answered/declined
        return n
    }

    private fun ongoingNotification(c: CallInfo) = NotificationCompat.Builder(this, App.CH_CALL)
        .setSmallIcon(R.drawable.ic_call)
        .setContentTitle(displayName(this, c))
        .setContentText(if (c.isLive) "iPhone call" else "Calling…")
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setOngoing(true)
        .setUsesChronometer(c.isLive)
        .setContentIntent(callScreen(null, c.id))
        .setStyle(NotificationCompat.CallStyle.forOngoingCall(person(c), broadcast(ActionReceiver.HANGUP, c.id)))
        .build()

    companion object {
        const val STATUS_ID = 1
        const val RING_ID = 2
        const val CALL_ID = 3
        const val ACTION_RELOAD = "reload"

        fun reload(ctx: Context) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, BridgeService::class.java).setAction(ACTION_RELOAD)
            )
        }

        /** Contact name for the caller if it's in the Fold's contacts, else what the iPhone sent. */
        fun displayName(ctx: Context, c: CallInfo): String {
            if (c.number.isNotBlank() &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
                        .appendPath(c.number).build()
                    ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) return it.getString(0) }
                } catch (_: Exception) {}
            }
            return c.name.ifBlank { c.number.ifBlank { "Unknown caller" } }
        }
    }
}
