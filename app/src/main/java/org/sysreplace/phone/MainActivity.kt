package org.sysreplace.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.sysreplace.common.ActionSetting
import org.sysreplace.common.PrefChoice
import org.sysreplace.common.Release
import org.sysreplace.common.SRActivity
import org.sysreplace.common.SRAppTheme
import org.sysreplace.common.PrefSwitch
import org.sysreplace.common.SRSettings
import org.sysreplace.common.SettingsScreen
import org.sysreplace.common.SettingsSection

private val CHANGELOG = emptyList<Release>()

sealed interface Screen {
    data object Home : Screen
    data class Dial(val number: String) : Screen
    data class ContactView(val id: Long) : Screen
    data class ContactEdit(val id: Long?, val number: String? = null) : Screen
    data class Chat(val thread: Long, val addresses: List<String>, val draft: String = "") : Screen
    data class Compose(val draft: String = "") : Screen
    data object Settings : Screen
    data object BlockedList : Screen
}

/** Where the user is; kept for the life of the process so turning the phone keeps the place. */
object Nav {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    var tab by mutableIntStateOf(-1)
    val top get() = stack.last()
    fun go(s: Screen) { stack += s }
    fun back(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
    fun reset(s: Screen) { stack.clear(); stack += Screen.Home; if (s != Screen.Home) stack += s }
}

val NEEDED = buildList {
    addAll(listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG,
        Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS))
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}

class MainActivity : SRActivity() {
    companion object { @Volatile var openThread: Long? = null }

    private val version = mutableIntStateOf(0)
    private val handler = Handler(Looper.getMainLooper())
    private val bump = Runnable { Contacts.forget(); version.intValue++ }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) { handler.removeCallbacks(bump); handler.postDelayed(bump, 250) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SRSettings.init(this)
        Notify.channels(this)
        if (savedInstanceState == null) route(intent)
        setContent { SRAppTheme { App(version.intValue) } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); route(intent) }

    override fun onStart() {
        super.onStart()
        for (u in listOf(ContactsContract.AUTHORITY_URI, CallLog.CONTENT_URI, Telephony.Sms.CONTENT_URI, Telephony.Mms.CONTENT_URI, Uri.parse("content://mms-sms/")))
            runCatching { contentResolver.registerContentObserver(u, true, observer) }
        version.intValue++
    }

    override fun onStop() { contentResolver.unregisterContentObserver(observer); super.onStop() }

    /** Links (tel:, sms:), shares and notifications. */
    private fun route(i: Intent) {
        val data = i.data
        when {
            i.hasExtra("thread") -> {
                val t = i.getLongExtra("thread", -1)
                val c = Messages.conversations(this, only = t).firstOrNull()
                if (c != null) { Nav.tab = 2; Nav.reset(Screen.Chat(t, c.addresses)) }
            }
            data?.scheme == "tel" -> { Nav.tab = 0; Nav.reset(Screen.Dial(data.schemeSpecificPart ?: "")) }
            data?.scheme in setOf("sms", "smsto", "mms", "mmsto") -> {
                val to = data!!.schemeSpecificPart.substringBefore('?').split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
                val body = i.getStringExtra("sms_body") ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                Nav.tab = 2
                Nav.reset(if (to.isEmpty()) Screen.Compose(body) else Screen.Chat(Messages.threadFor(this, to), to, body))
            }
            i.action == Intent.ACTION_DIAL -> { Nav.tab = 0; Nav.reset(Screen.Dial("")) }
            i.action == Intent.ACTION_SEND -> { Nav.tab = 2; Nav.reset(Screen.Compose(i.getStringExtra(Intent.EXTRA_TEXT) ?: "")) }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun App(version: Int) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(NEEDED.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = NEEDED.all { p -> ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED }
    }
    LaunchedEffect(version) { granted = NEEDED.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } }
    if (!granted) return Welcome { ask.launch(NEEDED.toTypedArray()) }

    BackHandler(Nav.stack.size > 1) { Nav.back() }
    when (val s = Nav.top) {
        Screen.Home -> Home(version)
        is Screen.Dial -> DialScreen(s.number, version)
        is Screen.ContactView -> ContactScreen(s.id, version, onBack = { Nav.back() }, onEdit = { Nav.go(Screen.ContactEdit(s.id)) }, onMessage = { openChat(ctx, listOf(it)) })
        is Screen.ContactEdit -> ContactEditor(s.id, s.number) { saved ->
            Nav.back()
            if (s.id == null && saved != null) Nav.go(Screen.ContactView(saved))
        }
        is Screen.Chat -> ConversationScreen(s.thread, s.addresses, version, s.draft, onBack = { Nav.back() }, onContact = { Nav.go(Screen.ContactView(it)) })
        is Screen.Compose -> NewMessage(version, onBack = { Nav.back() }) { to ->
            Nav.back(); Nav.go(Screen.Chat(Messages.threadFor(ctx, to), to, s.draft))
        }
        Screen.Settings -> Settings()
        Screen.BlockedList -> BlockedScreen(version)
    }
}

private fun openChat(ctx: android.content.Context, to: List<String>) = Nav.go(Screen.Chat(Messages.threadFor(ctx, to), to))

@Composable
private fun Welcome(onAllow: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Phone", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(16.dp))
        Text("Calls, contacts and messages in one app. It needs to read your contacts, call history and messages; nothing leaves your phone.",
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAllow) { Text("Allow") }
    }
}

private val TABS = listOf("Calls", "Contacts", "Messages", "Recordings")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Home(version: Int) {
    val ctx = LocalContext.current
    if (Nav.tab < 0) Nav.tab = SRSettings.string("ph_tab", "0").toInt()
    val recording = Recordings.enabled()
    if (Nav.tab == 3 && !recording) Nav.tab = 0 // the Recordings tab only exists while call recording is on
    val tab = Nav.tab
    LaunchedEffect(tab) { SRSettings.set("ph_tab", "$tab"); if (tab == 0) Calls.markSeen(ctx) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val unread by produceState(0, version) { value = withContext(Dispatchers.IO) { Messages.unreadCount(ctx) } }
    // Checked again whenever the app comes back, so putting a SIM in turns everything back on.
    var sim by remember { mutableStateOf(hasSim(ctx)) }
    LifecycleResumeEffect(Unit) { sim = hasSim(ctx); onPauseOrDispose {} }
    Scaffold(
        topBar = {
            if (searching) TopAppBar(title = {
                TextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("Search ${TABS[tab].lowercase()}") }, singleLine = true,
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent))
            }, navigationIcon = { IconButton(onClick = { searching = false; query = "" }) { Icon(Icons.Filled.Close, "Close search") } })
            else TopAppBar(title = { Text(TABS[tab]) }, actions = {
                if (tab != 0) IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, "Search") }
                IconButton(onClick = { Nav.go(Screen.Settings) }) { Icon(Icons.Outlined.Settings, "Settings") }
            })
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == 0, { Nav.tab = 0; searching = false; query = "" }, { Icon(Icons.Outlined.History, null) }, label = { Text("Calls") })
                NavigationBarItem(tab == 1, { Nav.tab = 1; searching = false; query = "" }, { Icon(Icons.Filled.Person, null) }, label = { Text("Contacts") })
                NavigationBarItem(tab == 2, { Nav.tab = 2; searching = false; query = "" }, {
                    BadgedBox(badge = { if (unread > 0) Badge { Text("$unread") } }) { Icon(Icons.AutoMirrored.Filled.Message, null) }
                }, label = { Text("Messages") })
                if (recording) NavigationBarItem(tab == 3, { Nav.tab = 3; searching = false; query = "" }, { Icon(Icons.Filled.Mic, null) }, label = { Text("Recordings") })
            }
        },
        floatingActionButton = {
            // Without a SIM card the button is greyed out: there's nothing to call or text with.
            if (tab != 3) FloatingActionButton(onClick = {
                if (sim) when (tab) { 0 -> Nav.go(Screen.Dial("")); 1 -> Nav.go(Screen.ContactEdit(null)); else -> Nav.go(Screen.Compose()) }
            }, containerColor = if (sim) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = if (sim) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                elevation = if (sim) FloatingActionButtonDefaults.elevation() else FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)) { Icon(when (tab) { 0 -> Icons.Filled.Dialpad; 1 -> Icons.Filled.Add; else -> Icons.Filled.Edit }, when (tab) { 0 -> "Keypad"; 1 -> "New contact"; else -> "New message" }) }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (sim) DefaultAppCard(version) else NoSimCard()
            when (tab) {
                0 -> CallLogList(version, onContact = { Nav.go(Screen.ContactView(it)) }, onMessage = { openChat(ctx, listOf(it)) },
                    onAddContact = { Nav.go(Screen.ContactEdit(null, it)) })
                1 -> ContactList(version, query) { Nav.go(Screen.ContactView(it)) }
                3 -> RecordingList(version, query)
                else -> ConversationList(version, query) { Nav.go(Screen.Chat(it.id, it.addresses)) }
            }
        }
    }
}

/** Whether any SIM slot has a working SIM card. */
fun hasSim(ctx: android.content.Context): Boolean = runCatching {
    val tm = ctx.getSystemService(android.telephony.TelephonyManager::class.java)
    @Suppress("DEPRECATION") val slots = tm.phoneCount.coerceAtLeast(1)
    (0 until slots).any { tm.getSimState(it) == android.telephony.TelephonyManager.SIM_STATE_READY }
}.getOrDefault(true)

fun isDefaultDialer(ctx: android.content.Context) = ctx.getSystemService(TelecomManager::class.java).defaultDialerPackage == ctx.packageName

@Composable
private fun rememberRoleLauncher(onResult: () -> Unit) = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onResult() }

fun roleIntent(ctx: android.content.Context, sms: Boolean): Intent =
    if (Build.VERSION.SDK_INT >= 29) ctx.getSystemService(RoleManager::class.java).createRequestRoleIntent(if (sms) RoleManager.ROLE_SMS else RoleManager.ROLE_DIALER)
    else if (sms) Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, ctx.packageName)
    else Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, ctx.packageName)

/** In place of the default-app request when there's no SIM card: nothing to call or text with yet. */
@Composable
private fun NoSimCard() {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest)) {
        Column(Modifier.padding(16.dp)) {
            Text("You don't have a SIM card yet", style = MaterialTheme.typography.titleMedium)
            Text("Calls, new contacts and messages work once a SIM card is in.", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Until Phone is the default phone and SMS app it can't handle calls or receive texts: offer it. */
@Composable
private fun DefaultAppCard(version: Int) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val dialer = remember(version, tick) { isDefaultDialer(ctx) }
    val sms = remember(version, tick) { Sms.isDefault(ctx) }
    var hidden by remember { mutableStateOf(SRSettings.bool("ph_hide_default_card", false)) }
    val launcher = rememberRoleLauncher { tick++ }
    if ((dialer && sms) || hidden) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp)) {
            Text(when { !dialer && !sms -> "Use Phone for calls and texts?"; !dialer -> "Use Phone for calls?"; else -> "Use Phone for texts?" },
                style = MaterialTheme.typography.titleMedium)
            Text("Only the default app can show incoming calls and receive messages.", style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { hidden = true; SRSettings.set("ph_hide_default_card", true) }) { Text("Not now") }
                if (!dialer) TextButton(onClick = { launcher.launch(roleIntent(ctx, false)) }) { Text("Calls") }
                if (!sms) TextButton(onClick = { launcher.launch(roleIntent(ctx, true)) }) { Text("Texts") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DialScreen(number: String, version: Int) {
    val ctx = LocalContext.current
    Scaffold(topBar = { TopAppBar(title = {}, navigationIcon = { IconButton(onClick = { Nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Dialer(number, version, onAddContact = { Nav.go(Screen.ContactEdit(null, it)) }, onMessage = { openChat(ctx, listOf(it)) })
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun Settings() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val launcher = rememberRoleLauncher { tick++ }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRecordings by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsScreen("Phone", CHANGELOG, onBack = { Nav.back() }, dataSummary = "Resets Phone's settings. Your contacts, calls and texts are kept") {
        SettingsSection("Default apps", "Calls, texts, caller ID & spam") {
            val dialer = remember(tick) { isDefaultDialer(ctx) }
            val sms = remember(tick) { Sms.isDefault(ctx) }
            ActionSetting("Phone app", if (dialer) "Phone handles your calls" else "Off: tap to use Phone for calls", enabled = !dialer) { launcher.launch(roleIntent(ctx, false)) }
            ActionSetting("SMS app", if (sms) "Phone handles your texts" else "Off: tap to use Phone for texts", enabled = !sms) { launcher.launch(roleIntent(ctx, true)) }
            if (Build.VERSION.SDK_INT >= 29) {
                val roles = ctx.getSystemService(RoleManager::class.java)
                val screening = remember(tick) { roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) }
                if (roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING))
                    ActionSetting("Caller ID & spam app", if (screening) "Phone checks incoming calls" else "Off: tap to use Phone", enabled = !screening) {
                        launcher.launch(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
                    }
            }
        }
        val sims = remember { runCatching { ctx.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty() }.getOrDefault(emptyList()) }
        if (sims.size > 1) SettingsSection("SIM cards", "Which SIM sends texts") {
            PrefChoice("ph_sms_sim", "-1", "Send texts with",
                listOf("-1" to "Phone's default") + sims.map { "${it.subscriptionId}" to "${it.displayName} (SIM ${it.simSlotIndex + 1})" })
        }
        SettingsSection("Calls", "Blocking and call history") {
            if (Blocked.can(ctx)) ActionSetting("Blocked numbers", "Calls and texts from them don't reach you") { Nav.go(Screen.BlockedList) }
            if (Build.VERSION.SDK_INT >= 29) {
                val screening = remember(tick) { ctx.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING) || isDefaultDialer(ctx) }
                val note = if (screening) null else "Needs Phone as the caller ID & spam app"
                PrefSwitch("ph_block_unknown", false, "Block numbers not in contacts", note ?: "They still show in the call history")
                PrefSwitch("ph_block_hidden", false, "Block hidden numbers", note ?: "Calls with no caller number")
            }
            ActionSetting("Clear call history", null) { confirmClear = true }
        }
        SettingsSection("Call recording", if (Recordings.enabled()) "On: tap Save recording to keep a call" else "Off") {
            PrefSwitch(Recordings.ON, false, "Record calls", "Every call is recorded while it lasts. Tap Save recording on the call screen to keep it; " +
                "otherwise it's deleted right away. The other person may only be heard clearly on speaker")
            if (Recordings.enabled()) {
                // Listing reads shared storage (and moves old files): off the main thread.
                val count by produceState<Int?>(null, tick) { value = withContext(Dispatchers.IO) { Recordings.count(ctx) } }
                val n = count
                ActionSetting("Delete all recordings", when (n) { null -> "…"; 0 -> "No recordings"; else -> "$n saved" }, enabled = (n ?: 0) > 0) { confirmRecordings = true }
            }
        }
    }
    // Recording needs the microphone: ask when it's switched on, and switch it back off if refused.
    val on = Recordings.enabled()
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (!ok) SRSettings.set(Recordings.ON, false) }
    LaunchedEffect(on) { if (on && !Recordings.canRecord(ctx)) askMic.launch(Manifest.permission.RECORD_AUDIO) }
    if (confirmRecordings) AlertDialog(onDismissRequest = { confirmRecordings = false }, title = { Text("Delete all recordings?") },
        text = { Text("Every recorded call is deleted. This can't be undone.") },
        confirmButton = { TextButton(onClick = {
            confirmRecordings = false
            scope.launch { withContext(Dispatchers.IO) { Recordings.deleteAll(ctx) }; tick++ }
        }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmRecordings = false }) { Text("Cancel") } })
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Clear call history?") },
        text = { Text("Every call is removed from the history. This can't be undone.") },
        confirmButton = { TextButton(onClick = { Calls.clear(ctx); confirmClear = false }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BlockedScreen(version: Int) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val list = remember(version, tick) { Blocked.all(ctx) }
    Scaffold(topBar = { TopAppBar(title = { Text("Blocked numbers") }, navigationIcon = { IconButton(onClick = { Nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (list.isEmpty()) Empty("No blocked numbers. Long-press a call to block its number.")
            list.forEach { n ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(Contacts.nameOf(ctx, n) ?: formatNumber(n), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { Blocked.unblock(ctx, n); tick++ }) { Text("Unblock") }
                }
            }
        }
    }
}

