package com.dlegion.tandem

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** "Tandem 0.1.6 – Check for updates / Update now", with download progress. */
@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val state by Updater.state.collectAsStateWithLifecycle()
    val canInstall = ctx.packageManager.canRequestPackageInstalls()

    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2026)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Tandem ${Updater.currentName(ctx)}", color = Color.White, fontWeight = FontWeight.SemiBold)
            val (line, color) = when (val s = state) {
                Updater.State.Idle -> "Updates install from your GitHub repo" to Color(0xFF8A939B)
                Updater.State.Checking -> "Checking…" to Color(0xFFB0B8BF)
                Updater.State.UpToDate -> "You're on the latest version" to Green
                is Updater.State.Available -> "Version ${s.release.name} is ready to install" to Color(0xFFFFC857)
                is Updater.State.Downloading -> "Downloading ${s.release.name}… ${s.percent}%" to Color(0xFFB0B8BF)
                is Updater.State.Installing ->
                    (if (s.withRoot) "Installing ${s.release.name}… the app will restart" else "Installing ${s.release.name}… confirm on the next screen") to Color(0xFFB0B8BF)
                is Updater.State.Failed -> s.message to Color(0xFFFF8A80)
            }
            Text(line, color = color, fontSize = 14.sp)
            (state as? Updater.State.Downloading)?.let {
                LinearProgressIndicator(progress = { it.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            when (state) {
                is Updater.State.Available -> Button(onClick = { Updater.update(ctx) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Update now")
                }
                is Updater.State.Downloading, is Updater.State.Installing, Updater.State.Checking -> {}
                else -> OutlinedButton(onClick = { Updater.check(ctx) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Check for updates")
                }
            }
            if (!canInstall) {
                Text(
                    "Without root, Android asks you to confirm each update. Allow Tandem to install apps first:",
                    color = Color(0xFF8A939B), fontSize = 13.sp,
                )
                OutlinedButton(onClick = {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }, modifier = Modifier.fillMaxWidth()) { Text("Allow installing updates") }
            }
        }
    }
}
