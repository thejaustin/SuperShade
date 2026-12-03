package com.supershade.integration

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.util.Log
import com.samsung.android.gtscell.RemoteCallback
import com.supershade.ui.shortcut.OpenNotificationShadeActivity
import com.supershade.ui.shortcut.OpenQuickSettingsActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Points Good Lock One Hand Operation+ gestures at SuperShade while SuperShade is on, and puts
 * them back when it is turned off.
 *
 * OHO+ publishes its settings through a Samsung "GTS cell" content provider (the same one
 * Good Guardians' backup uses), guarded by WRITE_SECURE_SETTINGS. Its gesture actions live
 * in the `handler_config` tag of item `key_1`:
 *
 *     side,enabled,color,…(6 more fields)…,action×6;  repeated for each of the 4 handles
 *
 * An action is either a keyword (`key_notipanel`, `key_quickpanel`, `key_back`, …) or an app
 * component in `flattenToShortString` form, which OHO+ launches directly.
 *
 * Only slots holding the two panel keywords are changed. The originals are kept, and on
 * restore a slot goes back only if it still points at SuperShade, so anything the user
 * changed in OHO+ in the meantime is left alone.
 */
class OhoBridge(
    private val context: Context,
    /** Grants this app WRITE_SECURE_SETTINGS (through Shizuku); true if it worked. */
    private val grantSecureSettings: () -> Boolean = { false },
) {

    sealed interface Status {
        data object NotInstalled : Status
        data object NoPermission : Status
        data object Idle : Status
        /** [count] gestures currently open SuperShade. */
        data class Linked(val count: Int) : Status
        data class NothingToLink(val reason: String) : Status
        data class Failed(val message: String) : Status
    }

    private val prefs = context.getSharedPreferences("oho_bridge", Context.MODE_PRIVATE)

    private val notifTarget: String
        get() = ComponentName(context.packageName, OpenNotificationShadeActivity::class.java.name).flattenToShortString()
    private val qsTarget: String
        get() = ComponentName(context.packageName, OpenQuickSettingsActivity::class.java.name).flattenToShortString()

    val isInstalled: Boolean
        get() = try {
            context.packageManager.getPackageInfo(PACKAGE, 0); true
        } catch (_: Exception) { false }

    /** Swap OHO+'s panel gestures for SuperShade's shortcuts. Safe to call repeatedly. */
    @Synchronized
    fun link(): Status = guarded {
        val cell = readCell()
        val item = cell.optJSONArray("items")?.optJSONObject(0) ?: return@guarded Status.Failed("OHO+ returned no settings")
        val tags = item.getJSONObject("item_tags")
        val handles = parse(tags.optString(HANDLER_CONFIG))

        val saved = savedOriginals()
        var changed = false
        handles.forEachIndexed { h, fields ->
            for (a in ACTION_START until fields.size) {
                val target = when (fields[a]) {
                    PANEL_NOTIFICATIONS -> notifTarget
                    PANEL_QUICK -> qsTarget
                    else -> continue
                }
                saved.put("$h,$a", fields[a])
                fields[a] = target
                changed = true
            }
        }
        if (changed) {
            // Save the originals before writing, so a crash mid-write can still be undone.
            prefs.edit().putString(KEY_SAVED, saved.toString()).commit()
            tags.put(HANDLER_CONFIG, format(handles))
            writeCell(cell)
        }
        val linked = handles.sumOf { f -> f.count { it == notifTarget || it == qsTarget } }
        if (linked > 0) Status.Linked(linked)
        else Status.NothingToLink("No One Hand Operation+ gesture is set to Notification panel or Quick panel")
    }.also { status.value = it }

    /** Put back every gesture [link] changed that still points at SuperShade. */
    @Synchronized
    fun restore(): Status = guarded {
        val saved = savedOriginals()
        if (saved.length() == 0) return@guarded Status.Idle
        val cell = readCell()
        val item = cell.optJSONArray("items")?.optJSONObject(0) ?: return@guarded Status.Failed("OHO+ returned no settings")
        val tags = item.getJSONObject("item_tags")
        val handles = parse(tags.optString(HANDLER_CONFIG))

        var changed = false
        for (key in saved.keys()) {
            val (h, a) = key.split(',').map { it.toInt() }
            val fields = handles.getOrNull(h) ?: continue
            if (a < fields.size && (fields[a] == notifTarget || fields[a] == qsTarget)) {
                fields[a] = saved.getString(key)
                changed = true
            }
        }
        if (changed) {
            tags.put(HANDLER_CONFIG, format(handles))
            writeCell(cell)
        }
        prefs.edit().remove(KEY_SAVED).commit()
        Status.Idle
    }.also { status.value = it }

    private val status = MutableStateFlow<Status>(Status.Idle)
    val state: StateFlow<Status> = status.asStateFlow()

    // ---- GTS provider -------------------------------------------------------------------

    private fun readCell(): JSONObject {
        val extras = Bundle().apply { putStringArrayList("gts_item_keys", arrayListOf(ITEM_KEY)) }
        val result = context.contentResolver.call(URI, "get_item", null, extras)
            ?: error("OHO+ did not answer")
        return JSONObject(result.getString("gts_item_cell") ?: error("OHO+ returned no settings"))
    }

    private fun writeCell(cell: JSONObject) {
        // OHO+ answers on this binder once it has applied the item. Its reply holds Samsung
        // classes we can't unpack, so it is acknowledged without being read.
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == FIRST_CALL_TRANSACTION) {
                    reply?.writeNoException()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val extras = Bundle().apply {
            putString("gts_item_cell", cell.toString())
            putParcelable("finish_callback", RemoteCallback(callback))
        }
        context.contentResolver.call(URI, "set_item", null, extras)
        Log.i(TAG, "OHO+ gestures written")
    }

    private inline fun guarded(block: () -> Status): Status {
        if (!isInstalled) return Status.NotInstalled
        return try {
            try {
                block()
            } catch (e: SecurityException) {
                // The provider needs WRITE_SECURE_SETTINGS. Grant it once through Shizuku and retry.
                Log.w(TAG, "OHO+ provider refused, trying to grant WRITE_SECURE_SETTINGS", e)
                if (grantSecureSettings()) block() else Status.NoPermission
            }
        } catch (e: SecurityException) {
            Status.NoPermission
        } catch (e: Exception) {
            Log.w(TAG, "OHO+ sync failed", e)
            Status.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun savedOriginals() = JSONObject(prefs.getString(KEY_SAVED, null) ?: "{}")

    private fun parse(config: String): List<MutableList<String>> =
        config.split(';').filter { it.isNotEmpty() }.map { it.split(',').toMutableList() }

    private fun format(handles: List<List<String>>): String =
        handles.joinToString("") { it.joinToString(",") + ";" }

    companion object {
        private const val TAG = "OhoBridge"
        const val PACKAGE = "com.samsung.android.sidegesturepad"
        private val URI: Uri = Uri.parse("content://$PACKAGE.gts.mygtscellprovider")
        private const val ITEM_KEY = "key_1"
        private const val HANDLER_CONFIG = "handler_config"
        /** Fields before this index describe the handle itself; the rest are its actions. */
        private const val ACTION_START = 9
        private const val PANEL_NOTIFICATIONS = "key_notipanel"
        private const val PANEL_QUICK = "key_quickpanel"
        private const val KEY_SAVED = "saved_originals"
    }
}
