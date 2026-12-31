package org.sysreplace.phone

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.CallLog
import android.telephony.PhoneNumberUtils
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

// --------------------------------------------------------------------------------------------- shared

private val photos: MutableMap<String, ImageBitmap?> = java.util.Collections.synchronizedMap(HashMap())

@Composable
fun Avatar(name: String, size: Dp = 44.dp, photo: String? = null) {
    val ctx = LocalContext.current
    val bmp by produceState(photo?.let { photos[it] }, photo) {
        if (photo != null && !photos.containsKey(photo)) value = withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.openInputStream(Uri.parse(photo))?.use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }.getOrNull()
                .also { photos[photo] = it }
        }
    }
    val cs = MaterialTheme.colorScheme
    Box(Modifier.size(size).clip(CircleShape).background(cs.primaryContainer), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(name.firstOrNull { it.isLetter() }?.uppercase() ?: "#", color = cs.onPrimaryContainer, fontSize = (size.value * 0.42f).sp)
    }
}

fun formatNumber(n: String): String = PhoneNumberUtils.formatNumber(n, Locale.getDefault().country) ?: n

fun whenText(ctx: Context, t: Long): String = when {
    System.currentTimeMillis() - t < 60_000 -> "Now"
    DateUtils.isToday(t) -> DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_TIME)
    System.currentTimeMillis() - t < 6 * 86_400_000L -> DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or DateUtils.FORMAT_SHOW_TIME)
    else -> DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
}

@Composable
fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
    }
}

// ------------------------------------------------------------------------------------------ call log

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CallLogList(version: Int, onContact: (Long) -> Unit, onMessage: (String) -> Unit, onAddContact: (String) -> Unit) {
    val ctx = LocalContext.current
    // Names of numbers the call log has none for are looked up here too, not row by row on the main thread.
    val calls by produceState<List<CallEntry>?>(null, version) {
        value = withContext(Dispatchers.IO) { Calls.recent(ctx).also { l -> l.take(80).forEach { if (it.name == null) Contacts.nameOf(ctx, it.number) } } }
    }
    val list = calls ?: return
    if (list.isEmpty()) return Empty("No calls yet")
    var menu by remember { mutableStateOf<CallEntry?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(list, key = { it.id }) { c ->
            val name = c.name ?: remember(c.number) { Contacts.nameOf(ctx, c.number) }
            val missed = c.type == CallLog.Calls.MISSED_TYPE || c.type == CallLog.Calls.REJECTED_TYPE
            Row(Modifier.fillMaxWidth().combinedClickable(onClick = { if (c.number.isNotBlank()) placeCall(ctx, c.number) }, onLongClick = { menu = c })
                .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(name ?: c.number)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text((name ?: formatNumber(c.number).ifBlank { "Private number" }) + if (c.count > 1) " (${c.count})" else "",
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(when (c.type) { CallLog.Calls.OUTGOING_TYPE -> Icons.AutoMirrored.Filled.CallMade; CallLog.Calls.INCOMING_TYPE -> Icons.AutoMirrored.Filled.CallReceived
                            CallLog.Calls.BLOCKED_TYPE -> Icons.Filled.Block; else -> Icons.AutoMirrored.Filled.CallMissed }, null, Modifier.size(16.dp),
                            tint = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Text(whenText(ctx, c.date) + if (c.duration > 0 && c.count == 1) " · " + duration(c.duration) else "",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                IconButton(onClick = { if (c.number.isNotBlank()) placeCall(ctx, c.number) }) { Icon(Icons.Filled.Call, "Call") }
            }
        }
    }
    menu?.let { c ->
        val id = remember(c) { Contacts.idOf(ctx, c.number) }
        var confirmBlock by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { menu = null }, title = { Text(Contacts.nameOf(ctx, c.number) ?: formatNumber(c.number)) }, text = {
            Column {
                if (c.number.isNotBlank()) {
                    MenuRow("Send a message") { menu = null; onMessage(c.number) }
                    if (id != null) MenuRow("Open contact") { menu = null; onContact(id) } else MenuRow("Add to contacts") { menu = null; onAddContact(c.number) }
                    if (Blocked.can(ctx)) MenuRow(if (Blocked.isBlocked(ctx, c.number)) "Unblock number" else "Block number") { confirmBlock = true }
                }
                MenuRow("Delete from history") { Calls.delete(ctx, c.ids); menu = null }
            }
        }, confirmButton = { TextButton(onClick = { menu = null }) { Text("Close") } })
        if (confirmBlock) {
            val blocked = Blocked.isBlocked(ctx, c.number)
            AlertDialog(onDismissRequest = { confirmBlock = false },
                title = { Text(if (blocked) "Unblock ${formatNumber(c.number)}?" else "Block ${formatNumber(c.number)}?") },
                text = { if (!blocked) Text("Calls and texts from this number won't reach you, in any app.") },
                confirmButton = { TextButton(onClick = { if (blocked) Blocked.unblock(ctx, c.number) else Blocked.block(ctx, c.number); confirmBlock = false; menu = null }) { Text(if (blocked) "Unblock" else "Block") } },
                dismissButton = { TextButton(onClick = { confirmBlock = false }) { Text("Cancel") } })
        }
    }
}

@Composable
fun MenuRow(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge) }
}

// -------------------------------------------------------------------------------------------- dialer

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Dialer(start: String, version: Int, onAddContact: (String) -> Unit, onMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    var number by rememberSaveable { mutableStateOf(start) }
    val contacts by produceState(emptyList<Contact>(), version) { value = withContext(Dispatchers.IO) { Contacts.all(ctx) } }
    val digits = number.filter { it.isDigit() }
    val matches = remember(digits, contacts) {
        if (digits.isEmpty()) emptyList() else contacts.flatMap { c -> c.numbers.map { c to it } }.filter { (c, n) ->
            c.t9.split(' ').any { it.startsWith(digits) } || c.t9.replace(" ", "").contains(digits) || n.number.filter(Char::isDigit).contains(digits)
        }.take(30)
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f)) {
            items(matches, key = { "${it.first.id}:${it.second.number}" }) { (c, n) ->
                Row(Modifier.fillMaxWidth().combinedClickable(onClick = { number = n.number }).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Avatar(c.name, 40.dp, c.photo)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(c.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        Text("${n.typeName(ctx)} · ${formatNumber(n.number)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { placeCall(ctx, n.number) }) { Icon(Icons.Filled.Call, "Call") }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            var more by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { more = true }, enabled = number.isNotEmpty()) { Icon(Icons.Filled.PersonAdd, "More") }
                DropdownMenu(more, { more = false }) {
                    DropdownMenuItem({ Text("Add to contacts") }, onClick = { more = false; onAddContact(number) })
                    DropdownMenuItem({ Text("Send a message") }, onClick = { more = false; onMessage(number) })
                }
            }
            Text(formatNumber(number), Modifier.weight(1f), fontSize = 32.sp, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            IconButton(onClick = { number = number.dropLast(1) }, enabled = number.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.Backspace, "Delete") }
        }
        Keypad(onKey = { number += it }, onLong = { k -> number += if (k == '0') '+' else k }, modifier = Modifier.padding(vertical = 8.dp))
        Box(Modifier.fillMaxWidth().padding(bottom = 16.dp, top = 4.dp), contentAlignment = Alignment.Center) {
            FilledIconButton(onClick = { if (number.isNotBlank()) placeCall(ctx, number) }, modifier = Modifier.size(width = 96.dp, height = 64.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF2E7D32), contentColor = Color.White)) {
                Icon(Icons.Filled.Call, "Call", Modifier.size(30.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

