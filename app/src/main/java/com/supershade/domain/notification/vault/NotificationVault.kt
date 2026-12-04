package com.supershade.domain.notification.vault

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.provider.Settings
import android.util.Log
import com.supershade.domain.notification.DismissedNotificationRecord
import com.supershade.domain.notification.model.ShadeCategory
import com.supershade.domain.notification.model.ShadeNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

/**
 * The Vault: SuperShade's own copy of the shade, so notifications survive a restart.
 *
 * Android drops every notification at shutdown and sends no removal callback for it, so a row
 * still here after the boot count changes is one the user never dealt with. Those come back as
 * restored cards. PendingIntents can't be saved, so restored cards have no action buttons and a
 * tap opens the app.
 *
 * Plain framework SQLite on purpose: no KSP to keep in step with the Kotlin version.
 * Every write runs on one background thread, in order.
 */
class NotificationVault(context: Context) {

    private val appContext = context.applicationContext
    private val helper = Helper(appContext)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val json = Json { ignoreUnknownKeys = true }
    private val prefs = appContext.getSharedPreferences("vault", Context.MODE_PRIVATE)

    /** What [load] found: the saved shade and whether the phone restarted since it was saved. */
    class Snapshot(
        val rebooted: Boolean,
        /** Rows to show as restored cards now. */
        val restored: List<ShadeNotification>,
        /** Rows saved as live this boot; the listener replay confirms or prunes them. */
        val liveKeys: Set<String>,
        val pinnedKeys: Set<String>,
        val history: List<DismissedNotificationRecord>,
    )

    /** Reads the Vault. Call once at startup, off the main thread. */
    fun load(): Snapshot {
        val boot = currentBootCount()
        val lastBoot = prefs.getInt(KEY_BOOT, -1)
        val rebooted = boot != -1 && lastBoot != -1 && boot != lastBoot
        prefs.edit().putInt(KEY_BOOT, boot).apply()

        val db = helper.writableDatabase
        if (rebooted) {
            // Nothing from the last boot is live any more.
            db.execSQL("UPDATE entries SET restored = 1")
        }
        val restored = mutableListOf<ShadeNotification>()
        val live = mutableSetOf<String>()
        val pinned = mutableSetOf<String>()
        db.rawQuery("SELECT key, payload, large_icon, pinned, restored FROM entries ORDER BY post_time DESC", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                if (c.getInt(3) == 1) pinned += key
                if (c.getInt(4) == 1) {
                    val record = runCatching { json.decodeFromString(Record.serializer(), c.getString(1)) }.getOrNull()
                    if (record == null) {
                        db.delete("entries", "key = ?", arrayOf(key))
                        continue
                    }
                    restored += record.toShadeNotification(c.getBlob(2))
                } else {
                    live += key
                }
            }
        }
        val history = runCatching {
            prefs.getString(KEY_HISTORY, null)?.let { json.decodeFromString(HistoryList.serializer(), it).items }
        }.getOrNull().orEmpty().map { it.toRecord() }
        Log.i(TAG, "Loaded: rebooted=$rebooted restored=${restored.size} live=${live.size} pinned=${pinned.size}")
        return Snapshot(rebooted, restored, live, pinned, history)
    }

    /** Saves or refreshes a live notification. */
    fun save(note: ShadeNotification, pinned: Boolean) {
        val record = Record.from(note)
        val icon = note.largeIcon
        io.launch {
            val values = ContentValues().apply {
                put("key", note.key)
                put("package", note.packageName)
                put("post_time", note.postTime)
                put("payload", json.encodeToString(Record.serializer(), record))
                put("large_icon", icon?.let { iconBytes(it) })
                put("pinned", if (pinned) 1 else 0)
                put("restored", 0)
            }
            helper.writableDatabase.insertWithOnConflict("entries", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    /** Keeps the saved copy but marks it restored: the system notification is gone. */
    fun markRestored(key: String) = io.launch {
        helper.writableDatabase.execSQL("UPDATE entries SET restored = 1 WHERE key = ?", arrayOf(key))
    }

    fun setPinned(key: String, pinned: Boolean) = io.launch {
        helper.writableDatabase.execSQL("UPDATE entries SET pinned = ? WHERE key = ?", arrayOf<Any>(if (pinned) 1 else 0, key))
    }

    fun delete(key: String) = io.launch {
        helper.writableDatabase.delete("entries", "key = ?", arrayOf(key))
    }

    /** Deletes every row except [keep]. */
    fun deleteAllExcept(keep: Set<String>) = io.launch {
        val db = helper.writableDatabase
        if (keep.isEmpty()) {
            db.delete("entries", null, null)
        } else {
            val marks = keep.joinToString(",") { "?" }
            db.delete("entries", "key NOT IN ($marks)", keep.toTypedArray())
        }
    }

    /** After the listener replays what is live, drops rows saved as live that no longer are. */
    fun pruneLive(stillLive: Set<String>, saved: Set<String>) {
        val gone = saved - stillLive
        if (gone.isEmpty()) return
        io.launch {
            val db = helper.writableDatabase
            gone.forEach { db.delete("entries", "key = ? AND restored = 0", arrayOf(it)) }
            Log.i(TAG, "Pruned ${gone.size} removed while SuperShade wasn't running")
        }
    }

    fun saveHistory(items: List<DismissedNotificationRecord>) {
        val text = json.encodeToString(HistoryList.serializer(), HistoryList(items.map { HistoryItem.from(it) }))
        io.launch { prefs.edit().putString(KEY_HISTORY, text).apply() }
    }

    private fun currentBootCount(): Int =
        try { Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT) } catch (_: Exception) { -1 }

    /** The sender's picture, shrunk to a small PNG. */
    private fun iconBytes(icon: Icon): ByteArray? = try {
        val drawable = icon.loadDrawable(appContext) ?: return null
        val size = ICON_PX
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(android.graphics.Canvas(bmp))
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't save icon", e)
        null
    }

    @Serializable
    private data class Record(
        val key: String,
        val packageName: String,
        val title: String,
        val text: String,
        val subText: String? = null,
        val category: String,
        val groupKey: String? = null,
        val postTime: Long,
        val isConversation: Boolean = false,
        val conversationTitle: String? = null,
        val channelId: String? = null,
    ) {
        fun toShadeNotification(iconBytes: ByteArray?) = ShadeNotification(
            key = key,
            packageName = packageName,
            title = title,
            text = text,
            subText = subText,
            category = runCatching { ShadeCategory.valueOf(category) }.getOrDefault(ShadeCategory.Apps),
            smallIcon = null,
            largeIcon = iconBytes?.let { Icon.createWithData(it, 0, it.size) },
            isGroupSummary = false,
            groupKey = groupKey,
            postTime = postTime,
            actions = emptyList(),
            isClearable = true,
            contentIntent = null,
            isConversation = isConversation,
            conversationTitle = conversationTitle,
            channelId = channelId,
            isRestored = true,
        )

        companion object {
            fun from(n: ShadeNotification) = Record(
                key = n.key,
                packageName = n.packageName,
                title = n.title,
                text = n.text,
                subText = n.subText,
                category = n.category.name,
                groupKey = n.groupKey,
                postTime = n.postTime,
                isConversation = n.isConversation,
                conversationTitle = n.conversationTitle,
                channelId = n.channelId,
            )
        }
    }

    @Serializable
    private data class HistoryList(val items: List<HistoryItem>)

    @Serializable
    private data class HistoryItem(
        val key: String,
        val packageName: String,
        val title: String,
        val text: String,
        val postTime: Long,
        val dismissedTime: Long,
        val category: String,
        val isClearable: Boolean,
        val channelId: String? = null,
        val removalReason: Int = 0,
    ) {
        fun toRecord() = DismissedNotificationRecord(
            key = key,
            packageName = packageName,
            title = title,
            text = text,
            postTime = postTime,
            dismissedTime = dismissedTime,
            category = runCatching { ShadeCategory.valueOf(category) }.getOrDefault(ShadeCategory.All),
            isClearable = isClearable,
            channelId = channelId,
            removalReason = removalReason,
        )

        companion object {
            fun from(r: DismissedNotificationRecord) = HistoryItem(
                r.key, r.packageName, r.title, r.text, r.postTime, r.dismissedTime,
                r.category.name, r.isClearable, r.channelId, r.removalReason,
            )
        }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "vault.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE entries (
                    key TEXT PRIMARY KEY,
                    package TEXT NOT NULL,
                    post_time INTEGER NOT NULL,
                    payload TEXT NOT NULL,
                    large_icon BLOB,
                    pinned INTEGER NOT NULL DEFAULT 0,
                    restored INTEGER NOT NULL DEFAULT 0
                )"""
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private companion object {
        const val TAG = "SuperShade/Vault"
        const val KEY_BOOT = "boot_count"
        const val KEY_HISTORY = "history"
        const val ICON_PX = 128
    }
}
