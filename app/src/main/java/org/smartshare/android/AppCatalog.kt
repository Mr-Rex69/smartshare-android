package org.smartshare.android

import android.content.Context
import android.content.Intent
import uniffi.smartshare_core.FfiAppEntry

/**
 * Discovers user-launchable Android apps for Phase 2 Chromebook-style App Streaming.
 */
object AppCatalog {
    fun listLaunchableApps(context: Context): List<FfiAppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, 0)
        return activities
            .asSequence()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm).toString().ifBlank { pkg }
                FfiAppEntry(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
            .toList()
    }
}
