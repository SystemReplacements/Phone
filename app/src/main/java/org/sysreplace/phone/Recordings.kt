package org.sysreplace.phone

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.ContentUris
import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.material.icons.outlined.FolderOpen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.Call
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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

/** A saved call recording: a file in shared storage (Android 10+), or in the app's own folder before. */
data class Recording(val uri: Uri, val start: Long, val length: Long, val incoming: Boolean, val number: String)

/** The call that just ended, recorded into a temporary file, waiting for Save (kept) or anything else (deleted). */
data class Pending(val file: File, val start: Long, val length: Long, val incoming: Boolean, val number: String)

object Recordings {
    /** Where saved recordings go: a folder a file manager can open ("Recordings" only takes audio from Android 12). */
    val DIR: String = if (Build.VERSION.SDK_INT >= 31) "Recordings/Calls" else "Music/Call recordings"
    val shared get() = Build.VERSION.SDK_INT >= 29

    /** Recordings in progress and waiting for Save; also the saved ones before Android 10 (and from older versions). */
    fun dir(ctx: Context) = File(ctx.filesDir, "recordings").apply { mkdirs() }

    /** Call recording is always on (it needs the microphone permission, asked for when Phone opens). */
    fun enabled() = true

    fun canRecord(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun digits(number: String) = number.filter { it.isDigit() || it in "+*#" }

    /** Old style, still used in the app's own folder: `<start ms>_<length ms>_<in|out>_<number>.m4a`. */
    fun fileName(start: Long, length: Long, incoming: Boolean, number: String) =
        "${start}_${length}_${if (incoming) "in" else "out"}_${digits(number)}.m4a"

    private fun parse(f: File): Recording? {
        val p = f.nameWithoutExtension.split('_', limit = 4)
        if (f.extension != "m4a" || p.size < 4) return null
        return Recording(Uri.fromFile(f), p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: 0, p[2] == "in", p[3])
    }

    private val STAMP get() = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US)
    private val NAME = Regex("""Call (\d{4}-\d\d-\d\d \d\d\.\d\d\.\d\d) (in|out)(?: (.+))?\.m4a""")

    /** Shared storage name, readable in a file manager: "Call 2026-12-31 20.01.50 in +48123456789.m4a". */
    private fun sharedName(start: Long, incoming: Boolean, number: String) =
        "Call ${STAMP.format(Date(start))} ${if (incoming) "in" else "out"}${digits(number).let { if (it.isEmpty()) "" else " $it" }}.m4a"

    /** Keeps the recording: into shared storage, or the app's folder before Android 10. The temporary file goes. */
    fun save(ctx: Context, p: Pending, dropOnFailure: Boolean = true): Boolean {
        val ok = if (!shared) p.file.renameTo(File(dir(ctx), fileName(p.start, p.length, p.incoming, p.number)))
        else runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, sharedName(p.start, p.incoming, p.number))
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, DIR)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
            try {
                ctx.contentResolver.openOutputStream(uri)!!.use { out -> p.file.inputStream().use { it.copyTo(out) } }
                ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                ctx.contentResolver.delete(uri, null, null); throw e
            }
            p.file.delete()
        }.getOrDefault(false)
        if (!ok && dropOnFailure) p.file.delete()
        return ok
    }

    private val lengths = java.util.concurrent.ConcurrentHashMap<Uri, Long>()

    /** Newest first. Recordings saved by an older version in the app's folder move to shared storage first. */
    fun list(ctx: Context): List<Recording> {
        cleanUp(ctx)
        val own = dir(ctx).listFiles().orEmpty().mapNotNull(::parse)
        if (!shared) return own.sortedByDescending { it.start }
        own.forEach { r -> File(r.uri.path!!).let { f -> save(ctx, Pending(f, r.start, r.length, r.incoming, r.number), dropOnFailure = false) } }
        val base = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val out = mutableListOf<Recording>()
        runCatching {
            ctx.contentResolver.query(base, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DURATION),
                "${MediaStore.Audio.Media.RELATIVE_PATH} = ?", arrayOf("$DIR/"), null)?.use { c ->
                while (c.moveToNext()) {
                    val m = NAME.matchEntire(c.getString(1) ?: continue) ?: continue
                    val uri = ContentUris.withAppendedId(base, c.getLong(0))
                    // Android fills in the length a moment after a file is saved.
                    val ms = c.getLong(2).takeIf { it > 0 } ?: lengths.getOrPut(uri) { length(ctx, uri) }
                    val start = runCatching { STAMP.parse(m.groupValues[1])!!.time }.getOrDefault(0L)
                    out += Recording(uri, start, ms, m.groupValues[2] == "in", m.groupValues[3])
                }
            }
        }
        return out.sortedByDescending { it.start }
    }

    private fun length(ctx: Context, uri: Uri): Long = runCatching {
        val r = MediaMetadataRetriever()
        try { r.setDataSource(ctx, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L } finally { r.release() }
    }.getOrDefault(0L)

    /** Temporary files neither recording nor waiting for Save: not saved, so deleted (also after a crash). */
    fun cleanUp(ctx: Context) {
        val busy = setOf(CallRecorder.file, CallRecorder.pending?.file) + synchronized(CallRecorder.saving) { CallRecorder.saving.toSet() }
        dir(ctx).listFiles().orEmpty().filter { it.name.startsWith("tmp_") && it !in busy }.forEach { it.delete() }
    }

    fun delete(ctx: Context, r: Recording) {
        if (r.uri.scheme == "file") File(r.uri.path!!).delete() else runCatching { ctx.contentResolver.delete(r.uri, null, null) }
    }

    fun count(ctx: Context) = list(ctx).size

    fun deleteAll(ctx: Context) = list(ctx).forEach { delete(ctx, it) }

    /** Opens the folder in Files (System Replacements), or else any file manager that opens folders. */
    fun openFolder(ctx: Context) {
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$DIR")
        // No read grant: Phone doesn't own the folder's address, and Android refuses to pass on what it doesn't have.
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
        runCatching { ctx.startActivity(Intent(view).setPackage("org.sysreplace.files")) }
            .recoverCatching { ctx.startActivity(view) }
            .onFailure { Toast.makeText(ctx, "No file manager to open $DIR", Toast.LENGTH_LONG).show() }
    }
}

// ----------------------------------------------------------------------------------------- recording

/**
 * Records every call while it is active, into a temporary file. After the call the call screen offers Save;
 * anything else deletes it. Normal apps can't use Android's call audio source, so this tries it and falls back
 * to the microphone: then the other person is only heard clearly on speaker.
 */
object CallRecorder {
    @Volatile var file: File? = null
    private var call: Call? = null
    /** A call is being recorded (or its recording is being finished). */
    var active by mutableStateOf(false)
    /** The ended call's recording, waiting for Save. */
    var pending by mutableStateOf<Pending?>(null)
    /** Save was tapped while the call was still being recorded: kept as soon as it ends. */
    var keep by mutableStateOf(false)

    /** Called by the call service on every change: starts once a call is answered, stops when that call ends. */
    fun update(ctx: Context, calls: List<Call>) {
        val recorded = call
        if (recorded != null) {
            if (recorded !in calls || recorded.state == Call.STATE_DISCONNECTED) {
                call = null
                runCatching { ctx.startService(Intent(ctx, RecordService::class.java).setAction("stop")) }.onFailure { active = false }
            }
            return
        }
        val active = calls.firstOrNull { it.state == Call.STATE_ACTIVE } ?: return
        if (!Recordings.enabled() || !Recordings.canRecord(ctx)) return
        val incoming = Build.VERSION.SDK_INT >= 29 && active.details.callDirection == Call.Details.DIRECTION_INCOMING
        call = active
        keep = false; abandoned = false
        val i = Intent(ctx, RecordService::class.java).putExtra("number", Ongoing.number(active)).putExtra("incoming", incoming)
        runCatching { ctx.startForegroundService(i); this.active = true }.onFailure { call = null }
    }

    /** Save: keeps the waiting recording, or the one still being recorded once it ends. */
    fun save(ctx: Context) {
        val p = pending
        if (p != null) {
            pending = null
            keepInBackground(ctx, p)
        } else if (active) keep = !keep
    }

    /** Files being copied into shared storage right now: not temporary leftovers. */
    val saving: MutableSet<File> = java.util.Collections.synchronizedSet(HashSet())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Copies the recording into shared storage off the main thread, then says how it went. */
    private fun keepInBackground(ctx: Context, p: Pending) {
        val app = ctx.applicationContext
        saving += p.file
        io.launch {
            val ok = runCatching { Recordings.save(app, p) }.getOrDefault(false)
            saving -= p.file
            withContext(Dispatchers.Main) { toast(app, if (ok) "Recording saved" else "Couldn't save the recording") }
        }
    }

    /** Not saved: the recording is deleted right away. */
    fun discard() {
        pending?.file?.delete()
        pending = null
    }

    /** The call screen went without Save: delete the waiting recording, or the one still finishing once it's done. */
    fun leave() {
        discard()
        if (active && !keep && call == null) abandoned = true
    }
    private var abandoned = false

    /** Called by the service when the recording ends. */
    internal fun finished(ctx: Context, p: Pending?) {
        active = false
        if (p == null) return
        if (abandoned) { abandoned = false; p.file.delete(); return }
        if (keep) {
            keep = false
            keepInBackground(ctx, p)
        } else {
            discard() // one waiting at a time: an older one not saved by now goes
            pending = p
        }
    }

    private fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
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
            .setContentTitle("Recording call").setContentText("Kept only if you tap Save recording")
            .setOngoing(true).setUsesChronometer(true).setContentIntent(open).build()
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(2, n)
        }.isSuccess
        started = System.currentTimeMillis()
        if (!ok || !begin(MediaRecorder.AudioSource.VOICE_CALL) && !begin(MediaRecorder.AudioSource.MIC)) {
            CallRecorder.finished(this, null); stopSelf(); return START_NOT_STICKY
        }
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
        var done: Pending? = null
        recorder?.let { r ->
            val ok = runCatching { r.stop() }.isSuccess
            r.release()
            val length = System.currentTimeMillis() - started
            if (f != null) { if (ok && length > 1000) done = Pending(f, started, length, incoming, number) else f.delete() }
        }
        recorder = null; CallRecorder.file = null
        CallRecorder.finished(this, done)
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
    var playing by remember { mutableStateOf<Uri?>(null) }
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
    fun play(f: Uri) {
        player[0]?.release(); player[0] = null
        if (playing == f) { playing = null; return }
        playing = runCatching {
            player[0] = MediaPlayer().apply { setDataSource(ctx, f); prepare(); start(); setOnCompletionListener { playing = null } }
            f
        }.getOrNull()
    }

    if (list.isEmpty()) return Empty(if (query.isNotBlank()) "No recordings match" else
        "No recordings yet. Every call is recorded while it lasts; tap Save recording on the call screen to keep it here " +
            (if (Recordings.shared) "(in ${Recordings.DIR}). " else ". ") + "Calls you don't save are deleted right away.\n\nAndroid only lets the phone maker's own app record the other person directly, " +
            "so they may only be heard clearly on speaker.")
    LazyColumn(Modifier.fillMaxSize()) {
        items(list, key = { it.uri.toString() }) { r ->
            val name = remember(r.number, version) { Contacts.nameOf(ctx, r.number) }
            Column(Modifier.fillMaxWidth().clickable { play(r.uri) }.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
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
                    IconButton(onClick = { play(r.uri) }) { Icon(if (playing == r.uri) Icons.Filled.Stop else Icons.Filled.PlayArrow, if (playing == r.uri) "Stop" else "Play") }
                    if (Recordings.shared) IconButton(onClick = { Recordings.openFolder(ctx) }) { Icon(Icons.Outlined.FolderOpen, "Open folder") }
                    IconButton(onClick = { toDelete = r }) { Icon(Icons.Filled.Delete, "Delete") }
                }
                if (playing == r.uri) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(start = 58.dp, end = 16.dp, top = 6.dp))
            }
        }
    }
    toDelete?.let { r ->
        AlertDialog(onDismissRequest = { toDelete = null }, title = { Text("Delete recording?") },
            text = { Text((Contacts.nameOf(ctx, r.number) ?: formatNumber(r.number)) + " · " + whenText(ctx, r.start)) },
            confirmButton = { TextButton(onClick = { if (playing == r.uri) play(r.uri); Recordings.delete(ctx, r); toDelete = null; reload++ }) {
                Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } })
    }
}
