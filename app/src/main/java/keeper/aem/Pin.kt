package keeper.aem

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.content.FileProvider
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A floating snip. Drag to move, pinch to resize, double-tap to go back to the snipped size,
 * long-press for the menu (copy, save, share, opacity, click-through, close). A click-through
 * pin lets touches pass to the app below; its small lock button turns that off again.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class Pin(private val svc: KeeperService, private val bmp: Bitmap, val state: PinState) {

    private val view = PinView()
    private val lp = overlayParams(1, 1)
    private var attached = false
    private var hidden = false
    private var closing = false
    private var menu: PinMenu? = null
    private var knob: View? = null
    private var knobLp: WindowManager.LayoutParams? = null
    private var anim: ValueAnimator? = null

    private val w get() = (bmp.width * state.scale).roundToInt().coerceAtLeast(1)
    private val h get() = (bmp.height * state.scale).roundToInt().coerceAtLeast(1)

    private val minScale get() = min(state.baseScale, svc.dp(48f) / max(bmp.width, bmp.height))
    private val maxScale: Float
        get() {
            val s = svc.screenSize()
            return max(state.baseScale, 1.5f * max(s.x, s.y) / max(bmp.width, bmp.height))
        }

    // ---- window ----

    fun attachAt(x: Int, y: Int, animate: Boolean) {
        lp.width = w
        lp.height = h
        lp.x = x
        lp.y = y
        clampInto()
        applyTouchable()
        view.alpha = if (animate) 0f else state.alpha
        try {
            svc.wm.addView(view, lp)
        } catch (_: Exception) {
            svc.removePin(this)
            return
        }
        attached = true
        updateFractions()
        if (animate) {
            view.scaleX = 0.94f
            view.scaleY = 0.94f
            view.animate().alpha(state.alpha).scaleX(1f).scaleY(1f)
                .setDuration(200).setInterpolator(DecelerateInterpolator()).start()
        }
        if (state.locked) showKnob()
    }

    fun attachFromState() {
        val s = svc.screenSize()
        attachAt(
            (state.cx * s.x - w / 2f).roundToInt(),
            (state.cy * s.y - h / 2f).roundToInt(),
            animate = true
        )
    }

    /** Screen rotated or resized: keep the same relative place. */
    fun onScreenChanged() {
        if (!attached || closing) return
        anim?.cancel()
        closeMenu()
        val s = svc.screenSize()
        lp.x = (state.cx * s.x - w / 2f).roundToInt()
        lp.y = (state.cy * s.y - h / 2f).roundToInt()
        clampInto()
        update()
    }

    private fun update() {
        if (!attached) return
        try {
            svc.wm.updateViewLayout(view, lp)
        } catch (_: Exception) {
        }
        placeKnob()
    }

    private fun updateFractions() {
        val s = svc.screenSize()
        state.cx = (lp.x + w / 2f) / s.x
        state.cy = (lp.y + h / 2f) / s.y
    }

    /** Keeps at least 40 dp of the pin on screen. */
    private fun clampInto() {
        val s = svc.screenSize()
        val k = svc.dp(40f).roundToInt()
        val kx = min(k, w)
        val ky = min(k, h)
        lp.x = lp.x.coerceIn(kx - w, s.x - kx)
        lp.y = lp.y.coerceIn(ky - h, s.y - ky)
    }

    private fun applyTouchable() {
        lp.flags = if (state.locked) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
    }

    /** Instant hide while a screenshot is taken; fades back in afterwards. */
    fun setHidden(hide: Boolean) {
        if (!attached || closing || hide == hidden) return
        hidden = hide
        view.animate().cancel()
        knob?.animate()?.cancel()
        if (hide) {
            view.visibility = View.INVISIBLE
            knob?.visibility = View.INVISIBLE
        } else {
            view.alpha = 0f
            view.visibility = View.VISIBLE
            view.animate().alpha(state.alpha).setDuration(180).start()
            knob?.let {
                it.alpha = 0f
                it.visibility = View.VISIBLE
                it.animate().alpha(KNOB_ALPHA).setDuration(180).start()
            }
        }
    }

    /** Animated close; removes the pin and its image. */
    fun close() {
        if (closing) return
        closing = true
        anim?.cancel()
        closeMenu()
        hideKnob()
        svc.removePin(this)
        if (!attached) return
        view.animate().cancel()
        view.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(160)
            .withEndAction { detach() }.start()
    }

    /** Removes the windows at once and keeps the saved pin (service stopping). */
    fun detach() {
        anim?.cancel()
        menu?.removeNow()
        menu = null
        knob?.let { svc.wm.removeQuietly(it) }
        knob = null
        if (attached) svc.wm.removeQuietly(view)
        attached = false
    }

    // ---- gestures ----

    private fun settle() {
        val fromX = lp.x
        val fromY = lp.y
        clampInto()
        val toX = lp.x
        val toY = lp.y
        if (fromX == toX && fromY == toY) {
            updateFractions()
            svc.saveStates()
            return
        }
        lp.x = fromX
        lp.y = fromY
        animate(220, { t ->
            lp.x = (fromX + (toX - fromX) * t).roundToInt()
            lp.y = (fromY + (toY - fromY) * t).roundToInt()
        }) {
            updateFractions()
            svc.saveStates()
        }
    }

    private fun resetScale() {
        val from = state.scale
        val to = state.baseScale
        if (from == to) return
        val cx = lp.x + w / 2f
        val cy = lp.y + h / 2f
        animate(240, { t ->
            state.scale = from + (to - from) * t
            lp.width = w
            lp.height = h
            lp.x = (cx - w / 2f).roundToInt()
            lp.y = (cy - h / 2f).roundToInt()
        }) { settle() }
    }

    private fun animate(ms: Long, step: (Float) -> Unit, end: () -> Unit) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                step(it.animatedValue as Float)
                update()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) end()
                }
            })
            start()
        }
    }

    // ---- menu actions ----

    private fun openMenu() {
        if (menu != null || closing) return
        menu = PinMenu().also { it.show() }
    }

    fun closeMenu() {
        menu?.dismiss()
        menu = null
    }

    private fun cycleOpacity() {
        state.alpha = when {
            state.alpha > 0.9f -> 0.75f
            state.alpha > 0.6f -> 0.5f
            state.alpha > 0.4f -> 0.25f
            else -> 1f
        }
        view.animate().cancel()
        view.animate().alpha(state.alpha).setDuration(150).start()
        svc.saveStates()
    }

    private fun lock() {
        state.locked = true
        applyTouchable()
        update()
        showKnob()
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        svc.saveStates()
    }

    private fun unlock() {
        state.locked = false
        applyTouchable()
        update()
        hideKnob()
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        svc.saveStates()
    }

    /** Runs [block] with a content URI of the pin image, writing the file first if needed. */
    private fun withUri(block: (Uri) -> Unit) {
        val id = state.id
        svc.io.execute {
            val f = svc.store.file(id)
            val ok = f.exists() || svc.store.writeImage(id, bmp)
            svc.main.post {
                if (!ok) {
                    fail()
                    return@post
                }
                try {
                    block(FileProvider.getUriForFile(svc, "${svc.packageName}.files", f))
                } catch (_: Exception) {
                    fail()
                }
            }
        }
    }

    private fun copy() = withUri { uri ->
        val cm = svc.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newUri(svc.contentResolver, "Keeper", uri))
        done()
    }

    private fun share() = withUri { uri ->
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        svc.startActivity(
            Intent.createChooser(send, null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    /** Saves a copy to Pictures/Keeper. */
    private fun save() {
        val id = state.id
        svc.io.execute {
            val ok = try {
                val f = svc.store.file(id)
                if (!f.exists()) svc.store.writeImage(id, bmp)
                val cr = svc.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "Keeper_${System.currentTimeMillis()}.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Keeper")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("insert failed")
                try {
                    cr.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    cr.update(uri, values, null, null)
                } catch (e: Exception) {
                    cr.delete(uri, null, null)
                    throw e
                }
                true
            } catch (_: Exception) {
                false
            }
            svc.main.post { if (ok) done() else fail() }
        }
    }

    private fun done() {
        if (!attached) return
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        view.flash()
    }

    private fun fail() {
        if (attached) view.performHapticFeedback(HapticFeedbackConstants.REJECT)
    }

    // ---- click-through lock button ----

    private fun showKnob() {
        if (knob != null || !attached) return
        val size = svc.dp(32f).roundToInt()
        val k = FrameLayout(svc).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE6202124.toInt())
                setStroke(svc.dp(1f).roundToInt(), 0x40FFFFFF)
            }
            addView(ImageView(svc).apply {
                setImageResource(R.drawable.ic_lock)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }, FrameLayout.LayoutParams(size / 2, size / 2, Gravity.CENTER))
            setOnClickListener { unlock() }
            alpha = 0f
            visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
        val klp = overlayParams(size, size)
        knob = k
        knobLp = klp
        placeKnob(add = true)
        k.animate().alpha(KNOB_ALPHA).setDuration(180).start()
    }

    private fun placeKnob(add: Boolean = false) {
        val k = knob ?: return
        val klp = knobLp ?: return
        val s = svc.screenSize()
        val off = svc.dp(10f).roundToInt()
        klp.x = (lp.x - off).coerceIn(0, max(0, s.x - klp.width))
        klp.y = (lp.y - off).coerceIn(0, max(0, s.y - klp.height))
        try {
            if (add) svc.wm.addView(k, klp) else if (k.isAttachedToWindow) svc.wm.updateViewLayout(k, klp)
        } catch (_: Exception) {
        }
    }

    private fun hideKnob() {
        val k = knob ?: return
        knob = null
        knobLp = null
        k.animate().cancel()
        k.animate().alpha(0f).setDuration(150).withEndAction { svc.wm.removeQuietly(k) }.start()
    }

    // ---- views ----

    private inner class PinView : View(svc) {
        private val shaderMatrix = Matrix()
        private val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = this@PinView.shader }
        private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = svc.dp(1f)
            color = 0x59000000
        }
        private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = svc.dp(1f)
            color = 0x38FFFFFF
        }
        private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val rect = RectF()
        private val radius = svc.dp(8f)
        private var flashT = 0f

        private val slop = ViewConfiguration.get(svc).scaledTouchSlop.toFloat()
        private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        private val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()

        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longPressed = false
        private var pinching = false
        private var pinchD0 = 1f
        private var pinchScale0 = 1f
        private var pinchFx = 0f
        private var pinchFy = 0f
        private var lastTap = 0L

        private val longPress = Runnable {
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openMenu()
        }

        fun flash() {
            ValueAnimator.ofFloat(0.55f, 0f).apply {
                duration = 320
                addUpdateListener {
                    flashT = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val r = min(radius, min(width, height) / 4f)
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            shaderMatrix.setScale(width / bmp.width.toFloat(), height / bmp.height.toFloat())
            shader.setLocalMatrix(shaderMatrix)
            c.drawRoundRect(rect, r, r, imgPaint)
            if (flashT > 0f) {
                flashPaint.alpha = (flashT * 255).roundToInt()
                c.drawRoundRect(rect, r, r, flashPaint)
            }
            val half = outer.strokeWidth / 2
            rect.inset(half, half)
            c.drawRoundRect(rect, r, r, outer)
            rect.inset(outer.strokeWidth, outer.strokeWidth)
            c.drawRoundRect(rect, r, r, inner)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (closing) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    anim?.cancel()
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    longPressed = false
                    pinching = false
                    postDelayed(longPress, longPressMs)
                }

                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && !longPressed) {
                    removeCallbacks(longPress)
                    closeMenu()
                    val x0 = e.getRawX(0)
                    val y0 = e.getRawY(0)
                    val x1 = e.getRawX(1)
                    val y1 = e.getRawY(1)
                    pinchD0 = max(1f, hypot(x1 - x0, y1 - y0))
                    pinchScale0 = state.scale
                    val mx = (x0 + x1) / 2
                    val my = (y0 + y1) / 2
                    pinchFx = (mx - lp.x) / w
                    pinchFy = (my - lp.y) / h
                    pinching = true
                    moved = true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (pinching && e.pointerCount >= 2) {
                        val x0 = e.getRawX(0)
                        val y0 = e.getRawY(0)
                        val x1 = e.getRawX(1)
                        val y1 = e.getRawY(1)
                        val d = hypot(x1 - x0, y1 - y0)
                        state.scale = (pinchScale0 * d / pinchD0).coerceIn(minScale, maxScale)
                        lp.width = w
                        lp.height = h
                        lp.x = ((x0 + x1) / 2 - pinchFx * w).roundToInt()
                        lp.y = ((y0 + y1) / 2 - pinchFy * h).roundToInt()
                        update()
                    } else if (!pinching && !longPressed) {
                        val dx = e.rawX - downRawX
                        val dy = e.rawY - downRawY
                        if (!moved && hypot(dx, dy) > slop) {
                            moved = true
                            removeCallbacks(longPress)
                            closeMenu()
                        }
                        if (moved) {
                            lp.x = startX + dx.roundToInt()
                            lp.y = startY + dy.roundToInt()
                            update()
                        }
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> if (pinching) {
                    // Keep dragging with the finger that stays down.
                    pinching = false
                    val keep = if (e.actionIndex == 0) 1 else 0
                    downRawX = e.getRawX(keep)
                    downRawY = e.getRawY(keep)
                    startX = lp.x
                    startY = lp.y
                }

                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    if (!moved && !longPressed) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTap < doubleTapMs) {
                            lastTap = 0
                            resetScale()
                        } else {
                            lastTap = now
                        }
                    } else if (moved) {
                        settle()
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    settle()
                }
            }
            return true
        }
    }

    private inner class PinMenu {
        private var gone = false
        private val mlp = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH }

        private val root = object : LinearLayout(svc) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    closeMenu()
                    return true
                }
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(0xF0202124.toInt())
                cornerRadius = svc.dp(26f)
                setStroke(svc.dp(1f).roundToInt(), 0x26FFFFFF)
            }
            val p = svc.dp(4f).roundToInt()
            setPadding(p, p, p, p)
        }

        init {
            add(R.drawable.ic_copy) {
                closeMenu()
                copy()
            }
            add(R.drawable.ic_save) {
                closeMenu()
                save()
            }
            add(R.drawable.ic_share) {
                closeMenu()
                share()
            }
            add(R.drawable.ic_opacity) { cycleOpacity() }
            add(R.drawable.ic_lock) {
                closeMenu()
                lock()
            }
            add(R.drawable.ic_close) { close() }
        }

        private fun add(icon: Int, action: () -> Unit) {
            val size = svc.dp(46f).roundToInt()
            val pad = svc.dp(12f).roundToInt()
            root.addView(ImageView(svc).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setPadding(pad, pad, pad, pad)
                background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, ShapeDrawable(OvalShape()))
                isClickable = true
                setOnClickListener {
                    if (!gone) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        action()
                    }
                }
            }, LinearLayout.LayoutParams(size, size))
        }

        fun show() {
            root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val mw = root.measuredWidth
            val mh = root.measuredHeight
            val s = svc.screenSize()
            val m = svc.dp(10f).roundToInt()
            val edge = svc.dp(48f).roundToInt()
            mlp.x = (lp.x + w / 2 - mw / 2).coerceIn(m, max(m, s.x - mw - m))
            var y = lp.y + h + m
            if (y + mh > s.y - edge) y = lp.y - mh - m
            if (y < edge) y = (lp.y + h / 2 - mh / 2).coerceIn(edge, max(edge, s.y - edge - mh))
            mlp.y = y
            root.alpha = 0f
            root.scaleX = 0.96f
            root.scaleY = 0.96f
            try {
                svc.wm.addView(root, mlp)
            } catch (_: Exception) {
                gone = true
                return
            }
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
                .setInterpolator(DecelerateInterpolator()).start()
        }

        fun dismiss() {
            if (gone) return
            gone = true
            root.animate().cancel()
            root.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(120)
                .withEndAction { svc.wm.removeQuietly(root) }.start()
        }

        fun removeNow() {
            gone = true
            root.animate().cancel()
            svc.wm.removeQuietly(root)
        }
    }

    private companion object {
        const val KNOB_ALPHA = 0.9f
    }
}
