package com.dlegion.tandem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Notifications currently on the iPhone, with their buttons. */
@Composable
fun AlertsScreen(onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val serverItems by Hub.client.notifications.collectAsStateWithLifecycle()
    val directItems by Hub.direct.notifications.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val state by Hub.client.state.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE") val t = tick
    val directUp = direct == DirectLink.Status.CONNECTED
    val items = if (directUp) directItems else serverItems
    val linkUp = directUp || state.notificationsUp
    val muted = Prefs.mutedApps(ctx)
    val visible = items.filter { it.title.isNotBlank() || it.message.isNotBlank() }
    val clearable = visible.filter { it.negative.lowercase() in setOf("clear", "dismiss") }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            "Alerts",
            actions = {
                if (clearable.isNotEmpty()) TextButton(onClick = {
                    clearable.forEach { Hub.act(it.uid, positive = false, direct = it.direct) }
                }) { Text("Clear all") }
            },
            below = {
                StatusPill(
                    when {
                        directUp -> "From your iPhone, nearby"
                        state.notificationsUp -> "From your iPhone, via home server"
                        else -> "iPhone not connected"
                    },
                    if (linkUp) Health.GOOD else Health.OFF,
                )
            },
        )
        when {
            !linkUp && visible.isEmpty() -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(
                    R.drawable.ic_bell, "Your iPhone isn't connected",
                    "Turn on direct mode if both phones are with you, or pair your home server.",
                )
                Button(onClick = onOpenSettings) { Text("Set up") }
            }
            visible.isEmpty() -> EmptyState(R.drawable.ic_bell, "All clear", "No notifications on your iPhone right now.")
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                items(visible, key = { "${it.direct}:${it.uid}" }) { n ->
                    AlertCard(n, canMute = n.app.isNotBlank() && n.app !in muted) {
                        Prefs.setMuted(ctx, n.app, true)
                        Hub.mirror.onNotificationsReset(emptyList())
                        tick++
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertCard(n: IosNotification, canMute: Boolean, onMute: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = if (n.isCall) c.primaryContainer else c.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(n.appName.ifBlank { "?" }, size = 28)
                Spacer(Modifier.width(10.dp))
                Text(n.appName, style = MaterialTheme.typography.labelLarge, color = c.primary, modifier = Modifier.weight(1f))
                Text(shortTime(n.time), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            if (n.title.isNotBlank()) Text(n.title, style = MaterialTheme.typography.titleMedium, color = c.onSurface)
            if (n.subtitle.isNotBlank()) Text(n.subtitle, style = MaterialTheme.typography.bodyMedium, color = c.onSurface)
            if (n.message.isNotBlank()) Text(n.message, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                maxLines = 6, overflow = TextOverflow.Ellipsis)
            if (n.positive.isNotBlank() || n.negative.isNotBlank() || canMute) {
                Row(
                    Modifier.padding(top = 6.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (n.positive.isNotBlank()) FilledTonalButton(onClick = { Hub.act(n.uid, true, n.direct) }) { Text(n.positive) }
                    if (n.negative.isNotBlank()) FilledTonalButton(onClick = { Hub.act(n.uid, false, n.direct) }) { Text(n.negative) }
                    Spacer(Modifier.weight(1f))
                    if (canMute && !n.isCall) TextButton(onClick = onMute) { Text("Mute app", color = c.onSurfaceVariant) }
                }
            }
        }
    }
}
