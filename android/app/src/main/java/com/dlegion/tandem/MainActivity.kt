package com.dlegion.tandem

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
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

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= 600.dp
                if (wide) {
                    Row(Modifier.fillMaxSize().safeDrawingPadding()) {
                        NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Spacer(Modifier.height(12.dp))
                            Icon(painterResource(R.drawable.ic_tandem), "Tandem", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                            Spacer(Modifier.height(20.dp))
                            dests.forEach { d ->
                                NavigationRailItem(
                                    selected = tab == d.tab, onClick = { tab = d.tab },
                                    icon = { NavIcon(d, badge(d)) }, label = { Text(d.label) },
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxSize()) { Content(wide = true) }
                    }
                } else {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.weight(1f)) { Content(wide = false) }
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                            dests.forEach { d ->
                                NavigationBarItem(
                                    selected = tab == d.tab, onClick = { tab = d.tab },
                                    icon = { NavIcon(d, badge(d)) }, label = { Text(d.label) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun NavIcon(d: Dest, badge: Int) {
        BadgedBox(badge = { if (badge > 0) Badge { Text(if (badge > 99) "99+" else "$badge") } }) {
            Icon(painterResource(d.icon), contentDescription = d.label, modifier = Modifier.size(24.dp))
        }
    }

    @Composable
    private fun Content(wide: Boolean) {
        when (tab) {
            TAB_TEXTS -> TextsScreen(thread) { thread = it }
            TAB_ALERTS -> AlertsScreen(onOpenSettings = { tab = TAB_SETTINGS })
            TAB_SETTINGS -> SettingsScreen(resumeTick)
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
