package com.dlegion.tandem

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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

/** Notifications currently on the iPhone, with their buttons, plus what to mirror. */
@Composable
fun AlertsScreen() {
    val ctx = LocalContext.current
    val serverItems by Hub.client.notifications.collectAsStateWithLifecycle()
    val directItems by Hub.direct.notifications.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val directPhone by Hub.direct.phone.collectAsStateWithLifecycle()
    val state by Hub.client.state.collectAsStateWithLifecycle()
    val items = if (direct == DirectLink.Status.CONNECTED) directItems else serverItems
    val linkUp = direct == DirectLink.Status.CONNECTED || state.notificationsUp
    var tick by remember { mutableIntStateOf(0) } // redraw after a settings change
    @Suppress("UNUSED_VARIABLE") val t = tick
    val mirror = Prefs.mirrorNotifications(ctx)
    val muted = Prefs.mutedApps(ctx)
    val visible = items.filter { it.title.isNotBlank() || it.message.isNotBlank() }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2026)), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Show iPhone notifications here", color = Color.White)
                            Text(
                                when {
                                    direct == DirectLink.Status.CONNECTED -> "Connected directly to ${directPhone ?: "your iPhone"}"
                                    state.notificationsUp -> "Connected to your iPhone through your home server"
                                    else -> "Not connected"
                                },
                                color = if (linkUp) Green else Color(0xFFFFC857), fontSize = 13.sp,
                            )
                        }
                        Switch(checked = mirror, onCheckedChange = {
                            Prefs.setMirrorNotifications(ctx, it)
                            Hub.mirror.onNotificationsReset(emptyList())
                            tick++
                        })
                    }
                    if (muted.isNotEmpty()) {
                        Text("Muted apps (tap to unmute):", color = Color(0xFFB0B8BF), fontSize = 13.sp)
                        muted.sorted().forEach { app ->
                            val name = items.firstOrNull { it.app == app }?.appName ?: app.substringAfterLast('.')
                            TextButton(onClick = {
                                Prefs.setMuted(ctx, app, false)
                                Hub.mirror.onNotificationsReset(emptyList())
                                tick++
                            }) { Text(name) }
                        }
                    }
                }
            }
        }
        item { DirectCard(direct) }
        if (visible.isEmpty()) item {
            Text("Nothing on your iPhone right now.", color = Color(0xFF8A939B), modifier = Modifier.padding(8.dp))
        }
        items(visible, key = { it.uid }) { n ->
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF161B20)), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row {
                        Text(n.appName, color = Color(0xFF8AB4F8), fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(shortTime(n.time), color = Color(0xFF8A939B), fontSize = 12.sp)
                    }
                    if (n.title.isNotBlank()) Text(n.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                    if (n.subtitle.isNotBlank()) Text(n.subtitle, color = Color(0xFFD0D6DB))
                    if (n.message.isNotBlank()) Text(n.message, color = Color(0xFFD0D6DB))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (n.positive.isNotBlank()) FilledTonalButton(onClick = { Hub.act(n.uid, true, n.direct) }) { Text(n.positive) }
                        if (n.negative.isNotBlank()) FilledTonalButton(onClick = { Hub.act(n.uid, false, n.direct) }) { Text(n.negative) }
                        if (n.app.isNotBlank() && n.app !in muted) TextButton(onClick = {
                            Prefs.setMuted(ctx, n.app, true)
                            Hub.mirror.onNotificationsReset(emptyList())
                            tick++
                        }) { Text("Mute ${n.appName}", color = Color(0xFF8A939B)) }
                    }
                }
            }
        }
    }
}

/** Direct mode: the Fold connects to the iPhone itself, for when both phones are with you. */
@Composable
private fun DirectCard(status: DirectLink.Status) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(Prefs.directMode(ctx)) }
    val askPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Hub.direct.restart()
    }
    fun enable(v: Boolean) {
        on = v
        Prefs.setDirectMode(ctx, v)
        if (v) {
            App.startBridge(ctx)
            if (!Hub.direct.hasPermissions() && Build.VERSION.SDK_INT >= 31) {
                askPerms.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE))
                return
            }
        }
        Hub.direct.restart()
    }
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2026)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Connect directly to my iPhone", color = Color.White)
                    Text("For when both phones are with you. No server or Wi-Fi needed.", color = Color(0xFF8A939B), fontSize = 13.sp)
                }
                Switch(checked = on, onCheckedChange = { enable(it) })
            }
            if (on) {
                val (text, color) = when (status) {
                    DirectLink.Status.CONNECTED -> "Connected" to Green
                    DirectLink.Status.CONNECTING -> "Connecting…" to Color(0xFFFFC857)
                    DirectLink.Status.WAITING -> "Waiting for your iPhone" to Color(0xFFFFC857)
                    DirectLink.Status.BLUETOOTH_OFF -> "Turn Bluetooth on" to Color(0xFFFF8A80)
                    DirectLink.Status.NEEDS_PERMISSION -> "Needs the Nearby devices permission" to Color(0xFFFF8A80)
                    DirectLink.Status.OFF -> "Off" to Color(0xFF8A939B)
                }
                Text(text, color = color, fontSize = 14.sp)
                if (status == DirectLink.Status.NEEDS_PERMISSION) FilledTonalButton(onClick = { enable(true) }) { Text("Allow") }
                if (status == DirectLink.Status.WAITING) Text(
                    "First time: on the iPhone, open Settings › Bluetooth, tap this Fold under Other Devices and " +
                        "pair. When the iPhone asks, allow it to share notifications. After that it reconnects by itself.",
                    color = Color(0xFFB0B8BF), fontSize = 13.sp,
                )
                if (status == DirectLink.Status.CONNECTED) Text(
                    "Calls ring here with Answer and Decline. The call itself stays on the iPhone (or earbuds connected to it). " +
                        "Texts arrive as notifications; reply on the iPhone for now.",
                    color = Color(0xFFB0B8BF), fontSize = 13.sp,
                )
            }
        }
    }
}
