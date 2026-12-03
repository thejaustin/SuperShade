package com.supershade.util

import android.content.Context
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clock formatting that follows the system 12/24-hour setting (issue #9).
 * Checked on every call, so changing the setting takes effect on the next clock tick.
 */
object ClockFormat {

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val is24Hour: Boolean
        get() = appContext?.let { DateFormat.is24HourFormat(it) } ?: false

    private fun format(pattern: String, date: Date) =
        SimpleDateFormat(pattern, Locale.getDefault()).format(date)

    /** "9:41" or "21:41", without AM/PM. */
    fun hourMinute(date: Date = Date()): String = format(if (is24Hour) "H:mm" else "h:mm", date)

    /** "PM", or empty in 24-hour mode. */
    fun amPm(date: Date = Date()): String = if (is24Hour) "" else format("a", date)

    /** "9:41 PM" or "21:41". */
    fun time(date: Date = Date()): String = format(if (is24Hour) "H:mm" else "h:mm a", date)

    /** "Wed 9:41 PM" or "Wed 21:41". */
    fun dayTime(date: Date = Date()): String = format(if (is24Hour) "EEE H:mm" else "EEE h:mm a", date)
}
