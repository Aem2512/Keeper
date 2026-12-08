package keeper.aem

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Captures the screen when the tile or the accessibility shortcut is used, shows the crop
 * screen, and owns the floating pins. Reads no screen content.
 */
class KeeperService : AccessibilityService() {

    internal val main = Handler(Looper.getMainLooper())

    /** One background thread, so image writes, reads and deletes run in order. */
    internal val io: ExecutorService = Executors.newSingleThreadExecutor()

    internal lateinit var wm: WindowManager
    internal lateinit var store: PinStore
    internal val pins = mutableListOf<Pin>()

    private var crop: CropOverlay? = null
    private var capturing = false

    private val buttonCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            capture(delayMs = 150, fromShade = false)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        store = PinStore(this)
        instance = this
        try {
            accessibilityButtonController.registerAccessibilityButtonCallback(buttonCallback)
        } catch (_: Exception) {
        }
        restorePins()
        refreshTile()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (instance !== this) return
        // The frozen screenshot no longer matches the screen after a rotation.
        crop?.dismissNow()
        pins.forEach { it.onScreenChanged() }
    }

    private fun shutdown() {
        if (instance !== this) return
        instance = null
        main.removeCallbacksAndMessages(null)
        crop?.dismissNow()
        crop = null
        capturing = false
        pins.forEach { it.detach() }
        pins.clear()
        try {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(buttonCallback)
        } catch (_: Exception) {
        }
        refreshTile()
    }

    private fun refreshTile() {
        try {
            TileService.requestListeningState(this, ComponentName(this, CaptureTile::class.java))
        } catch (_: Exception) {
        }
    }

    // ---- capture ----

    /**
     * Hides the pins, waits for the shade (or the button ripple) to go away, then takes the
     * screenshot. Ignored while a capture or the crop screen is already running.
     */
    fun capture(delayMs: Long, fromShade: Boolean) {
        if (instance !== this || capturing || crop != null) return
        capturing = true
        pins.forEach {
            it.closeMenu()
            it.setHidden(true)
        }
        if (fromShade) performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        main.postDelayed({ shoot(retry = true) }, delayMs + 60)
    }

    private fun shoot(retry: Boolean) {
        if (instance !== this) return
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val shot: Bitmap? = try {
                        val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val copy = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        copy
                    } catch (_: Throwable) {
                        null
                    } finally {
                        buffer.close()
                    }
                    capturing = false
                    if (instance !== this@KeeperService || shot == null) {
                        showPins()
                        return
                    }
                    val overlay = CropOverlay(this@KeeperService, shot) {
                        crop = null
                        showPins()
                    }
                    crop = overlay
                    overlay.show()
                }

                override fun onFailure(errorCode: Int) {
                    // Android allows about three screenshots a second; retry once if we were too quick.
                    if (retry && errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        main.postDelayed({ shoot(retry = false) }, 400)
                        return
                    }
                    capturing = false
                    showPins()
                }
            }
        )
    }

    private fun showPins() {
        pins.forEach { it.setHidden(false) }
    }

    // ---- pins ----

    fun canAddPin() = pins.size < MAX_PINS

    /** Adds a pin showing [bmp] with its top-left corner at screen position (x, y). */
    fun addPin(bmp: Bitmap, x: Int, y: Int, scale: Float) {
        val state = PinState(
            id = UUID.randomUUID().toString(),
            cx = 0f,
            cy = 0f,
            scale = scale,
            baseScale = scale,
            alpha = 1f,
            locked = false
        )
        val pin = Pin(this, bmp, state)
        pins += pin
        pin.attachAt(x, y, animate = true)
        saveStates()
        io.execute { store.writeImage(state.id, bmp) }
    }

    fun removePin(pin: Pin) {
        if (!pins.remove(pin)) return
        val id = pin.state.id
        io.execute { store.deleteImage(id) }
        saveStates()
    }

    fun saveStates() {
        if (instance === this) store.saveStates(pins.map { it.state })
    }

    fun closeAll() {
        pins.toList().forEach { it.close() }
    }

    private fun restorePins() {
        val states = store.loadStates()
        if (states.isEmpty()) {
            io.execute { store.cleanOrphans(emptySet()) }
            return
        }
        io.execute {
            store.cleanOrphans(states.map { it.id }.toSet())
            val loaded = states.mapNotNull { s -> store.readImage(s.id)?.let { s to it } }
            main.post {
                if (instance !== this) return@post
                for ((s, bmp) in loaded) {
                    if (pins.any { it.state.id == s.id }) continue
                    val pin = Pin(this, bmp, s)
                    pins += pin
                    pin.attachFromState()
                }
                saveStates()
            }
        }
    }

    companion object {
        const val MAX_PINS = 20

        @Volatile
        var instance: KeeperService? = null
            private set
    }
}
