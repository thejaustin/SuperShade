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
 * Lets SuperShade take over Good Lock One Hand Operation+ gestures while it is on, and puts
 * them back when it is turned off.
 *
 * OHO+ publishes its settings through a Samsung "GTS cell" content provider guarded by
 * WRITE_SECURE_SETTINGS. Its gesture actions live in the `handler_config` tag of item `key_1`:
 *
 *     side,enabled,color,…(6 more fields)…,action×6;   one entry per handle
 *
 * Handles: portrait left, portrait right, landscape left, landscape right. The six actions are
 * swipe in, up, down, then the same three as long swipes. An action is a keyword
 * (`key_notipanel`, `key_back`, …) or an app component in `flattenToShortString` form, which
 * OHO+ launches directly.
 *
 * What each slot should hold is decided in one place, [sync]:
 *  - SuperShade off: every slot goes back to OHO+'s original action.
 *  - A per-gesture choice the user made ([Choice]) wins.
 *  - Otherwise, with "replace panel gestures" on, Notification panel / Quick panel slots point
 *    at SuperShade.
 * Originals are kept, and a slot is only ever restored while it still points at SuperShade, so
 * changes made in OHO+ itself are left alone.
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
        data class Failed(val message: String) : Status
    }

    /** What the user picked for one gesture in SuperShade's settings. */
    enum class Choice(val id: String) {
        /** Follow the "replace panel gestures" toggle. */
        AUTO("auto"),
        NOTIFICATIONS("notif"),
        QUICK_SETTINGS("qs"),
        /** Leave OHO+'s own action, even if it is a panel. */
        KEEP("keep");

        companion object {
            fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    enum class Kind(val label: String) {
        SWIPE_IN("Swipe in"), SWIPE_UP("Swipe up"), SWIPE_DOWN("Swipe down"),
        LONG_IN("Long swipe in"), LONG_UP("Long swipe up"), LONG_DOWN("Long swipe down"),
    }

    data class Gesture(
        val handle: Int,
        val kind: Kind,
        /** OHO+'s own action for this gesture (what it goes back to). */
        val ohoAction: String,
        /** Whether it opens SuperShade right now, and which panel. */
        val opens: Choice?,
        val choice: Choice,
    ) {
        val slotKey: String get() = "$handle,${ACTION_START + kind.ordinal}"
    }

    data class Handle(val index: Int, val title: String, val enabled: Boolean, val gestures: List<Gesture>)

    private val prefs = context.getSharedPreferences("oho_bridge", Context.MODE_PRIVATE)

    private val status = MutableStateFlow<Status>(Status.Idle)
    val state: StateFlow<Status> = status.asStateFlow()

    private val _choices = MutableStateFlow(loadChoices())
    /** Per-gesture choices, keyed by slot. Changing them should trigger [sync]. */
    val choices: StateFlow<Map<String, Choice>> = _choices.asStateFlow()

    private val notifTarget: String
        get() = ComponentName(context.packageName, OpenNotificationShadeActivity::class.java.name).flattenToShortString()
    private val qsTarget: String
        get() = ComponentName(context.packageName, OpenQuickSettingsActivity::class.java.name).flattenToShortString()

    val isInstalled: Boolean
        get() = try {
            context.packageManager.getPackageInfo(PACKAGE, 0); true
        } catch (_: Exception) { false }

    fun setChoice(slotKey: String, choice: Choice) {
        val next = _choices.value.toMutableMap()
        if (choice == Choice.AUTO) next.remove(slotKey) else next[slotKey] = choice
        prefs.edit().putString(KEY_CHOICES, JSONObject(next.mapValues { it.value.id }).toString()).apply()
        _choices.value = next
    }

    /**
     * Bring OHO+ in line with SuperShade's state. [active]: SuperShade is on; [replacePanels]:
     * panel gestures without a per-gesture choice go to SuperShade.
     */
    @Synchronized
    fun sync(active: Boolean, replacePanels: Boolean): Status = guarded {
        val saved = savedOriginals()
        if (!active && saved.length() == 0) return@guarded Status.Idle

        val cell = readCell()
        val tags = tagsOf(cell)
        val handles = parse(tags.optString(HANDLER_CONFIG))
        val choices = _choices.value
        var changed = false

        handles.forEachIndexed { h, fields ->
            for (a in ACTION_START until minOf(fields.size, ACTION_START + ACTIONS)) {
                val key = "$h,$a"
                val current = fields[a]
                val ours = current == notifTarget || current == qsTarget
                // OHO+'s own action: the saved original while we hold the slot, else what's there.
                val original = if (ours) saved.optString(key, fallbackFor(current)) else current
                val want = when {
                    !active -> original
                    else -> when (choices[key] ?: Choice.AUTO) {
                        Choice.NOTIFICATIONS -> notifTarget
                        Choice.QUICK_SETTINGS -> qsTarget
                        Choice.KEEP -> original
                        Choice.AUTO -> when {
                            !replacePanels -> original
                            original == PANEL_NOTIFICATIONS -> notifTarget
                            original == PANEL_QUICK -> qsTarget
                            else -> original
                        }
                    }
                }
                if (want == current) continue
                // Leaving OHO+'s action for ours: remember it. Going back: forget it.
                if (!ours) saved.put(key, current)
                if (want == original) saved.remove(key)
                fields[a] = want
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
        if (active) Status.Linked(linked) else Status.Idle
    }.also { status.value = it }

    /** OHO+'s handles and gestures as SuperShade sees them, for the settings screen. */
    fun readHandles(): List<Handle> {
        if (!isInstalled) return emptyList()
        return try {
            val handles = parse(tagsOf(readCell()).optString(HANDLER_CONFIG))
            val saved = savedOriginals()
            val choices = _choices.value
            handles.mapIndexed { h, fields ->
                val side = fields.getOrNull(0) ?: ""
                val title = buildString {
                    append(if (side == "left") "Left handle" else "Right handle")
                    if (h >= 2) append(" (landscape)")
                }
                val gestures = Kind.entries.mapNotNull { kind ->
                    val a = ACTION_START + kind.ordinal
                    val current = fields.getOrNull(a) ?: return@mapNotNull null
                    val opens = when (current) {
                        notifTarget -> Choice.NOTIFICATIONS
                        qsTarget -> Choice.QUICK_SETTINGS
                        else -> null
                    }
                    Gesture(
                        handle = h,
                        kind = kind,
                        ohoAction = if (opens != null) saved.optString("$h,$a", fallbackFor(current)) else current,
                        opens = opens,
                        choice = choices["$h,$a"] ?: Choice.AUTO,
                    )
                }
                Handle(h, title, fields.getOrNull(1) == "true", gestures)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read OHO+ gestures", e)
            emptyList()
        }
    }

    // ---- GTS provider -------------------------------------------------------------------

    private fun tagsOf(cell: JSONObject): JSONObject =
        cell.optJSONArray("items")?.optJSONObject(0)?.getJSONObject("item_tags")
            ?: error("OHO+ returned no settings")

    private fun readCell(): JSONObject {
        val call = {
            val extras = Bundle().apply { putStringArrayList("gts_item_keys", arrayListOf(ITEM_KEY)) }
            val result = context.contentResolver.call(URI, "get_item", null, extras)
                ?: error("OHO+ did not answer")
            JSONObject(result.getString("gts_item_cell") ?: error("OHO+ returned no settings"))
        }
        return try {
            call()
        } catch (e: SecurityException) {
            // The provider needs WRITE_SECURE_SETTINGS. Grant it once through Shizuku and retry.
            Log.w(TAG, "OHO+ provider refused, trying to grant WRITE_SECURE_SETTINGS", e)
            if (grantSecureSettings()) call() else throw e
        }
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
            block()
        } catch (e: SecurityException) {
            Status.NoPermission
        } catch (e: Exception) {
            Log.w(TAG, "OHO+ sync failed", e)
            Status.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** If an original was lost, the panel keyword matching the SuperShade panel it opens. */
    private fun fallbackFor(ours: String) = if (ours == qsTarget) PANEL_QUICK else PANEL_NOTIFICATIONS

    private fun savedOriginals() = JSONObject(prefs.getString(KEY_SAVED, null) ?: "{}")

    private fun loadChoices(): Map<String, Choice> {
        val json = JSONObject(prefs.getString(KEY_CHOICES, null) ?: "{}")
        return json.keys().asSequence().associateWith { Choice.fromId(json.optString(it)) }
    }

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
        /** Fields before this index describe the handle itself; the next [ACTIONS] are its gestures. */
        private const val ACTION_START = 9
        private const val ACTIONS = 6
        const val PANEL_NOTIFICATIONS = "key_notipanel"
        const val PANEL_QUICK = "key_quickpanel"
        private const val KEY_SAVED = "saved_originals"
        private const val KEY_CHOICES = "choices"

        /** A readable name for an OHO+ action value. */
        fun describe(action: String): String = when (action) {
            "none", "" -> "Nothing"
            "key_back" -> "Back"
            "key_home" -> "Home"
            "key_recent" -> "Recent apps"
            PANEL_NOTIFICATIONS -> "Notification panel"
            PANEL_QUICK -> "Quick panel"
            "key_power" -> "Power menu"
            "screen_capture" -> "Screenshot"
            "toggle_flash" -> "Flashlight"
            "run_assist" -> "Assistant"
            "task_switcher" -> "Task switcher"
            "fast_action" -> "Quick tools"
            "group_control_panel" -> "Control panel"
            "widget_popup" -> "Widget popup"
            "kill_app" -> "Close app"
            else -> when {
                action.contains('/') -> "Open an app"
                action.startsWith("shortcutid") -> "App shortcut"
                else -> action.removePrefix("key_").removePrefix("quick_").replace('_', ' ')
                    .replaceFirstChar { it.uppercase() }
            }
        }
    }
}
