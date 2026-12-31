package org.sysreplace.phone

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.BlockedNumberContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import java.util.Locale

// ------------------------------------------------------------------------------------------------ models

data class Number(val number: String, val type: Int, val label: String?) {
    fun typeName(ctx: Context): String = Phone.getTypeLabel(ctx.resources, type, label).toString()
}

data class Contact(
    val id: Long, val lookup: String, val name: String, val starred: Boolean, val photo: String?,
    val numbers: List<Number>,
) {
    /** Digits of the name on a phone keypad, for T9 search. */
    val t9: String by lazy { name.lowercase(Locale.ROOT).map { T9[it] ?: if (it.isDigit()) it else ' ' }.joinToString("") }
}

data class ContactDetail(val contact: Contact, val emails: List<String>, val rawId: Long?)

data class CallEntry(
    val id: Long, val number: String, val name: String?, val type: Int, val date: Long, val duration: Long,
    val count: Int = 1, val ids: List<Long> = listOf(id),
)

data class Conversation(val id: Long, val addresses: List<String>, val snippet: String, val date: Long, val unread: Boolean)

data class Message(
    val id: Long, val mms: Boolean, val address: String, val body: String, val date: Long,
    /** Telephony.Sms.MESSAGE_TYPE_*: 1 received, 2 sent, 4 sending, 5 failed, 6 queued */
    val box: Int, val images: List<Uri> = emptyList(),
) {
    val incoming get() = box == 1
}

private val T9 = buildMap {
    listOf("2" to "abcąć", "3" to "defęé", "4" to "ghi", "5" to "jklł", "6" to "mnoóń", "7" to "pqrsś", "8" to "tuv", "9" to "wxyzźż")
        .forEach { (d, letters) -> letters.forEach { put(it, d[0]) } }
}

private inline fun <T> Cursor?.rows(f: (Cursor) -> T): List<T> = this?.use { c -> buildList { while (c.moveToNext()) add(f(c)) } } ?: emptyList()
private fun Cursor.str(col: String): String? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getString(it) }
private fun Cursor.long(col: String): Long = getColumnIndex(col).let { if (it < 0 || isNull(it)) 0L else getLong(it) }
private fun Cursor.int(col: String): Int = getColumnIndex(col).let { if (it < 0 || isNull(it)) 0 else getInt(it) }

fun sameNumber(a: String, b: String) = PhoneNumberUtils.compare(a, b)

// ---------------------------------------------------------------------------------------------- contacts

object Contacts {
    /** Every contact, or only the one with id [only]. */
    fun all(ctx: Context, only: Long? = null): List<Contact> = runCatching {
        val cr = ctx.contentResolver
        val args = only?.let { arrayOf("$it") }
        val numbers = cr.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER, Phone.TYPE, Phone.LABEL),
            only?.let { "${Phone.CONTACT_ID}=?" }, args, null)
            .rows { it.long(Phone.CONTACT_ID) to Number(it.str(Phone.NUMBER) ?: "", it.int(Phone.TYPE), it.str(Phone.LABEL)) }
            .groupBy({ it.first }, { it.second })
        cr.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY,
            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, ContactsContract.Contacts.STARRED, ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),
            only?.let { "${ContactsContract.Contacts._ID}=?" }, args, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY + " COLLATE LOCALIZED ASC").rows {
            val id = it.long(ContactsContract.Contacts._ID)
            Contact(id, it.str(ContactsContract.Contacts.LOOKUP_KEY) ?: "", it.str(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY) ?: "",
                it.int(ContactsContract.Contacts.STARRED) == 1, it.str(ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),
                numbers[id].orEmpty().distinctBy { n -> PhoneNumberUtils.normalizeNumber(n.number) })
        }
    }.getOrDefault(emptyList())

    fun detail(ctx: Context, id: Long): ContactDetail? = runCatching {
        val c = all(ctx, only = id).firstOrNull() ?: return null // just this one, not every contact
        val cr = ctx.contentResolver
        val emails = cr.query(Email.CONTENT_URI, arrayOf(Email.ADDRESS), "${Email.CONTACT_ID}=?", arrayOf("$id"), null).rows { it.str(Email.ADDRESS) ?: "" }
        val raw = cr.query(ContactsContract.RawContacts.CONTENT_URI, arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.CONTACT_ID}=?", arrayOf("$id"), null).rows { it.long(ContactsContract.RawContacts._ID) }.firstOrNull()
        ContactDetail(c, emails.distinct(), raw)
    }.getOrNull()

    // Filled from the main thread and from background loads, so synchronized.
    private val names: MutableMap<String, String?> = java.util.Collections.synchronizedMap(HashMap())

    /** The contact name for a phone number, or null. Cached; [forget] after contacts change. */
    fun nameOf(ctx: Context, number: String): String? {
        if (number.isBlank()) return null
        fun lookup(n: String) = runCatching {
            ctx.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(n)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null).rows { it.str(ContactsContract.PhoneLookup.DISPLAY_NAME) }.firstOrNull()
        }.getOrNull()
        return names.getOrPut(number) {
            // Some networks drop the "+" of international numbers (4477… for +4477…): try it with the "+" too.
            lookup(number) ?: if (!number.startsWith("+") && number.count { it.isDigit() } >= 11) lookup("+$number") else null
        }
    }

    fun idOf(ctx: Context, number: String): Long? = runCatching {
        ctx.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
            arrayOf(ContactsContract.PhoneLookup._ID), null, null, null).rows { it.long(ContactsContract.PhoneLookup._ID) }.firstOrNull()
    }.getOrNull()

    fun forget() = names.clear()

    fun star(ctx: Context, id: Long, on: Boolean) {
        ctx.contentResolver.update(ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id),
            ContentValues().apply { put(ContactsContract.Contacts.STARRED, if (on) 1 else 0) }, null, null)
    }

    fun delete(ctx: Context, c: Contact) {
        ctx.contentResolver.delete(Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_LOOKUP_URI, c.lookup), null, null)
        forget()
    }

    /** Creates a contact (rawId null) or replaces the name, numbers and emails of an existing one. */
    fun save(ctx: Context, rawId: Long?, name: String, numbers: List<Pair<String, Int>>, emails: List<String>): Boolean = runCatching {
        val ops = ArrayList<ContentProviderOperation>()
        val back: Int
        if (rawId == null) {
            ops += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null).withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build()
            back = 0
        } else {
            back = -1
            val sel = "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE} IN (?,?,?)"
            ops += ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI)
                .withSelection(sel, arrayOf("$rawId", StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)).build()
        }
        fun data(mime: String) = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI).let {
            if (back == 0) it.withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0) else it.withValue(ContactsContract.Data.RAW_CONTACT_ID, rawId)
        }.withValue(ContactsContract.Data.MIMETYPE, mime)
        ops += data(StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name).build()
        numbers.filter { it.first.isNotBlank() }.forEach { (n, t) -> ops += data(Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, n).withValue(Phone.TYPE, t).build() }
        emails.filter { it.isNotBlank() }.forEach { ops += data(Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, it).withValue(Email.TYPE, Email.TYPE_HOME).build() }
        ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        forget(); true
    }.getOrDefault(false)
}

// -------------------------------------------------------------------------------------------- call log

object Calls {
    fun recent(ctx: Context, limit: Int = 500): List<CallEntry> = runCatching {
        val raw = ctx.contentResolver.query(CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("limit", "$limit").build(),
            arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            null, null, CallLog.Calls.DATE + " DESC").rows {
            CallEntry(it.long(CallLog.Calls._ID), it.str(CallLog.Calls.NUMBER) ?: "", it.str(CallLog.Calls.CACHED_NAME)?.takeIf { n -> n.isNotBlank() },
                it.int(CallLog.Calls.TYPE), it.long(CallLog.Calls.DATE), it.long(CallLog.Calls.DURATION))
        }
        // Consecutive calls with the same number and kind on the same day become one row.
        val out = ArrayList<CallEntry>()
        for (c in raw) {
            val last = out.lastOrNull()
            if (last != null && last.type == c.type && sameNumber(last.number, c.number) && sameDay(last.date, c.date))
                out[out.lastIndex] = last.copy(count = last.count + 1, ids = last.ids + c.id)
            else out += c
        }
        out
    }.getOrDefault(emptyList())

    fun delete(ctx: Context, ids: List<Long>) {
        ctx.contentResolver.delete(CallLog.Calls.CONTENT_URI, "${CallLog.Calls._ID} IN (${ids.joinToString(",")})", null)
    }

    fun clear(ctx: Context) { ctx.contentResolver.delete(CallLog.Calls.CONTENT_URI, null, null) }

    fun markSeen(ctx: Context) = runCatching {
        ctx.contentResolver.update(CallLog.Calls.CONTENT_URI, ContentValues().apply { put(CallLog.Calls.NEW, 0); put(CallLog.Calls.IS_READ, 1) },
            "${CallLog.Calls.NEW}=1 AND ${CallLog.Calls.TYPE}=${CallLog.Calls.MISSED_TYPE}", null)
    }
}

fun sameDay(a: Long, b: Long): Boolean {
    val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
    val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
    return ca[java.util.Calendar.YEAR] == cb[java.util.Calendar.YEAR] && ca[java.util.Calendar.DAY_OF_YEAR] == cb[java.util.Calendar.DAY_OF_YEAR]
}

// ------------------------------------------------------------------------------------------- blocking

object Blocked {
    fun can(ctx: Context) = runCatching { BlockedNumberContract.canCurrentUserBlockNumbers(ctx) }.getOrDefault(false)
    fun isBlocked(ctx: Context, n: String) = runCatching { BlockedNumberContract.isBlocked(ctx, n) }.getOrDefault(false)
    fun block(ctx: Context, n: String) = runCatching {
        ctx.contentResolver.insert(BlockedNumberContract.BlockedNumbers.CONTENT_URI,
            ContentValues().apply { put(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER, n) }); Unit
    }
    fun unblock(ctx: Context, n: String) = runCatching { BlockedNumberContract.unblock(ctx, n); Unit }
    fun all(ctx: Context): List<String> = runCatching {
        ctx.contentResolver.query(BlockedNumberContract.BlockedNumbers.CONTENT_URI, arrayOf(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER),
            null, null, null).rows { it.str(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER) ?: "" }
    }.getOrDefault(emptyList())
}

// ------------------------------------------------------------------------------------------- messages

object Messages {
    private val CONVERSATIONS: Uri = Uri.parse("content://mms-sms/conversations?simple=true")
    private val CANONICAL: Uri = Uri.parse("content://mms-sms/canonical-addresses")

    /** Every conversation, or only the one with id [only]. */
    fun conversations(ctx: Context, only: Long? = null): List<Conversation> = runCatching {
        val cr = ctx.contentResolver
        val addresses = cr.query(CANONICAL, arrayOf("_id", "address"), null, null, null).rows { it.long("_id") to (it.str("address") ?: "") }.toMap()
        cr.query(CONVERSATIONS, arrayOf("_id", "recipient_ids", "snippet", "date", "read", "message_count"),
            only?.let { "_id=?" }, only?.let { arrayOf("$it") }, "date DESC").rows { c ->
            Conversation(c.long("_id"), (c.str("recipient_ids") ?: "").split(' ').mapNotNull { it.toLongOrNull()?.let(addresses::get) },
                c.str("snippet") ?: "", c.long("date"), c.int("read") == 0) to c.int("message_count")
        }.filter { it.second > 0 && it.first.addresses.isNotEmpty() }.map { it.first }
    }.getOrDefault(emptyList())

    fun thread(ctx: Context, threadId: Long): List<Message> = runCatching {
        val cr = ctx.contentResolver
        val sms = cr.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
            "${Telephony.Sms.THREAD_ID}=?", arrayOf("$threadId"), null).rows {
            Message(it.long(Telephony.Sms._ID), false, it.str(Telephony.Sms.ADDRESS) ?: "", it.str(Telephony.Sms.BODY) ?: "",
                it.long(Telephony.Sms.DATE), it.int(Telephony.Sms.TYPE))
        }
        val mms = cr.query(Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
            "${Telephony.Mms.THREAD_ID}=?", arrayOf("$threadId"), null).rows { Triple(it.long(Telephony.Mms._ID), it.long(Telephony.Mms.DATE) * 1000, it.int(Telephony.Mms.MESSAGE_BOX)) }
            .map { (id, date, box) ->
                val parts = cr.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid=?", arrayOf("$id"), null)
                    .rows { Triple(it.long("_id"), it.str("ct") ?: "", it.str("text")) }
                val text = parts.filter { it.second == "text/plain" }.joinToString("\n") { it.third ?: "" }
                val images = parts.filter { it.second.startsWith("image/") }.map { Uri.parse("content://mms/part/${it.first}") }
                val from = cr.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), "type=137", null, null).rows { it.str("address") ?: "" }.firstOrNull() ?: ""
                Message(id, true, from, text, date, if (box == 1) 1 else 2, images)
            }
        (sms + mms).sortedBy { it.date }
    }.getOrDefault(emptyList())

    fun markRead(ctx: Context, threadId: Long) = runCatching {
        val v = ContentValues().apply { put("read", 1); put("seen", 1) }
        ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, v, "thread_id=? AND read=0", arrayOf("$threadId"))
        ctx.contentResolver.update(Telephony.Mms.CONTENT_URI, v, "thread_id=? AND read=0", arrayOf("$threadId"))
    }

    fun deleteThread(ctx: Context, threadId: Long) = runCatching {
        ctx.contentResolver.delete(ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, threadId), null, null)
    }

    fun deleteMessage(ctx: Context, m: Message) = runCatching {
        ctx.contentResolver.delete(ContentUris.withAppendedId(if (m.mms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI, m.id), null, null)
    }

    fun threadFor(ctx: Context, addresses: List<String>): Long = Telephony.Threads.getOrCreateThreadId(ctx, addresses.toSet())

    fun unreadCount(ctx: Context): Int = runCatching {
        ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf("_id"), "read=0", null, null)?.use { it.count } ?: 0
    }.getOrDefault(0)
}

/** "Anna", "Anna, Tom" or the number. */
fun displayName(ctx: Context, addresses: List<String>): String =
    addresses.joinToString(", ") { Contacts.nameOf(ctx, it) ?: PhoneNumberUtils.formatNumber(it, Locale.getDefault().country) ?: it }
