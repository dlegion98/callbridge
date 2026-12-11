package com.dlegion.tandem

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val Muted = Color(0xFF8A939B)
private val Panel = Color(0xFF1A2026)
private val Bubble = Color(0xFF2A323A)
private val Mine = Color(0xFF1F6FEB)

data class Conversation(val thread: String, val number: String, val title: String, val last: TextMessage, val unread: Int)

fun conversations(ctx: Context, all: List<TextMessage>): List<Conversation> =
    all.groupBy { it.thread }.map { (thread, msgs) ->
        val last = msgs.maxBy { it.time }
        val named = msgs.firstOrNull { it.incoming && it.name.isNotBlank() }?.name
        val number = msgs.firstOrNull { it.number.isNotBlank() }?.number ?: thread
        Conversation(
            thread = thread,
            number = number,
            title = Contacts.name(ctx, number) ?: named ?: number,
            last = last,
            unread = msgs.count { it.incoming && !it.read },
        )
    }.sortedByDescending { it.last.time }

fun shortTime(t: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = t }
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    return SimpleDateFormat(if (sameDay) "HH:mm" else "d MMM", Locale.UK).format(Date(t))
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
    val convos = remember(all) { conversations(ctx, all) }
    var composing by remember { mutableStateOf(false) }
    var extraNumbers by remember { mutableStateOf(mapOf<String, String>()) } // new threads with no messages yet

    if (composing) NewTextDialog(onDismiss = { composing = false }) { number ->
        composing = false
        val key = Phone.key(number)
        extraNumbers = extraNumbers + (key to Phone.normalise(number))
        onSelect(key)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val numberFor: (String) -> String = { t -> convos.firstOrNull { it.thread == t }?.number ?: extraNumbers[t] ?: t }
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(340.dp).fillMaxHeight()) {
                    ConversationList(convos, selected, state.messagesUp, onSelect) { composing = true }
                }
                Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF12171B))) {
                    if (selected != null) ThreadView(selected, numberFor(selected), all, state.messagesUp, onBack = null)
                    else Text("Pick a conversation", color = Muted, modifier = Modifier.align(Alignment.Center))
                }
            }
        } else {
            if (selected != null) {
                BackHandler { onSelect(null) }
                ThreadView(selected, numberFor(selected), all, state.messagesUp, onBack = { onSelect(null) })
            } else {
                ConversationList(convos, null, state.messagesUp, onSelect) { composing = true }
            }
        }
    }
}

@Composable
private fun ConversationList(
    convos: List<Conversation>, selected: String?, linkUp: Boolean,
    onSelect: (String) -> Unit, onNew: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (linkUp) "Texts on your iPhone" else "iPhone texts not connected",
                color = if (linkUp) Muted else Color(0xFFFFC857), fontSize = 13.sp, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { Hub.client.refreshMessages() }) { Text("Refresh") }
            Button(onClick = onNew) { Text("New") }
        }
        if (convos.isEmpty()) {
            Text(
                "No texts yet. They'll appear here once your iPhone shares its messages with the server " +
                    "(on the iPhone: Settings › Bluetooth › Tandem › Show Notifications).",
                color = Muted, modifier = Modifier.padding(20.dp),
            )
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(convos, key = { it.thread }) { c ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (c.thread == selected) Panel else Color.Transparent)
                        .clickable { onSelect(c.thread) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(c.title)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row {
                            Text(
                                c.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (c.unread > 0) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f),
                            )
                            Text(shortTime(c.last.time), color = Muted, fontSize = 12.sp)
                        }
                        Text(
                            (if (c.last.incoming) "" else "You: ") + c.last.text,
                            color = if (c.unread > 0) Color.White else Muted, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, fontSize = 14.sp,
                        )
                    }
                    if (c.unread > 0) {
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.size(10.dp).background(Mine, CircleShape))
                    }
                }
                HorizontalDivider(color = Color(0xFF20272D))
            }
        }
    }
}

@Composable
fun Avatar(name: String) {
    Box(Modifier.size(42.dp).background(Color(0xFF34404A), CircleShape), contentAlignment = Alignment.Center) {
        Text(name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#", color = Color.White, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ThreadView(thread: String, number: String, all: List<TextMessage>, linkUp: Boolean, onBack: (() -> Unit)?) {
    val ctx = LocalContext.current
    val msgs = remember(all, thread) { all.filter { it.thread == thread }.sortedByDescending { it.time } }
    val title = Contacts.name(ctx, number) ?: msgs.firstOrNull { it.incoming && it.name.isNotBlank() }?.name ?: number
    var draft by remember(thread) { mutableStateOf("") }

    // Opening a conversation reads it, here and on the iPhone.
    DisposableEffect(thread) {
        MainActivity.openThread = thread
        onDispose { if (MainActivity.openThread == thread) MainActivity.openThread = null }
    }
    LaunchedEffect(thread, msgs.size) {
        msgs.filter { it.incoming && !it.read }.forEach { Hub.client.markRead(it.id) }
        Hub.mirror.clearThread(thread)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) TextButton(onClick = onBack) { Text("‹ Back") }
            Column(Modifier.padding(start = 8.dp)) {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                if (title != number) Text(number, color = Muted, fontSize = 12.sp)
            }
        }
        HorizontalDivider(color = Color(0xFF20272D))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(msgs, key = { it.id }) { m -> MessageBubble(m) }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft, onValueChange = { draft = it },
                placeholder = { Text(if (linkUp) "Text from your iPhone" else "iPhone texts not connected") },
                modifier = Modifier.weight(1f), maxLines = 5,
            )
            Spacer(Modifier.width(8.dp))
            Button(
                enabled = draft.isNotBlank() && linkUp,
                onClick = {
                    Hub.client.sendText(number, draft.trim())
                    draft = ""
                },
            ) { Text("Send") }
        }
    }
}

@Composable
private fun MessageBubble(m: TextMessage) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.incoming) Arrangement.Start else Arrangement.End) {
        Column(horizontalAlignment = if (m.incoming) Alignment.Start else Alignment.End) {
            Box(
                Modifier.widthIn(max = 300.dp)
                    .background(if (m.incoming) Bubble else if (m.failed) Color(0xFF6B2A2D) else Mine, RoundedCornerShape(16.dp))
                    .clickable(enabled = m.failed) { Hub.client.sendText(m.number, m.text) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) { Text(m.text, color = Color.White) }
            Text(
                when {
                    m.failed -> "Not sent – tap to retry"
                    m.pending -> "Sending…"
                    else -> shortTime(m.time)
                },
                color = if (m.failed) Color(0xFFFF8A80) else Muted, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun NewTextDialog(onDismiss: () -> Unit, onStart: (String) -> Unit) {
    var number by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New text") },
        text = {
            OutlinedTextField(value = number, onValueChange = { number = it }, label = { Text("Phone number") }, singleLine = true)
        },
        confirmButton = {
            TextButton(enabled = Phone.normalise(number).length >= 5, onClick = { onStart(number) }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
