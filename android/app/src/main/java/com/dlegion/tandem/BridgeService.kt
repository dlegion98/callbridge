package com.dlegion.tandem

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
import android.os.PowerManager
import android.content.IntentFilter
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
import kotlinx.coroutines.flow.collectLatest

/**
 * Foreground service that keeps the server connection alive, rings for incoming iPhone calls
 * and runs call audio while a call is on this phone.
 */
class BridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CrashReporter.handler)
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private var ringingId: String? = null
    private var inCallFg = false
    private var lastStatus: String? = null
    private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Android kills the whole app if a service started with startForegroundService() doesn't go
        // foreground in time. If it can't (rare, e.g. started from the background), stop cleanly instead.
        if (!goForeground(STATUS_ID, statusNotification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)) {
            android.util.Log.w("BridgeService", "couldn't go foreground; stopping")
            stopped = true
            stopSelf()
            return
        }
        Hub.client.start()
        if (Prefs.directMode(this)) Hub.direct.start()
        scope.launch { Hub.client.state.collect { onState(it) } }
        scope.launch { Hub.direct.status.collect { updateStatus(Hub.client.state.value) } }
        scope.launch { Hub.direct.battery.collect { lastStatus = null; updateStatus(Hub.client.state.value) } }
        scope.launch { Hub.direct.nowPlaying.collect { showMedia(it) } }
        scope.launch { RingSync.loop(this@BridgeService) } // ring sync: own short connections, see RingLink

        // ----- home-screen widget -----
        scope.launch { Hub.client.state.collect { TandemWidget.update(this@BridgeService) } }
        scope.launch { Hub.client.messages.collect { TandemWidget.update(this@BridgeService) } }
        scope.launch { Hub.direct.status.collect { TandemWidget.update(this@BridgeService) } }
        scope.launch { Hub.direct.battery.collect { TandemWidget.update(this@BridgeService) } }
        scope.launch { CallLog.entries.collect { TandemWidget.update(this@BridgeService) } }

        // ----- battery -----
        ContextCompat.registerReceiver(
            this, powerReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            Power.saving.collect {
                Hub.client.applyPower()
                Hub.direct.applyPower()
                lastStatus = null
                updateStatus(Hub.client.state.value)
            }
        }
        // While the iPhone is connected directly it's with you, so the home server can't reach it:
        // drop that connection (after a short grace period) and pick it up again when the iPhone leaves.
        scope.launch {
            Hub.direct.status.collectLatest { st ->
                if (st == DirectLink.Status.CONNECTED && Power.pauseServerWhenNearby()) {
                    kotlinx.coroutines.delay(20_000)
                    Hub.client.setPaused(true)
                } else {
                    Hub.client.setPaused(false)
                }
            }
        }
        scope.launch {
            while (true) {
                Updater.checkIfDue(this@BridgeService)
                NotificationHistory.pruneNow()
                kotlinx.coroutines.delay(60 * 60 * 1000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopped) return START_NOT_STICKY
        if (intent?.action == ACTION_RELOAD) Hub.client.reload()
        return START_STICKY
    }

    override fun onDestroy() {
        if (stopped) {
            scope.cancel()
            super.onDestroy()
            return
        }
        Hub.audio.stop()
        Hub.client.stop()
        Hub.direct.stop()
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        scope.cancel()
        super.onDestroy()
    }

    private fun onState(s: BridgeState) {
        CallLog.trackServer(s.calls)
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

        updateStatus(s)
    }

    private fun updateStatus(s: BridgeState) {
        if (!inCallFg) {
            val direct = Hub.direct.status.value
            val battery = Hub.direct.battery.value?.let { " · iPhone $it%" } ?: ""
            val text = if (direct == DirectLink.Status.CONNECTED) "Connected directly to your iPhone$battery" else when (s.link) {
                Link.NOT_PAIRED -> if (direct != DirectLink.Status.OFF) "Waiting for your iPhone" else "Not paired with your server"
                Link.CONNECTING -> "Connecting to home server…"
                Link.PAUSED -> "Home server paused to save battery"
                Link.CONNECTED -> when {
                    s.phone != null || s.messagesUp || s.notificationsUp ->
                        "Ready – " + listOfNotNull(
                            "calls".takeIf { s.phone != null },
                            "texts".takeIf { s.messagesUp },
                            "notifications".takeIf { s.notificationsUp },
                        ).joinToString(", ")
                    else -> "Server connected – iPhone not in range"
                }
            }
            if (text != lastStatus) {
                lastStatus = text
                goForeground(STATUS_ID, statusNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                nm.cancel(CALL_ID)
            }
        }
    }

    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = Power.refresh()
    }

    /** Music playing on the iPhone (direct mode): a media notification with previous / play-pause / next. */
    private fun showMedia(np: NowPlaying?) {
        if (np == null || np.title.isBlank()) {
            nm.cancel(MEDIA_ID)
            return
        }
        fun cmd(c: Int) = PendingIntent.getBroadcast(
            this, 100 + c,
            Intent(this, MirrorReceiver::class.java).setAction(Mirror.MEDIA).putExtra(Mirror.EXTRA_COMMAND, c),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(this, App.CH_MEDIA)
            .setSmallIcon(R.drawable.ic_tandem)
            .setContentTitle(np.title)
            .setContentText(listOf(np.artist, np.album).filter { it.isNotBlank() }.joinToString(" — "))
            .setSubText("On your iPhone" + (np.player.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""))
            .setOngoing(np.playing)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_prev, "Previous", cmd(Ams.PREVIOUS))
            .addAction(if (np.playing) R.drawable.ic_pause else R.drawable.ic_play, if (np.playing) "Pause" else "Play", cmd(Ams.TOGGLE))
            .addAction(R.drawable.ic_next, "Next", cmd(Ams.NEXT))
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .setContentIntent(MainActivity.open(this, MainActivity.TAB_ALERTS))
            .build()
        nm.notify(MEDIA_ID, n)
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
        .setSmallIcon(R.drawable.ic_tandem)
        .setContentTitle("Tandem")
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(openApp())
        .setSilent(true)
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
        const val MEDIA_ID = 4
        const val ACTION_RELOAD = "reload"

        fun reload(ctx: Context) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, BridgeService::class.java).setAction(ACTION_RELOAD)
            )
        }

        /** Contact name for the caller if it's in the Fold's contacts, else what the iPhone sent. */
        fun displayName(ctx: Context, c: CallInfo): String {
            Contacts.name(ctx, c.number)?.let { return it }
            return c.name.ifBlank { c.number.ifBlank { "Unknown caller" } }
        }
    }
}
