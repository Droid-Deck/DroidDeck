package com.droiddeck.launcher.stores.humble

import android.content.Context
import android.content.SharedPreferences

object HumblePrefs {
    const val FILE = "stores.humble"

    @JvmStatic
    fun get(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
