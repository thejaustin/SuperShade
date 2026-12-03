package com.supershade.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.supershade.shizuku.StatusBarGovernor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The connected Wi-Fi name.
 *
 * Android hides the SSID ("<unknown ssid>") from apps without location access. SuperShade
 * doesn't ask for location; instead, when Shizuku is available, `cmd wifi status` (run as
 * shell, which may see it) supplies the name. The shell result is cached and refreshed in
 * the background, so callers stay synchronous.
 */
object WifiNames {
    @Volatile private var shellSsid: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectedTo = Regex("""Wifi is connected to "(.+?)"""")

    /** Best name available right now; also kicks off a background refresh via Shizuku. */
    fun current(context: Context, governor: StatusBarGovernor?): String? {
        fromApi(context)?.let { return it }
        if (governor != null) scope.launch { shellSsid = fromShell(governor) }
        return shellSsid
    }

    /** Waits for the shell lookup; use from coroutines when a fresh answer matters. */
    suspend fun currentFresh(context: Context, governor: StatusBarGovernor?): String? {
        fromApi(context)?.let { return it }
        if (governor == null) return shellSsid
        return fromShell(governor).also { shellSsid = it }
    }

    /** Link details (frequency, speed, RSSI) for the active Wi-Fi network, if any. */
    fun currentInfo(context: Context): WifiInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.getNetworkCapabilities(cm.activeNetwork)?.transportInfo as? WifiInfo
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(WifiManager::class.java)?.connectionInfo
        }
    } catch (_: Exception) { null }

    private fun fromApi(context: Context): String? {
        val raw = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    (caps.transportInfo as? WifiInfo)?.ssid
                } else null
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
            }
        } catch (_: Exception) { null }
        return clean(raw)
    }

    private suspend fun fromShell(governor: StatusBarGovernor): String? {
        val out = governor.runShellOutput("cmd", "wifi", "status")
        return clean(connectedTo.find(out)?.groupValues?.get(1))
    }

    private fun clean(raw: String?): String? {
        val s = raw?.trim()?.trim('"') ?: return null
        return if (s.isBlank() || s == WifiManager.UNKNOWN_SSID.trim('<', '>') || s == "<unknown ssid>") null else s
    }
}
