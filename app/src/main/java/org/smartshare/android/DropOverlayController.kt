package org.smartshare.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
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
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Edge drop-zone overlay attached to Android displays (including streamed virtual displays).
 * Collapses to a subtle 5dp pill handle when idle, smoothly expands on system drag, shows
 * live state transitions (Drag here -> Release -> Sending -> Sent), and streams items to PC.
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
        var animator: ValueAnimator? = null,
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
                slot.animator?.cancel()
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
        slot.animator?.cancel()
        try {
            slot.wm.removeViewImmediate(slot.root)
        } catch (_: Throwable) {}
    }

    private fun buildSlot(ctx: Context, wm: WindowManager, displayId: Int): OverlaySlot {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                dp(22).toFloat(), dp(22).toFloat(),
                dp(4).toFloat(), dp(4).toFloat(),
                dp(4).toFloat(), dp(4).toFloat(),
                dp(22).toFloat(), dp(22).toFloat(),
            )
            setColor(Color.parseColor("#E60F172A"))
            setStroke(dp(2), Color.parseColor("#38BDF8"))
        }

        val pill = TextView(ctx).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = bg
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }

        val root = FrameLayout(ctx).apply {
            alpha = 0.14f
            addView(
                pill,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        val params = WindowManager.LayoutParams(
            dp(5),
            dp(96),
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
                    styleIdleDrag(slot, density)
                    animateSize(slot, dp(136), dp(228), 0.96f)
                    true
                }

                DragEvent.ACTION_DRAG_ENTERED -> {
                    styleHoverDrag(slot, density)
                    true
                }

                DragEvent.ACTION_DRAG_EXITED -> {
                    styleIdleDrag(slot, density)
                    true
                }

                DragEvent.ACTION_DROP -> {
                    Log.i(TAG, "ACTION_DROP on displayId=$displayId")
                    styleSending(slot, density)
                    handleDrop(ctx, slot, density, event)
                    true
                }

                DragEvent.ACTION_DRAG_ENDED -> {
                    if (!slot.pill.text.toString().startsWith("Sending") &&
                        !slot.pill.text.toString().startsWith("Sent")
                    ) {
                        collapseSlot(slot, density)
                    }
                    true
                }

                else -> false
            }
        }

        return slot
    }

    private fun styleIdleDrag(slot: OverlaySlot, density: Float) {
        val stroke = (2 * density).toInt().coerceAtLeast(1)
        slot.bg.setColor(Color.parseColor("#E80F172A"))
        slot.bg.setStroke(stroke, Color.parseColor("#38BDF8"))
        slot.pill.text = "↗\n\nSend to PC\nDrop here"
    }

    private fun styleHoverDrag(slot: OverlaySlot, density: Float) {
        val stroke = (2 * density).toInt().coerceAtLeast(1)
        slot.bg.setColor(Color.parseColor("#F52563EB"))
        slot.bg.setStroke(stroke, Color.WHITE)
        slot.pill.text = "✓\n\nRelease to\nSend to PC"
    }

    private fun styleSending(slot: OverlaySlot, density: Float) {
        val stroke = (2 * density).toInt().coerceAtLeast(1)
        slot.bg.setColor(Color.parseColor("#F51E293B"))
        slot.bg.setStroke(stroke, Color.parseColor("#38BDF8"))
        slot.pill.text = "↑\n\nSending…"
    }

    private fun styleDone(slot: OverlaySlot, ok: Boolean, density: Float) {
        val stroke = (2 * density).toInt().coerceAtLeast(1)
        slot.bg.setColor(Color.parseColor(if (ok) "#F510B981" else "#F5EF4444"))
        slot.bg.setStroke(stroke, Color.WHITE)
        slot.pill.text = if (ok) "✓\n\nSent to PC" else "!\n\nFailed"
    }

    private fun animateSize(slot: OverlaySlot, targetW: Int, targetH: Int, targetAlpha: Float) {
        slot.animator?.cancel()
        val startW = slot.params.width
        val startH = slot.params.height
        val startA = slot.root.alpha
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                slot.params.width = (startW + (targetW - startW) * f).toInt().coerceAtLeast(1)
                slot.params.height = (startH + (targetH - startH) * f).toInt().coerceAtLeast(1)
                slot.root.alpha = startA + (targetAlpha - startA) * f
                try {
                    slot.wm.updateViewLayout(slot.root, slot.params)
                } catch (_: Throwable) {}
            }
        }
        slot.animator = anim
        anim.start()
    }

    private fun collapseSlot(slot: OverlaySlot, density: Float) {
        fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)
        slot.pill.text = ""
        slot.bg.setColor(Color.parseColor("#E60F172A"))
        slot.bg.setStroke(dp(2), Color.parseColor("#38BDF8"))
        animateSize(slot, dp(5), dp(96), 0.14f)
    }

    private fun handleDrop(ctx: Context, slot: OverlaySlot, density: Float, event: DragEvent) {
        val clip = event.clipData ?: run {
            collapseSlot(slot, density)
            return
        }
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
            val ok = summary.startsWith("Sent")
            mainHandler.post {
                styleDone(slot, ok, density)
                Toast.makeText(ctx.applicationContext, summary, Toast.LENGTH_SHORT).show()
                mainHandler.postDelayed({ collapseSlot(slot, density) }, 1100L)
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
