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
    private const val MIRROR_FASTEST = "download_mirror_fastest"

    /** [mirrorIndex] value meaning "whatever measured fastest". */
    const val AUTO = -1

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

    fun segments(context: Context): Int = prefs(context).getInt(SEGMENTS, 16).coerceIn(1, 16)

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

    /** Pin a source, or [AUTO] to always follow the fastest measured mirror. */
    fun mirrorIndex(context: Context): Int =
        prefs(context).getInt(MIRROR_INDEX, AUTO).coerceIn(AUTO, MIRRORS.size - 1)

    fun setMirrorIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(MIRROR_INDEX, index.coerceIn(AUTO, MIRRORS.size - 1)).apply()
    }

    /** Name of the built-in source that won the last speed test, or null. */
    fun fastestMirror(context: Context): String? =
        prefs(context).getString(MIRROR_FASTEST, null)?.takeIf { it.isNotBlank() }

    /** Records the winner of a speed test so the UI can show it without probing again. */
    fun recordFastest(context: Context, mirrorUrl: String) {
        val host = try {
            java.net.URI(mirrorUrl).host
        } catch (_: Exception) {
            null
        } ?: return
        val source = MIRRORS.firstOrNull { it.prefix.contains(host) } ?: return
        prefs(context).edit().putString(MIRROR_FASTEST, source.name).apply()
    }

    /** Active mirror name for display, or "直连". */
    fun mirrorName(context: Context): String {
        if (mirror(context).isNotEmpty()) return "自定义"
        if (!mirrorAuto(context)) return "直连"
        val index = mirrorIndex(context)
        if (index >= 0) return MIRRORS.getOrNull(index)?.name ?: "直连"
        val fastest = fastestMirror(context)
        return if (fastest.isNullOrEmpty()) "自动·测速中" else "自动·$fastest"
    }

    /**
     * Mirror prefixes to try, in order: the pinned source first, or the last
     * measured winner in automatic mode, then everything else as fallbacks.
     * Empty when mirroring is off.
     */
    fun mirrorCandidates(context: Context): List<String> {
        val custom = mirror(context)
        if (custom.isNotEmpty()) return listOf(custom)
        if (!mirrorAuto(context)) return emptyList()
        val index = mirrorIndex(context)
        if (index >= 0) {
            return MIRRORS.indices.map { MIRRORS[(index + it) % MIRRORS.size].prefix }
        }
        val fastest = fastestMirror(context)
        return MIRRORS.sortedBy { if (it.name == fastest) 0 else 1 }.map { it.prefix }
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
        put("mirrorFastest", fastestMirror(context) ?: "")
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
