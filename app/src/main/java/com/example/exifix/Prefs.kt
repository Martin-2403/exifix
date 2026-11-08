package com.example.exifix

import android.content.Context
import com.example.exifix.core.DateOrder
import com.example.exifix.core.DatePattern
import com.example.exifix.core.Precision
import java.time.LocalTime

/** Options and remembered pattern confirmations, stored in SharedPreferences. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("exifix", Context.MODE_PRIVATE)

    fun loadOptions() = Options(
        precision = enumOr(sp.getString("precision", null), Precision.DAY),
        defaultTime = sp.getString("defaultTime", null)?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: LocalTime.NOON,
        ambiguousOrder = enumOr(sp.getString("ambiguousOrder", null), DateOrder.DAY_FIRST),
        includeSubfolders = sp.getBoolean("includeSubfolders", true),
        includeMotionPhotos = sp.getBoolean("includeMotionPhotos", false),
        writeOffset = sp.getBoolean("writeOffset", true),
    )

    fun saveOptions(o: Options) = sp.edit()
        .putString("precision", o.precision.name)
        .putString("defaultTime", o.defaultTime.toString())
        .putString("ambiguousOrder", o.ambiguousOrder.name)
        .putBoolean("includeSubfolders", o.includeSubfolders)
        .putBoolean("includeMotionPhotos", o.includeMotionPhotos)
        .putBoolean("writeOffset", o.writeOffset)
        .apply()

    /** Only clear-cut (non-risky) patterns can be remembered. */
    fun rememberedPatterns(): Set<DatePattern> =
        sp.getStringSet("remembered", emptySet())!!.mapNotNull { n -> DatePattern.entries.firstOrNull { it.name == n } }
            .filter { !it.risky }.toSet()

    fun setRemembered(pattern: DatePattern, remember: Boolean) {
        if (pattern.risky) return
        val set = sp.getStringSet("remembered", emptySet())!!.toMutableSet()
        if (remember) set += pattern.name else set -= pattern.name
        sp.edit().putStringSet("remembered", set).apply()
    }

    var notificationPermissionAsked: Boolean
        get() = sp.getBoolean("notifAsked", false)
        set(v) = sp.edit().putBoolean("notifAsked", v).apply()

    private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
        name?.let { n -> enumValues<T>().firstOrNull { it.name == n } } ?: default
}
