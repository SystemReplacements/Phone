package org.sysreplace.phone

import android.app.Activity
import android.app.IntentService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import androidx.core.content.FileProvider
import org.sysreplace.common.SRSettings
import java.io.File
import android.app.Notification

// ---------------------------------------------------------------------------------------------- sending

object Sms {
    const val EXTRA_URI = "uri"

    /**
     * The SIM to send with: the one chosen in settings, else the phone's default for texts. With two SIMs and
     * "ask every time" there is no default (-1), and sending with -1 fails, so then the first active SIM is used.
     */
    fun subscription(ctx: Context): Int {
        val active = runCatching { ctx.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().map { it.subscriptionId } }
            .getOrDefault(emptyList())
        val chosen = SRSettings.string("ph_sms_sim", "-1").toIntOrNull() ?: -1
        if (chosen >= 0 && (active.isEmpty() || chosen in active)) return chosen
        val def = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (def >= 0) return def
        return active.firstOrNull() ?: -1
    }

    fun manager(ctx: Context, subId: Int = subscription(ctx)): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java).let { if (subId >= 0) it.createForSubscriptionId(subId) else it }
        else @Suppress("DEPRECATION") (if (subId >= 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault())

    /** Sends [text] to each address, storing it in the conversation; a failed message can be retried. */
    fun send(ctx: Context, addresses: List<String>, text: String) {
        if (text.isBlank() || addresses.isEmpty()) return
        val thread = runCatching { Messages.threadFor(ctx, addresses) }.getOrNull()
        val sub = subscription(ctx)
        for (to in addresses) {
            val uri = runCatching {
                ctx.contentResolver.insert(Telephony.Sms.CONTENT_URI, ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, to); put(Telephony.Sms.BODY, text); put(Telephony.Sms.DATE, System.currentTimeMillis())
                    put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1); put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                    if (thread != null) put(Telephony.Sms.THREAD_ID, thread)
                    if (sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
                })
            }.getOrNull()
            // Not being able to save it in the conversation is no reason not to send it.
            sendStored(ctx, uri, to, text, sub)
        }
    }

    fun sendStored(ctx: Context, uri: Uri?, to: String, text: String, sub: Int = subscription(ctx)) {
        val sent = uri?.let {
            PendingIntent.getBroadcast(ctx, it.hashCode(), Intent(ctx, SmsSentReceiver::class.java).setData(it),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        runCatching {
            val sm = manager(ctx, sub)
            val parts = sm.divideMessage(text)
            if (parts.size <= 1) sm.sendTextMessage(to, null, text, sent, null)
            else sm.sendMultipartTextMessage(to, null, parts, ArrayList(parts.map { sent }), null)
        }.onFailure { e ->
            uri?.let { setBox(ctx, it, Telephony.Sms.MESSAGE_TYPE_FAILED) }
            failed(ctx, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Says why a text didn't go, so it isn't a silent failure. */
    fun failed(ctx: Context, why: String) = android.os.Handler(android.os.Looper.getMainLooper()).post {
        android.widget.Toast.makeText(ctx.applicationContext, "Message not sent: $why", android.widget.Toast.LENGTH_LONG).show()
    }

    fun setBox(ctx: Context, uri: Uri, type: Int) = runCatching {
        ctx.contentResolver.update(uri, ContentValues().apply { put(Telephony.Sms.TYPE, type) }, null, null)
    }

    fun retry(ctx: Context, m: Message) {
        val uri = Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, "${m.id}")
        setBox(ctx, uri, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
        sendStored(ctx, uri, m.address, m.body)
    }

    fun isDefault(ctx: Context) = Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName
}

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val uri = intent.data ?: return
        val ok = resultCode == Activity.RESULT_OK
        Sms.setBox(ctx, uri, if (ok) Telephony.Sms.MESSAGE_TYPE_SENT else Telephony.Sms.MESSAGE_TYPE_FAILED)
        if (!ok) Sms.failed(ctx, when (resultCode) {
            android.telephony.SmsManager.RESULT_ERROR_NO_SERVICE -> "no signal"
            android.telephony.SmsManager.RESULT_ERROR_RADIO_OFF -> "mobile network is off"
            android.telephony.SmsManager.RESULT_ERROR_NULL_PDU, android.telephony.SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "the network refused it (code $resultCode)"
            else -> "error $resultCode"
        })
    }
}

// -------------------------------------------------------------------------------------------- receiving

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        val from = msgs[0].displayOriginatingAddress ?: return
        val body = msgs.joinToString("") { it.displayMessageBody ?: "" }
        if (Blocked.isBlocked(ctx, from)) return
        val sub = intent.getIntExtra("subscription", -1)
        val thread = Messages.threadFor(ctx, listOf(from))
        ctx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, ContentValues().apply {
            put(Telephony.Sms.ADDRESS, from); put(Telephony.Sms.BODY, body); put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.DATE_SENT, msgs[0].timestampMillis); put(Telephony.Sms.READ, 0); put(Telephony.Sms.SEEN, 0)
            put(Telephony.Sms.THREAD_ID, thread); put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
        })
        Notify.message(ctx, thread, listOf(from), body)
    }
}

/** Reply and mark-as-read buttons on message notifications. */
class SmsActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val thread = intent.getLongExtra("thread", -1)
        val addresses = intent.getStringArrayExtra("to")?.toList().orEmpty()
        when (intent.action) {
            "reply" -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("text")?.toString() ?: return
                Sms.send(ctx, addresses, text)
                Messages.markRead(ctx, thread)
            }
            "read" -> Messages.markRead(ctx, thread)
        }
        Notify.cancelMessage(ctx, thread)
    }
}

/** "Reply with a message" when declining a call. */
@Suppress("DEPRECATION")
class QuickReplyService : IntentService("QuickReply") {
    override fun onHandleIntent(intent: Intent?) {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val to = intent.data?.schemeSpecificPart?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return
        Sms.send(this, to, text)
    }
}

// --------------------------------------------------------------------------------------------------- MMS

/** A picture message arrived: the phone only gets a link, so download it through the carrier. */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pdu = intent.getByteArrayExtra("data") ?: return
        val from = Mms.sender(pdu)
        if (from != null && Blocked.isBlocked(ctx, from)) return
        val sub = intent.getIntExtra("subscription", -1)
        val url = Mms.contentLocation(pdu)
        // Not lost silently: a notification says so (with Try again when there is a link to try).
        if (url == null) Mms.failedNotice(ctx, null, from, sub)
        else if (!Mms.download(ctx, url, from, sub)) Mms.failedNotice(ctx, url, from, sub)
    }
}

/** The download finished (or failed); also "Try again" on the couldn't-download notification. */
class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val url = intent.getStringExtra("url")
        val from = intent.getStringExtra("from")
        val sub = intent.getIntExtra("sub", -1)
        if (intent.action == "retry") {
            if (url == null) return
            Mms.cancelFailedNotice(ctx, url)
            if (!Mms.download(ctx, url, from, sub)) Mms.failedNotice(ctx, url, from, sub)
            return
        }
        val file = File(intent.getStringExtra("file") ?: return)
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        Thread {
            val stored = ok && file.exists() && runCatching { Mms.store(ctx, file.readBytes()) }.getOrDefault(false)
            if (!stored) Mms.failedNotice(ctx, url, from, sub)
            file.delete(); pending.finish()
        }.start()
    }
}

/** Just enough of the MMS (WAP binary) format to read a received message. */
object Mms {
    fun contentLocation(pdu: ByteArray): String? {
        val h = headers(pdu) ?: return null
        return (h.values[0x83] as? ByteArray)?.let(::text)
    }

    /** Who sent it, from the arrival notice (for the couldn't-download notification), or null. */
    fun sender(pdu: ByteArray): String? = headers(pdu)?.let { h -> runCatching { fromOf(h) }.getOrNull() }

    private fun fromOf(h: Parsed): String? = (h.values[0x89] as? ByteArray)?.let { r ->
        val i = if ((r[0].toInt() and 0xFF) == 31) 1 + uintvar(r, 1).second else 1
        if ((r[i].toInt() and 0xFF) == 0x80) address(encodedString(r.copyOfRange(i + 1, r.size))) else null
    }

    /** Asks the carrier for the message; false when Android refused to start the download. */
    fun download(ctx: Context, url: String, from: String?, sub: Int): Boolean = runCatching {
        val dir = File(ctx.cacheDir, "mms").apply { mkdirs() }
        val file = File(dir, "${System.currentTimeMillis()}.pdu")
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        for (p in listOf("com.android.phone", "com.android.mms.service")) ctx.grantUriPermission(p, uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val done = PendingIntent.getBroadcast(ctx, file.name.hashCode(), Intent(ctx, MmsDownloadedReceiver::class.java).putExtra("file", file.path)
            .putExtra("url", url).putExtra("from", from).putExtra("sub", sub),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        Sms.manager(ctx, sub).downloadMultimediaMessage(ctx, url, uri, null, done)
    }.isSuccess

    private fun noticeId(url: String?) = 200_000 + ((url ?: "").hashCode() and 0xFFFF)

    /** "Picture message from … couldn't be downloaded", with Try again when there is a link. */
    fun failedNotice(ctx: Context, url: String?, from: String?, sub: Int) {
        Notify.channels(ctx)
        val who = from?.let { displayName(ctx, listOf(it)) } ?: "unknown sender"
        val b = Notification.Builder(ctx, Notify.MESSAGES)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Picture message from $who couldn't be downloaded")
            .setContentText(if (url != null) "Check mobile data, then tap Try again" else "Ask them to send it again")
            .setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true)
        if (url != null) {
            val retry = PendingIntent.getBroadcast(ctx, noticeId(url), Intent(ctx, MmsDownloadedReceiver::class.java).setAction("retry")
                .putExtra("url", url).putExtra("from", from).putExtra("sub", sub), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Try again", retry).build())
        }
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(noticeId(url), b.build()) }
    }

    fun cancelFailedNotice(ctx: Context, url: String) = ctx.getSystemService(NotificationManager::class.java).cancel(noticeId(url))

    private class Parsed(val values: Map<Int, Any>, val tos: List<String>, val bodyStart: Int, val contentType: Any?)

    /** Reads the header fields; values are raw bytes, except To which is collected. */
    private fun headers(b: ByteArray): Parsed? = runCatching {
        var i = 0; val values = HashMap<Int, Any>(); val tos = ArrayList<String>(); var ct: Any? = null
        while (i < b.size) {
            val name = b[i].toInt() and 0xFF
            if (name < 0x80) { // unknown text header: skip name and value strings
                while (b[i].toInt() != 0) i++; i++; while (b[i].toInt() != 0) i++; i++; continue
            }
            i++
            val start = i
            i = skipValue(b, i)
            val raw = b.copyOfRange(start, i)
            when (name and 0x7F) {
                0x17 -> tos += encodedString(raw)
                0x04 -> { ct = raw; values[0x84] = raw; return@runCatching Parsed(values, tos, i, ct) }
                else -> values[name] = raw
            }
        }
        Parsed(values, tos, i, ct)
    }.getOrNull()

    /** WSP generic rule: 0-30 length-prefixed, 31 uintvar length, 32-127 text up to NUL, 128+ one byte. */
    private fun skipValue(b: ByteArray, at: Int): Int {
        val v = b[at].toInt() and 0xFF
        return when {
            v <= 30 -> at + 1 + v
            v == 31 -> { val (len, n) = uintvar(b, at + 1); at + 1 + n + len }
            v < 128 -> { var i = at; while (b[i].toInt() != 0) i++; i + 1 }
            else -> at + 1
        }
    }

    private fun uintvar(b: ByteArray, at: Int): Pair<Int, Int> {
        var value = 0; var i = at
        while (true) { val x = b[i].toInt() and 0xFF; value = (value shl 7) or (x and 0x7F); i++; if (x and 0x80 == 0) break }
        return value to (i - at)
    }

    private fun text(raw: ByteArray): String {
        var s = 0; if (raw.isNotEmpty() && raw[0].toInt() == 0x7F) s = 1
        var e = raw.size; while (e > s && raw[e - 1].toInt() == 0) e--
        return String(raw, s, e - s, Charsets.UTF_8)
    }

    /** Text-string, or length + charset + text. */
    private fun encodedString(raw: ByteArray): String {
        val v = raw[0].toInt() and 0xFF
        if (v >= 32) return text(raw)
        var i = if (v == 31) 1 + uintvar(raw, 1).second else 1
        i = skipValue(raw, i) // charset
        return text(raw.copyOfRange(i, raw.size))
    }

    private fun address(s: String) = s.substringBefore("/TYPE=")

    private val WELL_KNOWN = mapOf(0x03 to "text/plain", 0x1D to "image/gif", 0x1E to "image/jpeg", 0x20 to "image/png", 0x21 to "image/vnd.wap.wbmp",
        0x33 to "application/vnd.wap.multipart.related", 0x23 to "application/vnd.wap.multipart.mixed")

    private fun mediaType(raw: ByteArray, at: Int = 0): String {
        val v = raw[at].toInt() and 0xFF
        return when {
            v >= 0x80 -> WELL_KNOWN[v and 0x7F] ?: "application/octet-stream"
            v >= 32 -> { var e = at; while (e < raw.size && raw[e].toInt() != 0) e++; String(raw, at, e - at) }
            else -> mediaType(raw, at + if (v == 31) 1 + uintvar(raw, at + 1).second else 1)
        }
    }

    /** Stores a downloaded message (M-Retrieve.conf) in the phone's message database and notifies. False: couldn't. */
    fun store(ctx: Context, b: ByteArray): Boolean {
        val h = headers(b) ?: return false
        val from = fromOf(h) ?: return false
        if (Blocked.isBlocked(ctx, from)) return true
        val dateRaw = h.values[0x85] as? ByteArray
        val date = dateRaw?.let { r -> var x = 0L; for (k in 1..r[0].toInt()) x = (x shl 8) or (r[k].toLong() and 0xFF); x } ?: (System.currentTimeMillis() / 1000)
        val subject = (h.values[0x96] as? ByteArray)?.let(::encodedString)
        val recipients = (listOf(from) + if (h.tos.size > 1) h.tos.map(::address) else emptyList()).distinctBy { android.telephony.PhoneNumberUtils.normalizeNumber(it) }
        val thread = Messages.threadFor(ctx, recipients)
        val cr = ctx.contentResolver
        val msg = cr.insert(Telephony.Mms.Inbox.CONTENT_URI, ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, thread); put(Telephony.Mms.DATE, date); put(Telephony.Mms.READ, 0); put(Telephony.Mms.SEEN, 0)
            put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_INBOX); put(Telephony.Mms.MESSAGE_TYPE, 132)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related"); put(Telephony.Mms.MMS_VERSION, 18)
            subject?.let { put(Telephony.Mms.SUBJECT, it); put(Telephony.Mms.SUBJECT_CHARSET, 106) }
        }) ?: return false
        val id = msg.lastPathSegment
        cr.insert(Uri.parse("content://mms/$id/addr"), ContentValues().apply { put("address", from); put("type", 137); put("charset", 106) })
        // Body: multipart entries.
        var i = h.bodyStart; var texts = ""; var pictures = 0
        val (count, n) = uintvar(b, i); i += n
        repeat(count) {
            val (hl, a) = uintvar(b, i); i += a
            val (dl, c) = uintvar(b, i); i += c
            val type = mediaType(b.copyOfRange(i, i + hl))
            val data = b.copyOfRange(i + hl, i + hl + dl)
            i += hl + dl
            val partUri = Uri.parse("content://mms/$id/part")
            if (type == "text/plain") {
                val t = String(data, Charsets.UTF_8); texts += (if (texts.isEmpty()) "" else "\n") + t
                cr.insert(partUri, ContentValues().apply { put("ct", type); put("chset", 106); put("text", t) })
            } else if (type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/")) {
                pictures++
                cr.insert(partUri, ContentValues().apply { put("ct", type) })?.let { p -> cr.openOutputStream(p)?.use { it.write(data) } }
            }
        }
        Notify.message(ctx, thread, recipients, texts.ifBlank { if (pictures > 0) "Picture" else subject ?: "Message" })
        return true
    }
}

// ----------------------------------------------------------------------------------------- notifications

object Notify {
    const val MESSAGES = "messages"
    const val INCOMING = "incoming_calls"
    const val ONGOING = "ongoing_call"

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH))
        // The system plays the ringtone for calls; this channel only shows the call.
        nm.createNotificationChannel(NotificationChannel(INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        nm.createNotificationChannel(NotificationChannel(ONGOING, "Current call", NotificationManager.IMPORTANCE_LOW))
    }

    private fun id(thread: Long) = 1000 + (thread % 100000).toInt()

    fun message(ctx: Context, thread: Long, addresses: List<String>, text: String) {
        channels(ctx)
        if (MainActivity.openThread == thread) return // already on screen
        val open = PendingIntent.getActivity(ctx, id(thread), Intent(ctx, MainActivity::class.java).putExtra("thread", thread)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun action(a: String, mutable: Boolean) = PendingIntent.getBroadcast(ctx, id(thread) * 4 + a.length,
            Intent(ctx, SmsActionReceiver::class.java).setAction(a).putExtra("thread", thread).putExtra("to", addresses.toTypedArray()),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        val reply = Notification.Action.Builder(null, "Reply", action("reply", true))
            .addRemoteInput(RemoteInput.Builder("text").setLabel("Message").build()).build()
        val n = Notification.Builder(ctx, MESSAGES)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(displayName(ctx, addresses)).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE).setContentIntent(open).setAutoCancel(true)
            .addAction(reply).addAction(Notification.Action.Builder(null, "Mark as read", action("read", false)).build())
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(id(thread), n) }
    }

    fun cancelMessage(ctx: Context, thread: Long) = ctx.getSystemService(NotificationManager::class.java).cancel(id(thread))
}
