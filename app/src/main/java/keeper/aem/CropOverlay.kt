package keeper.aem

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen frozen screenshot. Drag to select, drag the edges or corners to adjust, drag
 * inside to move. Pin with the check button or a double-tap inside the selection. Cancel with
 * the X button, Back, or a tap when nothing is selected. A tap outside a selection clears it.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class CropOverlay(
    private val svc: KeeperService,
    private val shot: Bitmap,
    private val onClosed: () -> Unit
) {
    private val view = CropView()
    private var closing = false
    private var closed = false
    private var dimAnim: ValueAnimator? = null

    fun show() {
        val size = svc.screenSize()
        val lp = overlayParams(size.x, size.y, focusable = true)
        try {
            svc.wm.addView(view, lp)
        } catch (_: Exception) {
            finish()
            return
        }
        view.requestFocus()
        animateDim(1f, 180) {}
    }

    /** Animated cancel. */
    fun cancel() = close()

    /** Immediate removal (rotation or service shutdown). */
    fun dismissNow() {
        dimAnim?.cancel()
        view.animate().cancel()
        finish()
    }

    private fun close() {
        if (closing || closed) return
        closing = true
        animateDim(0f, 160) {
            view.animate().alpha(0f).setDuration(140).withEndAction { finish() }.start()
        }
    }

    private fun finish() {
        if (closed) return
        closed = true
        svc.wm.removeQuietly(view)
        if (!shot.isRecycled) shot.recycle()
        onClosed()
    }

    private fun animateDim(to: Float, ms: Long, end: () -> Unit) {
        dimAnim?.cancel()
        dimAnim = ValueAnimator.ofFloat(view.dimT, to).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                view.dimT = it.animatedValue as Float
                view.invalidate()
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

    /** Copies the selected part, adds it as a pin at the same place, and closes. */
    private fun commit(sel: RectF) {
        if (closing || closed) return
        if (!svc.canAddPin() || view.width == 0 || view.height == 0) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
            return
        }
        val sx = shot.width / view.width.toFloat()
        val sy = shot.height / view.height.toFloat()
        val l = (sel.left * sx).roundToInt().coerceIn(0, shot.width - 1)
        val t = (sel.top * sy).roundToInt().coerceIn(0, shot.height - 1)
        val r = (sel.right * sx).roundToInt().coerceIn(l + 1, shot.width)
        val b = (sel.bottom * sy).roundToInt().coerceIn(t + 1, shot.height)
        // Always a separate copy, so recycling the screenshot can never touch the pin.
        val part = try {
            Bitmap.createBitmap(r - l, b - t, Bitmap.Config.ARGB_8888, true, shot.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)).also {
                Canvas(it).drawBitmap(shot, Rect(l, t, r, b), Rect(0, 0, r - l, b - t), null)
            }
        } catch (_: Throwable) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
            return
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        svc.addPin(part, loc[0] + sel.left.roundToInt(), loc[1] + sel.top.roundToInt(), 1f / sx)
        close()
    }

    private inner class CropView : View(svc) {
        var dimT = 0f

        private val minSide = svc.dp(24f)
        private val slop = ViewConfiguration.get(svc).scaledTouchSlop.toFloat()
        private val doubleTap = ViewConfiguration.getDoubleTapTimeout().toLong()

        private val full = RectF()
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dimPaint = Paint().apply { color = Color.BLACK }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = svc.dp(2f)
            color = Color.WHITE
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0202124.toInt() }
        private val iconClose = svc.getDrawable(R.drawable.ic_close)!!.mutate().apply { setTint(Color.WHITE) }
        private val iconPin = svc.getDrawable(R.drawable.ic_pin)!!.mutate().apply { setTint(Color.WHITE) }

        private var sel: RectF? = null
        private var mode = 0
        private var edges = 0
        private val start = RectF()
        private var downX = 0f
        private var downY = 0f
        private var dragged = false
        private var pressed = 0
        private var lastTap = 0L

        private var barVisible = false
        private val bar = RectF()
        private val btnClose = RectF()
        private val btnPin = RectF()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            // Let drags that start at the screen edges select instead of going back.
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) cancel()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onDraw(c: Canvas) {
            if (shot.isRecycled) return
            full.set(0f, 0f, width.toFloat(), height.toFloat())
            c.drawBitmap(shot, null, full, bmpPaint)
            dimPaint.alpha = (dimT * 120).roundToInt()
            val s = sel
            if (s == null) {
                c.drawRect(full, dimPaint)
                return
            }
            c.save()
            c.clipOutRect(s)
            c.drawRect(full, dimPaint)
            c.restore()

            val a = (dimT * 255).roundToInt()
            border.alpha = a
            c.drawRect(s, border)
            handlePaint.alpha = a
            val hr = svc.dp(5f)
            c.drawCircle(s.left, s.top, hr, handlePaint)
            c.drawCircle(s.right, s.top, hr, handlePaint)
            c.drawCircle(s.left, s.bottom, hr, handlePaint)
            c.drawCircle(s.right, s.bottom, hr, handlePaint)

            if (barVisible) {
                barPaint.alpha = (dimT * 240).roundToInt()
                c.drawRoundRect(bar, bar.height() / 2, bar.height() / 2, barPaint)
                drawIcon(c, iconClose, btnClose, a)
                drawIcon(c, iconPin, btnPin, a)
            }
        }

        private fun drawIcon(c: Canvas, d: android.graphics.drawable.Drawable, r: RectF, a: Int) {
            val half = svc.dp(12f)
            d.setBounds(
                (r.centerX() - half).roundToInt(), (r.centerY() - half).roundToInt(),
                (r.centerX() + half).roundToInt(), (r.centerY() + half).roundToInt()
            )
            d.alpha = a
            d.draw(c)
        }

        private fun layoutBar() {
            val s = sel
            if (s == null) {
                barVisible = false
                return
            }
            val bw = svc.dp(120f)
            val bh = svc.dp(52f)
            val m = svc.dp(14f)
            val edge = svc.dp(56f)
            var by = s.bottom + m
            if (by + bh > height - edge) by = s.top - m - bh
            if (by < edge) by = s.bottom - m - bh
            by = by.coerceIn(0f, max(0f, height - bh))
            val bx = (s.centerX() - bw / 2).coerceIn(m, max(m, width - m - bw))
            bar.set(bx, by, bx + bw, by + bh)
            btnClose.set(bx, by, bx + bw / 2, by + bh)
            btnPin.set(bx + bw / 2, by, bx + bw, by + bh)
            barVisible = true
        }

        private fun hitEdges(s: RectF, x: Float, y: Float): Int {
            val tx = min(svc.dp(24f), s.width() / 4)
            val ty = min(svc.dp(24f), s.height() / 4)
            val inY = y > s.top - ty && y < s.bottom + ty
            val inX = x > s.left - tx && x < s.right + tx
            var f = 0
            if (inY && abs(x - s.left) < tx) f = f or E_L
            if (inY && abs(x - s.right) < tx) f = f or E_R
            if (inX && abs(y - s.top) < ty) f = f or E_T
            if (inX && abs(y - s.bottom) < ty) f = f or E_B
            return f
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (closing || closed) return true
            val x = e.x
            val y = e.y
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragged = false
                    downX = x
                    downY = y
                    pressed = 0
                    val s = sel
                    if (s != null && barVisible && bar.contains(x, y)) {
                        pressed = if (btnPin.contains(x, y)) 2 else 1
                        return true
                    }
                    mode = if (s == null) {
                        CREATE
                    } else {
                        start.set(s)
                        edges = hitEdges(s, x, y)
                        when {
                            edges != 0 -> RESIZE
                            s.contains(x, y) -> MOVE
                            else -> CREATE
                        }
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (pressed != 0) return true
                    if (!dragged && hypot(x - downX, y - downY) > slop) {
                        dragged = true
                        barVisible = false
                    }
                    if (!dragged) return true
                    val w = width.toFloat()
                    val h = height.toFloat()
                    val cx = x.coerceIn(0f, w)
                    val cy = y.coerceIn(0f, h)
                    when (mode) {
                        CREATE -> sel = RectF(min(downX, cx), min(downY, cy), max(downX, cx), max(downY, cy))
                        MOVE -> {
                            val r = RectF(start)
                            r.offset(
                                (x - downX).coerceIn(-start.left, w - start.right),
                                (y - downY).coerceIn(-start.top, h - start.bottom)
                            )
                            sel = r
                        }
                        RESIZE -> {
                            val r = RectF(start)
                            val dx = x - downX
                            val dy = y - downY
                            if (edges and E_L != 0) r.left = (start.left + dx).coerceIn(0f, r.right - minSide)
                            if (edges and E_R != 0) r.right = (start.right + dx).coerceIn(r.left + minSide, w)
                            if (edges and E_T != 0) r.top = (start.top + dy).coerceIn(0f, r.bottom - minSide)
                            if (edges and E_B != 0) r.bottom = (start.bottom + dy).coerceIn(r.top + minSide, h)
                            sel = r
                        }
                    }
                    invalidate()
                }

                MotionEvent.ACTION_UP -> {
                    if (pressed != 0) {
                        val p = pressed
                        pressed = 0
                        val s = sel
                        if (p == 2 && btnPin.contains(x, y) && s != null) commit(RectF(s))
                        else if (p == 1 && btnClose.contains(x, y)) cancel()
                        return true
                    }
                    if (!dragged) {
                        tap(x, y)
                    } else {
                        val s = sel
                        if (s != null && mode == CREATE && (s.width() < minSide || s.height() < minSide)) sel = null
                        layoutBar()
                    }
                    invalidate()
                }

                MotionEvent.ACTION_CANCEL -> {
                    pressed = 0
                    layoutBar()
                    invalidate()
                }
            }
            return true
        }

        private fun tap(x: Float, y: Float) {
            val s = sel
            val now = SystemClock.uptimeMillis()
            when {
                s != null && s.contains(x, y) -> {
                    if (now - lastTap < doubleTap) {
                        lastTap = 0
                        commit(RectF(s))
                    } else {
                        lastTap = now
                    }
                }
                s != null -> {
                    sel = null
                    barVisible = false
                }
                else -> cancel()
            }
        }
    }

    private companion object {
        const val CREATE = 1
        const val MOVE = 2
        const val RESIZE = 3
        const val E_L = 1
        const val E_T = 2
        const val E_R = 4
        const val E_B = 8
    }
}
