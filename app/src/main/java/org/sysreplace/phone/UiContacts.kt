package org.sysreplace.phone

import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ContactList(version: Int, query: String, onOpen: (Long) -> Unit) {
    val ctx = LocalContext.current
    val all by produceState<List<Contact>?>(null, version) { value = withContext(Dispatchers.IO) { Contacts.all(ctx) } }
    val list = all ?: return
    val q = query.trim().lowercase()
    val shown = if (q.isEmpty()) list else list.filter { c -> c.name.lowercase().contains(q) || c.numbers.any { it.number.filter(Char::isDigit).contains(q.filter(Char::isDigit).ifEmpty { "\u0000" }) } }
    if (shown.isEmpty()) return Empty(if (list.isEmpty()) "No contacts yet. Tap + to add one." else "Nothing found")
    val favs = if (q.isEmpty()) shown.filter { it.starred } else emptyList()
    LazyColumn(Modifier.fillMaxSize()) {
        if (favs.isNotEmpty()) {
            item { Header("Favourites") }
            items(favs, key = { "f${it.id}" }) { ContactRow(it) { onOpen(it.id) } }
            item { Header("All contacts") }
        }
        var last: Char? = null
        shown.forEach { c ->
            val letter = c.name.firstOrNull()?.uppercaseChar()?.takeIf { it.isLetter() } ?: '#'
            if (q.isEmpty() && letter != last) { last = letter; item(key = "h$letter") { Header("$letter") } }
            item(key = c.id) { ContactRow(c) { onOpen(c.id) } }
        }
    }
}

@Composable
private fun Header(t: String) = Text(t, Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.primary)

@Composable
private fun ContactRow(c: Contact, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(c.name, 44.dp, c.photo)
        Text(c.name.ifBlank { c.numbers.firstOrNull()?.number ?: "(no name)" }, Modifier.weight(1f).padding(start = 16.dp),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactScreen(id: Long, version: Int, onBack: () -> Unit, onEdit: () -> Unit, onMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    val d by produceState<ContactDetail?>(null, id, version) { value = withContext(Dispatchers.IO) { Contacts.detail(ctx, id) } }
    var confirmDelete by remember { mutableStateOf(false) }
    val detail = d
    Scaffold(topBar = {
        TopAppBar(title = {}, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }, actions = {
            if (detail != null) {
                IconButton(onClick = { Contacts.star(ctx, id, !detail.contact.starred) }) {
                    Icon(if (detail.contact.starred) Icons.Filled.Star else Icons.Outlined.StarOutline, "Favourite")
                }
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, "Edit") }
                IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "Delete") }
            }
        })
    }) { pad ->
        if (detail == null) return@Scaffold
        val c = detail.contact
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(c.name, 112.dp, c.photo)
            Spacer(Modifier.height(16.dp))
            Text(c.name, style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(24.dp))
            c.numbers.forEach { n ->
                Row(Modifier.fillMaxWidth().clickable { placeCall(ctx, n.number) }.padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(formatNumber(n.number), style = MaterialTheme.typography.titleMedium)
                        Text(n.typeName(ctx), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { onMessage(n.number) }) { Icon(Icons.AutoMirrored.Filled.Message, "Message") }
                    IconButton(onClick = { placeCall(ctx, n.number) }) { Icon(Icons.Filled.Call, "Call") }
                }
            }
            if (detail.emails.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 8.dp))
            detail.emails.forEach { e ->
                Row(Modifier.fillMaxWidth().clickable {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$e"))) }
                }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(e, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Icon(Icons.Filled.Email, "Email")
                }
            }
        }
        if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false }, title = { Text("Delete ${c.name}?") },
            text = { Text("The contact is removed from this phone and from any account it syncs with.") },
            confirmButton = { TextButton(onClick = { Contacts.delete(ctx, c); confirmDelete = false; onBack() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
    }
}

private val TYPES = listOf(Phone.TYPE_MOBILE to "Mobile", Phone.TYPE_HOME to "Home", Phone.TYPE_WORK to "Work", Phone.TYPE_OTHER to "Other")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactEditor(id: Long?, prefill: String?, onDone: (Long?) -> Unit) {
    val ctx = LocalContext.current
    val existing = remember(id) { id?.let { Contacts.detail(ctx, it) } }
    var name by remember { mutableStateOf(existing?.contact?.name ?: "") }
    val numbers = remember { mutableStateListOf<Pair<String, Int>>().apply {
        addAll(existing?.contact?.numbers?.map { it.number to it.type } ?: listOf((prefill ?: "") to Phone.TYPE_MOBILE))
    } }
    val emails = remember { mutableStateListOf<String>().apply { addAll(existing?.emails ?: emptyList()) } }
    var error by remember { mutableStateOf(false) }
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (id == null) "New contact" else "Edit contact") },
            navigationIcon = { IconButton(onClick = { onDone(null) }) { Icon(Icons.Filled.Close, "Cancel") } },
            actions = {
                TextButton(enabled = name.isNotBlank() || numbers.any { it.first.isNotBlank() }, onClick = {
                    if (Contacts.save(ctx, existing?.rawId, name.trim(), numbers.map { it.first.trim() to it.second }, emails.map { it.trim() }))
                        onDone(id ?: numbers.firstOrNull { it.first.isNotBlank() }?.let { Contacts.idOf(ctx, it.first) })
                    else error = true
                }) { Text("Save") }
            })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
            numbers.forEachIndexed { i, (n, t) ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    OutlinedTextField(n, { numbers[i] = it to t }, Modifier.weight(1f), label = { Text("Phone") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                    var open by remember { mutableStateOf(false) }
                    TextButton(onClick = { open = true }) { Text(TYPES.find { it.first == t }?.second ?: "Other") }
                    DropdownMenu(open, { open = false }) { TYPES.forEach { (v, l) -> DropdownMenuItem({ Text(l) }, onClick = { numbers[i] = n to v; open = false }) } }
                    IconButton(onClick = { numbers.removeAt(i) }) { Icon(Icons.Filled.Close, "Remove") }
                }
            }
            TextButton(onClick = { numbers += "" to Phone.TYPE_MOBILE }) { Text("Add phone number") }
            emails.forEachIndexed { i, e ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(e, { emails[i] = it }, Modifier.weight(1f), label = { Text("Email") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                    IconButton(onClick = { emails.removeAt(i) }) { Icon(Icons.Filled.Close, "Remove") }
                }
            }
            TextButton(onClick = { emails += "" }) { Text("Add email") }
            if (error) Text("Couldn't save the contact", color = MaterialTheme.colorScheme.error)
        }
    }
}
