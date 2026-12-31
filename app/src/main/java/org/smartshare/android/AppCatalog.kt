package org.smartshare.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import uniffi.smartshare_core.FfiAppEntry
import uniffi.smartshare_core.FfiAppIconEntry
import java.io.ByteArrayOutputStream

/**
 * Discovers user-launchable Android apps and renders compact PNG icons for Linux App Streaming.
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

    fun renderAppIcons(
        context: Context,
        packages: List<String>,
        sizePx: Int,
    ): List<FfiAppIconEntry> {
        val pm = context.packageManager
        val clamped = sizePx.coerceIn(48, 192)
        val out = mutableListOf<FfiAppIconEntry>()
        for (pkg in packages.distinct().take(64)) {
            if (pkg.isBlank()) continue
            val pngBase64 = try {
                val drawable = pm.getApplicationIcon(pkg)
                val bmp = Bitmap.createBitmap(clamped, clamped, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, clamped, clamped)
                    drawable.draw(canvas)
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)
                    val bytes = baos.toByteArray()
                    if (bytes.isEmpty() || bytes.size > 512 * 1024) null
                    else Base64.encodeToString(bytes, Base64.NO_WRAP)
                } finally {
                    bmp.recycle()
                }
            } catch (_: Throwable) {
                null
            }
            if (pngBase64 != null) {
                out.add(FfiAppIconEntry(packageName = pkg, pngBase64 = pngBase64))
            }
        }
        return out
    }
}
