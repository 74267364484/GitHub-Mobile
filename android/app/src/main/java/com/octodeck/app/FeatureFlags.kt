package com.octodeck.app

import android.content.Context
import org.json.JSONObject

/**
 * User-facing feature switches. They are stored in the same private prefs as
 * the rest of the app so the floating window, settings page and download
 * pipeline always read the same state.
 */
object FeatureFlags {
    const val ACCEL = "accel_download"
    const val KEEPALIVE = "background_keepalive"
    const val LINKS = "link_takeover"
    const val FLOATING = "floating_window"

    /** Same pref key as [mirrorAuto]; the floating window flips it as a switch. */
    const val MIRROR_AUTO_KEY = "download_mirror_auto"

    data class MirrorSource(val id: String, val name: String, val prefix: String)

    /** Built-in mirrors, ordered: the first one is the default. */
    val MIRRORS = listOf(
        MirrorSource("ghproxy", "gh-proxy", "https://gh-proxy.com/"),
        MirrorSource("ghproxyorg", "gh-proxy.org", "https://gh-proxy.org/"),
        MirrorSource("kdns", "kdns", "https://xsadwsd.kdns.fr/"),
        MirrorSource("ednovas", "ednovas", "https://github.ednovas.xyz/"),
        MirrorSource("ghproxynet", "ghproxy.net", "https://ghproxy.net/"),
    )

    private const val PREFS = "octodeck"
    private const val SEGMENTS = "accel_segments"
    private const val MIRROR = "download_mirror"
    private const val MIRROR_AUTO = "download_mirror_auto"
    private const val MIRROR_INDEX = "download_mirror_index"

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context, key: String): Boolean {
        val default = when (key) {
            FLOATING -> false
            else -> true
        }
        return prefs(context).getBoolean(key, default)
    }

    fun set(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean(key, value).apply()
    }

    fun segments(context: Context): Int = prefs(context).getInt(SEGMENTS, 4).coerceIn(1, 16)

    fun setSegments(context: Context, value: Int) {
        prefs(context).edit().putInt(SEGMENTS, value.coerceIn(1, 16)).apply()
    }

    /** Optional download mirror prefix, e.g. "https://ghproxy.net/". Empty means automatic. */
    fun mirror(context: Context): String = prefs(context).getString(MIRROR, "")?.trim().orEmpty()

    fun setMirror(context: Context, value: String) {
        val clean = value.trim()
        if (clean.isEmpty()) {
            prefs(context).edit().remove(MIRROR).apply()
            return
        }
        prefs(context).edit().putString(MIRROR, clean).apply()
    }

    /**
     * When enabled, anonymous public downloads try the built-in mirrors first and
     * fall back to GitHub when a mirror fails. Requests that carry the user's
     * token never use a mirror.
     */
    fun mirrorAuto(context: Context): Boolean = prefs(context).getBoolean(MIRROR_AUTO, true)

    fun setMirrorAuto(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(MIRROR_AUTO, value).apply()
    }

    fun mirrorIndex(context: Context): Int =
        prefs(context).getInt(MIRROR_INDEX, 0).coerceIn(0, MIRRORS.size - 1)

    fun setMirrorIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(MIRROR_INDEX, index.coerceIn(0, MIRRORS.size - 1)).apply()
    }

    /** Active mirror name for display, or "直连". */
    fun mirrorName(context: Context): String {
        if (mirror(context).isNotEmpty()) return "自定义"
        if (!mirrorAuto(context)) return "直连"
        return MIRRORS.getOrNull(mirrorIndex(context))?.name ?: "直连"
    }

    /**
     * Mirror prefixes to try, in order: the selected one first, then the other
     * built-in sources as fallbacks. Empty when mirroring is off.
     */
    fun mirrorCandidates(context: Context): List<String> {
        val custom = mirror(context)
        if (custom.isNotEmpty()) return listOf(custom)
        if (!mirrorAuto(context)) return emptyList()
        val start = mirrorIndex(context)
        return MIRRORS.indices.map { MIRRORS[(start + it) % MIRRORS.size].prefix }
    }

    fun toJson(context: Context): String = JSONObject().apply {
        put(ACCEL, isEnabled(context, ACCEL))
        put(KEEPALIVE, isEnabled(context, KEEPALIVE))
        put(LINKS, isEnabled(context, LINKS))
        put(FLOATING, isEnabled(context, FLOATING))
        put("segments", segments(context))
        put("mirror", mirror(context))
        put("mirrorAuto", mirrorAuto(context))
        put("mirrorIndex", mirrorIndex(context))
        put("mirrorName", mirrorName(context))
        put("mirrorSources", org.json.JSONArray(MIRRORS.map { it.name }))
        put("overlayGranted", android.provider.Settings.canDrawOverlays(context))
        put("ignoringBatteryOptimizations", isIgnoringBatteryOptimizations(context))
    }.toString()

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            false
        }
    }
}
