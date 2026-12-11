package com.dlegion.tandem

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/** Full-screen incoming / in-call screen. Also shows over the lock screen. */
class CallActivity : ComponentActivity() {
    private var callId by mutableStateOf<String?>(null)
    private var proximity: PowerManager.WakeLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        handle(intent)
        setContent { TandemTheme { CallScreen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent?.getStringExtra(EXTRA_ID)?.let { callId = it }
        if (intent?.action == ACTION_ANSWER) {
            callId?.let { answer(it) }
            intent.action = null
        }
    }

    private fun answer(id: String) {
        getSystemService(NotificationManager::class.java).cancel(BridgeService.RING_ID)
        Hub.client.answer(id)
    }

    override fun onDestroy() {
        setProximity(false)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun setProximity(on: Boolean) {
        if (on && proximity == null) {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "tandem:proximity")
                    .apply { acquire(4 * 60 * 60 * 1000L) }
            }
        } else if (!on) {
            proximity?.let { if (it.isHeld) it.release() }
            proximity = null
        }
    }

    @Composable
    private fun CallScreen() {
        val state by Hub.client.state.collectAsStateWithLifecycle()
        val muted by Hub.audio.muted.collectAsStateWithLifecycle()
        val speaker by Hub.audio.speaker.collectAsStateWithLifecycle()
        val call = state.calls.firstOrNull { it.id == callId } ?: state.calls.firstOrNull()
        var seenCall by remember { mutableStateOf(false) }
        var showKeypad by remember { mutableStateOf(false) }
        var activeSince by remember { mutableLongStateOf(0L) }
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        val ctx = LocalContext.current

        LaunchedEffect(call?.id) { if (call != null) { seenCall = true; callId = call.id } }
        LaunchedEffect(call == null, seenCall) {
            if (call == null) {
                delay(if (seenCall) 800 else 4000)
                finish()
            }
        }
        LaunchedEffect(call?.isLive) {
            if (call?.isLive == true && activeSince == 0L) activeSince = SystemClock.elapsedRealtime()
            while (true) { now = SystemClock.elapsedRealtime(); delay(1000) }
        }
        LaunchedEffect(call?.isLive, call?.here, speaker) {
            setProximity(call != null && call.isLive && call.here && !speaker)
        }

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(48.dp))
                Text("iPhone call", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
                Spacer(Modifier.height(20.dp))
                Avatar(call?.let { BridgeService.displayName(ctx, it) } ?: "?", size = 96)
                Spacer(Modifier.height(16.dp))
                Text(
                    call?.let { BridgeService.displayName(ctx, it) } ?: "Call ended",
                    fontSize = 34.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface,
                )
                if (call != null && call.number.isNotBlank()) {
                    Text(call.number, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    when {
                        call == null -> ""
                        call.isRinging -> "Incoming…"
                        call.isOutgoing -> "Calling…"
                        call.isLive && !call.here -> "On your iPhone"
                        call.isLive -> formatDuration(now - activeSince)
                        else -> call.state
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 18.sp,
                )

                Spacer(Modifier.weight(1f))

                if (call != null && call.here && (call.isLive || call.isOutgoing)) {
                    if (showKeypad) {
                        Keypad(onKey = { Hub.client.dtmf(it) })
                        TextButton(onClick = { showKeypad = false }) { Text("Hide keypad") }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            ToggleAction(if (muted) "Muted" else "Mute", muted) { Hub.audio.toggleMute() }
                            ToggleAction(if (speaker) "Speaker on" else "Speaker", speaker) { Hub.audio.toggleSpeaker() }
                            ToggleAction("Keypad", false) { showKeypad = true }
                            ToggleAction("Move call to iPhone", false) { Hub.client.give(call.id) }
                        }
                    }
                    Spacer(Modifier.height(28.dp))
                }

                Row(
                    Modifier.fillMaxWidth().padding(bottom = 24.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    when {
                        call == null -> {}
                        call.isRinging -> {
                            RoundAction("Decline", Red, R.drawable.ic_call_end) { Hub.client.hangup(call.id) }
                            RoundAction("Answer", Green) { answer(call.id) }
                        }
                        call.isLive && !call.here -> {
                            RoundAction("End", Red, R.drawable.ic_call_end) { Hub.client.hangup(call.id) }
                            RoundAction("Take here", Green) { Hub.client.take(call.id) }
                        }
                        else -> RoundAction("End", Red, R.drawable.ic_call_end) { Hub.client.hangup(call.id) }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_ID = "call_id"
        const val ACTION_ANSWER = "com.dlegion.tandem.ANSWER"

        fun formatDuration(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
            else "%d:%02d".format(s / 60, s % 60)
        }
    }
}
