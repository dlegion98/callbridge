package com.dlegion.tandem

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Settings › Ring sync: turn it on, see the last sync, and pair the iPhone companion. */
@Composable
fun RingPanel(resumeTick: Int) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val status by RingSync.status.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var showQr by remember { mutableStateOf(false) }

    LaunchedEffect(resumeTick) { enabled = RingSync.hasPermissions(ctx) }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        enabled = it.containsAll(RingSync.PERMISSIONS - HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (enabled == true) { App.startBridge(ctx); RingSync.syncNow() }
    }

    Panel {
        Text("RingConn on both phones", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
        Text(
            "The ring pairs to one phone at a time. This shares its heart rate, SpO2, sleep, steps and more " +
                "between Health Connect here and Apple Health on the iPhone, through your home server.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
        )
        when {
            !RingSync.available(ctx) -> Text("Needs Health Connect.", color = c.bad, style = MaterialTheme.typography.labelLarge)
            Pairing.load(ctx) == null -> Text("Pair with your home server first.", color = c.warn, style = MaterialTheme.typography.labelLarge)
            enabled == false -> Button(onClick = { ask.launch(RingSync.PERMISSIONS) }) { Text("Turn on ring sync") }
            enabled == true -> {
                Text(status.ifEmpty { "Starting…" }, color = c.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { RingSync.syncNow() }) { Text("Sync now") }
                    OutlinedButton(onClick = { showQr = true }) { Text("Pair iPhone") }
                }
            }
        }
    }
    if (showQr) PairIphoneDialog(ctx) { showQr = false }
}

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
