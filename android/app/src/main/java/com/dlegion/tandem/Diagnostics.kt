package com.dlegion.tandem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Shown after Tandem crashed: one tap to share the report. */
@Composable
fun CrashBanner() {
    val ctx = LocalContext.current
    var crash by remember { mutableStateOf(CrashReporter.lastCrash()) }
    val text = crash ?: return
    val c = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = c.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Tandem stopped unexpectedly", style = MaterialTheme.typography.titleMedium, color = c.onErrorContainer)
            Text(
                text.lineSequence().drop(1).firstOrNull()?.trim() ?: "",
                style = MaterialTheme.typography.bodySmall, color = c.onErrorContainer, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                "Share the report so it can be fixed. It has the error and the app's own log, nothing else from your phone.",
                style = MaterialTheme.typography.bodySmall, color = c.onErrorContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { CrashReporter.share(ctx) }) { Text("Share report") }
                TextButton(onClick = { CrashReporter.dismissCrash(); crash = null }) { Text("Dismiss", color = c.onErrorContainer) }
            }
        }
    }
}

/** Settings › Help & diagnostics. */
@Composable
fun DiagnosticsPanel() {
    val ctx = LocalContext.current
    val crash = remember { CrashReporter.lastCrash() }
    Panel {
        Text("Something not working?", style = MaterialTheme.typography.bodyLarge)
        Text(
            if (crash != null) "Last crash: " + crash.substringBefore(" [") else "No crashes recorded.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Diagnostics include the app version, your phone model, connection status, recent errors and Tandem's own log.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = { CrashReporter.share(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("Share diagnostics") }
    }
}
