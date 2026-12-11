package com.dlegion.tandem

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.content.ContextCompat

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        Power.init(this)
        CallLog.init(this)
        NotificationHistory.init(this)
        Hub.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shows that Tandem is connected to your home server"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_RING, "Incoming iPhone calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800, 600)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_CALL, "Ongoing calls", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_TEXTS, "iPhone texts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Texts and iMessages that arrive on your iPhone"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MEDIA, "iPhone music controls", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS_UPDATES, "App updates", NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_IOS, "iPhone notifications", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Notifications from apps on your iPhone"
            }
        )
        if (Pairing.load(this) != null || Prefs.directMode(this)) startBridge(this)
    }

    companion object {
        const val CH_STATUS = "status"
        const val CH_RING = "ring_v1"
        const val CH_CALL = "call"
        const val CH_TEXTS = "texts"
        const val CH_IOS = "ios"
        const val CH_STATUS_UPDATES = "updates"
        const val CH_MEDIA = "media"

        fun startBridge(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, BridgeService::class.java))
            } catch (e: Exception) {
                android.util.Log.w("App", "could not start service: $e")
            }
        }
    }
}

/** Process-wide access to the connection, shared by the service and the screens. */
object Hub {
    lateinit var client: BridgeClient
        private set
    lateinit var audio: CallAudio
        private set
    lateinit var mirror: Mirror
        private set
    lateinit var direct: DirectLink
        private set

    fun init(ctx: Context) {
        client = BridgeClient(ctx.applicationContext)
        audio = CallAudio(ctx.applicationContext, client)
        mirror = Mirror(ctx.applicationContext)
        direct = DirectLink(ctx.applicationContext)
        client.listener = mirror
        direct.listener = mirror
    }

    /** Taps a button on an iPhone notification, over whichever link it came from. */
    fun act(uid: Long, positive: Boolean, direct: Boolean) {
        if (direct) this.direct.act(uid, positive) else client.notificationAction(uid, positive)
    }

    /** iPhone notifications to list: straight from the iPhone when it's with you, else via the server. */
    fun currentNotifications(): List<IosNotification> =
        if (direct.connected) direct.notifications.value else client.notifications.value
}
