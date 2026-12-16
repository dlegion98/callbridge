@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.dlegion.tandem

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.VerticalDivider
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/** Notifications on the iPhone right now (with their buttons), music controls, and history. */
@Composable
fun AlertsScreen(onOpenSettings: () -> Unit, wide: Boolean = false) {
    val ctx = LocalContext.current
    val serverItems by Hub.client.notifications.collectAsStateWithLifecycle()
    val directItems by Hub.direct.notifications.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val state by Hub.client.state.collectAsStateWithLifecycle()
    val nowPlaying by Hub.direct.nowPlaying.collectAsStateWithLifecycle()
    val history by NotificationHistory.entries.collectAsStateWithLifecycle()
    var showHistory by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE") val t = tick
    val directUp = direct == DirectLink.Status.CONNECTED
    val items = if (directUp) directItems else serverItems
    val linkUp = directUp || state.notificationsUp
    val muted = Prefs.mutedApps(ctx)
    val visible = items.filter { it.title.isNotBlank() || it.message.isNotBlank() }
    val clearable = visible.filter { it.negative.lowercase() in setOf("clear", "dismiss") }
    val c = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            "Alerts",
            actions = {
                if ((!showHistory || wide) && clearable.isNotEmpty()) TextButton(onClick = {
                    clearable.forEach { Hub.act(it.uid, positive = false, direct = it.direct) }
                }) { Text("Clear all") }
                if ((showHistory || wide) && history.isNotEmpty()) TextButton(onClick = { NotificationHistory.clear() }) { Text("Clear history") }
            },
            below = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!wide) FilterChip(selected = !showHistory, onClick = { showHistory = false }, label = { Text("On iPhone now") })
                    if (!wide) FilterChip(
                        selected = showHistory, onClick = { showHistory = true }, label = { Text("History") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_history), null, Modifier.size(18.dp)) },
                    )
                    Spacer(Modifier.weight(1f))
                    StatusPill(
                        when {
                            directUp -> "Nearby"
                            state.notificationsUp -> "Via server"
                            else -> "Offline"
                        },
                        if (linkUp) Health.GOOD else Health.OFF,
                    )
                }
            },
        )

        val historyPane: @Composable () -> Unit = {
            val shown = if (query.isBlank()) history else history.filter {
                it.appName.contains(query, true) || it.title.contains(query, true) || it.message.contains(query, true)
            }
            TextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("Search notifications") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                singleLine = true, shape = CircleShape,
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    focusedContainerColor = c.surfaceContainerHigh, unfocusedContainerColor = c.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Text(
                (if (NotificationHistory.retentionDays() == 0) "Kept forever" else "Kept for ${NotificationHistory.retentionLabel()}") +
                    " · change in Settings",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
            )
            if (shown.isEmpty()) EmptyState(R.drawable.ic_history, "Nothing here yet", "iPhone notifications you've received are kept here, even after you clear them and when the app updates.")
            else LazyColumn(
                Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                items(shown) { n -> AlertCard(n, live = false, canMute = false, onMute = {}) }
            }
        }
        val livePane: @Composable () -> Unit = {
            when {
            !linkUp && visible.isEmpty() -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(
                    R.drawable.ic_bell, "Your iPhone isn't connected",
                    "Turn on direct mode if both phones are with you, or pair your home server.",
                )
                Button(onClick = onOpenSettings) { Text("Set up") }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                nowPlaying?.let { np -> item(key = "np") { NowPlayingCard(np) } }
                if (visible.isEmpty()) item(key = "empty") {
                    EmptyState(R.drawable.ic_bell, "All clear", "No notifications on your iPhone right now.")
                }
                items(visible, key = { "${it.direct}:${it.uid}" }) { n ->
                    AlertCard(n, live = true, canMute = n.app.isNotBlank() && n.app !in muted) {
                        Prefs.setMuted(ctx, n.app, true)
                        Hub.mirror.onNotificationsReset(emptyList())
                        tick++
                    }
                }
            }
                    }
        }
        // Fold open: what's on the iPhone now and the history side by side.
        if (wide) Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight()) { SectionTitle("On iPhone now"); livePane() }
            VerticalDivider(thickness = 0.5.dp, color = c.outlineVariant)
            Column(Modifier.weight(1f).fillMaxHeight()) { SectionTitle("History"); historyPane() }
        } else if (showHistory) historyPane() else livePane()
    }
}

/** The matching Android app's icon (WhatsApp, Gmail…) if it's on the Fold, else a coloured letter. */
@Composable
fun AppIcon(n: IosNotification, size: Int = 32) {
    val ctx = LocalContext.current
    val bmp = remember(n.app) { AppMatch.icon(ctx, AppMatch.resolve(ctx, n.app, n.appName)) }
    if (bmp != null) {
        Image(bmp.asImageBitmap(), contentDescription = n.appName, modifier = Modifier.size(size.dp).clip(RoundedCornerShape((size / 4).dp)))
    } else {
        Avatar(n.appName.ifBlank { "?" }, size = size)
    }
}

@Composable
private fun AlertCard(n: IosNotification, live: Boolean, canMute: Boolean, onMute: () -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val target = remember(n.app) { AppMatch.resolve(ctx, n.app, n.appName) }
    val openLabel = AppMatch.label(target)
    Card(
        onClick = { AppMatch.open(ctx, n) },
        modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = if (n.isCall) c.primaryContainer else c.surfaceContainer),
        elevation = CardDefaults.cardElevation(0.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(n, 22)
                Spacer(Modifier.width(8.dp))
                Text(n.appName.uppercase(), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text(shortTime(n.time), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            if (n.title.isNotBlank()) Text(n.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = c.onSurface)
            if (n.subtitle.isNotBlank()) Text(n.subtitle, style = MaterialTheme.typography.bodyMedium, color = c.onSurface)
            if (n.message.isNotBlank()) Text(n.message, style = MaterialTheme.typography.bodyMedium, color = c.onSurface,
                maxLines = 6, overflow = TextOverflow.Ellipsis)
            Row(
                Modifier.padding(top = 6.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (live && n.positive.isNotBlank()) TextButton(onClick = { Hub.act(n.uid, true, n.direct) }) { Text(n.positive) }
                if (live && n.negative.isNotBlank()) TextButton(onClick = { Hub.act(n.uid, false, n.direct) }) { Text(n.negative) }
                Spacer(Modifier.weight(1f))
                if (canMute && !n.isCall) TextButton(onClick = onMute) { Text("Mute", color = c.onSurfaceVariant) }
                TextButton(onClick = { AppMatch.open(ctx, n) }) {
                    Icon(painterResource(R.drawable.ic_open), null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(openLabel?.let { "Open $it" } ?: "Find app")
                }
            }
        }
    }
}

/** Music on the iPhone, with controls (direct mode). */
@Composable
private fun NowPlayingCard(np: NowPlaying) {
    val c = MaterialTheme.colorScheme
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(np) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val raw = np.elapsedSec + if (np.playing) (now - np.at) / 1000.0 else 0.0
    val elapsed = if (np.durationSec > 0) raw.coerceAtMost(np.durationSec) else raw
    Card(
        modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = c.secondaryContainer),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Playing on your iPhone" + (np.player.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.labelMedium, color = c.onSecondaryContainer)
            Text(np.title.ifBlank { "Nothing playing" }, style = MaterialTheme.typography.titleLarge, color = c.onSecondaryContainer,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val sub = listOf(np.artist, np.album).filter { it.isNotBlank() }.joinToString(" — ")
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = c.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (np.durationSec > 0) {
                LinearProgressIndicator(progress = { (elapsed / np.durationSec).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                Row {
                    Text(CallActivity.formatDuration((elapsed * 1000).toLong()), style = MaterialTheme.typography.labelSmall, color = c.onSecondaryContainer, modifier = Modifier.weight(1f))
                    Text(CallActivity.formatDuration((np.durationSec * 1000).toLong()), style = MaterialTheme.typography.labelSmall, color = c.onSecondaryContainer)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { Hub.direct.media(Ams.VOLUME_DOWN) }) { Text("–", style = MaterialTheme.typography.titleLarge, color = c.onSecondaryContainer) }
                IconButton(onClick = { Hub.direct.media(Ams.PREVIOUS) }) { Icon(painterResource(R.drawable.ic_prev), "Previous", tint = c.onSecondaryContainer) }
                FilledIconButton(onClick = { Hub.direct.media(Ams.TOGGLE) }, modifier = Modifier.size(56.dp)) {
                    Icon(painterResource(if (np.playing) R.drawable.ic_pause else R.drawable.ic_play), if (np.playing) "Pause" else "Play")
                }
                IconButton(onClick = { Hub.direct.media(Ams.NEXT) }) { Icon(painterResource(R.drawable.ic_next), "Next", tint = c.onSecondaryContainer) }
                IconButton(onClick = { Hub.direct.media(Ams.VOLUME_UP) }) { Text("+", style = MaterialTheme.typography.titleLarge, color = c.onSecondaryContainer) }
            }
        }
    }
}
