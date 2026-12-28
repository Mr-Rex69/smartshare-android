package org.smartshare.android

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.DragAndDropPermissions
import android.view.DragEvent
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Lightweight edge drop-zone overlay attached to Android displays (including streamed
 * virtual displays). Stays collapsed as a 4dp edge tab when idle, expands automatically
 * on system `ACTION_DRAG_STARTED`, and streams dropped images/files/text straight to Linux PC.
 */
object DropOverlayController {
    private const val TAG = "DropOverlayController"
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class OverlaySlot(
        val displayId: Int,
        val wm: WindowManager,
        val root: FrameLayout,
        val pill: TextView,
        val params: WindowManager.LayoutParams,
        val bg: GradientDrawable,
    )

    private val slots = mutableMapOf<Int, OverlaySlot>()
    private var displayMgr: DisplayManager? = null
    private var appContext: Context? = null
    private var started = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            mainHandler.post { attachToDisplayId(displayId) }
        }

        override fun onDisplayChanged(displayId: Int) {}

        override fun onDisplayRemoved(displayId: Int) {
            mainHandler.post { detachDisplay(displayId) }
        }
    }

    fun start(context: Context) {
        val ctx = context.applicationContext
        mainHandler.post {
            appContext = ctx
            if (!Settings.canDrawOverlays(ctx)) {
                Log.i(TAG, "SYSTEM_ALERT_WINDOW not granted yet; overlay paused")
                return@post
            }
            if (!started) {
                val dm = ctx.getSystemService(DisplayManager::class.java)
                displayMgr = dm
                dm?.registerDisplayListener(displayListener, mainHandler)
                started = true
            }
            attachAllDisplays()
        }
    }

    fun refresh(context: Context) {
        start(context)
    }

    fun stop(context: Context) {
        val ctx = context.applicationContext
        mainHandler.post {
            if (started) {
                displayMgr?.unregisterDisplayListener(displayListener)
                started = false
            }
            for (slot in slots.values.toList()) {
                try {
                    slot.wm.removeViewImmediate(slot.root)
                } catch (_: Throwable) {}
            }
            slots.clear()
            appContext = ctx
        }
    }

    private fun attachAllDisplays() {
        val dm = displayMgr ?: return
        for (d in dm.displays) {
            attachToDisplay(d)
        }
    }

    private fun attachToDisplayId(displayId: Int) {
        val d = displayMgr?.getDisplay(displayId) ?: return
        attachToDisplay(d)
    }

    private fun attachToDisplay(display: Display) {
        val ctx = appContext ?: return
        if (!Settings.canDrawOverlays(ctx)) return
        if (slots.containsKey(display.displayId)) return
        // Skip private virtual displays owned by other packages.
        if ((display.flags and Display.FLAG_PRIVATE) != 0) return

        try {
            val dispCtx = ctx.createWindowContext(
                display,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                null,
            )
            val wm = dispCtx.getSystemService(WindowManager::class.java) ?: return
            val slot = buildSlot(dispCtx, wm, display.displayId)
            wm.addView(slot.root, slot.params)
            slots[display.displayId] = slot
            Log.i(TAG, "Drop overlay attached on displayId=${display.displayId} (${display.name})")
        } catch (e: Throwable) {
            Log.w(TAG, "Could not attach overlay on displayId=${display.displayId}: ${e.message}")
        }
    }

    private fun detachDisplay(displayId: Int) {
        val slot = slots.remove(displayId) ?: return
        try {
            slot.wm.removeViewImmediate(slot.root)
        } catch (_: Throwable) {}
    }

    private fun buildSlot(ctx: Context, wm: WindowManager, displayId: Int): OverlaySlot {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#E61A202C"))
            setStroke(dp(2), Color.parseColor("#60A5FA"))
        }

        val pill = TextView(ctx).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = bg
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val root = FrameLayout(ctx).apply {
            alpha = 0.06f
            addView(
                pill,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        val params = WindowManager.LayoutParams(
            dp(6),
            dp(104),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        val slot = OverlaySlot(displayId, wm, root, pill, params, bg)

        root.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    Log.i(TAG, "ACTION_DRAG_STARTED on displayId=$displayId")
                    expandSlot(slot, density)
                    true
                }

                DragEvent.ACTION_DRAG_ENTERED -> {
                    bg.setColor(Color.parseColor("#F02563EB"))
                    bg.setStroke(dp(2), Color.WHITE)
                    pill.text = "Release to\nSend to PC"
                    true
                }

                DragEvent.ACTION_DRAG_EXITED -> {
                    bg.setColor(Color.parseColor("#E61A202C"))
                    bg.setStroke(dp(2), Color.parseColor("#60A5FA"))
                    pill.text = "Drop here\n→ PC"
                    true
                }

                DragEvent.ACTION_DROP -> {
                    Log.i(TAG, "ACTION_DROP on displayId=$displayId")
                    handleDrop(ctx, event)
                    true
                }

                DragEvent.ACTION_DRAG_ENDED -> {
                    collapseSlot(slot, density)
                    true
                }

                else -> false
            }
        }

        return slot
    }

    private fun expandSlot(slot: OverlaySlot, density: Float) {
        fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)
        slot.params.width = dp(128)
        slot.params.height = dp(220)
        slot.root.alpha = 0.94f
        slot.bg.setColor(Color.parseColor("#E61A202C"))
        slot.bg.setStroke(dp(2), Color.parseColor("#60A5FA"))
        slot.pill.text = "Drop here\n→ PC"
        try {
            slot.wm.updateViewLayout(slot.root, slot.params)
        } catch (_: Throwable) {}
    }

    private fun collapseSlot(slot: OverlaySlot, density: Float) {
        fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)
        slot.params.width = dp(6)
        slot.params.height = dp(104)
        slot.root.alpha = 0.06f
        slot.pill.text = ""
        try {
            slot.wm.updateViewLayout(slot.root, slot.params)
        } catch (_: Throwable) {}
    }

    private fun handleDrop(ctx: Context, event: DragEvent) {
        val clip = event.clipData ?: return
        val perms = obtainTransientPermissions(event)

        val uris = mutableListOf<Uri>()
        var textItem: String? = null
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            item.uri?.let { uris.add(it) }
            if (textItem == null) {
                val t = item.text?.toString()
                if (!t.isNullOrBlank()) textItem = t
            }
        }

        SmartShareCoreBridge.sendDropItems(
            context = ctx.applicationContext,
            uris = uris,
            fallbackText = textItem,
        ) { summary ->
            releasePermissions(perms)
            mainHandler.post {
                Toast.makeText(ctx.applicationContext, summary, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun obtainTransientPermissions(event: DragEvent): DragAndDropPermissions? = try {
        val obtain = DragAndDropPermissions::class.java.getMethod("obtain", DragEvent::class.java)
        val perms = obtain.invoke(null, event) as? DragAndDropPermissions
        if (perms != null) {
            val takeTransient = DragAndDropPermissions::class.java.getMethod("takeTransient")
            takeTransient.invoke(perms)
        }
        perms
    } catch (e: Throwable) {
        Log.d(TAG, "DragAndDropPermissions.obtain/takeTransient unavailable: ${e.message}")
        null
    }

    private fun releasePermissions(perms: DragAndDropPermissions?) {
        try {
            perms?.release()
        } catch (_: Throwable) {}
    }
}
