package com.dlegion.tandem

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
    val items by Hub.client.notifications.collectAsStateWithLifecycle()
    val state by Hub.client.state.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) } // redraw after a settings change
    @Suppress("UNUSED_VARIABLE") val t = tick
    val mirror = Prefs.mirrorNotifications(ctx)
    val muted = Prefs.mutedApps(ctx)
    val visible = items.filter { !it.isCall && (it.title.isNotBlank() || it.message.isNotBlank()) }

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
                                if (state.notificationsUp) "Connected to your iPhone"
                                else "Not connected – see “Notifications” in the setup guide",
                                color = if (state.notificationsUp) Green else Color(0xFFFFC857), fontSize = 13.sp,
                            )
                        }
                        Switch(checked = mirror, onCheckedChange = {
                            Prefs.setMirrorNotifications(ctx, it)
                            Hub.mirror.onNotificationsReset(Hub.client.notifications.value)
                            tick++
                        })
                    }
                    if (muted.isNotEmpty()) {
                        Text("Muted apps (tap to unmute):", color = Color(0xFFB0B8BF), fontSize = 13.sp)
                        muted.sorted().forEach { app ->
                            val name = items.firstOrNull { it.app == app }?.appName ?: app.substringAfterLast('.')
                            TextButton(onClick = {
                                Prefs.setMuted(ctx, app, false)
                                Hub.mirror.onNotificationsReset(Hub.client.notifications.value)
                                tick++
                            }) { Text(name) }
                        }
                    }
                }
            }
        }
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
                        if (n.positive.isNotBlank()) FilledTonalButton(onClick = { Hub.client.notificationAction(n.uid, true) }) { Text(n.positive) }
                        if (n.negative.isNotBlank()) FilledTonalButton(onClick = { Hub.client.notificationAction(n.uid, false) }) { Text(n.negative) }
                        if (n.app.isNotBlank() && n.app !in muted) TextButton(onClick = {
                            Prefs.setMuted(ctx, n.app, true)
                            Hub.mirror.onNotificationsReset(Hub.client.notifications.value)
                            tick++
                        }) { Text("Mute ${n.appName}", color = Color(0xFF8A939B)) }
                    }
                }
            }
        }
    }
}
