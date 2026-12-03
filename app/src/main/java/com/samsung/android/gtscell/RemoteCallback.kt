package com.samsung.android.gtscell

import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable

/**
 * Wire-compatible stand-in for the RemoteCallback in Samsung's GTS cell SDK.
 *
 * Samsung apps that expose a GTS cell provider (One Hand Operation+ among them) expect
 * `set_item` calls to carry one of these under `finish_callback`. Its parcel is a single
 * strong binder, and the receiver looks the class up by this exact name, so the package and
 * class name must not change (see proguard-rules.pro).
 */
class RemoteCallback(private val binder: IBinder) : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeStrongBinder(binder)

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<RemoteCallback> = object : Parcelable.Creator<RemoteCallback> {
            override fun createFromParcel(source: Parcel) = RemoteCallback(source.readStrongBinder())
            override fun newArray(size: Int) = arrayOfNulls<RemoteCallback>(size)
        }
    }
}
