package com.dlegion.tandem

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

val Green = Color(0xFF1DB954)
val Red = Color(0xFFE5484D)

enum class Health { GOOD, WAIT, OFF }

/** A small coloured dot + label, e.g. "● Texts". */
@Composable
fun StatusPill(label: String, health: Health) {
    val c = MaterialTheme.colorScheme
    val dot = when (health) { Health.GOOD -> c.good; Health.WAIT -> c.warn; Health.OFF -> c.outline }
    Surface(shape = CircleShape, color = c.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(dot, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = c.onSurface)
        }
    }
}

/** What's connected right now, at a glance. */
@Composable
fun ConnectionSummary(modifier: Modifier = Modifier) {
    val s by Hub.client.state.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val battery by Hub.direct.battery.collectAsStateWithLifecycle()
    val directUp = direct == DirectLink.Status.CONNECTED
    val serverUp = s.link == Link.CONNECTED
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            directUp -> StatusPill("iPhone nearby" + (battery?.let { " · $it%" } ?: ""), if ((battery ?: 100) <= 15) Health.WAIT else Health.GOOD)
            serverUp -> StatusPill("Home server", Health.GOOD)
            s.link == Link.PAUSED -> StatusPill("Server paused", Health.OFF)
            direct == DirectLink.Status.WAITING || direct == DirectLink.Status.CONNECTING || s.link == Link.CONNECTING ->
                StatusPill("Looking for iPhone", Health.WAIT)
            else -> StatusPill("Not connected", Health.OFF)
        }
        StatusPill("Calls", if (s.phone != null || directUp) Health.GOOD else Health.OFF)
        StatusPill("Texts", if (s.messagesUp || directUp) Health.GOOD else Health.OFF)
        StatusPill("Alerts", if (s.notificationsUp || directUp) Health.GOOD else Health.OFF)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary, letterSpacing = 1.sp,
        modifier = modifier.padding(start = 4.dp, top = 16.dp, bottom = 6.dp),
    )
}

/** Rounded group of settings rows / content. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() } }
}

@Composable
fun EmptyState(icon: Int, title: String, body: String, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).background(c.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, tint = c.onSecondaryContainer, modifier = Modifier.size(32.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = c.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp))
    }
}

private val AVATAR_COLOURS = listOf(
    Color(0xFF2E7D6B), Color(0xFF3557B7), Color(0xFF8E4EC6), Color(0xFFC2410C), Color(0xFF0E7490), Color(0xFFB4235A),
)

@Composable
fun Avatar(name: String, size: Int = 44) {
    val bg = AVATAR_COLOURS[(name.hashCode() and 0x7fffffff) % AVATAR_COLOURS.size]
    Box(Modifier.size(size.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Text(
            name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#",
            color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (size * 0.42).sp,
        )
    }
}

private val KEYS = listOf(
    listOf("1" to "", "2" to "ABC", "3" to "DEF"),
    listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
    listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
    listOf("*" to "", "0" to "+", "#" to ""),
)

/** Phone keypad. Long-press 0 for +. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Keypad(onKey: (String) -> Unit, onLongZero: (() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        for (row in KEYS) {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                for ((k, letters) in row) {
                    Box(
                        Modifier.size(74.dp).clip(CircleShape).background(c.surfaceContainerHigh)
                            .combinedClickable(
                                onClick = { onKey(k) },
                                onLongClick = if (k == "0" && onLongZero != null) onLongZero else null,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(k, fontSize = 28.sp, color = c.onSurface)
                            if (letters.isNotEmpty()) Text(letters, fontSize = 10.sp, color = c.onSurfaceVariant, letterSpacing = 1.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RoundAction(label: String, color: Color, icon: Int = R.drawable.ic_call, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Button(
            onClick = onClick,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White),
            modifier = Modifier.size(76.dp),
        ) { Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(30.dp)) }
        Text(label, modifier = Modifier.padding(top = 6.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
fun ToggleAction(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = if (on) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
    if (on) Button(onClick = onClick, colors = colors, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(label) }
    else FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(label) }
}

/** Big screen title with optional actions on the right and content (e.g. status pills) underneath. */
@Composable
fun ScreenHeader(
    title: String,
    actions: @Composable () -> Unit = {},
    below: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f))
            actions()
        }
        if (below != null) {
            Spacer(Modifier.height(8.dp))
            below()
        }
    }
}

/** A settings row with a switch. */
@Composable
fun SettingSwitch(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** A checklist row: ✓ when done, otherwise a button to fix it. */
@Composable
fun SettingCheck(title: String, subtitle: String?, done: Boolean, action: String = "Allow", onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (done) Text("✓", color = MaterialTheme.colorScheme.good, style = MaterialTheme.typography.titleLarge)
        else FilledTonalButton(onClick = onClick) { Text(action) }
    }
}
