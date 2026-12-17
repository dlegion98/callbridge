package com.dlegion.tandem

import android.content.Context
import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.math.roundToInt

/**
 * The Health tab: ring sync status, today's ring data as Apple Health-style tiles, sleep, workouts and
 * sync history. Two columns when the Fold is open.
 */
@Composable
fun HealthScreen(resumeTick: Int, wide: Boolean) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val history by RingSync.history.collectAsStateWithLifecycle()
    val syncing by RingSync.syncing.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var missingExtras by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf<RingSync.Summary?>(null) }
    var showQr by remember { mutableStateOf(false) }
    val last = history.firstOrNull()

    LaunchedEffect(resumeTick) {
        enabled = RingSync.hasPermissions(ctx)
        missingExtras = RingSync.missingExtras(ctx)
    }
    LaunchedEffect(resumeTick, last?.time, enabled) { if (enabled == true) summary = RingSync.summary(ctx) }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        val all = RingSync.PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        enabled = it.containsAll(all) || enabled == true
        missingExtras = !it.containsAll(all)
        if (enabled == true) { App.startBridge(ctx); RingSync.syncNow() }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Health", actions = {
            if (enabled == true) {
                if (syncing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { RingSync.syncNow() }) {
                    Icon(painterResource(R.drawable.ic_sync), "Sync now", tint = c.primary)
                }
            }
        })
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp),
        ) {
            when {
                !RingSync.available(ctx) -> Setup("Health Connect is needed", "Install or update Health Connect to use ring sync.", null)
                Pairing.load(ctx) == null -> Setup(
                    "Pair with your home server first",
                    "Ring sync goes through your home server. Pair it under Settings › Home server.", null,
                )
                enabled == false -> Setup(
                    "RingConn on both phones",
                    "The ring pairs to one phone at a time. Tandem shares its heart rate, blood oxygen, sleep, steps and more " +
                        "between Health Connect here and Apple Health on the iPhone, through your home server.",
                ) { Button(onClick = { ask.launch(RingSync.PERMISSIONS) }) { Text("Turn on ring sync") } }
                enabled == true -> {
                    val left: @Composable () -> Unit = {
                        StatusCard(last, syncing, summary, missingExtras, onAllow = { ask.launch(RingSync.PERMISSIONS) },
                            onPairIphone = { showQr = true })
                        summary?.let { TodayTiles(it) }
                        if (last != null && last.ok && last.sentTotal + last.receivedTotal > 0) LastSync(last)
                    }
                    val right: @Composable () -> Unit = {
                        summary?.let { s ->
                            s.lastNight?.let { SectionTitle("Last night"); Panel { SleepCard(it) } }
                            if (s.nights.size > 1) { SectionTitle("Last 7 nights"); Panel { NightsChart(s.nights) } }
                            if (s.workouts.isNotEmpty()) { SectionTitle("Workouts this week"); Workouts(s.workouts) }
                        }
                        if (history.isNotEmpty()) History(history)
                        SamsungHealthHelp()
                    }
                    if (wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Column(Modifier.weight(1f)) { left() }
                        Column(Modifier.weight(1f)) { right() }
                    } else Column(Modifier.widthIn(max = 720.dp).align(Alignment.CenterHorizontally)) { left(); right() }
                }
            }
        }
    }
    if (showQr) PairIphoneDialog(ctx) { showQr = false }
}

@Composable
private fun Setup(title: String, body: String, action: (@Composable () -> Unit)?) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        IconTile(R.drawable.ic_heart, c.iosPink, size = 64)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = c.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 440.dp))
        if (action != null) { Spacer(Modifier.height(20.dp)); action() }
    }
}

@Composable
private fun StatusCard(
    last: SyncReport?, syncing: Boolean, summary: RingSync.Summary?, missingExtras: Boolean,
    onAllow: () -> Unit, onPairIphone: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    SectionTitle("Ring sync")
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(R.drawable.ic_sync, when {
                last == null -> c.onSurfaceVariant
                last.ok -> c.good
                else -> c.warn
            })
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        last == null -> if (syncing) "Syncing…" else "Not synced yet"
                        last.ok -> "Synced ${ago(last.time)}"
                        else -> "Last sync failed ${ago(last.time)}"
                    },
                    style = MaterialTheme.typography.bodyLarge, color = c.onSurface,
                )
                Text(
                    when {
                        last == null -> "Syncs every minute while Tandem is open."
                        !last.ok -> last.error.orEmpty()
                        else -> (last.route?.let { "Via $it · " } ?: "") +
                            if (last.ringHere) "ring paired to this phone" else "receiving from the iPhone"
                    },
                    style = MaterialTheme.typography.bodySmall, color = if (last?.ok == false) c.warn else c.onSurfaceVariant,
                )
            }
        }
        staleWarning(summary)?.let {
            Separator()
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(R.drawable.ic_info, c.warn)
                Spacer(Modifier.width(12.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurface)
            }
        }
        if (missingExtras) {
            Separator()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Distance, temperature and workouts can sync too.", style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                TextButton(onClick = onAllow) { Text("Allow") }
            }
        }
        Separator()
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { RingSync.syncNow() }, enabled = !syncing) { Text(if (syncing) "Syncing…" else "Sync now") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onPairIphone) { Text("Pair iPhone") }
        }
    }
}

/** Apple Health-style tiles: coloured icon and label on top, big number underneath. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodayTiles(s: RingSync.Summary) {
    val c = MaterialTheme.colorScheme
    SectionTitle("Today from your ring")
    if (s.isEmpty) {
        Panel { Text("No ring data in Health Connect yet.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant) }
        return
    }
    val tiles = buildList {
        s.heartRate?.let { add(Tile("Heart rate", R.drawable.ic_heart, c.iosPink, "${it.value.toInt()}", "bpm", it.time)) }
        s.restingHeartRate?.let { add(Tile("Resting", R.drawable.ic_heart, c.bad, "${it.value.toInt()}", "bpm", it.time)) }
        s.spo2?.let { add(Tile("Blood oxygen", R.drawable.ic_drop, c.iosTeal, "${it.value.roundToInt()}", "%", it.time)) }
        s.hrv?.let { add(Tile("HRV", R.drawable.ic_bolt, c.iosPurple, "${it.value.toInt()}", "ms", it.time)) }
        s.stepsToday?.let { add(Tile("Steps", R.drawable.ic_walk, c.warn, "%,d".format(it), "", null)) }
        s.distanceToday?.let {
            add(if (it >= 1000) Tile("Distance", R.drawable.ic_walk, c.good, "%.2f".format(it / 1000), "km", null)
                else Tile("Distance", R.drawable.ic_walk, c.good, "${it.roundToInt()}", "m", null))
        }
        s.bodyTemperature?.let { add(Tile("Temperature", R.drawable.ic_info, c.warn, "%.1f".format(it.value), "°C", it.time)) }
    }
    FlowRow(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = 2,
    ) {
        tiles.forEach { t -> TileView(t, Modifier.weight(1f)) }
        if (tiles.size % 2 != 0) Spacer(Modifier.weight(1f))
    }
}

private data class Tile(val label: String, val icon: Int, val color: Color, val value: String, val unit: String, val time: Instant?)

@Composable
private fun TileView(t: Tile, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(c.surfaceContainer).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(t.icon), null, tint = t.color, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text(t.label, style = MaterialTheme.typography.labelLarge, color = t.color, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f), maxLines = 1)
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(t.value, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
            if (t.unit.isNotEmpty()) Text(" ${t.unit}", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp))
        }
        Text(t.time?.let { ago(it.toEpochMilli()) } ?: "Today", style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
    }
}

private val DEEP = Color(0xFF3634A3)
private val LIGHT = Color(0xFF5E5CE6)
private val REM = Color(0xFF64D2FF)
private val AWAKE = Color(0xFFFF9F0A)

@Composable
private fun SleepCard(n: RingSync.Night) {
    val c = MaterialTheme.colorScheme
    val tf = DateFormat.getTimeInstance(DateFormat.SHORT)
    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text("Asleep", style = MaterialTheme.typography.labelLarge, color = c.iosIndigo, fontWeight = FontWeight.SemiBold)
            Text(hm(n.asleep), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        }
        Text("${tf.format(Date(n.start.toEpochMilli()))} – ${tf.format(Date(n.end.toEpochMilli()))}",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
    }
    val parts = listOf(n.deep to DEEP, (n.light + n.other) to LIGHT, n.rem to REM, n.awake to AWAKE).filter { !it.first.isZero }
    val total = parts.sumOf { it.first.seconds }.coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().height(14.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        parts.forEach { (d, col) ->
            Box(Modifier.weight(d.seconds.toFloat() / total).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(col))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Legend("Deep", DEEP, n.deep); Legend("Core", LIGHT, n.light + n.other); Legend("REM", REM, n.rem); Legend("Awake", AWAKE, n.awake)
    }
}

@Composable
private fun Legend(name: String, color: Color, d: Duration) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(4.dp))
            Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(hm(d), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Seven nights as vertical bars, like the Health app's sleep chart. */
@Composable
private fun NightsChart(nights: List<RingSync.Night>) {
    val c = MaterialTheme.colorScheme
    val ordered = nights.sortedBy { it.end }
    val longest = ordered.maxOf { it.asleep.seconds }.coerceAtLeast(1)
    val avg = Duration.ofSeconds(ordered.sumOf { it.asleep.seconds } / ordered.size)
    val day = java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault())
    Column {
        Text("Average", style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
        Text(hm(avg), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
    }
    Row(Modifier.fillMaxWidth().height(130.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        ordered.forEach { n ->
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                Text(hm(n.asleep), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, maxLines = 1, fontSize = 10.sp)
                Spacer(Modifier.height(3.dp))
                Box(
                    Modifier.fillMaxWidth().fillMaxHeight(0.75f * n.asleep.seconds / longest)
                        .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp)).background(LIGHT),
                )
                Spacer(Modifier.height(4.dp))
                Text(day.format(Date(n.end.toEpochMilli())), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Workouts(workouts: List<RingSync.Workout>) {
    val c = MaterialTheme.colorScheme
    val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    Panel {
        workouts.forEachIndexed { i, w ->
            if (i > 0) Separator()
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(R.drawable.ic_walk, c.good)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(w.activity.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                    Text(df.format(Date(w.start.toEpochMilli())), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
                Text(hm(Duration.between(w.start, w.end)), style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun LastSync(r: SyncReport) {
    val c = MaterialTheme.colorScheme
    SectionTitle("Last sync")
    Panel {
        val rows = r.sent.entries.sortedByDescending { it.value }.map { "Sent" to it } +
            r.received.entries.sortedByDescending { it.value }.map { "Received" to it }
        rows.forEachIndexed { i, (dir, e) ->
            if (i > 0) Separator()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(SyncReport.NAMES[e.key] ?: e.key, style = MaterialTheme.typography.bodyLarge, color = c.onSurface,
                    modifier = Modifier.weight(1f))
                Text("$dir ${e.value}", style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun History(history: List<SyncReport>) {
    val c = MaterialTheme.colorScheme
    var showAll by remember { mutableStateOf(false) }
    SectionTitle("History")
    Panel {
        history.take(if (showAll) 30 else 5).forEachIndexed { i, r ->
            if (i > 0) Separator()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (r.ok) c.good else c.warn))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(r.summary, style = MaterialTheme.typography.bodyMedium, color = c.onSurface, maxLines = 2)
                    Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(r.time)),
                        style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
        }
        if (history.size > 5) {
            Separator()
            TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Show less" else "Show all") }
        }
    }
}

@Composable
private fun SamsungHealthHelp() {
    val ctx = LocalContext.current
    SectionTitle("Samsung Health")
    Panel {
        Text(
            "Samsung Health picks up sleep, heart rate, blood oxygen and workouts when you open it or pull down on its home screen. " +
                "Its step count only uses this phone and Galaxy wearables, so the ring's steps stay in Health Connect. " +
                "It doesn't take resting heart rate, breathing rate, HRV or temperature from other apps.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Separator()
        TextButton(onClick = { runCatching { ctx.startActivity(HealthConnectClient.getHealthConnectManageDataIntent(ctx)) } }) {
            Text("Open Health Connect settings")
        }
    }
}

/** Warns when the newest ring reading is old: RingConn hasn't synced with the ring lately. */
private fun staleWarning(s: RingSync.Summary?): String? {
    val newest = s?.heartRate?.time ?: return null
    if (Duration.between(newest, Instant.now()) < Duration.ofHours(6)) return null
    return "Newest ring data is from ${ago(newest.toEpochMilli())}. Open RingConn on the phone the ring is paired to " +
        "so it copies the ring's data into Health; Tandem picks it up within a minute."
}

private fun hm(d: Duration): String = if (d.toHours() > 0) "${d.toHours()}h ${d.toMinutes() % 60}m" else "${d.toMinutes()}m"

private fun ago(ms: Long): String =
    DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

@Composable
private fun PairIphoneDialog(ctx: Context, onDismiss: () -> Unit) {
    val qr = remember { Pairing.rawCode(ctx)?.let { qrBitmap(it, 720) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        title = { Text("Pair your iPhone") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Open Tandem on the iPhone, tap Scan and point it at this code.")
                if (qr != null) Image(
                    qr.asImageBitmap(), contentDescription = "Pairing code",
                    modifier = Modifier.size(260.dp).background(Color.White).padding(8.dp),
                ) else Text("Pair this phone with your home server first.")
            }
        },
    )
}

private fun qrBitmap(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(size * size) { i -> if (m[i % size, i / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}
