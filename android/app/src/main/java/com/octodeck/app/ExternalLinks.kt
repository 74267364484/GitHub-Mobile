package com.octodeck.app

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Opens links outside the app.
 *
 * A plain `ACTION_VIEW` for a github.com URL resolves back to GitHub Mobile
 * itself, which turns "open in browser" into an endless loop. These helpers
 * always pick an explicit browser package so external links really leave the
 * app, even while the link-takeover switch is on.
 */
object ExternalLinks {

    private val PROBE_URL = Uri.parse("https://example.com/")

    fun browserPackage(context: Context): String? {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, PROBE_URL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val candidates = try {
            pm.queryIntentActivities(probe, 0)
                .map { it.activityInfo?.packageName }
                .filterNotNull()
                .distinct()
                .filter { it != context.packageName }
        } catch (_: Exception) {
            emptyList()
        }
        if (candidates.isEmpty()) return null
        val preferred = try {
            pm.resolveActivity(probe, 0)?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }
        return if (preferred != null && preferred != context.packageName) preferred else candidates.first()
    }

    fun open(context: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "mailto") return false
        val app = context.applicationContext
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (scheme != "mailto") {
            val pkg = browserPackage(app) ?: return false
            intent.setPackage(pkg)
        }
        return try {
            app.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
