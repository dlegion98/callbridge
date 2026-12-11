package com.dlegion.tandem

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** "Tandem 0.1.6 – Check for updates / Update now", with download progress. */
@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val state by Updater.state.collectAsStateWithLifecycle()
    val canInstall = ctx.packageManager.canRequestPackageInstalls()
    val c = MaterialTheme.colorScheme

    Panel {
        Text("Version ${Updater.currentName(ctx)}", style = MaterialTheme.typography.bodyLarge)
        val (line, colour) = when (val s = state) {
            Updater.State.Idle -> "Updates come from your GitHub repo" to c.onSurfaceVariant
            Updater.State.Checking -> "Checking…" to c.onSurfaceVariant
            Updater.State.UpToDate -> "You're on the latest version" to c.good
            is Updater.State.Available -> "Version ${s.release.name} is ready to install" to c.warn
            is Updater.State.Downloading -> "Downloading ${s.release.name}… ${s.percent}%" to c.onSurfaceVariant
            is Updater.State.Installing ->
                (if (s.withRoot) "Installing ${s.release.name}… the app will restart" else "Installing ${s.release.name}… confirm on the next screen") to c.onSurfaceVariant
            is Updater.State.Failed -> s.message to c.bad
        }
        Text(line, color = colour, style = MaterialTheme.typography.bodyMedium)
        (state as? Updater.State.Downloading)?.let {
            LinearProgressIndicator(progress = { it.percent / 100f }, modifier = Modifier.fillMaxWidth())
        }
        when (state) {
            is Updater.State.Available -> Button(onClick = { Updater.update(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("Update now") }
            is Updater.State.Downloading, is Updater.State.Installing, Updater.State.Checking -> {}
            else -> OutlinedButton(onClick = { Updater.check(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("Check for updates") }
        }
        if (!canInstall) {
            Text(
                "Without root, Android asks you to confirm each update. Allow Tandem to install apps first:",
                color = c.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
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
