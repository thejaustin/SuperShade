package com.supershade.util

import android.content.Context
import android.content.Intent
import com.supershade.shizuku.StatusBarGovernor

/**
 * Galaxy Buds settings, the page the system shade's output panel links to. Each Buds model has
 * its own Galaxy Wearable plugin (com.samsung.accessory.*mgr); they share this entry action.
 */
object BudsSettings {
    private const val ACTION = "com.samsung.accessory.hearablemgr.ACTION_START_BUDS_UNITE_APPLICATION"

    /** The installed Buds plugin that answers [ACTION], or null if there is none. */
    fun pluginPackage(context: Context): String? = try {
        context.packageManager.queryIntentActivities(Intent(ACTION), 0)
            .map { it.activityInfo.packageName }
            .firstOrNull { it.startsWith("com.samsung.accessory.") }
    } catch (_: Exception) { null }

    /** Opens it directly, or through the shell if the plugin doesn't export the activity to apps. */
    suspend fun open(context: Context, pkg: String, governor: StatusBarGovernor): Boolean {
        val intent = Intent(ACTION).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            governor.runShell("am", "start", "-a", ACTION, "-p", pkg)
        }
    }
}
