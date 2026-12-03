package com.dlegion.callbridge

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
        Hub.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shows that CallBridge is listening for iPhone calls"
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
        if (Pairing.load(this) != null) startBridge(this)
    }

    companion object {
        const val CH_STATUS = "status"
        const val CH_RING = "ring_v1"
        const val CH_CALL = "call"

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

    fun init(ctx: Context) {
        client = BridgeClient(ctx.applicationContext)
        audio = CallAudio(ctx.applicationContext, client)
    }
}
