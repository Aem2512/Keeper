package keeper.aem

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.content.FileProvider
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FlingAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A floating snip. Drag to move (it keeps gliding when flicked), pinch to resize, double-tap to go
 * back to the snipped size, long-press for the menu (QR link, copy, save, share, original size,
 * opacity, click-through, close). A click-through pin lets touches pass to the app below; its
 * small lock button turns that off again.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class Pin(private val svc: KeeperService, private val bmp: Bitmap, val state: PinState) {

    /** Text of a QR code found in this snip, if any. */
    var qr: String? = null

    /** Image top-left on screen (not View.x/y, which would move the picture inside its window); the window is larger by [pad] on every side for the shadow. */
    private var posX = 0f
    private var posY = 0f
    private var pad = 0
    private var radius = 0f

    private val view = PinView()
    private val lp = overlayParams(1, 1)
    private var attached = false
    private var hidden = false
    private var closing = false
    private var menu: PinMenu? = null
    private var knob: View? = null
    private var knobLp: WindowManager.LayoutParams? = null

    private var anim: ValueAnimator? = null
    private var flingX: FlingAnimation? = null
    private var flingY: FlingAnimation? = null
    private var springX: SpringAnimation? = null
    private var springY: SpringAnimation? = null

    private val iw get() = (bmp.width * state.scale).roundToInt().coerceAtLeast(1)
    private val ih get() = (bmp.height * state.scale).roundToInt().coerceAtLeast(1)

    private val minScale get() = min(state.baseScale, svc.dp(48f) / max(bmp.width, bmp.height))
    private val maxScale: Float
        get() {
            val s = svc.screenSize()
            return max(state.baseScale, 1.5f * max(s.x, s.y) / max(bmp.width, bmp.height))
        }

    // ---- window ----

    private fun readStyle() {
        pad = when {
            Prefs.on(svc, Prefs.SHADOW) -> svc.dp(16f).roundToInt()
            svc.animOn() -> svc.dp(6f).roundToInt()   // room for the reveal's small overshoot
            else -> 0
        }
        radius = if (Prefs.on(svc, Prefs.ROUND)) svc.dp(10f) else 0f
    }

    private fun setLayout() {
        lp.width = iw + 2 * pad
        lp.height = ih + 2 * pad
        lp.x = posX.roundToInt() - pad
        lp.y = posY.roundToInt() - pad
    }

    private fun update() {
        setLayout()
        if (!attached) return
        try {
            svc.wm.updateViewLayout(view, lp)
        } catch (_: Exception) {
        }
        placeKnob()
    }

    fun attachAt(x0: Float, y0: Float, animate: Boolean) {
        readStyle()
        posX = x0
        posY = y0
        clampNow()
        applyTouchable()
        setLayout()
        val fade = animate && svc.animOn()
        view.alpha = if (fade) 0f else state.alpha
        try {
            svc.wm.addView(view, lp)
        } catch (_: Exception) {
            svc.removePin(this)
            return
        }
        attached = true
        updateFractions()
        if (fade) reveal()
        if (state.locked) showKnob()
    }

    fun attachFromState() {
        val s = svc.screenSize()
        attachAt(state.cx * s.x - iw / 2f, state.cy * s.y - ih / 2f, animate = true)
    }

    private var revealX: SpringAnimation? = null
    private var revealY: SpringAnimation? = null
    private var revealBlur: ValueAnimator? = null

    /**
     * The entrance, after the original 3D Touch peek: the snip comes into focus out of a blur while
     * it grows on an underdamped spring, so it overshoots a touch past full size and settles.
     */
    private fun reveal() {
        val from = 0.6f
        view.scaleX = from
        view.scaleY = from
        view.animate().alpha(state.alpha).setDuration(240).setInterpolator(EASE).start()
        fun grow(prop: DynamicAnimation.ViewProperty) = SpringAnimation(view, prop).apply {
            spring = SpringForce(1f).setStiffness(300f).setDampingRatio(0.64f)
            setStartValue(from)
            start()
        }
        revealX = grow(DynamicAnimation.SCALE_X)
        revealY = grow(DynamicAnimation.SCALE_Y)
        val maxBlur = svc.dp(14f)
        revealBlur = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 520
            interpolator = EASE
            addUpdateListener {
                val r = maxBlur * (it.animatedValue as Float)
                view.setRenderEffect(if (r < 0.5f) null else RenderEffect.createBlurEffect(r, r, Shader.TileMode.DECAL))
            }
            start()
        }
    }

    /** Stops the entrance where it is and makes the snip sharp. */
    private fun endReveal() {
        revealX?.cancel()
        revealY?.cancel()
        revealBlur?.cancel()
        revealX = null
        revealY = null
        revealBlur = null
        view.setRenderEffect(null)
    }

    /** Rounded corners or shadow changed in Settings. */
    fun restyle() {
        if (!attached || closing) return
        readStyle()
        update()
        view.invalidate()
    }

    /** Screen rotated or resized: keep the same relative place. */
    fun onScreenChanged() {
        if (!attached || closing) return
        stopMotion()
        closeMenu()
        val s = svc.screenSize()
        posX = state.cx * s.x - iw / 2f
        posY = state.cy * s.y - ih / 2f
        clampNow()
        update()
    }

    private fun updateFractions() {
        val s = svc.screenSize()
        state.cx = (posX + iw / 2f) / s.x
        state.cy = (posY + ih / 2f) / s.y
    }

    /** Allowed range for the image's top-left: at least 40 dp stays on screen. */
    private fun rangeX(): ClosedFloatingPointRange<Float> {
        val k = min(svc.dp(40f), iw.toFloat())
        return (k - iw)..(svc.screenSize().x - k)
    }

    private fun rangeY(): ClosedFloatingPointRange<Float> {
        val k = min(svc.dp(40f), ih.toFloat())
        return (k - ih)..(svc.screenSize().y - k)
    }

    private fun clampNow() {
        posX = posX.coerceIn(rangeX())
        posY = posY.coerceIn(rangeY())
    }

    private fun applyTouchable() {
        lp.flags = if (state.locked) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
    }

    /**
     * Hides the snip while a screenshot is taken: a quick fade over [fadeMs] (0 = at once), then
     * invisible. It fades back in afterwards.
     */
    fun setHidden(hide: Boolean, fadeMs: Long = 0) {
        if (!attached || closing || hide == hidden) return
        hidden = hide
        view.animate().cancel()
        knob?.animate()?.cancel()
        endReveal()
        cancelPress()
        if (hide) {
            if (fadeMs > 0) {
                view.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(fadeMs).setInterpolator(STANDARD)
                    .withEndAction { view.visibility = View.INVISIBLE }.start()
                knob?.let { k ->
                    k.animate().alpha(0f).setDuration(fadeMs).setInterpolator(STANDARD)
                        .withEndAction { k.visibility = View.INVISIBLE }.start()
                }
            } else {
                view.visibility = View.INVISIBLE
                knob?.visibility = View.INVISIBLE
            }
        } else {
            view.alpha = 0f
            view.scaleX = 1f
            view.scaleY = 1f
            view.visibility = View.VISIBLE
            view.animate().alpha(state.alpha).setDuration(svc.dur(260)).setInterpolator(EASE).start()
            knob?.let {
                it.alpha = 0f
                it.visibility = View.VISIBLE
                it.animate().alpha(KNOB_ALPHA).setDuration(svc.dur(260)).setInterpolator(EASE).start()
            }
        }
    }

    /** Animated close; removes the pin and its image. */
    fun close() {
        if (closing) return
        closing = true
        stopMotion()
        closeMenu()
        hideKnob()
        svc.removePin(this)
        if (!attached) return
        endReveal()
        cancelPress()
        view.animate().cancel()
        view.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(svc.dur(220))
            .setInterpolator(STANDARD).withEndAction { detach() }.start()
    }

    /** Keeper switched off: fades out and removes its windows, keeping the saved snip. */
    fun retire() {
        if (closing) return
        closing = true
        stopMotion()
        closeMenu()
        hideKnob()
        endReveal()
        cancelPress()
        if (!attached) return
        view.animate().cancel()
        view.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(svc.dur(220))
            .setInterpolator(STANDARD).withEndAction { detach() }.start()
    }

    /** Removes the windows at once and keeps the saved pin (service stopping). */
    fun detach() {
        stopMotion()
        endReveal()
        cancelPress()
        dropShot()
        menu?.removeNow()
        menu = null
        knob?.let { svc.wm.removeQuietly(it) }
        knob = null
        if (attached) svc.wm.removeQuietly(view)
        attached = false
    }

    // ---- motion ----

    private fun stopMotion() {
        anim?.cancel()
        flingX?.cancel()
        flingY?.cancel()
        springX?.cancel()
        springY?.cancel()
    }

    private fun saveSpot() {
        updateFractions()
        svc.saveStates()
    }

    /** Springs back inside the screen if needed, then saves the position. */
    private fun settle() {
        val tx = posX.coerceIn(rangeX())
        val ty = posY.coerceIn(rangeY())
        if (tx == posX && ty == posY) {
            saveSpot()
            return
        }
        if (!svc.animOn()) {
            posX = tx
            posY = ty
            update()
            saveSpot()
            return
        }
        stopMotion()
        var running = 2
        val end = {
            running--
            if (running == 0) saveSpot()
        }
        springX = SpringAnimation(FloatValueHolder(posX)).apply {
            spring = SpringForce(tx).setStiffness(420f).setDampingRatio(0.82f)
            addUpdateListener { _, v, _ -> posX = v; update() }
            addEndListener { _, canceled, _, _ -> if (!canceled) end() }
            start()
        }
        springY = SpringAnimation(FloatValueHolder(posY)).apply {
            spring = SpringForce(ty).setStiffness(420f).setDampingRatio(0.82f)
            addUpdateListener { _, v, _ -> posY = v; update() }
            addEndListener { _, canceled, _, _ -> if (!canceled) end() }
            start()
        }
    }

    /** Lets a flicked pin glide and slow down, stopping at the screen edges. */
    private fun fling(vx: Float, vy: Float) {
        val rx = rangeX()
        val ry = rangeY()
        if (!svc.animOn() || posX !in rx || posY !in ry) {
            settle()
            return
        }
        stopMotion()
        var running = 2
        val end = {
            running--
            if (running == 0) settle()
        }
        flingX = FlingAnimation(FloatValueHolder(posX)).apply {
            setStartVelocity(vx)
            setMinValue(rx.start)
            setMaxValue(rx.endInclusive)
            friction = 2.4f
            addUpdateListener { _, v, _ -> posX = v; update() }
            addEndListener { _, canceled, _, _ -> if (!canceled) end() }
            start()
        }
        flingY = FlingAnimation(FloatValueHolder(posY)).apply {
            setStartVelocity(vy)
            setMinValue(ry.start)
            setMaxValue(ry.endInclusive)
            friction = 2.4f
            addUpdateListener { _, v, _ -> posY = v; update() }
            addEndListener { _, canceled, _, _ -> if (!canceled) end() }
            start()
        }
    }

    /** Back to the size it was snipped at, around its centre. */
    private fun resetScale() {
        val from = state.scale
        val to = state.baseScale
        if (from == to) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            return
        }
        stopMotion()
        val cx = posX + iw / 2f
        val cy = posY + ih / 2f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = svc.dur(380)
            interpolator = EASE
            addUpdateListener {
                val t = it.animatedValue as Float
                state.scale = from + (to - from) * t
                posX = cx - iw / 2f
                posY = cy - ih / 2f
                update()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) settle()
                }
            })
            start()
        }
    }

    /** A short, soft pulse (a QR code was found). */
    fun pulse() {
        if (!attached || hidden || closing) return
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (!svc.animOn()) return
        view.animate().scaleX(1.04f).scaleY(1.04f).setDuration(140).setInterpolator(EASE).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(EASE).start()
        }.start()
    }

    // ---- menu actions ----

    /** Takes a snapshot for the blur first, then shows the menu (no buttons on: just a buzz). */
    private fun openMenu() {
        if (menu != null || closing) return
        val m = PinMenu()
        if (m.count == 0) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
            return
        }
        menu = m
        val ready = shotReady
        when {
            ready != null -> {
                shotReady = null
                m.show(ready)
            }
            shotPending -> waitingMenu = m
            else -> svc.snapshot { shot -> m.show(shot) }
        }
    }

    // ---- hold to open the menu, after the original 3D Touch ----
    //
    // Measured from a screen recording of iOS 3D Touch: the image sinks about 2% as the finger
    // presses, swells slowly past its size while held, then blooms fast and settles with a hair
    // of overshoot. Here: the snip sinks fast, swells slowly until the long-press fires, then gets
    // a quick springy lift while the menu blooms out of it.

    private var pressAnim: ValueAnimator? = null
    private var pressSpringX: SpringAnimation? = null
    private var pressSpringY: SpringAnimation? = null
    private val slowSwell = android.view.animation.PathInterpolator(0.35f, 0f, 0.65f, 1f)

    /** The blur snapshot for the menu, taken during the hold so the menu never waits. */
    private var shotReady: Bitmap? = null
    private var shotPending = false
    private var waitingMenu: PinMenu? = null
    private var holding = false

    private fun cancelPress() {
        pressAnim?.cancel()
        pressAnim = null
        pressSpringX?.cancel()
        pressSpringY?.cancel()
    }

    /** Finger down: sink fast, then swell slowly while it is held. */
    private fun pressDown(holdMs: Long) {
        holding = true
        if (!svc.animOn()) return
        endReveal()
        cancelPress()
        val from = view.scaleX
        val sink = 0.955f
        val swell = 1.02f
        val sinkPart = (110f / holdMs).coerceIn(0.1f, 0.6f)
        pressAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = holdMs
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                val sc = if (t < sinkPart) {
                    from + (sink - from) * EASE.getInterpolation(t / sinkPart)
                } else {
                    sink + (swell - sink) * slowSwell.getInterpolation((t - sinkPart) / (1f - sinkPart))
                }
                view.scaleX = sc
                view.scaleY = sc
            }
            start()
        }
    }

    /** Springs the snip's scale to 1, optionally with a push ([velocity], scale per second). */
    private fun springHome(velocity: Float, stiffness: Float, damping: Float) {
        cancelPress()
        if (!svc.animOn()) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        fun spring(prop: DynamicAnimation.ViewProperty) = SpringAnimation(view, prop).apply {
            spring = SpringForce(1f).setStiffness(stiffness).setDampingRatio(damping)
            setStartVelocity(velocity)
            start()
        }
        pressSpringX = spring(DynamicAnimation.SCALE_X)
        pressSpringY = spring(DynamicAnimation.SCALE_Y)
    }

    /** Let go, moved or pinched before the menu: back to normal with a small bounce. */
    private fun pressRelease() {
        holding = false
        if (waitingMenu == null) dropShot()
        if (pressAnim != null || view.scaleX != 1f) springHome(0f, 600f, 0.55f)
    }

    /** The long-press fired: a quick lift, then it settles while the menu blooms. */
    private fun pressPop() = springHome(1.6f, 420f, 0.5f)

    private fun prefetchShot() {
        if (shotPending || shotReady != null || menu != null) return
        shotPending = true
        svc.snapshot { b ->
            shotPending = false
            val m = waitingMenu
            when {
                m != null -> {
                    waitingMenu = null
                    m.show(b)
                }
                holding -> shotReady = b
                else -> b?.recycle()
            }
        }
    }

    private fun dropShot() {
        shotReady?.recycle()
        shotReady = null
    }

    fun closeMenu() {
        waitingMenu = null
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
        view.animate().alpha(state.alpha).setDuration(svc.dur(220)).setInterpolator(EASE).start()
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

    /** Copies the image to the clipboard. [quiet]: no haptic or flash (Copy to Clipboard setting). */
    fun copyImage(quiet: Boolean = false) = withUri { uri ->
        val cm = svc.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newUri(svc.contentResolver, "Keeper", uri))
        if (!quiet) done()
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

    /** Opens the QR link in the browser, or copies the QR text when it is not a link. */
    private fun useQr() {
        val text = qr ?: return
        if (Qr.isUrl(text) && Qr.open(svc, text)) {
            done()
            return
        }
        svc.copyText(text)
        done()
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
            scaleX = 0.8f
            scaleY = 0.8f
            visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
        knob = k
        knobLp = overlayParams(size, size)
        placeKnob(add = true)
        k.animate().alpha(KNOB_ALPHA).scaleX(1f).scaleY(1f).setDuration(svc.dur(300)).setInterpolator(EASE).start()
    }

    private fun placeKnob(add: Boolean = false) {
        val k = knob ?: return
        val klp = knobLp ?: return
        val s = svc.screenSize()
        val off = svc.dp(10f).roundToInt()
        klp.x = (posX.roundToInt() - off).coerceIn(0, max(0, s.x - klp.width))
        klp.y = (posY.roundToInt() - off).coerceIn(0, max(0, s.y - klp.height))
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
        k.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(svc.dur(180)).setInterpolator(STANDARD)
            .withEndAction { svc.wm.removeQuietly(k) }.start()
    }

    // ---- views ----

    private inner class PinView : View(svc) {
        private val shaderMatrix = Matrix()
        private val bitmapShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = bitmapShader }
        private val ambientShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            setShadowLayer(svc.dp(12f), 0f, svc.dp(3f), 0x47000000)
        }
        private val keyShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            setShadowLayer(svc.dp(2.5f), 0f, svc.dp(1f), 0x33000000)
        }
        private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = svc.dp(1f)
            color = 0x40000000
        }
        private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = svc.dp(1f)
            color = 0x30FFFFFF
        }
        private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val rect = RectF()
        private val clip = Path()
        private var flashT = 0f

        private val slop = ViewConfiguration.get(svc).scaledTouchSlop.toFloat()
        private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        private val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()
        private val minFling = svc.dp(500f)
        private var tracker: VelocityTracker? = null

        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0f
        private var startY = 0f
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
            pressPop()
            openMenu()
        }
        private val preSnap = Runnable { prefetchShot() }

        private fun stopHold() {
            removeCallbacks(longPress)
            removeCallbacks(preSnap)
            pressRelease()
        }

        fun flash() {
            ValueAnimator.ofFloat(0.5f, 0f).apply {
                duration = 360
                interpolator = EASE
                addUpdateListener {
                    flashT = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val p = pad.toFloat()
            val w = width - 2 * p
            val h = height - 2 * p
            if (w <= 0f || h <= 0f) return
            val r = min(radius, min(w, h) / 4f)
            rect.set(p, p, p + w, p + h)
            if (pad > 0) {
                // The shadow is drawn only outside the image, so it never darkens a see-through pin.
                clip.reset()
                clip.addRoundRect(rect, r, r, Path.Direction.CW)
                c.save()
                c.clipOutPath(clip)
                c.drawRoundRect(rect, r, r, ambientShadow)
                c.drawRoundRect(rect, r, r, keyShadow)
                c.restore()
            }
            shaderMatrix.setScale(w / bmp.width, h / bmp.height)
            shaderMatrix.postTranslate(p, p)
            bitmapShader.setLocalMatrix(shaderMatrix)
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
            // Velocity in screen coordinates (the window moves under the finger).
            val raw = MotionEvent.obtain(e).apply { setLocation(e.rawX, e.rawY) }
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                tracker?.recycle()
                tracker = VelocityTracker.obtain()
            }
            tracker?.addMovement(raw)
            raw.recycle()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopMotion()
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = posX
                    startY = posY
                    moved = false
                    longPressed = false
                    pinching = false
                    postDelayed(longPress, longPressMs)
                    postDelayed(preSnap, max(0L, longPressMs - 180L))
                    pressDown(longPressMs)
                }

                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && !longPressed) {
                    stopHold()
                    closeMenu()
                    val x0 = e.getRawX(0)
                    val y0 = e.getRawY(0)
                    val x1 = e.getRawX(1)
                    val y1 = e.getRawY(1)
                    pinchD0 = max(1f, hypot(x1 - x0, y1 - y0))
                    pinchScale0 = state.scale
                    pinchFx = ((x0 + x1) / 2 - posX) / iw
                    pinchFy = ((y0 + y1) / 2 - posY) / ih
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
                        posX = (x0 + x1) / 2 - pinchFx * iw
                        posY = (y0 + y1) / 2 - pinchFy * ih
                        update()
                    } else if (!pinching && !longPressed) {
                        val dx = e.rawX - downRawX
                        val dy = e.rawY - downRawY
                        if (!moved && hypot(dx, dy) > slop) {
                            moved = true
                            stopHold()
                            closeMenu()
                        }
                        if (moved) {
                            posX = startX + dx
                            posY = startY + dy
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
                    startX = posX
                    startY = posY
                }

                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    removeCallbacks(preSnap)
                    if (longPressed) holding = false else pressRelease()
                    if (!moved && !longPressed) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTap < doubleTapMs) {
                            lastTap = 0
                            resetScale()
                        } else {
                            lastTap = now
                        }
                    } else if (moved) {
                        val t = tracker
                        t?.computeCurrentVelocity(1000)
                        val vx = t?.xVelocity ?: 0f
                        val vy = t?.yVelocity ?: 0f
                        if (hypot(vx, vy) > minFling) fling(vx, vy) else settle()
                    }
                    tracker?.recycle()
                    tracker = null
                }

                MotionEvent.ACTION_CANCEL -> {
                    stopHold()
                    tracker?.recycle()
                    tracker = null
                    settle()
                }
            }
            return true
        }
    }

    /**
     * The long-press menu in ColorOS style: a rounded glass panel over a real blur of what is
     * behind it (a snapshot taken just before it opens), with round icon buttons that shrink
     * under the finger. Which buttons show is set in Settings › Menu Buttons.
     */
    private inner class PinMenu {
        private var gone = false
        private val bloom = mutableListOf<DynamicAnimation<*>>()
        private var below = true
        private val g = Glass(svc)
        private val corner = svc.dp(26f)
        private val mlp = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH }

        private val root = object : FrameLayout(svc) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    closeMenu()
                    return true
                }
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, corner)
                }
            }
            clipToOutline = true
            foreground = GradientDrawable().apply {
                cornerRadius = corner
                setStroke(svc.dp(1f).roundToInt().coerceAtLeast(1), g.edge)
            }
        }
        /** The whole screen, small and blurred, shifted so the panel shows the part behind it. */
        private val blur = ImageView(svc).apply { scaleType = ImageView.ScaleType.FIT_XY }
        private val tint = View(svc)
        private val row = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = svc.dp(6f).roundToInt()
            setPadding(p, p, p, p)
        }

        /** How many buttons are on. */
        val count get() = row.childCount

        init {
            val m = FrameLayout.LayoutParams.MATCH_PARENT
            root.addView(blur, FrameLayout.LayoutParams(m, m))
            root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.invalidateOutline() }
            root.addView(tint, FrameLayout.LayoutParams(m, m))
            root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            fun on(key: String) = Prefs.on(svc, key)
            if (qr != null && on(Prefs.BTN_QR)) add(R.drawable.ic_link, g.accent) {
                closeMenu()
                useQr()
            }
            if (on(Prefs.BTN_COPY)) add(R.drawable.ic_copy) {
                closeMenu()
                copyImage()
            }
            if (on(Prefs.BTN_SAVE)) add(R.drawable.ic_save) {
                closeMenu()
                save()
            }
            if (on(Prefs.BTN_SHARE)) add(R.drawable.ic_share) {
                closeMenu()
                share()
            }
            if (on(Prefs.BTN_FIT)) add(R.drawable.ic_fit) {
                closeMenu()
                resetScale()
            }
            if (on(Prefs.BTN_OPACITY)) add(R.drawable.ic_opacity) { cycleOpacity() }
            if (on(Prefs.BTN_LOCK)) add(R.drawable.ic_lock) {
                closeMenu()
                lock()
            }
            if (on(Prefs.BTN_CLOSE)) {
                add(R.drawable.ic_close, g.red) { if (!confirming) close() }
                    .setOnLongClickListener { askCloseAll() }
            }
        }

        private fun add(icon: Int, color: Int = g.ink, action: () -> Unit): ImageView {
            val size = svc.dp(44f).roundToInt()
            val b = button(icon, color, action)
            row.addView(b, LinearLayout.LayoutParams(size, size))
            return b
        }

        /** A round ColorOS icon button: a pressed circle, and it sinks under the finger. */
        private fun button(icon: Int, color: Int, action: () -> Unit): ImageView {
            val p = svc.dp(11f).roundToInt()
            fun circle(c: Int) = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
            }
            return ImageView(svc).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(color)
                setPadding(p, p, p, p)
                background = StateListDrawable().apply {
                    setEnterFadeDuration(90)
                    setExitFadeDuration(240)
                    addState(intArrayOf(android.R.attr.state_pressed), circle(g.press))
                    addState(intArrayOf(), circle(Color.TRANSPARENT))
                }
                isClickable = true
                // ColorOS press feedback: the button sinks a little and springs back.
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN ->
                            v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(120).setInterpolator(EASE).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            v.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(EASE).start()
                    }
                    false
                }
                setOnClickListener {
                    if (!gone) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        action()
                    }
                }
            }
        }

        private var confirming = false

        /**
         * Holding the red X with several snips on screen: the buttons give way to a confirmation,
         * a red "Close All" pill and a cancel button. Returns false with fewer than two snips
         * (then letting go just closes this one).
         */
        private fun askCloseAll(): Boolean {
            val n = svc.pins.size
            if (gone || confirming || n < 2) return false
            confirming = true
            root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val h = svc.dp(44f).roundToInt()
            val p = svc.dp(6f).roundToInt()
            val pill = android.widget.TextView(svc).apply {
                text = "Close All $n"
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
                val sp = svc.dp(18f).roundToInt()
                setPadding(sp, 0, sp, 0)
                background = GradientDrawable().apply {
                    cornerRadius = h / 2f
                    setColor(g.red)
                }
                isClickable = true
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN ->
                            v.animate().scaleX(0.94f).scaleY(0.94f).alpha(0.85f).setDuration(120).setInterpolator(EASE).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(320).setInterpolator(EASE).start()
                    }
                    false
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    svc.closeAll(first = this@Pin)
                }
            }
            val cancel = button(R.drawable.ic_close, g.ink) { closeMenu() }
            val box = LinearLayout(svc).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(p, p, p, p)
                addView(cancel, LinearLayout.LayoutParams(h, h))
                addView(pill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, h).apply {
                    marginStart = svc.dp(4f).roundToInt()
                })
            }
            box.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            // The panel narrows (or widens) to fit the confirmation, keeping its centre.
            morphWidth(box.measuredWidth)
            root.addView(box, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
            val d = svc.dur(1)
            row.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(140 * d).setInterpolator(STANDARD)
                .withEndAction { row.visibility = View.INVISIBLE }.start()
            box.alpha = 0f
            box.scaleX = 0.9f
            box.scaleY = 0.9f
            box.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(60 * d).setDuration(300 * d)
                .setInterpolator(EASE).start()
            return true
        }

        /** Places the panel next to the snip; [shot] is the screen right before (null: no blur). */
        fun show(shot: Bitmap?) {
            if (gone) {
                shot?.recycle()
                return
            }
            root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val mw = root.measuredWidth
            val mh = root.measuredHeight
            val s = svc.screenSize()
            val m = svc.dp(10f).roundToInt()
            val edge = svc.dp(48f).roundToInt()
            val px = posX.roundToInt()
            val py = posY.roundToInt()
            mlp.x = (px + iw / 2 - mw / 2).coerceIn(m, max(m, s.x - mw - m))
            var my = py + ih + m
            below = true
            if (my + mh > s.y - edge) {
                my = py - mh - m
                below = false
            }
            if (my < edge) my = (py + ih / 2 - mh / 2).coerceIn(edge, max(edge, s.y - edge - mh))
            mlp.y = my
            // Exact size: with WRAP_CONTENT the blur and tint layers would stretch to the screen.
            mlp.width = mw
            mlp.height = mh

            val blurred = shot != null && setBlur(shot, s.x, s.y, mw, mh)
            tint.setBackgroundColor(if (blurred) g.tint else g.tintNoBlur)

            // Blooms out of the snip: from the point nearest to it, fast, out of a blur, settling
            // with a hair of overshoot (the 3D Touch peek's last phase).
            root.pivotX = (px + iw / 2f - mlp.x).coerceIn(0f, mw.toFloat())
            root.pivotY = if (below) 0f else mh.toFloat()
            val fade = svc.animOn()
            root.alpha = if (fade) 0f else 1f
            root.scaleX = if (fade) 0.5f else 1f
            root.scaleY = if (fade) 0.5f else 1f
            val maxBlur = svc.dp(12f)
            if (fade) root.setRenderEffect(RenderEffect.createBlurEffect(maxBlur, maxBlur, Shader.TileMode.DECAL))
            try {
                svc.wm.addView(root, mlp)
            } catch (_: Exception) {
                gone = true
                return
            }
            if (!fade) return
            root.animate().alpha(1f).setDuration(150).setInterpolator(EASE).start()
            for (prop in listOf(DynamicAnimation.SCALE_X, DynamicAnimation.SCALE_Y)) {
                bloom += SpringAnimation(root, prop).apply {
                    spring = SpringForce(1f).setStiffness(600f).setDampingRatio(0.8f)
                    start()
                }
            }
            ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 240
                interpolator = EASE
                addUpdateListener {
                    val r = maxBlur * (it.animatedValue as Float)
                    root.setRenderEffect(if (r < 0.5f) null else RenderEffect.createBlurEffect(r, r, Shader.TileMode.DECAL))
                }
                start()
            }
        }

        /**
         * Shrinks [shot] to a third and lays it, blurred, under the whole screen; the panel shows
         * the part behind it, so the blur stays right when the panel moves or changes size.
         */
        @Suppress("UNUSED_PARAMETER")
        private fun setBlur(shot: Bitmap, sw: Int, sh: Int, mw: Int, mh: Int): Boolean = try {
            val small = Bitmap.createScaledBitmap(shot, max(1, shot.width / 3), max(1, shot.height / 3), true)
            blur.setImageBitmap(small)
            blur.layoutParams = FrameLayout.LayoutParams(sw, sh)
            alignBlur()
            val r = svc.dp(22f)
            blur.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
            true
        } catch (_: Throwable) {
            false
        } finally {
            shot.recycle()
        }

        private fun alignBlur() {
            blur.translationX = -mlp.x.toFloat()
            blur.translationY = -mlp.y.toFloat()
        }

        /** Smoothly resizes the panel to [w] wide around its centre (the blur keeps its place). */
        private fun morphWidth(w: Int) {
            val s = svc.screenSize()
            val m = svc.dp(10f).roundToInt()
            val fromX = mlp.x
            val fromW = mlp.width
            val toX = (fromX + (fromW - w) / 2).coerceIn(m, max(m, s.x - w - m))
            if (fromW == w && fromX == toX) return
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = svc.dur(320)
                interpolator = EASE
                addUpdateListener {
                    val t = it.animatedValue as Float
                    mlp.x = (fromX + (toX - fromX) * t).roundToInt()
                    mlp.width = (fromW + (w - fromW) * t).roundToInt()
                    alignBlur()
                    try {
                        if (root.isAttachedToWindow) svc.wm.updateViewLayout(root, mlp)
                    } catch (_: Exception) {
                    }
                }
                start()
            }
        }

        fun dismiss() {
            if (gone) return
            gone = true
            bloom.forEach { it.cancel() }
            if (!root.isAttachedToWindow) return
            root.animate().cancel()
            root.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(svc.dur(160)).setInterpolator(STANDARD)
                .withEndAction { svc.wm.removeQuietly(root) }.start()
        }

        fun removeNow() {
            gone = true
            bloom.forEach { it.cancel() }
            root.animate().cancel()
            svc.wm.removeQuietly(root)
        }
    }

    private companion object {
        const val KNOB_ALPHA = 0.9f
    }
}
