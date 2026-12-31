package org.sysreplace.phone

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.Call
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.sysreplace.common.SRSettings
import java.io.File

// ------------------------------------------------------------------------------------------- storage

/** A recorded call. Everything is kept in the file name: `<start ms>_<length ms>_<in|out>_<number>.m4a`. */
data class Recording(val file: File, val start: Long, val length: Long, val incoming: Boolean, val number: String)

object Recordings {
    const val ON = "ph_record_calls"
    const val KEEP = "ph_record_keep"
    val KEEP_CHOICES = listOf("0" to "Never", "1" to "After 1 day", "3" to "After 3 days", "7" to "After 1 week",
        "14" to "After 2 weeks", "30" to "After 1 month", "90" to "After 3 months", "365" to "After 1 year")

    fun dir(ctx: Context) = File(ctx.filesDir, "recordings").apply { mkdirs() }

    fun enabled() = SRSettings.bool(ON, false)

    fun canRecord(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun fileName(start: Long, length: Long, incoming: Boolean, number: String) =
        "${start}_${length}_${if (incoming) "in" else "out"}_${number.filter { it.isDigit() || it in "+*#" }}.m4a"

    fun parse(f: File): Recording? {
        val p = f.nameWithoutExtension.split('_', limit = 4)
        if (f.extension != "m4a" || p.size < 4) return null
        return Recording(f, p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: 0, p[2] == "in", p[3])
    }

    /** Newest first. Deletes the ones older than the chosen time first. */
    fun list(ctx: Context): List<Recording> {
        cleanUp(ctx)
        return dir(ctx).listFiles().orEmpty().mapNotNull(::parse).sortedByDescending { it.start }
    }

    /** Auto delete: removes recordings older than the chosen number of days (0 keeps them). */
    fun cleanUp(ctx: Context) {
        SRSettings.init(ctx)
        val days = SRSettings.string(KEEP, "0").toIntOrNull() ?: 0
        val files = dir(ctx).listFiles().orEmpty()
        files.filter { it.name.startsWith("tmp_") && System.currentTimeMillis() - it.lastModified() > 86_400_000L && CallRecorder.file != it }
            .forEach { it.delete() } // left over from a crash
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        files.mapNotNull(::parse).filter { it.start < cutoff }.forEach { it.file.delete() }
    }

    fun count(ctx: Context) = dir(ctx).listFiles().orEmpty().count { parse(it) != null }

    fun deleteAll(ctx: Context) = dir(ctx).listFiles().orEmpty().filter { parse(it) != null }.forEach { it.delete() }
}

// ----------------------------------------------------------------------------------------- recording

/**
 * Records the current call while it is active. Normal apps can't use Android's call audio source, so this
 * tries it and falls back to the microphone: then the other person is only heard clearly on speaker.
 */
object CallRecorder {
    @Volatile var file: File? = null
    private var call: Call? = null

    /** Called by the call service on every change: starts once a call is answered, stops when that call ends. */
    fun update(ctx: Context, calls: List<Call>) {
        val recorded = call
        if (recorded != null) {
            if (recorded !in calls || recorded.state == Call.STATE_DISCONNECTED) {
                call = null
                runCatching { ctx.startService(Intent(ctx, RecordService::class.java).setAction("stop")) }
            }
            return
        }
        val active = calls.firstOrNull { it.state == Call.STATE_ACTIVE } ?: return
        if (!Recordings.enabled() || !Recordings.canRecord(ctx)) return
        val incoming = Build.VERSION.SDK_INT >= 29 && active.details.callDirection == Call.Details.DIRECTION_INCOMING
        call = active
        val i = Intent(ctx, RecordService::class.java).putExtra("number", Ongoing.number(active)).putExtra("incoming", incoming)
        runCatching { ctx.startForegroundService(i) }.onFailure { call = null }
    }
}

class RecordService : Service() {
    private var recorder: MediaRecorder? = null
    private var source = 0
    private var started = 0L
    private var number = ""
    private var incoming = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { finish(); return START_NOT_STICKY }
        if (recorder != null) return START_NOT_STICKY
        number = intent?.getStringExtra("number").orEmpty()
        incoming = intent?.getBooleanExtra("incoming", false) ?: false
        Notify.channels(this)
        val open = PendingIntent.getActivity(this, 2, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, Notify.ONGOING).setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Recording call").setOngoing(true).setUsesChronometer(true).setContentIntent(open).build()
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(2, n)
        }.isSuccess
        started = System.currentTimeMillis()
        if (!ok || !begin(MediaRecorder.AudioSource.VOICE_CALL) && !begin(MediaRecorder.AudioSource.MIC)) { stopSelf(); return START_NOT_STICKY }
        // The call source can "work" but record silence on some phones: if nothing is heard, switch to the microphone.
        if (source == MediaRecorder.AudioSource.VOICE_CALL) handler.postDelayed({
            val r = recorder ?: return@postDelayed
            if (runCatching { r.maxAmplitude }.getOrDefault(0) == 0) { drop(); begin(MediaRecorder.AudioSource.MIC) }
        }, 4000)
        return START_NOT_STICKY
    }

    private fun begin(src: Int): Boolean {
        val f = File(Recordings.dir(this), "tmp_${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        return try {
            r.setAudioSource(src)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1); r.setAudioEncodingBitRate(64_000); r.setAudioSamplingRate(32_000)
            r.setOutputFile(f.absolutePath)
            r.prepare(); r.start()
            runCatching { r.maxAmplitude } // the next call returns the loudest since this one
            recorder = r; source = src; CallRecorder.file = f
            true
        } catch (e: Exception) {
            r.release(); f.delete(); false
        }
    }

    /** Throws away the current take. */
    private fun drop() {
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
        CallRecorder.file?.delete(); CallRecorder.file = null
    }

    private fun finish() {
        handler.removeCallbacksAndMessages(null)
        val f = CallRecorder.file
        recorder?.let { r ->
            val saved = runCatching { r.stop() }.isSuccess
            r.release()
            val length = System.currentTimeMillis() - started
            if (f != null) {
                if (saved && length > 1000) f.renameTo(File(f.parentFile, Recordings.fileName(started, length, incoming, number))) else f.delete()
            }
        }
        recorder = null; CallRecorder.file = null
        Recordings.cleanUp(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { if (recorder != null) finish(); super.onDestroy() }
}

// ---------------------------------------------------------------------------------------------- screen

@Composable
fun RecordingList(version: Int, query: String) {
    val ctx = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    val all by produceState<List<Recording>?>(null, version, reload) {
        value = withContext(Dispatchers.IO) { Recordings.list(ctx).also { l -> l.take(80).forEach { Contacts.nameOf(ctx, it.number) } } }
    }
    val list = (all ?: return).filter {
        query.isBlank() || (Contacts.nameOf(ctx, it.number) ?: it.number).contains(query, ignoreCase = true) || it.number.contains(query)
    }
    var playing by remember { mutableStateOf<File?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var toDelete by remember { mutableStateOf<Recording?>(null) }
    val player = remember { arrayOfNulls<MediaPlayer>(1) }
    DisposableEffect(Unit) { onDispose { player[0]?.release(); player[0] = null } }
    LaunchedEffect(playing) {
        while (playing != null) {
            player[0]?.let { p -> progress = runCatching { p.currentPosition.toFloat() / p.duration.coerceAtLeast(1) }.getOrDefault(0f) }
            delay(250)
        }
        progress = 0f
    }
    fun play(f: File) {
        player[0]?.release(); player[0] = null
        if (playing == f) { playing = null; return }
        playing = runCatching {
            player[0] = MediaPlayer().apply { setDataSource(f.absolutePath); prepare(); start(); setOnCompletionListener { playing = null } }
            f
        }.getOrNull()
    }

    if (list.isEmpty()) return Empty(if (query.isNotBlank()) "No recordings match" else
        "No recordings yet. Calls are recorded when they start.\n\nAndroid only lets the phone maker's own app record the other person directly, " +
            "so they may only be heard clearly on speaker.")
    LazyColumn(Modifier.fillMaxSize()) {
        items(list, key = { it.file.name }) { r ->
            val name = remember(r.number, version) { Contacts.nameOf(ctx, r.number) }
            Column(Modifier.fillMaxWidth().clickable { play(r.file) }.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(name ?: r.number)
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(name ?: formatNumber(r.number).ifBlank { "Private number" }, style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (r.incoming) Icons.AutoMirrored.Filled.CallReceived else Icons.AutoMirrored.Filled.CallMade, null, Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(whenText(ctx, r.start) + " · " + duration(r.length / 1000), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(onClick = { play(r.file) }) { Icon(if (playing == r.file) Icons.Filled.Stop else Icons.Filled.PlayArrow, if (playing == r.file) "Stop" else "Play") }
                    IconButton(onClick = { toDelete = r }) { Icon(Icons.Filled.Delete, "Delete") }
                }
                if (playing == r.file) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(start = 58.dp, end = 16.dp, top = 6.dp))
            }
        }
    }
    toDelete?.let { r ->
        AlertDialog(onDismissRequest = { toDelete = null }, title = { Text("Delete recording?") },
            text = { Text((Contacts.nameOf(ctx, r.number) ?: formatNumber(r.number)) + " · " + whenText(ctx, r.start)) },
            confirmButton = { TextButton(onClick = { if (playing == r.file) play(r.file); r.file.delete(); toDelete = null; reload++ }) {
                Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } })
    }
}
