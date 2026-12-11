@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.dlegion.tandem

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallsScreen(
    number: String,
    onNumber: (String) -> Unit,
    wide: Boolean,
    onOpenSettings: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val state by Hub.client.state.collectAsStateWithLifecycle()
    val log by CallLog.entries.collectAsStateWithLifecycle()
    val canDial = state.link == Link.CONNECTED && state.phone != null
    var showPad by remember { mutableStateOf(number.isNotEmpty()) }
    var pendingDial by remember { mutableStateOf<String?>(null) }

    fun startCall(n: String) {
        Hub.client.dial(n)
        ctx.startSafely(Intent(ctx, CallActivity::class.java))
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val n = pendingDial
        pendingDial = null
        if (ok && n != null) startCall(n)
    }
    val dial: (String) -> Unit = { raw ->
        val n = raw.filter { it.isDigit() || it in "+*#" }
        when {
            n.isEmpty() -> {}
            !canDial -> Toast.makeText(
                ctx, "Calling out goes through your home server, with the iPhone in range of it", Toast.LENGTH_LONG,
            ).show()
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                pendingDial = n
                askMic.launch(Manifest.permission.RECORD_AUDIO)
            }
            else -> {
                showPad = false
                startCall(n)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            "Calls",
            actions = { if (log.isNotEmpty()) TextButton(onClick = { CallLog.clear() }) { Text("Clear") } },
            below = { Box(Modifier.horizontalScroll(rememberScrollState())) { ConnectionSummary() } },
        )
        CrashBanner()
        state.calls.firstOrNull()?.let { c -> OngoingCallBanner(c) }
        if (Pairing.load(ctx) == null && !Prefs.directMode(ctx)) WelcomeCard(onOpenSettings)

        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) { Recents(log, canDial, dial, onMessage) }
                Card(
                    modifier = Modifier.width(380.dp).fillMaxHeight().padding(12.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) { DialPanel(number, onNumber, canDial, dial) }
            }
        } else {
            Box(Modifier.fillMaxSize()) {
                Recents(log, canDial, dial, onMessage)
                ExtendedFloatingActionButton(
                    onClick = { showPad = true },
                    icon = { Icon(painterResource(R.drawable.ic_dialpad), null) },
                    text = { Text("Keypad") },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                )
            }
            if (showPad) {
                ModalBottomSheet(
                    onDismissRequest = { showPad = false },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) { DialPanel(number, onNumber, canDial, dial) }
            }
        }
    }
}

@Composable
private fun OngoingCallBanner(c: CallInfo) {
    val ctx = LocalContext.current
    Card(
        onClick = {
            ctx.startActivity(
                Intent(ctx, CallActivity::class.java).putExtra(CallActivity.EXTRA_ID, c.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_call), null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(BridgeService.displayName(ctx, c), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(
                    when {
                        c.isRinging -> "Incoming call"
                        c.isOutgoing -> "Calling…"
                        c.here -> "On this phone"
                        else -> "On your iPhone"
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Text("Open", color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** First run: pick how the phones will connect. */
@Composable
private fun WelcomeCard(onOpenSettings: () -> Unit) {
    val enableDirect = rememberDirectModeEnabler()
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Welcome to Tandem", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(
                "Get your iPhone's calls, texts and notifications here. How will you usually use it?",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Button(onClick = { enableDirect(true) }, modifier = Modifier.fillMaxWidth()) { Text("Both phones are with me") }
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) { Text("My iPhone stays at home (home server)") }
        }
    }
}

@Composable
private fun Recents(log: List<CallRecord>, canDial: Boolean, dial: (String) -> Unit, onMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    if (log.isEmpty()) {
        EmptyState(R.drawable.ic_call, "No calls yet", "Calls to your iPhone will show up here.")
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
        items(log, key = { it.id }) { r ->
            val name = Contacts.name(ctx, r.number) ?: r.name.ifBlank { r.number.ifBlank { "Unknown" } }
            val c = MaterialTheme.colorScheme
            val (icon, label, tint) = when (r.outcome) {
                "missed" -> Triple(R.drawable.ic_call_missed, "Missed", c.bad)
                "declined" -> Triple(R.drawable.ic_call_missed, "Declined", c.onSurfaceVariant)
                "outgoing" -> Triple(R.drawable.ic_call_out, "Outgoing", c.onSurfaceVariant)
                "ringing" -> Triple(R.drawable.ic_call_in, "Ringing", c.warn)
                "answered_iphone" -> Triple(R.drawable.ic_call_in, "Answered on iPhone", c.onSurfaceVariant)
                else -> Triple(R.drawable.ic_call_in, "Incoming", c.onSurfaceVariant)
            }
            Row(
                Modifier.fillMaxWidth()
                    .clickable(enabled = r.number.isNotBlank() && canDial) { dial(r.number) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(name)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (r.missed) c.bad else c.onSurface)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(icon), null, tint = tint, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        val dur = if (r.durationMs > 0) " · " + CallActivity.formatDuration(r.durationMs) else ""
                        Text("$label$dur · ${shortTime(r.time)}", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                    }
                }
                if (r.number.isNotBlank()) {
                    IconButton(onClick = { onMessage(Phone.key(r.number)) }) {
                        Icon(painterResource(R.drawable.ic_bubble), "Text", tint = c.onSurfaceVariant)
                    }
                    if (canDial) IconButton(onClick = { dial(r.number) }) {
                        Icon(painterResource(R.drawable.ic_call), "Call", tint = c.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun DialPanel(number: String, onNumber: (String) -> Unit, canDial: Boolean, dial: (String) -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        res.data?.data?.let { uri ->
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                ?.use { if (it.moveToFirst()) onNumber(it.getString(0).filter { ch -> ch.isDigit() || ch in "+*#" }) }
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val name = if (number.length >= 5) Contacts.name(ctx, number) else null
        Text(
            number.ifEmpty { "Enter a number" },
            fontSize = if (number.length > 13) 28.sp else 34.sp,
            color = if (number.isEmpty()) c.onSurfaceVariant else c.onSurface,
            textAlign = TextAlign.Center, maxLines = 1,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(name ?: " ", style = MaterialTheme.typography.bodyMedium, color = c.primary)
        Spacer(Modifier.height(12.dp))
        Keypad(onKey = { onNumber(number + it) }, onLongZero = { onNumber("$number+") })
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                try { pickContact.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) } catch (e: Exception) { CrashReporter.record(e, false) }
            }, modifier = Modifier.size(56.dp)) { Icon(painterResource(R.drawable.ic_person), "Contacts", tint = c.onSurfaceVariant) }
            RoundAction("Call", if (canDial) Green else c.outline) { dial(number) }
            IconButton(onClick = { onNumber(number.dropLast(1)) }, modifier = Modifier.size(56.dp)) {
                Icon(painterResource(R.drawable.ic_backspace), "Delete", tint = c.onSurfaceVariant)
            }
        }
        if (!canDial) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Calling out needs the home server with your iPhone in range. In direct mode, incoming calls still ring here.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
