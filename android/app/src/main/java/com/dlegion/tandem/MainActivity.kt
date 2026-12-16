package com.dlegion.tandem

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private var number by mutableStateOf("")
    private var tab by mutableIntStateOf(TAB_CALLS)
    private var thread by mutableStateOf<String?>(null)
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        takeIntent(intent)
        setContent { TandemTheme { Root() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
        AppMatch.reset() // apps may have been installed since
        RingSync.setForeground(true) // ring sync now, then every minute while open
        openThread = if (tab == TAB_TEXTS) thread else null
        thread?.let { Hub.mirror.clearThread(it) }
    }

    override fun onPause() {
        openThread = null
        RingSync.setForeground(false)
        super.onPause()
    }

    private fun takeIntent(intent: Intent?) {
        intent ?: return
        if (intent.getBooleanExtra(EXTRA_UPDATE, false)) {
            intent.removeExtra(EXTRA_UPDATE)
            tab = TAB_SETTINGS
            Updater.update(this)
        }
        if (intent.hasExtra(EXTRA_TAB)) {
            tab = intent.getIntExtra(EXTRA_TAB, TAB_CALLS)
            thread = intent.getStringExtra(EXTRA_THREAD)
        }
        val data = intent.data ?: return
        if (data.scheme == "tel") {
            tab = TAB_CALLS
            number = Uri.decode(data.schemeSpecificPart).filter { it.isDigit() || it in "+*#" }
        }
    }

    private data class Dest(val tab: Int, val label: String, val icon: Int)

    private val dests = listOf(
        Dest(TAB_CALLS, "Calls", R.drawable.ic_call),
        Dest(TAB_TEXTS, "Texts", R.drawable.ic_bubble),
        Dest(TAB_ALERTS, "Alerts", R.drawable.ic_bell),
        Dest(TAB_HEALTH, "Health", R.drawable.ic_heart),
        Dest(TAB_SETTINGS, "Settings", R.drawable.ic_settings),
    )

    @Composable
    private fun Root() {
        val messages by Hub.client.messages.collectAsStateWithLifecycle()
        val calls by CallLog.entries.collectAsStateWithLifecycle()
        val serverAlerts by Hub.client.notifications.collectAsStateWithLifecycle()
        val directAlerts by Hub.direct.notifications.collectAsStateWithLifecycle()
        @Suppress("UNUSED_VARIABLE") val t = resumeTick
        val unreadTexts = messages.count { it.incoming && !it.read }
        val missed = remember(calls, tab) { CallLog.unseenMissed() }
        val alerts = (if (Hub.direct.connected) directAlerts else serverAlerts).count { !it.isCall }

        LaunchedEffect(tab) { if (tab == TAB_CALLS) CallLog.markSeen() }

        fun badge(d: Dest) = when (d.tab) {
            TAB_TEXTS -> unreadTexts
            TAB_CALLS -> if (tab == TAB_CALLS) 0 else missed
            TAB_ALERTS -> if (tab == TAB_ALERTS) 0 else alerts
            else -> 0
        }

        val c = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxSize(), color = c.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= 600.dp
                if (wide) {
                    // Fold open: an iPad-style sidebar on the left, the screen on the right.
                    Row(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Sidebar(badge = ::badge)
                        VerticalDivider(thickness = 0.5.dp, color = c.outlineVariant)
                        Box(Modifier.weight(1f).fillMaxSize()) { Content(wide = true) }
                    }
                } else {
                    // Folded: an iOS tab bar along the bottom.
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.weight(1f)) { Content(wide = false) }
                        TabBar(badge = ::badge)
                    }
                }
            }
        }
    }

    @Composable
    private fun TabBar(badge: (Dest) -> Int) {
        val c = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().background(c.surfaceContainerLow)) {
            HorizontalDivider(thickness = 0.5.dp, color = c.outlineVariant)
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                dests.forEach { d ->
                    val selected = tab == d.tab
                    val tint = if (selected) c.primary else c.onSurfaceVariant
                    Column(
                        Modifier.weight(1f).fillMaxHeight()
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { tab = d.tab },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        NavIcon(d, badge(d), tint)
                        Text(d.label, fontSize = 10.sp, fontWeight = FontWeight.Medium, color = tint, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
    }

    @Composable
    private fun Sidebar(badge: (Dest) -> Int) {
        val c = MaterialTheme.colorScheme
        Column(
            Modifier.width(250.dp).fillMaxHeight().background(c.surfaceContainerLow).padding(horizontal = 10.dp),
        ) {
            Row(Modifier.padding(start = 8.dp, top = 20.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_tandem), null, tint = c.primary, modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(10.dp))
                Text("Tandem", style = MaterialTheme.typography.headlineMedium, color = c.onSurface)
            }
            dests.forEach { d ->
                val selected = tab == d.tab
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (selected) c.primary else Color.Transparent)
                        .clickable { tab = d.tab }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(d.icon), null, tint = if (selected) Color.White else c.primary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(d.label, style = MaterialTheme.typography.bodyLarge, color = if (selected) Color.White else c.onSurface,
                        modifier = Modifier.weight(1f))
                    val n = badge(d)
                    if (n > 0) Text(if (n > 99) "99+" else "$n", style = MaterialTheme.typography.bodyMedium,
                        color = if (selected) Color.White else c.onSurfaceVariant)
                }
            }
            Spacer(Modifier.weight(1f))
            ConnectionSummaryColumn(Modifier.padding(start = 8.dp, bottom = 16.dp))
        }
    }

    @Composable
    private fun NavIcon(d: Dest, badge: Int, tint: Color) {
        BadgedBox(badge = {
            if (badge > 0) Badge(containerColor = MaterialTheme.colorScheme.bad, contentColor = Color.White) {
                Text(if (badge > 99) "99+" else "$badge")
            }
        }) {
            Icon(painterResource(d.icon), contentDescription = d.label, tint = tint, modifier = Modifier.size(25.dp))
        }
    }

    @Composable
    private fun Content(wide: Boolean) {
        when (tab) {
            TAB_TEXTS -> TextsScreen(thread) { thread = it }
            TAB_ALERTS -> AlertsScreen(onOpenSettings = { tab = TAB_SETTINGS }, wide = wide)
            TAB_HEALTH -> HealthScreen(resumeTick, wide)
            TAB_SETTINGS -> SettingsScreen(resumeTick, wide) { tab = TAB_HEALTH }
            else -> CallsScreen(
                number = number,
                onNumber = { number = it },
                wide = wide,
                onOpenSettings = { tab = TAB_SETTINGS },
                onMessage = { key -> thread = key; tab = TAB_TEXTS },
            )
        }
    }

    companion object {
        const val TAB_CALLS = 0
        const val TAB_TEXTS = 1
        const val TAB_ALERTS = 2
        const val TAB_SETTINGS = 3
        const val TAB_HEALTH = 4
        const val EXTRA_TAB = "tab"
        const val EXTRA_THREAD = "thread"
        const val EXTRA_UPDATE = "update"

        /** The conversation on screen right now, so its notification isn't shown on top of it. */
        @Volatile var openThread: String? = null

        fun open(ctx: Context, tab: Int, thread: String? = null): PendingIntent = PendingIntent.getActivity(
            ctx, (thread ?: "tab$tab").hashCode(),
            Intent(ctx, MainActivity::class.java)
                .putExtra(EXTRA_TAB, tab).putExtra(EXTRA_THREAD, thread)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
