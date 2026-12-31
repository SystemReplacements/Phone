package org.sysreplace.phone

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Message
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Mic
import androidx.compose.runtime.SideEffect
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import org.sysreplace.common.SRActivity
import org.sysreplace.common.SRAppTheme
import org.sysreplace.common.SRSettings

/** The calls Android has given us, observable by the call screen. */
object Ongoing {
    val calls = mutableStateListOf<Call>()
    var tick by mutableLongStateOf(0L) // bumps on every change, so the UI redraws
    var audio by mutableStateOf<CallAudioState?>(null)
    var service: CallService? = null

    /** The call shown with its buttons: a ringing one first (a call waiting during a call can be answered), then the active one. */
    val current: Call? get() = calls.firstOrNull { it.state == Call.STATE_RINGING }
        ?: calls.firstOrNull { it.state != Call.STATE_HOLDING && it.state != Call.STATE_DISCONNECTED } ?: calls.firstOrNull()

    fun number(c: Call): String = c.details?.handle?.schemeSpecificPart ?: ""
}

class CallService : InCallService() {
    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = changed(call)
        override fun onDetailsChanged(call: Call, details: Call.Details) = changed(call)
    }
    private var proximity: PowerManager.WakeLock? = null

    override fun onCreate() { super.onCreate(); SRSettings.init(this); Ongoing.service = this; Notify.channels(this) }
    override fun onDestroy() { Ongoing.service = null; release(); super.onDestroy() }

    override fun onCallAdded(call: Call) {
        call.registerCallback(callback)
        Ongoing.calls += call
        changed(call)
        // Outgoing calls and calls while using the phone: straight to the call screen. Ringing behind the
        // lock screen or in the background: the full-screen notification opens it.
        if (call.state != Call.STATE_RINGING || !getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            runCatching { startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        Ongoing.calls -= call
        changed(call)
        // The last call ended while recording and the call screen isn't showing: show it, for Save recording.
        if (Ongoing.calls.isEmpty() && CallRecorder.active && !CallActivity.visible)
            runCatching { startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        Ongoing.audio = audioState; Ongoing.tick++; updateProximity()
    }

    private fun changed(call: Call) {
        Ongoing.tick++
        CallRecorder.update(this, Ongoing.calls.toList())
        updateNotification()
        updateProximity()
    }

    @SuppressLint("WakelockTimeout")
    private fun updateProximity() {
        val pm = getSystemService(PowerManager::class.java)
        // Any call at the ear (not only the shown one: a second call may be ringing during it).
        val wanted = Ongoing.calls.any { it.state in setOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING) } &&
            (Ongoing.audio?.route ?: CallAudioState.ROUTE_EARPIECE) == CallAudioState.ROUTE_EARPIECE
        if (wanted && proximity == null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "sr:proximity").apply { acquire() }
        else if (!wanted) release()
    }

    private fun release() { proximity?.let { if (it.isHeld) it.release() }; proximity = null }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val c = Ongoing.current
        if (c == null || Ongoing.calls.isEmpty()) { nm.cancel(1); return }
        val name = Contacts.nameOf(this, Ongoing.number(c)) ?: Ongoing.number(c).ifEmpty { "Unknown" }
        val open = PendingIntent.getActivity(this, 0, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun action(a: String) = PendingIntent.getBroadcast(this, a.hashCode(), Intent(this, CallActionReceiver::class.java).setAction(a),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val ringing = c.state == Call.STATE_RINGING
        val b = Notification.Builder(this, if (ringing) Notify.INCOMING else Notify.ONGOING)
            .setSmallIcon(R.drawable.ic_launcher_monochrome).setContentTitle(name)
            .setContentText(if (ringing) "Incoming call" else stateText(c)).setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL).setContentIntent(open)
        if (ringing) {
            b.setFullScreenIntent(open, true)
            b.addAction(Notification.Action.Builder(null, "Decline", action("decline")).build())
            b.addAction(Notification.Action.Builder(null, "Answer", action("answer")).build())
        } else {
            if (c.state == Call.STATE_ACTIVE) b.setUsesChronometer(true).setWhen(c.details.connectTimeMillis)
            b.addAction(Notification.Action.Builder(null, "Hang up", action("hangup")).build())
        }
        runCatching { nm.notify(1, b.build()) }
    }

    fun route(r: Int) = setAudioRoute(r)
    fun mute(on: Boolean) = setMuted(on)
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val c = Ongoing.current ?: return
        when (intent.action) {
            "answer" -> { c.answer(VideoProfile.STATE_AUDIO_ONLY); ctx.startActivity(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "decline" -> c.reject(false, null)
            "hangup" -> c.disconnect()
        }
    }
}

fun stateText(c: Call): String = when (c.state) {
    Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_NEW, Call.STATE_PULLING_CALL -> "Calling…"
    Call.STATE_RINGING -> "Incoming call"
    Call.STATE_HOLDING -> "On hold"
    Call.STATE_DISCONNECTING -> "Hanging up…"
    Call.STATE_DISCONNECTED -> "Call ended"
    Call.STATE_SELECT_PHONE_ACCOUNT -> "Choose a SIM"
    Call.STATE_ACTIVE -> ""
    else -> ""
}

/** Starts a call through the system (it then reaches CallService). */
@SuppressLint("MissingPermission")
fun placeCall(ctx: Context, number: String, account: PhoneAccountHandle? = null) {
    val tm = ctx.getSystemService(TelecomManager::class.java)
    val extras = Bundle().apply { account?.let { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) } }
    runCatching { tm.placeCall(Uri.fromParts("tel", number, null), extras) }
        .onFailure { runCatching { ctx.startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
}

// ---------------------------------------------------------------------------------------------- screen

class CallActivity : SRActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SRAppTheme { CallScreen(onDone = { CallRecorder.leave(); finishAndRemoveTask() }) } }
    }

    override fun onStart() { super.onStart(); visible = true }

    override fun onStop() {
        super.onStop()
        visible = false
        // Left after the call without tapping Save: the recording is deleted right away, and the screen goes.
        if (Ongoing.calls.isEmpty() && !isChangingConfigurations && !isFinishing) { CallRecorder.leave(); finishAndRemoveTask() }
    }

    companion object { var visible = false }
}

@Composable
private fun CallScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_EXPRESSION") Ongoing.tick
    val call = Ongoing.current
    var ended by remember { mutableStateOf(false) }
    // A recording to Save or not, after the call: the screen waits for it (deleted if not saved in time).
    val waiting = call == null && (CallRecorder.pending != null || CallRecorder.active)
    LaunchedEffect(call, waiting) {
        if (call == null) { ended = true; delay(if (waiting) 20_000 else 900); onDone() }
    }
    BackHandler { if (call == null || call.state != Call.STATE_RINGING) onDone() }
    // Android forgets the number once the call is gone: keep showing the last one, not "Unknown".
    var lastNumber by remember { mutableStateOf("") }
    SideEffect { call?.let { lastNumber = Ongoing.number(it) } }
    var keypad by remember { mutableStateOf(false) }
    var dtmf by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Ticks only while the screen is showing.
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(500) } } }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val number = call?.let(Ongoing::number) ?: lastNumber
            val name = remember(number) { Contacts.nameOf(ctx, number) }
            Spacer(Modifier.height(48.dp))
            Avatar(name ?: number, 96.dp)
            Spacer(Modifier.height(16.dp))
            Text(name ?: number.ifEmpty { "Unknown" }, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            if (name != null) Text(number, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            val status = when {
                call == null || ended -> "Call ended"
                call.state == Call.STATE_ACTIVE -> duration((now - call.details.connectTimeMillis) / 1000)
                else -> stateText(call)
            }
            Text(status, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            if (Ongoing.calls.size > 1) {
                // A call waiting: the call already going on is the other one (Answer puts it on hold).
                val others = Ongoing.calls.filter { it !== call }
                val text = if (call?.state == Call.STATE_RINGING && others.any { it.state == Call.STATE_ACTIVE }) {
                    val o = others.first { it.state == Call.STATE_ACTIVE }
                    "On a call with " + (Contacts.nameOf(ctx, Ongoing.number(o)) ?: Ongoing.number(o).ifEmpty { "Unknown" })
                } else "${others.size} more on hold"
                Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            if (dtmf.isNotEmpty()) Text(dtmf, fontSize = 28.sp, modifier = Modifier.padding(top = 12.dp))
            Spacer(Modifier.weight(1f))
            when {
                call == null -> if (waiting) {
                    Button(onClick = { CallRecorder.save(ctx); if (CallRecorder.pending == null) onDone() }, Modifier.fillMaxWidth().height(56.dp),
                        enabled = !CallRecorder.keep) {
                        Icon(Icons.Filled.Mic, null); Spacer(Modifier.width(8.dp))
                        Text(if (CallRecorder.keep) "Saving…" else "Save recording", fontSize = 18.sp)
                    }
                    TextButton(onClick = onDone, Modifier.padding(top = 8.dp)) { Text("Don't save") }
                    Text("Not saved, the recording is deleted when you leave this screen.", textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                call.state == Call.STATE_SELECT_PHONE_ACCOUNT -> SimChooser(call)
                call.state == Call.STATE_RINGING -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    RoundButton(Icons.Filled.CallEnd, "Decline", Color(0xFFD32F2F)) { call.reject(false, null) }
                    RoundButton(Icons.Filled.Message, "Message", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) {
                        call.reject(false, null)
                        ctx.startActivity(Intent(ctx, MainActivity::class.java).setData(Uri.fromParts("smsto", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        // Another call going on keeps its screen.
                        if (Ongoing.calls.none { it !== call && it.state != Call.STATE_DISCONNECTED }) onDone()
                    }
                    RoundButton(Icons.Filled.Call, "Answer", Color(0xFF2E7D32)) { call.answer(VideoProfile.STATE_AUDIO_ONLY) }
                }
                else -> {
                    if (keypad) Keypad(onKey = { k -> dtmf += k; call.playDtmfTone(k); call.stopDtmfTone() }, modifier = Modifier.padding(bottom = 16.dp))
                    val audio = Ongoing.audio
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Toggle(Icons.Filled.MicOff, "Mute", audio?.isMuted == true) { Ongoing.service?.mute(!(audio?.isMuted ?: false)) }
                        Toggle(Icons.Filled.VolumeUp, "Speaker", audio?.route == CallAudioState.ROUTE_SPEAKER) {
                            Ongoing.service?.route(if (audio?.route == CallAudioState.ROUTE_SPEAKER) CallAudioState.ROUTE_WIRED_OR_EARPIECE else CallAudioState.ROUTE_SPEAKER)
                        }
                        Toggle(Icons.Filled.Dialpad, "Keypad", keypad) { keypad = !keypad }
                        val canHold = call.details.can(Call.Details.CAPABILITY_HOLD)
                        Toggle(Icons.Filled.Pause, "Hold", call.state == Call.STATE_HOLDING, enabled = canHold) {
                            if (call.state == Call.STATE_HOLDING) call.unhold() else call.hold()
                        }
                    }
                    if (audio != null && audio.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH != 0)
                        TextButton(onClick = { Ongoing.service?.route(if (audio.route == CallAudioState.ROUTE_BLUETOOTH) CallAudioState.ROUTE_WIRED_OR_EARPIECE else CallAudioState.ROUTE_BLUETOOTH) }) {
                            Text(if (audio.route == CallAudioState.ROUTE_BLUETOOTH) "Using Bluetooth: switch to phone" else "Use Bluetooth")
                        }
                    // Every call is recorded while recording is on; this keeps this one (the same as Save after the call).
                    if (CallRecorder.active) OutlinedButton(onClick = { CallRecorder.save(ctx) }, Modifier.padding(top = 8.dp)) {
                        Icon(if (CallRecorder.keep) Icons.Filled.Check else Icons.Filled.Mic, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(if (CallRecorder.keep) "Recording will be saved" else "Save recording")
                    }
                    Spacer(Modifier.height(24.dp))
                    RoundButton(Icons.Filled.CallEnd, "Hang up", Color(0xFFD32F2F)) { call.disconnect() }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun SimChooser(call: Call) {
    val ctx = LocalContext.current
    val tm = ctx.getSystemService(TelecomManager::class.java)
    val accounts = remember { runCatching { tm.callCapablePhoneAccounts }.getOrDefault(emptyList()) }
    Text("Call with", style = MaterialTheme.typography.titleMedium)
    accounts.forEach { h ->
        val label = runCatching { tm.getPhoneAccount(h).label.toString() }.getOrDefault("SIM")
        TextButton(onClick = { call.phoneAccountSelected(h, false) }, modifier = Modifier.fillMaxWidth()) { Text(label, fontSize = 18.sp) }
    }
    TextButton(onClick = { call.disconnect() }) { Text("Cancel") }
}

@Composable
private fun RoundButton(icon: ImageVector, label: String, bg: Color, fg: Color = Color.White, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(onClick = onClick, modifier = Modifier.size(72.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = bg, contentColor = fg)) { Icon(icon, label, Modifier.size(32.dp)) }
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun Toggle(icon: ImageVector, label: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp)) {
        FilledIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(60.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (on) cs.primary else cs.surfaceVariant,
                contentColor = if (on) cs.onPrimary else cs.onSurfaceVariant)) { Icon(icon, label) }
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
    }
}

fun duration(s: Long): String = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

/** The 12-key pad, shared by the dialer and the call screen. */
@Composable
fun Keypad(onKey: (Char) -> Unit, modifier: Modifier = Modifier, onLong: ((Char) -> Unit)? = null) {
    val rows = listOf("123", "456", "789", "*0#")
    val letters = mapOf('2' to "ABC", '3' to "DEF", '4' to "GHI", '5' to "JKL", '6' to "MNO", '7' to "PQRS", '8' to "TUV", '9' to "WXYZ", '0' to "+", '1' to "")
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { r ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                r.forEach { k ->
                    Box(Modifier.size(width = 96.dp, height = 60.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                        .combinedKey(k, onKey, onLong), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("$k", fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            letters[k]?.takeIf { it.isNotEmpty() }?.let { Text(it, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedKey(k: Char, onKey: (Char) -> Unit, onLong: ((Char) -> Unit)?): Modifier =
    clip(CircleShape).then(
        if (onLong == null) Modifier.clickable { onKey(k) }
        else Modifier.combinedClickable(onClick = { onKey(k) }, onLongClick = { onLong(k) }))
