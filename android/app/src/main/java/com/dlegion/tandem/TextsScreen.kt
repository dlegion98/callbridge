package com.dlegion.tandem

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class Conversation(val thread: String, val number: String, val title: String, val last: TextMessage, val unread: Int)

fun conversations(ctx: Context, all: List<TextMessage>): List<Conversation> =
    all.groupBy { it.thread }.map { (thread, msgs) ->
        val last = msgs.maxBy { it.time }
        val named = msgs.firstOrNull { it.incoming && it.name.isNotBlank() }?.name
        val number = msgs.firstOrNull { it.number.isNotBlank() }?.number ?: thread
        Conversation(thread, number, Contacts.name(ctx, number) ?: named ?: number, last, msgs.count { it.incoming && !it.read })
    }.sortedByDescending { it.last.time }

fun shortTime(t: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = t }
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    now.add(Calendar.DAY_OF_YEAR, -1)
    val yesterday = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    return when {
        sameDay -> SimpleDateFormat("HH:mm", Locale.UK).format(Date(t))
        yesterday -> "Yesterday"
        else -> SimpleDateFormat("d MMM", Locale.UK).format(Date(t))
    }
}

/**
 * Texts tab. On the Fold's inner screen the conversation list and the open conversation
 * sit side by side; on the cover screen they take turns.
 */
@Composable
fun TextsScreen(selected: String?, onSelect: (String?) -> Unit) {
    val ctx = LocalContext.current
    val all by Hub.client.messages.collectAsStateWithLifecycle()
    val state by Hub.client.state.collectAsStateWithLifecycle()
    val direct by Hub.direct.status.collectAsStateWithLifecycle()
    val convos = remember(all) { conversations(ctx, all) }
    var composing by remember { mutableStateOf(false) }
    var extraNumbers by remember { mutableStateOf(mapOf<String, String>()) } // new threads with no messages yet
    val canSend = state.messagesUp

    if (composing) NewTextDialog(onDismiss = { composing = false }) { number ->
        composing = false
        val key = Phone.key(number)
        extraNumbers = extraNumbers + (key to Phone.normalise(number))
        onSelect(key)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val numberFor: (String) -> String = { t -> convos.firstOrNull { it.thread == t }?.number ?: extraNumbers[t] ?: t }
        val subtitle = when {
            canSend -> "Synced with your iPhone"
            direct == DirectLink.Status.CONNECTED -> "Direct mode: new texts arrive as notifications. Replies need the home server."
            else -> "iPhone texts not connected"
        }
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(360.dp).fillMaxHeight()) {
                    ConversationList(convos, selected, subtitle, canSend, onSelect) { composing = true }
                }
                Surface(Modifier.weight(1f).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(topStart = 28.dp)) {
                    if (selected != null) ThreadView(selected, numberFor(selected), all, canSend, onBack = null)
                    else EmptyState(R.drawable.ic_bubble, "Pick a conversation", "Your iPhone's texts appear on the left.")
                }
            }
        } else if (selected != null) {
            BackHandler { onSelect(null) }
            ThreadView(selected, numberFor(selected), all, canSend, onBack = { onSelect(null) })
        } else {
            ConversationList(convos, null, subtitle, canSend, onSelect) { composing = true }
        }
    }
}

@Composable
private fun ConversationList(
    convos: List<Conversation>, selected: String?, subtitle: String, canSend: Boolean,
    onSelect: (String) -> Unit, onNew: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val shown = if (query.isBlank()) convos else convos.filter {
        it.title.contains(query, true) || it.number.contains(query) || it.last.text.contains(query, true)
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader(
                "Texts",
                actions = { TextButton(onClick = { Hub.client.refreshMessages() }) { Text("Refresh") } },
                below = { Text(subtitle, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant) },
            )
            if (convos.isNotEmpty()) {
                TextField(
                    value = query, onValueChange = { query = it },
                    placeholder = { Text("Search texts") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                    singleLine = true,
                    shape = CircleShape,
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                        focusedContainerColor = c.surfaceContainerHigh, unfocusedContainerColor = c.surfaceContainerHigh,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (convos.isEmpty()) {
                EmptyState(
                    R.drawable.ic_bubble, "No texts yet",
                    "With the home server, texts sync here once the iPhone shares them " +
                        "(iPhone: Settings › Bluetooth › Tandem › Show Notifications).",
                )
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                items(shown, key = { it.thread }) { cv ->
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .background(if (cv.thread == selected) c.secondaryContainer else Color.Transparent, RoundedCornerShape(20.dp))
                            .clickable { onSelect(cv.thread) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Avatar(cv.title)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    cv.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (cv.unread > 0) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f),
                                )
                                Text(shortTime(cv.last.time), style = MaterialTheme.typography.bodySmall,
                                    color = if (cv.unread > 0) c.primary else c.onSurfaceVariant)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    (if (cv.last.incoming) "" else "You: ") + cv.last.text,
                                    style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = if (cv.unread > 0) c.onSurface else c.onSurfaceVariant, modifier = Modifier.weight(1f),
                                )
                                if (cv.unread > 0) {
                                    Spacer(Modifier.width(8.dp))
                                    Box(Modifier.size(10.dp).background(c.primary, CircleShape))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (canSend) ExtendedFloatingActionButton(
            onClick = onNew,
            icon = { Icon(painterResource(R.drawable.ic_edit), null) },
            text = { Text("New text") },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        )
    }
}

@Composable
private fun ThreadView(thread: String, number: String, all: List<TextMessage>, canSend: Boolean, onBack: (() -> Unit)?) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val msgs = remember(all, thread) { all.filter { it.thread == thread }.sortedByDescending { it.time } }
    val title = Contacts.name(ctx, number) ?: msgs.firstOrNull { it.incoming && it.name.isNotBlank() }?.name ?: number
    var draft by remember(thread) { mutableStateOf("") }

    DisposableEffect(thread) {
        MainActivity.openThread = thread
        onDispose { if (MainActivity.openThread == thread) MainActivity.openThread = null }
    }
    // Opening a conversation reads it, here and on the iPhone.
    LaunchedEffect(thread, msgs.size) {
        msgs.filter { it.incoming && !it.read }.forEach { Hub.client.markRead(it.id) }
        Hub.mirror.clearThread(thread)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), "Back") }
            else Spacer(Modifier.width(8.dp))
            Avatar(title, size = 40)
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (title != number) Text(number, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(msgs, key = { it.id }) { m -> MessageBubble(m) }
        }
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.Bottom) {
            TextField(
                value = draft, onValueChange = { draft = it },
                placeholder = { Text(if (canSend) "Text from your iPhone" else "Replies need the home server") },
                enabled = canSend,
                shape = RoundedCornerShape(24.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    focusedContainerColor = c.surfaceContainerHigh, unfocusedContainerColor = c.surfaceContainerHigh,
                ),
                modifier = Modifier.weight(1f), maxLines = 5,
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                enabled = draft.isNotBlank() && canSend,
                onClick = {
                    Hub.client.sendText(number, draft.trim())
                    draft = ""
                },
                modifier = Modifier.size(52.dp),
            ) { Icon(painterResource(R.drawable.ic_send), "Send") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(m: TextMessage) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val bg = when {
        m.incoming -> c.surfaceContainerHighest
        m.failed -> c.errorContainer
        else -> c.primary
    }
    val fg = when {
        m.incoming -> c.onSurface
        m.failed -> c.onErrorContainer
        else -> c.onPrimary
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.incoming) Arrangement.Start else Arrangement.End) {
        Column(horizontalAlignment = if (m.incoming) Alignment.Start else Alignment.End) {
            Box(
                Modifier.widthIn(max = 320.dp)
                    .background(
                        bg,
                        RoundedCornerShape(
                            topStart = 20.dp, topEnd = 20.dp,
                            bottomStart = if (m.incoming) 6.dp else 20.dp, bottomEnd = if (m.incoming) 20.dp else 6.dp,
                        ),
                    )
                    .combinedClickable(
                        onClick = { if (m.failed) Hub.client.sendText(m.number, m.text) },
                        onLongClick = {
                            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Text", m.text))
                            Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
                        },
                    )
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) { Text(m.text, color = fg, style = MaterialTheme.typography.bodyLarge) }
            Text(
                when {
                    m.failed -> "Not sent – tap to retry"
                    m.pending -> "Sending…"
                    else -> shortTime(m.time)
                },
                color = if (m.failed) c.bad else c.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun NewTextDialog(onDismiss: () -> Unit, onStart: (String) -> Unit) {
    val ctx = LocalContext.current
    var number by remember { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        res.data?.data?.let { uri ->
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                ?.use { if (it.moveToFirst()) number = it.getString(0) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New text") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = number, onValueChange = { number = it }, label = { Text("Phone number") }, singleLine = true)
                OutlinedButton(onClick = {
                    try { pick.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) } catch (e: Exception) { CrashReporter.record(e, false) }
                }) {
                    Icon(painterResource(R.drawable.ic_person), null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Choose a contact")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = Phone.normalise(number).length >= 5, onClick = { onStart(number) }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
