package org.sysreplace.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import android.provider.Telephony
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ConversationList(version: Int, query: String, onOpen: (Conversation) -> Unit) {
    val ctx = LocalContext.current
    val all by produceState<List<Conversation>?>(null, version) {
        value = withContext(Dispatchers.IO) { Messages.conversations(ctx).also { l -> l.take(60).forEach { displayName(ctx, it.addresses) } } }
    }
    val list = all ?: return
    val q = query.trim().lowercase()
    val shown = if (q.isEmpty()) list else list.filter { displayName(ctx, it.addresses).lowercase().contains(q) || it.snippet.lowercase().contains(q) }
    if (shown.isEmpty()) return Empty(if (list.isEmpty()) "No messages yet" else "Nothing found")
    var delete by remember { mutableStateOf<Conversation?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(shown, key = { it.id }) { c -> ConversationRow(c, { onOpen(c) }, { delete = c }) }
    }
    delete?.let { c ->
        AlertDialog(onDismissRequest = { delete = null }, title = { Text("Delete this conversation?") },
            text = { Text("All messages with ${displayName(ctx, c.addresses)} are deleted. This can't be undone.") },
            confirmButton = { TextButton(onClick = { Messages.deleteThread(ctx, c.id); delete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(c: Conversation, onClick: () -> Unit, onLong: () -> Unit) {
    val ctx = LocalContext.current
    val name = remember(c.addresses) { displayName(ctx, c.addresses) }
    val weight = if (c.unread) FontWeight.Bold else FontWeight.Normal
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLong).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Avatar(name)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(c.snippet.ifBlank { "Picture" }, style = MaterialTheme.typography.bodyMedium, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (c.unread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(whenText(ctx, c.date), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (c.unread) Box(Modifier.padding(top = 6.dp).size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ConversationScreen(threadId: Long, addresses: List<String>, version: Int, draft: String, onBack: () -> Unit, onContact: (Long) -> Unit) {
    val ctx = LocalContext.current
    val name = remember(addresses) { displayName(ctx, addresses) }
    // The chat counts as open only while the app is on screen: texts arriving in the background still notify.
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var started by remember { mutableStateOf(false) }
    DisposableEffect(threadId, owner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> { started = true; MainActivity.openThread = threadId; Notify.cancelMessage(ctx, threadId) }
                Lifecycle.Event.ON_STOP -> { started = false; MainActivity.openThread = null }
                else -> {}
            }
        }
        owner.lifecycle.addObserver(obs) // replays ON_START when already started
        onDispose { owner.lifecycle.removeObserver(obs); started = false; MainActivity.openThread = null }
    }
    val messages by produceState<List<Message>>(emptyList(), threadId, version, started) {
        // Marked read only when seen.
        value = withContext(Dispatchers.IO) { if (started) Messages.markRead(ctx, threadId); Messages.thread(ctx, threadId) }
    }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) { if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex) }
    var text by rememberSaveable(threadId) { mutableStateOf(draft) }
    var menu by remember { mutableStateOf<Message?>(null) }
    val canSend = Sms.isDefault(ctx)
    Scaffold(topBar = {
        TopAppBar(title = {
            Column(Modifier.clickable { if (addresses.size == 1) Contacts.idOf(ctx, addresses[0])?.let(onContact) }) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (addresses.size == 1 && Contacts.nameOf(ctx, addresses[0]) != null)
                    Text(formatNumber(addresses[0]), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { if (addresses.size == 1) IconButton(onClick = { placeCall(ctx, addresses[0]) }) { Icon(Icons.Filled.Call, "Call") } })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(messages, key = { (if (it.mms) "m" else "s") + it.id }) { m ->
                    Bubble(m, addresses.size > 1, Modifier.combinedClickable(onClick = { if (m.box == Telephony.Sms.MESSAGE_TYPE_FAILED) Sms.retry(ctx, m) }, onLongClick = { menu = m }))
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp).navigationBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(text, { text = it }, Modifier.weight(1f).heightIn(max = 160.dp), enabled = canSend,
                    placeholder = { Text(if (canSend) "Message" else "Set Phone as the default SMS app to send") }, shape = RoundedCornerShape(24.dp),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, keyboardType = KeyboardType.Text))
                FilledIconButton(onClick = {
                    // Saving and sending touch the message database: off the main thread.
                    val body = text.trim(); text = ""
                    scope.launch(Dispatchers.IO) { Sms.send(ctx.applicationContext, addresses, body) }
                }, enabled = canSend && text.isNotBlank(),
                    modifier = Modifier.padding(start = 8.dp).size(52.dp)) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
            if (text.length > 60) {
                val parts = remember(text) { runCatching { Sms.manager(ctx).divideMessage(text).size }.getOrDefault(1) }
                Text("${text.length} characters · $parts SMS", Modifier.padding(start = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    menu?.let { m ->
        AlertDialog(onDismissRequest = { menu = null }, text = {
            Column {
                MenuRow("Copy text") {
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("message", m.body)); menu = null
                }
                if (m.box == Telephony.Sms.MESSAGE_TYPE_FAILED) MenuRow("Send again") { Sms.retry(ctx, m); menu = null }
                MenuRow("Delete message") { Messages.deleteMessage(ctx, m); menu = null }
            }
        }, confirmButton = { TextButton(onClick = { menu = null }) { Text("Close") } })
    }
}

@Composable
private fun Bubble(m: Message, group: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val mine = !m.incoming
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        if (group && !mine) Text(remember(m.address) { Contacts.nameOf(ctx, m.address) ?: formatNumber(m.address) },
            style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, bottom = 2.dp))
        Column(modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(20.dp)).background(if (mine) cs.primary else cs.surfaceVariant).padding(horizontal = 14.dp, vertical = 9.dp)) {
            m.images.forEach { uri ->
                val bmp by produceState(mmsImages.get(uri), uri) {
                    if (value == null) value = withContext(Dispatchers.IO) { loadPicture(ctx, uri)?.also { mmsImages.put(uri, it) } }
                }
                bmp?.let { Image(it, "Picture", Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.FillWidth) }
            }
            if (m.body.isNotEmpty()) Text(m.body, color = if (mine) cs.onPrimary else cs.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
        }
        val status = when (m.box) {
            Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> "Sending…"
            Telephony.Sms.MESSAGE_TYPE_FAILED -> "Not sent · tap to try again"
            else -> whenText(ctx, m.date)
        }
        Text(status, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            color = if (m.box == Telephony.Sms.MESSAGE_TYPE_FAILED) cs.error else cs.onSurfaceVariant)
    }
}

/** Pick who to write to: contacts or a typed number. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessage(version: Int, onBack: () -> Unit, onStart: (List<String>) -> Unit) {
    val ctx = LocalContext.current
    val contacts by produceState(emptyList<Contact>(), version) { value = withContext(Dispatchers.IO) { Contacts.all(ctx).filter { it.numbers.isNotEmpty() } } }
    var query by remember { mutableStateOf("") }
    val chosen = remember { mutableStateListOf<String>() }
    Scaffold(topBar = {
        TopAppBar(title = { Text("New message") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { TextButton(enabled = chosen.isNotEmpty() || query.any(Char::isDigit), onClick = {
                onStart((chosen + listOfNotNull(query.trim().takeIf { q -> q.any(Char::isDigit) && q.none(Char::isLetter) })).distinct())
            }) { Text("Next") } })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (chosen.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text("To: " + displayName(ctx, chosen), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                IconButton(onClick = { chosen.clear() }) { Icon(Icons.Filled.Delete, "Clear") }
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
                placeholder = { Text("Name or number") })
            val q = query.trim().lowercase()
            LazyColumn(Modifier.weight(1f)) {
                items(contacts.flatMap { c -> c.numbers.map { c to it } }.filter { (c, n) -> q.isEmpty() || c.name.lowercase().contains(q) || n.number.contains(q) },
                    key = { "${it.first.id}:${it.second.number}" }) { (c, n) ->
                    Row(Modifier.fillMaxWidth().clickable {
                        if (chosen.none { sameNumber(it, n.number) }) chosen += n.number; query = ""
                    }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(c.name, 40.dp, c.photo)
                        Column(Modifier.padding(start = 14.dp)) {
                            Text(c.name, style = MaterialTheme.typography.titleMedium)
                            Text("${n.typeName(ctx)} · ${formatNumber(n.number)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/** Pictures in messages, decoded once and kept while there's room (about 24 MB). */
private val mmsImages = object : android.util.LruCache<android.net.Uri, androidx.compose.ui.graphics.ImageBitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: android.net.Uri, value: androidx.compose.ui.graphics.ImageBitmap) = value.width * value.height * 4
}

/** Decodes a message picture no bigger than needed for a bubble (camera photos are 12+ megapixels). */
private fun loadPicture(ctx: android.content.Context, uri: android.net.Uri, maxPx: Int = 1080) = runCatching {
    val cr = ctx.contentResolver
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
    var sample = 1
    while (o.outWidth / (sample * 2) >= maxPx || o.outHeight / (sample * 2) >= maxPx) sample *= 2
    cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap() }
}.getOrNull()
