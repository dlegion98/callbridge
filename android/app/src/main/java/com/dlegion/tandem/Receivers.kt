package com.dlegion.tandem

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Decline / hang up buttons on the call notifications. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent): Unit = CrashReporter.guard {
        val id = intent.getStringExtra(CallActivity.EXTRA_ID) ?: return
        when (intent.action) {
            DECLINE -> {
                ctx.getSystemService(NotificationManager::class.java).cancel(BridgeService.RING_ID)
                Hub.client.hangup(id)
            }
            HANGUP -> Hub.client.hangup(id)
        }
    }

    companion object {
        const val DECLINE = "decline"
        const val HANGUP = "hangup"
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent): Unit = CrashReporter.guard {
        if (Pairing.load(ctx) != null || Prefs.directMode(ctx)) App.startBridge(ctx)
    }
}
