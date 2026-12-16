package com.dlegion.tandem

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import android.text.format.DateUtils
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Settings › Ring sync: status, today's ring data, last night, the last sync and history. */
@Composable
fun RingPanel(resumeTick: Int) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val history by RingSync.history.collectAsStateWithLifecycle()
    val syncing by RingSync.syncing.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var summary by remember { mutableStateOf<RingSync.Summary?>(null) }
    var showQr by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }
    var missingExtras by remember { mutableStateOf(false) }
    val last = history.firstOrNull()

    LaunchedEffect(resumeTick) {
        enabled = RingSync.hasPermissions(ctx)
        missingExtras = RingSync.missingExtras(ctx)
    }
    // Refresh today's numbers on open and after every sync.
    LaunchedEffect(resumeTick, last?.time, enabled) { if (enabled == true) summary = RingSync.summary(ctx) }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        enabled = it.containsAll(RingSync.PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND) ||
            enabled == true
        missingExtras = !it.containsAll(RingSync.PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (enabled == true) { App.startBridge(ctx); RingSync.syncNow() }
    }

    Panel {
        Text("RingConn on both phones", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
        when {
            !RingSync.available(ctx) -> Text("Needs Health Connect.", color = c.bad, style = MaterialTheme.typography.labelLarge)
            Pairing.load(ctx) == null -> Text("Pair with your home server first.", color = c.warn, style = MaterialTheme.typography.labelLarge)
            enabled == false -> {
                Text(
                    "The ring pairs to one phone at a time. This shares its heart rate, SpO2, sleep, steps and more " +
                        "between Health Connect here and Apple Health on the iPhone, through your home server.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                )
                Button(onClick = { ask.launch(RingSync.PERMISSIONS) }) { Text("Turn on ring sync") }
            }
            enabled == true -> {
                StatusLine(last, syncing)
                staleWarning(summary)?.let { Text(it, color = c.warn, style = MaterialTheme.typography.bodySmall) }
                if (missingExtras) {
                    Text("New: distance, temperature and workouts can sync too.", style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant)
                    Button(onClick = { ask.launch(RingSync.PERMISSIONS) }) { Text("Allow new data types") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { RingSync.syncNow() }, enabled = !syncing) { Text(if (syncing) "Syncing…" else "Sync now") }
                    OutlinedButton(onClick = { showQr = true }) { Text("Pair iPhone") }
                }
                Text(
                    "To see this in Samsung Health: Samsung Health › Settings › Health Connect, then let Samsung Health read " +
                        "steps, heart rate, sleep, blood oxygen and exercise. It doesn't import resting heart rate, breathing " +
                        "rate, HRV or temperature from other apps.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                )
                TextButton(onClick = {
                    runCatching { ctx.startActivity(HealthConnectClient.getHealthConnectManageDataIntent(ctx)) }
                }) { Text("Open Health Connect settings") }
            }
        }
    }

    if (enabled == true) {
        summary?.let { s ->
            Panel {
                Text("Today from your ring", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                if (s.isEmpty) Text("No ring data in Health Connect yet.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                s.heartRate?.let { Metric("Heart rate", "${it.value.toInt()} bpm", it.time) }
                s.restingHeartRate?.let { Metric("Resting heart rate", "${it.value.toInt()} bpm", it.time) }
                s.spo2?.let { Metric("Blood oxygen", "${it.value.roundToInt()}%", it.time) }
                s.hrv?.let { Metric("HRV", "${it.value.toInt()} ms", it.time) }
                s.stepsToday?.let { Metric("Steps today", "%,d".format(it), null) }
                s.distanceToday?.let { Metric("Distance today", if (it >= 1000) "%.2f km".format(it / 1000) else "${it.roundToInt()} m", null) }
                s.bodyTemperature?.let { Metric("Temperature", "%.1f °C".format(it.value), it.time) }
            }
            s.lastNight?.let { n -> Panel { SleepCard(n) } }
            if (s.nights.size > 1) Panel { NightsCard(s.nights) }
            if (s.workouts.isNotEmpty()) Panel {
                Text("Workouts this week", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                s.workouts.forEach { w ->
                    Metric(w.activity.replaceFirstChar { it.uppercase() },
                        hm(Duration.between(w.start, w.end)), null)
                    Text(df.format(Date(w.start.toEpochMilli())), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
                }
            }
        }
        if (last != null && last.ok && last.sentTotal + last.receivedTotal > 0) Panel {
            Text("Last sync", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            last.sent.entries.sortedByDescending { it.value }.forEach { Metric("Sent · ${SyncReport.NAMES[it.key] ?: it.key}", "${it.value}", null) }
            last.received.entries.sortedByDescending { it.value }.forEach { Metric("Received · ${SyncReport.NAMES[it.key] ?: it.key}", "${it.value}", null) }
        }
        if (history.isNotEmpty()) Panel {
            Text("History", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            history.take(if (showAll) 30 else 5).forEach { r ->
                Column {
                    Text(
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.time)),
                        style = MaterialTheme.typography.labelLarge, color = if (r.ok) c.onSurface else c.warn,
                    )
                    Text(r.summary, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
            if (history.size > 5) TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Show less" else "Show all") }
        }
    }
    if (showQr) PairIphoneDialog(ctx) { showQr = false }
}

/** Warns when the newest ring reading is old: RingConn hasn't synced with the ring lately. */
private fun staleWarning(s: RingSync.Summary?): String? {
    val newest = s?.heartRate?.time ?: return null
    if (Duration.between(newest, Instant.now()) < Duration.ofHours(6)) return null
    return "Newest ring data is from ${ago(newest.toEpochMilli())}. Open RingConn on the phone the ring is paired to, " +
        "so it copies the ring's data into Health; Tandem picks it up within a minute."
}

@Composable
private fun NightsCard(nights: List<RingSync.Night>) {
    val c = MaterialTheme.colorScheme
    val longest = nights.maxOf { it.asleep.seconds }.coerceAtLeast(1)
    val day = java.text.SimpleDateFormat("EEE d", java.util.Locale.getDefault())
    Text("Last 7 nights", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
    nights.forEach { n ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(day.format(Date(n.end.toEpochMilli())), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurface)
            Box(Modifier.weight(1f).height(10.dp)) {
                Box(Modifier.fillMaxWidth(n.asleep.seconds.toFloat() / longest).fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp)).background(DEEP))
            }
            Text(hm(n.asleep), Modifier.width(64.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurface,
                textAlign = TextAlign.End)
        }
    }
    val avg = Duration.ofSeconds(nights.sumOf { it.asleep.seconds } / nights.size)
    Row(Modifier.fillMaxWidth()) {
        Text("Average", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        Text(hm(avg), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
    }
}

@Composable
private fun StatusLine(last: SyncReport?, syncing: Boolean) {
    val c = MaterialTheme.colorScheme
    val (title, detail, color) = when {
        last == null -> Triple(if (syncing) "Syncing…" else "Not synced yet", "", c.onSurfaceVariant)
        last.ok -> Triple(
            "Synced ${ago(last.time)}" + (last.route?.let { " via $it" } ?: ""),
            if (last.ringHere) "Ring data on this phone is being shared with the iPhone."
            else "No RingConn data on this phone; receiving from the iPhone.",
            c.good,
        )
        else -> Triple("Last sync failed ${ago(last.time)}", last.error.orEmpty(), c.warn)
    }
    Text(title, color = color, style = MaterialTheme.typography.labelLarge)
    if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
    Text("Syncs every minute while Tandem is open.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
}

@Composable
private fun Metric(label: String, value: String, time: Instant?) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.onSurface)
        Column(horizontalAlignment = Alignment.End) {
            Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = c.onSurface)
            if (time != null) Text(ago(time.toEpochMilli()), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
        }
    }
}

private val DEEP = Color(0xFF5C6BC0)
private val LIGHT = Color(0xFF42A5F5)
private val REM = Color(0xFF26C6DA)
private val AWAKE = Color(0xFFFFA726)

@Composable
private fun SleepCard(n: RingSync.Night) {
    val c = MaterialTheme.colorScheme
    val tf = DateFormat.getTimeInstance(DateFormat.SHORT)
    Row(Modifier.fillMaxWidth()) {
        Text("Last night", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
        Text(hm(n.asleep), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = c.onSurface)
    }
    val parts = listOf(n.deep to DEEP, (n.light + n.other) to LIGHT, n.rem to REM, n.awake to AWAKE).filter { !it.first.isZero }
    val total = parts.sumOf { it.first.seconds }.coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().height(12.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        parts.forEach { (d, col) ->
            Box(Modifier.weight(d.seconds.toFloat() / total).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(col))
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Legend("Deep", DEEP, n.deep); Legend("Light", LIGHT, n.light + n.other); Legend("REM", REM, n.rem); Legend("Awake", AWAKE, n.awake)
    }
    Text("${tf.format(Date(n.start.toEpochMilli()))} – ${tf.format(Date(n.end.toEpochMilli()))}",
        style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
}

@Composable
private fun Legend(name: String, color: Color, d: Duration) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text("$name ${hm(d)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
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
