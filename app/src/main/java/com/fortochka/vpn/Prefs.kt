package com.fortochka.vpn

import android.content.Context
import org.json.JSONObject

object Prefs {
    const val MODE_ALL = "all"
    const val MODE_INCLUDE = "include"
    const val MODE_EXCLUDE = "exclude"

    private val sp by lazy { FortApp.app.getSharedPreferences("fort", Context.MODE_PRIVATE) }

    var key: String
        get() = sp.getString("key", "") ?: ""
        set(v) = sp.edit().putString("key", v).apply()

    var server: Server?
        get() = sp.getString("server", null)?.let {
            try {
                Server.fromJson(JSONObject(it))
            } catch (_: Exception) {
                null
            }
        }
        set(v) = sp.edit().putString("server", v?.toJson()?.toString()).apply()

    var mode: String
        get() = sp.getString("mode", MODE_ALL) ?: MODE_ALL
        set(v) = sp.edit().putString("mode", v).apply()

    var includeApps: Set<String>
        get() = sp.getStringSet("include", null) ?: DEFAULT_INCLUDE
        set(v) = sp.edit().putStringSet("include", v).apply()

    var excludeApps: Set<String>
        get() = sp.getStringSet("exclude", null) ?: emptySet()
        set(v) = sp.edit().putStringSet("exclude", v).apply()

    var ruDirect: Boolean
        get() = sp.getBoolean("ru", true)
        set(v) = sp.edit().putBoolean("ru", v).apply()

    val DEFAULT_INCLUDE = setOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "com.google.android.youtube",
    )
}
