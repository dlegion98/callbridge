package com.dlegion.callbridge

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** "Ring sync" card on the home screen: one button to turn it on, then status, sync and iPhone pairing. */
@Composable
fun RingCard(resumeTick: Int) {
    val ctx = LocalContext.current
    val status by RingSync.status.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var showQr by remember { mutableStateOf(false) }

    LaunchedEffect(resumeTick) { enabled = RingSync.hasPermissions(ctx) }
    val permLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        enabled = it.containsAll(RingSync.PERMISSIONS - androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (enabled == true) RingSync.syncNow()
    }

    if (!RingSync.available(ctx)) return
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2026)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ring sync", fontWeight = FontWeight.SemiBold, color = Color.White)
            when (enabled) {
                null -> {}
                false -> {
                    Text("Share your RingConn data between this phone and your iPhone.", color = Color(0xFFB0B8BF), fontSize = 14.sp)
                    Button(onClick = { permLauncher.launch(RingSync.PERMISSIONS) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Turn on ring sync")
                    }
                }
                true -> {
                    Text(status.ifEmpty { "Waiting for the home server…" }, color = Color(0xFFB0B8BF), fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { RingSync.syncNow() }) { Text("Sync now") }
                        OutlinedButton(onClick = { showQr = true }) { Text("Pair iPhone") }
                    }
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
                ) else Text("Pair this phone with your server first.")
            }
        },
    )
}

private fun qrBitmap(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(size * size) { i -> if (m[i % size, i / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}
