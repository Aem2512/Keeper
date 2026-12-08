package keeper.aem

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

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
