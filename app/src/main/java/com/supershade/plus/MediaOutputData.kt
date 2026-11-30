package com.supershade.plus

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlin.math.roundToInt

/** An audio output the phone can play to. */
class OutputDevice(val id: Int, val name: String, val kind: Kind, val active: Boolean) {
    enum class Kind { SPEAKER, WIRED, BLUETOOTH, USB, HDMI }
}

/**
 * What the in-shade media output panel shows: the outputs attached right now, which one media is
 * going to, and the media volume. Android keeps switching between outputs to the system's own
 * panel, so this reads and sets the volume, and shows where the sound is going.
 */
object MediaOutputs {
    private fun kindOf(type: Int): OutputDevice.Kind? = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputDevice.Kind.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> OutputDevice.Kind.WIRED
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> OutputDevice.Kind.BLUETOOTH
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> OutputDevice.Kind.USB
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> OutputDevice.Kind.HDMI
        else -> null
    }

    private fun label(kind: OutputDevice.Kind): String = when (kind) {
        OutputDevice.Kind.SPEAKER -> "Phone speaker"
        OutputDevice.Kind.WIRED -> "Wired headphones"
        OutputDevice.Kind.BLUETOOTH -> "Bluetooth audio"
        OutputDevice.Kind.USB -> "USB audio"
        OutputDevice.Kind.HDMI -> "HDMI"
    }

    /** The outputs attached now, the one media goes to marked active. Empty where they can't be read. */
    fun read(context: Context): List<OutputDevice> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
        val attached = try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
        } catch (_: Exception) {
            return emptyList()
        }
        // Where media goes now, where the system says so (Android 13+).
        val routedIds: Set<Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                am.getAudioDevicesForAttributes(attrs).map { it.id }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        } else {
            emptySet()
        }

        val seen = HashSet<String>()
        val devices = ArrayList<Pair<AudioDeviceInfo, OutputDevice.Kind>>()
        for (info in attached) {
            val kind = kindOf(info.type) ?: continue
            val name = info.productName?.toString()?.takeIf { it.isNotBlank() && kind != OutputDevice.Kind.SPEAKER } ?: label(kind)
            // The same earbuds can be listed twice (once per profile): one row.
            if (seen.add("$kind|$name")) devices += info to kind
        }
        // Without the system's answer: wired or Bluetooth first, else the speaker.
        val priority = listOf(
            OutputDevice.Kind.BLUETOOTH,
            OutputDevice.Kind.WIRED,
            OutputDevice.Kind.USB,
            OutputDevice.Kind.HDMI,
            OutputDevice.Kind.SPEAKER,
        )
        val fallbackId = priority.firstNotNullOfOrNull { wanted -> devices.firstOrNull { it.second == wanted }?.first?.id }
        return devices
            .map { (info, kind) ->
                val name = info.productName?.toString()?.takeIf { it.isNotBlank() && kind != OutputDevice.Kind.SPEAKER } ?: label(kind)
                val active = if (routedIds.isNotEmpty()) info.id in routedIds else info.id == fallbackId
                OutputDevice(info.id, name, kind, active)
            }
            .sortedWith(compareByDescending<OutputDevice> { it.active }.thenBy { priority.indexOf(it.kind) })
    }

    /** The media volume, 0 to 1. */
    fun volume(context: Context): Float {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max).coerceIn(0f, 1f)
    }

    /** Sets the media volume to [fraction] (0 to 1), without the system's volume panel. */
    fun setVolume(context: Context, fraction: Float) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (fraction.coerceIn(0f, 1f) * max).roundToInt(), 0)
        } catch (_: Exception) {}
    }
}

/** Reads what Shizuku's shell prints; kept apart from the screens so it can be checked on its own. */
internal object ShellParsers {
    private val record = Regex("""ServiceRecord\{\S+ u(\d+) ([\w.]+)/""")

    /**
     * The packages with a foreground service, from `dumpsys activity services` lines (the
     * `ServiceRecord{...}` header of each service and its `isForeground=true` line). Only the main
     * user's apps; work and dual profiles are left out.
     */
    fun foregroundPackages(output: String): List<String> {
        if (output.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()
        var current: String? = null
        for (line in output.lineSequence()) {
            val m = record.find(line)
            if (m != null) {
                current = if (m.groupValues[1] == "0") m.groupValues[2] else null
                continue
            }
            val pkg = current
            if (pkg != null && line.contains("isForeground=true")) found += pkg
        }
        return found.toList()
    }
}
