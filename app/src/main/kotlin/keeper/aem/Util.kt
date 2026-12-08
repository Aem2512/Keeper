package keeper.aem

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator

internal fun Context.dp(v: Float): Float = v * resources.displayMetrics.density

/** Full physical screen size in the current rotation (status and navigation bars included). */
internal fun Context.screenSize(): Point {
    val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    val p = Point()
    @Suppress("DEPRECATION")
    display.getRealSize(p)
    return p
}

/**
 * Window parameters for an accessibility overlay placed in raw screen coordinates.
 * Accessibility overlays need no overlay permission and are trusted, so touches pass
 * through click-through pins even when they are fully opaque.
 */
internal fun overlayParams(width: Int, height: Int, focusable: Boolean = false): WindowManager.LayoutParams {
    var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    return WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        windowAnimations = 0
    }
}

internal fun WindowManager.removeQuietly(view: View) {
    try {
        if (view.isAttachedToWindow) removeViewImmediate(view)
    } catch (_: Exception) {
    }
}

/** Ambient's curves: a long, soft ease-out for things arriving, the standard curve for leaving. */
internal val EASE = PathInterpolator(0.16f, 1f, 0.3f, 1f)
internal val STANDARD = PathInterpolator(0.4f, 0f, 0.2f, 1f)

/** Animation length, or 0 when Enable Animations is off (everything then jumps to its end). */
internal fun Context.dur(ms: Long): Long = if (Prefs.on(this, Prefs.ANIM)) ms else 0L

internal fun Context.animOn(): Boolean = Prefs.on(this, Prefs.ANIM)
