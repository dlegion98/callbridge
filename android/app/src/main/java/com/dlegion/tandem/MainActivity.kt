package com.dlegion.tandem

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : ComponentActivity() {
    private var number by mutableStateOf("")
    private var resumeTick by mutableIntStateOf(0)
    private var tab by mutableIntStateOf(TAB_CALLS)
    private var thread by mutableStateOf<String?>(null)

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
        openThread = if (tab == TAB_TEXTS) thread else null
        thread?.let { Hub.mirror.clearThread(it) }
    }

    override fun onPause() {
        openThread = null
        super.onPause()
    }

    private fun takeIntent(intent: Intent?) {
        intent ?: return
        if (intent.getBooleanExtra(EXTRA_UPDATE, false)) {
            intent.removeExtra(EXTRA_UPDATE)
            tab = TAB_CALLS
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

    @Composable
    private fun Root() {
        val state by Hub.client.state.collectAsStateWithLifecycle()
        val messages by Hub.client.messages.collectAsStateWithLifecycle()
        val unread = messages.count { it.incoming && !it.read }
        val shown = tab

        Surface(Modifier.fillMaxSize(), color = Color(0xFF0E1215)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Box(Modifier.weight(1f)) {
                    when (shown) {
                        TAB_TEXTS -> TextsScreen(thread) { thread = it }
                        TAB_ALERTS -> AlertsScreen()
                        else -> Home()
                    }
                }
                NavigationBar(containerColor = Color(0xFF151A1F)) {
                    NavTab("Calls", R.drawable.ic_call, shown == TAB_CALLS, 0) { tab = TAB_CALLS }
                    NavTab("Texts", R.drawable.ic_bubble, shown == TAB_TEXTS, unread) { tab = TAB_TEXTS }
                    NavTab("Alerts", R.drawable.ic_bell, shown == TAB_ALERTS, 0) { tab = TAB_ALERTS }
                }
            }
        }
    }

    @Composable
    private fun RowScope.NavTab(label: String, icon: Int, selected: Boolean, badge: Int, onClick: () -> Unit) {
        NavigationBarItem(
            selected = selected,
            onClick = onClick,
            icon = {
                BadgedBox(badge = { if (badge > 0) Badge { Text(if (badge > 99) "99+" else "$badge") } }) {
                    Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(22.dp))
                }
            },
            label = { Text(label) },
        )
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun savePairing(code: String): Boolean {
        if (Pairing.parse(code) == null) {
            Toast.makeText(this, "That isn't a valid Tandem pairing code", Toast.LENGTH_LONG).show()
            return false
        }
        Pairing.save(this, code)
        App.startBridge(this)
        BridgeService.reload(this)
        Toast.makeText(this, "Paired – connecting to your server", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun placeCall() {
        val n = number.trim()
        if (n.isEmpty()) return
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(this, "Allow the microphone first", Toast.LENGTH_SHORT).show()
            return
        }
        Hub.client.dial(n)
        startActivity(Intent(this, CallActivity::class.java))
    }

    @SuppressLint("BatteryLife")
    @Composable
    private fun Home() {
        val state by Hub.client.state.collectAsStateWithLifecycle()
        @Suppress("UNUSED_VARIABLE") val tick = resumeTick // re-check permissions when coming back
        var code by remember { mutableStateOf("") }

        val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            resumeTick++
        }
        val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            res.data?.data?.let { uri ->
                contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                    ?.use { if (it.moveToFirst()) number = it.getString(0).filter { c -> c.isDigit() || c in "+*#" } }
            }
        }

        val missingPerms = buildList {
            if (!granted(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
            if (!granted(Manifest.permission.READ_CONTACTS)) add(Manifest.permission.READ_CONTACTS)
        }
        val nm = getSystemService(NotificationManager::class.java)
        val fullScreenOk = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()
        val batteryOk = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val paired = state.link != Link.NOT_PAIRED || Pairing.load(this) != null

        Surface(Modifier.fillMaxSize(), color = Color(0xFF0E1215)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("Tandem", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)

                // ---- status ----
                StatusCard(state)

                // ---- a call in progress ----
                state.calls.firstOrNull()?.let { c ->
                    Button(
                        onClick = { startActivity(Intent(this@MainActivity, CallActivity::class.java).putExtra(CallActivity.EXTRA_ID, c.id)) },
                        colors = ButtonDefaults.buttonColors(containerColor = Green),
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    ) { Text("Call with ${BridgeService.displayName(this@MainActivity, c)} – open") }
                }

                // ---- setup checklist ----
                if (missingPerms.isNotEmpty() || !fullScreenOk || !batteryOk) {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2312)), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Finish setup", fontWeight = FontWeight.SemiBold, color = Color(0xFFFFD27A))
                            if (missingPerms.isNotEmpty()) OutlinedButton(onClick = { permLauncher.launch(missingPerms.toTypedArray()) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Allow microphone, notifications & contacts")
                            }
                            if (!fullScreenOk) OutlinedButton(onClick = {
                                startActivity(Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", Uri.parse("package:$packageName")))
                            }, modifier = Modifier.fillMaxWidth()) { Text("Allow full-screen incoming calls") }
                            if (!batteryOk) OutlinedButton(onClick = {
                                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                            }, modifier = Modifier.fillMaxWidth()) { Text("Let it run in the background") }
                        }
                    }
                }

                // ---- pairing ----
                if (!paired) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Pair with your home server", fontWeight = FontWeight.SemiBold)
                            Text(
                                "For when your iPhone is at home. If both phones are with you, use “Connect directly to my iPhone” in the Alerts tab instead.",
                                fontSize = 13.sp, color = Color(0xFFB0B8BF),
                            )
                            Text(
                                "Open the Tandem container's logs on ZimaOS (or run tandem-pair in it), then scan the QR code or paste the code.",
                                fontSize = 14.sp,
                            )
                            Button(onClick = {
                                GmsBarcodeScanning.getClient(this@MainActivity).startScan()
                                    .addOnSuccessListener { b -> b.rawValue?.let { savePairing(it) } }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Scan QR code") }
                            OutlinedTextField(
                                value = code, onValueChange = { code = it },
                                label = { Text("Pairing code") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.let { code = it.toString() }
                                }) { Text("Paste") }
                                Button(onClick = { if (savePairing(code)) code = "" }) { Text("Save") }
                            }
                        }
                    }
                    UpdateCard()
                } else {
                    // ---- dialer ----
                    Text(
                        number.ifEmpty { "Enter a number" },
                        fontSize = if (number.length > 13) 26.sp else 32.sp,
                        color = if (number.isEmpty()) Color(0xFF6B757E) else Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                    Keypad(onKey = { number += it }, onLongZero = { number += "+" })
                    Row(
                        Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = {
                            pickContact.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
                        }) { Text("Contacts") }
                        RoundAction("Call", Green) { placeCall() }
                        TextButton(onClick = { number = number.dropLast(1) }) { Text("Delete") }
                    }
                    Spacer(Modifier.height(12.dp))
                    UpdateCard()
                    TextButton(onClick = {
                        Pairing.clear(this@MainActivity)
                        BridgeService.reload(this@MainActivity)
                        resumeTick++
                    }) { Text("Unpair from server", color = Color(0xFF8A939B)) }
                }
            }
        }
    }

    @Composable
    private fun StatusCard(s: BridgeState) {
        val (serverText, serverColor) = when (s.link) {
            Link.NOT_PAIRED -> "Not paired" to Color(0xFF8A939B)
            Link.CONNECTING -> "Connecting${s.host?.let { " to $it" } ?: ""}…" to Color(0xFFFFC857)
            Link.CONNECTED -> "Connected${s.host?.let { " via $it" } ?: ""}" to Green
        }
        val (phoneText, phoneColor) = when {
            s.link != Link.CONNECTED -> "Unknown" to Color(0xFF8A939B)
            s.phone != null -> "${s.phone} connected" to Green
            else -> "Not connected to the server (out of Bluetooth range?)" to Red
        }
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2026)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row { Text("Home server: ", color = Color(0xFFB0B8BF)); Text(serverText, color = serverColor) }
                Row { Text("iPhone calls: ", color = Color(0xFFB0B8BF)); Text(phoneText, color = phoneColor) }
                if (s.link == Link.CONNECTED) {
                    Row {
                        Text("Texts: ", color = Color(0xFFB0B8BF))
                        Text(if (s.messagesUp) "Connected" else "Not connected", color = if (s.messagesUp) Green else Color(0xFF8A939B))
                    }
                    Row {
                        Text("Notifications: ", color = Color(0xFFB0B8BF))
                        Text(if (s.notificationsUp) "Connected" else "Not connected", color = if (s.notificationsUp) Green else Color(0xFF8A939B))
                    }
                }
                s.error?.let {
                    Text(it, color = Color(0xFFFF8A80), fontSize = 13.sp)
                }
            }
        }
    }

    companion object {
        const val TAB_CALLS = 0
        const val TAB_TEXTS = 1
        const val TAB_ALERTS = 2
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
