@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.dlegion.tandem

import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.BoxWithConstraints
import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

private const val REPO_URL = "https://github.com/dlegion98/callbridge"

private fun granted(ctx: Context, p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

/** Turns direct mode on or off, asking for the Bluetooth permission first when needed. */
@Composable
fun rememberDirectModeEnabler(onChanged: (Boolean) -> Unit = {}): (Boolean) -> Unit {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Hub.direct.restart()
        onChanged(true)
    }
    return { on ->
        Prefs.setDirectMode(ctx, on)
        if (on) App.startBridge(ctx)
        if (on && Build.VERSION.SDK_INT >= 31 && !Hub.direct.hasPermissions()) {
            ask.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE))
        } else {
            Hub.direct.restart()
            onChanged(on)
        }
    }
}

private enum class Page(val title: String) {
    DIRECT("Direct to iPhone"), SERVER("Home server"), NOTIFICATIONS("Notifications"), HISTORY("Notification history"),
    BATTERY("Battery"), PERMISSIONS("Permissions"), APPEARANCE("Appearance"), UPDATES("Updates"), HELP("Help & diagnostics"),
}

private fun missingPermissions(ctx: Context): Int {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    return listOf(
        Build.VERSION.SDK_INT < 33 || granted(ctx, Manifest.permission.POST_NOTIFICATIONS),
        Build.VERSION.SDK_INT < 31 || Hub.direct.hasPermissions(),
        granted(ctx, Manifest.permission.READ_CONTACTS),
        granted(ctx, Manifest.permission.RECORD_AUDIO),
        Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent(),
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName),
    ).count { !it }
}

/** iPhone-style Settings: a short list of rows, each opening its own page. Fold open: list left, page right. */
@Composable
fun SettingsScreen(resumeTick: Int, wide: Boolean = false, onOpenHealth: () -> Unit = {}) {
    var tick by remember { mutableIntStateOf(0) }
    val key = resumeTick + tick
    val refresh: () -> Unit = { tick++ }
    var page by remember { mutableStateOf<Page?>(null) }

    // Split into list + page only when there's room beside the app's sidebar.
    BoxWithConstraints(Modifier.fillMaxSize()) {
    if (wide && maxWidth >= 640.dp) Row(Modifier.fillMaxSize()) {
        val shown = page ?: Page.DIRECT
        Column(Modifier.width(320.dp).fillMaxHeight()) {
            ScreenHeader("Settings")
            SettingsList(key, shown, onOpenHealth) { page = it }
        }
        VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxHeight()) { SettingsPage(shown, null, refresh) }
    } else {
        val p = page
        if (p == null) Column(Modifier.fillMaxSize()) {
            ScreenHeader("Settings")
            SettingsList(key, null, onOpenHealth) { page = it }
        } else {
            BackHandler { page = null }
            SettingsPage(p, { page = null }, refresh)
        }
    }
    }
}

@Composable
private fun SettingsList(key: Int, selected: Page?, onOpenHealth: () -> Unit, onOpen: (Page) -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val s by Hub.client.state.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val update by Updater.state.collectAsStateWithLifecycle()
    val history by NotificationHistory.entries.collectAsStateWithLifecycle()
    @Suppress("UNUSED_VARIABLE") val k = key
    val missing = missingPermissions(ctx)

    @Composable
    fun row(p: Page, icon: Int, colour: Color, value: String = "", valueColour: Color = c.onSurfaceVariant, last: Boolean = false) =
        NavRow(icon, colour, p.title, value, valueColour, selected == p, last) { onOpen(p) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp),
    ) {
        Column(Modifier.widthIn(max = 720.dp).align(Alignment.CenterHorizontally)) {
            // Like the Apple ID card at the top of iPhone Settings.
            Group {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconTile(R.drawable.ic_tandem, c.primary, size = 56)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("Tandem", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(2.dp))
                        ConnectionSummaryColumn()
                    }
                }
            }
            Spacer(Modifier.height(28.dp))

            Group {
                row(Page.DIRECT, R.drawable.ic_bluetooth, c.primary,
                    if (!Prefs.directMode(ctx)) "Off" else when (direct) {
                        DirectLink.Status.CONNECTED -> "Connected"
                        DirectLink.Status.BLUETOOTH_OFF, DirectLink.Status.NEEDS_PERMISSION -> "Needs attention"
                        else -> "Waiting"
                    })
                row(Page.SERVER, R.drawable.ic_server, c.iosIndigo,
                    when (s.link) {
                        Link.CONNECTED -> "Connected"; Link.CONNECTING -> "Connecting"
                        Link.PAUSED -> "Paused"; Link.NOT_PAIRED -> "Not paired"
                    })
                NavRow(R.drawable.ic_heart, c.iosPink, "Health", "", c.onSurfaceVariant, false, last = true, onClick = onOpenHealth)
            }
            Spacer(Modifier.height(28.dp))

            Group {
                row(Page.NOTIFICATIONS, R.drawable.ic_bell, c.bad, if (Prefs.mirrorNotifications(ctx)) "On" else "Off")
                row(Page.HISTORY, R.drawable.ic_history, c.iosTeal, if (history.isEmpty()) "" else "${history.size}")
                row(Page.BATTERY, R.drawable.ic_battery, c.good, Power.mode().label, last = true)
            }
            Spacer(Modifier.height(28.dp))

            Group {
                row(Page.PERMISSIONS, R.drawable.ic_lock, c.onSurfaceVariant,
                    if (missing == 0) "" else "$missing to allow", if (missing == 0) c.onSurfaceVariant else c.bad,
                    last = Build.VERSION.SDK_INT < 31)
                if (Build.VERSION.SDK_INT >= 31)
                    row(Page.APPEARANCE, R.drawable.ic_moon, c.iosPurple, if (Prefs.dynamicColour(ctx)) "Wallpaper" else "iPhone", last = true)
            }
            Spacer(Modifier.height(28.dp))

            Group {
                row(Page.UPDATES, R.drawable.ic_sync, c.primary,
                    if (update is Updater.State.Available) "Available" else "", if (update is Updater.State.Available) c.bad else c.onSurfaceVariant)
                row(Page.HELP, R.drawable.ic_info, c.onSurfaceVariant, last = true)
            }

            Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Tandem ${Updater.currentName(ctx)}", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                Row {
                    TextButton(onClick = { open(ctx, "$REPO_URL#readme") }) { Text("Setup guide") }
                    TextButton(onClick = { open(ctx, REPO_URL) }) { Text("GitHub") }
                }
            }
        }
    }
}

/** An iOS grouped section with no inner padding, for full-width rows. */
@Composable
private fun Group(content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(0.dp),
    ) { Column { content() } }
}

/** iOS settings row: coloured icon, title, grey value, chevron. */
@Composable
private fun NavRow(
    icon: Int, colour: Color, title: String, value: String, valueColour: Color,
    selected: Boolean, last: Boolean = false, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(if (selected) c.primary else Color.Transparent).clickable(onClick = onClick)) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(icon, colour)
            Spacer(Modifier.width(14.dp))
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (selected) Color.White else c.onSurface,
                modifier = Modifier.weight(1f), maxLines = 1)
            if (value.isNotEmpty()) Text(value, style = MaterialTheme.typography.bodyLarge,
                color = if (selected) Color.White.copy(alpha = 0.8f) else valueColour, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            Icon(painterResource(R.drawable.ic_chevron), null,
                tint = if (selected) Color.White else c.onSurfaceVariant.copy(alpha = 0.6f), modifier = Modifier.size(16.dp))
        }
        if (!last && !selected) Separator(Modifier.padding(start = 59.dp))
    }
}

/** One settings page: "‹ Settings" back link when folded, large title, its options. */
@Composable
private fun SettingsPage(page: Page, onBack: (() -> Unit)?, refresh: () -> Unit) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 4.dp)) {
            Row(Modifier.height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) TextButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), null, modifier = Modifier.size(20.dp))
                    Text("Settings", style = MaterialTheme.typography.bodyLarge)
                }
            }
            Text(page.title, style = MaterialTheme.typography.displaySmall, modifier = Modifier.padding(start = 12.dp))
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp),
        ) {
            Column(Modifier.widthIn(max = 720.dp).align(Alignment.CenterHorizontally)) {
                Spacer(Modifier.height(12.dp))
                when (page) {
                    Page.DIRECT -> DirectPanel(refresh)
                    Page.SERVER -> ServerPanel(refresh)
                    Page.NOTIFICATIONS -> NotificationPanel(refresh)
                    Page.HISTORY -> HistoryPanel()
                    Page.BATTERY -> BatteryPanel(refresh)
                    Page.PERMISSIONS -> PermissionsPanel(refresh)
                    Page.APPEARANCE -> {
                        Panel {
                            SettingSwitch("Colours from your wallpaper", null, Prefs.dynamicColour(ctx)) {
                                Prefs.setDynamicColour(ctx, it)
                                (ctx as? Activity)?.recreate()
                            }
                        }
                        SectionFooter("Off uses Tandem's iPhone-style colours.")
                    }
                    Page.UPDATES -> UpdateCard()
                    Page.HELP -> DiagnosticsPanel()
                }
            }
        }
    }
}

private fun open(ctx: Context, url: String) =
    ctx.startSafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

@Composable
private fun DirectPanel(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val status by Hub.direct.status.collectAsStateWithLifecycle()
    val phone by Hub.direct.phone.collectAsStateWithLifecycle()
    var on by remember { mutableStateOf(Prefs.directMode(ctx)) }
    val enable = rememberDirectModeEnabler { refresh() }
    val c = MaterialTheme.colorScheme
    Panel {
        SettingSwitch("Connect directly to my iPhone", null, on) { on = it; enable(it) }
        if (on) {
            val (text, colour) = when (status) {
                DirectLink.Status.CONNECTED -> "Connected to ${phone ?: "your iPhone"}" to c.good
                DirectLink.Status.CONNECTING -> "Connecting…" to c.warn
                DirectLink.Status.WAITING -> "Waiting for your iPhone" to c.warn
                DirectLink.Status.BLUETOOTH_OFF -> "Bluetooth is off" to c.bad
                DirectLink.Status.NEEDS_PERMISSION -> "Needs the Nearby devices permission" to c.bad
                DirectLink.Status.OFF -> "Starting…" to c.onSurfaceVariant
            }
            Text(text, color = colour, style = MaterialTheme.typography.labelLarge)
            when (status) {
                DirectLink.Status.NEEDS_PERMISSION -> Button(onClick = { enable(true) }) { Text("Allow") }
                DirectLink.Status.WAITING -> Text(
                    "First time only: on the iPhone open Settings › Bluetooth, tap this Fold under Other Devices and pair. " +
                        "When asked, allow it to receive your notifications.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                )
                else -> {}
            }
        }
    }
    SectionFooter("For when both phones are with you. Uses Bluetooth only. Calls ring here; the call audio stays on the iPhone.")
}

@Composable
private fun ServerPanel(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val s by Hub.client.state.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }
    val c = MaterialTheme.colorScheme
    val paired = Pairing.load(ctx) != null

    fun save(raw: String) {
        if (Pairing.parse(raw) == null) {
            Toast.makeText(ctx, "That isn't a valid Tandem pairing code", Toast.LENGTH_LONG).show()
            return
        }
        if (Pairing.rawCode(ctx) != raw.trim()) RingSync.resetState(ctx) // new server: ring sync starts afresh
        Pairing.save(ctx, raw)
        RingSync.syncNow()
        App.startBridge(ctx)
        BridgeService.reload(ctx)
        code = ""
        refresh()
        Toast.makeText(ctx, "Paired – connecting to your server", Toast.LENGTH_SHORT).show()
    }

    Panel {
        if (paired) {
            val (text, colour) = when (s.link) {
                Link.CONNECTED -> "Connected via ${s.host}" to c.good
                Link.CONNECTING -> "Connecting${s.host?.let { " to $it" } ?: ""}…" to c.warn
                Link.PAUSED -> "Paused to save battery while your iPhone is connected directly" to c.onSurfaceVariant
                Link.NOT_PAIRED -> "Not paired" to c.onSurfaceVariant
            }
            Text(text, color = colour, style = MaterialTheme.typography.labelLarge)
            if (s.link == Link.CONNECTED) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusPill(s.phone?.let { "Calls · $it" } ?: "Calls", if (s.phone != null) Health.GOOD else Health.OFF)
                    StatusPill("Texts", if (s.messagesUp) Health.GOOD else Health.OFF)
                    StatusPill("Alerts", if (s.notificationsUp) Health.GOOD else Health.OFF)
                }
                if (s.phone == null) Text("iPhone isn't in Bluetooth range of the server.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            s.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.bad) }
            TextButton(onClick = {
                Pairing.clear(ctx)
                BridgeService.reload(ctx)
                refresh()
            }) { Text("Unpair from server", color = c.bad) }
        } else {
            Text(
                "In the Tandem container's logs on ZimaOS (or `tandem-pair`), scan the QR code or paste the code.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
            )
            Button(onClick = {
                GmsBarcodeScanning.getClient(ctx).startScan()
                    .addOnSuccessListener { b -> b.rawValue?.let { save(it) } }
                    .addOnFailureListener { Toast.makeText(ctx, "Scanner unavailable – paste the code instead", Toast.LENGTH_LONG).show() }
            }, modifier = Modifier.fillMaxWidth()) { Text("Scan QR code") }
            OutlinedTextField(
                value = code, onValueChange = { code = it }, label = { Text("Or paste the pairing code") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.let { code = it.toString() }
                }) { Text("Paste") }
                Button(enabled = code.isNotBlank(), onClick = { save(code) }) { Text("Pair") }
            }
        }
    }
    SectionFooter("For when your iPhone stays at home. Works from anywhere over Tailscale, and adds call audio, calling out and text replies.")
}

/** iPhone apps seen recently that are also on the Fold: skipped, or shown anyway. */
@Composable
private fun SkippedApps(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val history by NotificationHistory.entries.collectAsStateWithLifecycle()
    val always = Prefs.alwaysShow(ctx)
    val apps = remember(history) {
        history.filter { !it.isCall && it.app.isNotBlank() && it.app != Mirror.IMESSAGE_APP }
            .distinctBy { it.app }
            .filter { AppMatch.resolve(ctx, it.app, it.appName) is AppMatch.Target.App }
            .sortedBy { it.appName.lowercase() }
    }
    if (apps.isEmpty()) return
    apps.forEach { n ->
        Separator()
        val shown = n.app in always
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(n.appName.ifBlank { n.app.substringAfterLast('.') })
                Text(if (shown) "Shown from both phones" else "Skipped – the Fold's app notifies you",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            TextButton(onClick = {
                Prefs.setAlwaysShow(ctx, n.app, !shown)
                Hub.mirror.onNotificationsReset(emptyList())
                refresh()
            }) { Text(if (shown) "Skip" else "Show anyway") }
        }
    }
}

@Composable
private fun NotificationPanel(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val items = Hub.currentNotifications()
    val muted = Prefs.mutedApps(ctx)
    val reset = { Hub.mirror.onNotificationsReset(emptyList()); refresh() }
    Panel {
        SettingSwitch("Show iPhone notifications", null, Prefs.mirrorNotifications(ctx)) { Prefs.setMirrorNotifications(ctx, it); reset() }
    }
    SectionFooter("Calls still ring when this is off.")

    Spacer(Modifier.height(24.dp))
    Panel {
        SettingSwitch("Skip apps also on this Fold", null, Prefs.skipAppsOnFold(ctx)) { Prefs.setSkipAppsOnFold(ctx, it); reset() }
        if (Prefs.skipAppsOnFold(ctx)) SkippedApps(refresh)
    }
    SectionFooter("The Fold's own copy of the app already notifies you.")

    SectionTitle("Quiet hours")
    Panel { QuietHours(refresh) }
    SectionFooter("Notifications and texts arrive silently. Calls still ring.")

    SectionTitle("Muted apps")
    Panel {
        if (muted.isEmpty()) Text("None", color = MaterialTheme.colorScheme.onSurfaceVariant)
        muted.sorted().forEachIndexed { i, app ->
            if (i > 0) Separator()
            val name = items.firstOrNull { it.app == app }?.appName ?: app.substringAfterLast('.')
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, modifier = Modifier.weight(1f))
                TextButton(onClick = { Prefs.setMuted(ctx, app, false); reset() }) { Text("Unmute") }
            }
        }
    }
    SectionFooter("To mute an app, tap Mute on one of its notifications in Alerts.")
}

@Composable
private fun BatteryPanel(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val saving by Power.saving.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf(Power.mode()) }
    var pause by remember { mutableStateOf(Power.pauseServerWhenNearby()) }
    val c = MaterialTheme.colorScheme
    Panel {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Power.Mode.entries.forEach { m ->
                FilterChip(selected = mode == m, onClick = { mode = m; Power.setMode(m); refresh() }, label = { Text(m.label) })
            }
        }
        Text(
            when (mode) {
                Power.Mode.AUTO -> "Normal, switching to battery saver whenever your phone's Power saving is on" +
                    if (Power.phoneSaverOn()) " (it's on now)." else "."
                Power.Mode.NORMAL -> "Notices a dropped connection within about a minute and a half."
                Power.Mode.SAVER -> "Checks the connection every 4 minutes, retries less often and uses the lowest Bluetooth power."
            } + " Calls, texts and notifications still arrive instantly in every mode.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
        )
        if (saving) StatusPill("Battery saver active", Health.GOOD)
    }
    SectionTitle("Home server")
    Panel {
        SettingSwitch("Pause when iPhone is nearby", null, pause) {
            pause = it
            Power.setPauseServerWhenNearby(it)
            if (!it) Hub.client.setPaused(false)
            else if (Hub.direct.connected) Hub.client.setPaused(true)
        }
    }
    SectionFooter("Saves the most battery. Turn off if you want server call audio and text replies at home.")
}

@Composable
private fun HistoryPanel() {
    val ctx = LocalContext.current
    val entries by NotificationHistory.entries.collectAsStateWithLifecycle()
    var days by remember { mutableIntStateOf(NotificationHistory.retentionDays()) }
    var confirmClear by remember { mutableStateOf(false) }
    val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK).format(java.util.Date())
    val exportTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val msg = try { "Saved ${NotificationHistory.export(ctx, uri)} notifications" } catch (e: Exception) { "Export failed: ${e.message}" }
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }
    val importFrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val msg = try { "Added ${NotificationHistory.import(ctx, uri)} notifications" } catch (e: Exception) { "Import failed: ${e.message}" }
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }
    val c = MaterialTheme.colorScheme
    Text("KEEP NOTIFICATIONS FOR", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, bottom = 7.dp))
    Panel {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NotificationHistory.RETENTION.forEach { (d, label) ->
                FilterChip(selected = days == d, onClick = {
                    days = d
                    NotificationHistory.setRetention(d)
                }, label = { Text(label) })
            }
        }
    }
    val oldest = entries.lastOrNull()?.time
    SectionFooter("${entries.size} saved" + (oldest?.let { ", oldest from ${shortTime(it)}" } ?: "") + ". Kept through updates and in your phone's backup.")
    Spacer(Modifier.height(24.dp))
    Panel {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = entries.isNotEmpty(), onClick = { exportTo.launch("tandem-notifications-$stamp.json") }) { Text("Export") }
            TextButton(onClick = { importFrom.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) { Text("Import") }
            Spacer(Modifier.weight(1f))
            TextButton(enabled = entries.isNotEmpty(), onClick = { confirmClear = true }) { Text("Clear", color = c.bad) }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear notification history?") },
        text = { Text("This deletes all ${entries.size} saved iPhone notifications from this phone. Export them first if you want a copy.") },
        confirmButton = { TextButton(onClick = { NotificationHistory.clear(); confirmClear = false }) { Text("Clear", color = c.bad) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
}

@Composable
private fun QuietHours(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val on = Prefs.quietHours(ctx)
    fun fmt(m: Int) = "%02d:%02d".format(m / 60, m % 60)
    fun pick(current: Int, onPicked: (Int) -> Unit) {
        android.app.TimePickerDialog(ctx, { _, h, min -> onPicked(h * 60 + min); refresh() }, current / 60, current % 60, true).show()
    }
    SettingSwitch("Quiet hours", null, on) { Prefs.setQuietHours(ctx, it); refresh() }
    if (on) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val s = Prefs.quietStart(ctx)
        val e = Prefs.quietEnd(ctx)
        TextButton(onClick = { pick(s) { Prefs.setQuietTimes(ctx, it, e) } }) { Text("From ${fmt(s)}") }
        TextButton(onClick = { pick(e) { Prefs.setQuietTimes(ctx, s, it) } }) { Text("Until ${fmt(e)}") }
        if (Prefs.inQuietHours(ctx)) StatusPill("On now", Health.GOOD)
    }
}

@Composable
private fun PermissionsPanel(refresh: () -> Unit) {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Hub.direct.restart()
        refresh()
    }
    val nm = ctx.getSystemService(NotificationManager::class.java)
    val notifOk = Build.VERSION.SDK_INT < 33 || granted(ctx, Manifest.permission.POST_NOTIFICATIONS)
    val btOk = Build.VERSION.SDK_INT < 31 || Hub.direct.hasPermissions()
    Panel {
        SettingCheck("Notifications", "To show iPhone calls, texts and alerts", notifOk) {
            if (Build.VERSION.SDK_INT >= 33) ask.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        SettingCheck("Nearby devices", "Bluetooth, for direct mode", btOk) {
            if (Build.VERSION.SDK_INT >= 31) ask.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE))
        }
        SettingCheck("Contacts", "Shows names instead of numbers", granted(ctx, Manifest.permission.READ_CONTACTS)) {
            ask.launch(arrayOf(Manifest.permission.READ_CONTACTS))
        }
        SettingCheck("Microphone", "For call audio through the home server", granted(ctx, Manifest.permission.RECORD_AUDIO)) {
            ask.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
        SettingCheck("Full-screen calls", "Incoming calls ring over the lock screen", Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()) {
            ctx.startSafely(
                Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        SettingCheck(
            "Run in the background",
            "Needed so calls reach you; it doesn't add battery use by itself. Samsung also needs: Battery › Never sleeping apps › Tandem",
            ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName),
        ) {
            ctx.startSafely(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
