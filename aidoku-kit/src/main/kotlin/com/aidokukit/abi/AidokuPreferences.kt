package com.aidokukit.abi

import android.content.Context
import android.content.SharedPreferences

/**
 * Abstraction for per-source Aidoku `defaults` key-value storage.
 */
interface AidokuPreferences {
    fun get(key: String): Any?
    fun set(key: String, value: Any?)
}

/**
 * Default [AidokuPreferences] backed by Android [SharedPreferences] scoped to a single source.
 */
class SharedPreferencesAidokuStore(
    context: Context,
    sourceId: String,
) : AidokuPreferences {
    private val prefs: SharedPreferences = context.getSharedPreferences(
        "aidoku_prefs_${sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}",
        Context.MODE_PRIVATE,
    )

    override fun get(key: String): Any? = prefs.all[key]

    override fun set(key: String, value: Any?) {
        val editor = prefs.edit()
        when (value) {
            null -> editor.remove(key)
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Double -> editor.putFloat(key, value.toFloat())
            is Collection<*> -> editor.putStringSet(key, value.mapNotNull { it?.toString() }.toSet())
            else -> editor.putString(key, value.toString())
        }
        editor.apply()
    }
}
