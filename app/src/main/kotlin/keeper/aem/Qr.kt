package keeper.aem

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.util.Patterns
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.max
import kotlin.math.roundToInt

/** Reads QR codes from snips, on the phone (no internet). */
object Qr {

    /** The text of a QR code in [bmp], or null. Background thread. */
    fun read(bmp: Bitmap): String? = try {
        val src = prepare(bmp)
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        if (src !== bmp) src.recycle()
        val lum = RGBLuminanceSource(w, h, px)
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        )
        val reader = QRCodeReader()
        var found: String? = null
        // Normal and inverted (light-on-dark codes), with both binarizers.
        loop@ for (s in listOf(lum, lum.invert())) {
            for (bin in listOf(HybridBinarizer(s), GlobalHistogramBinarizer(s))) {
                try {
                    found = reader.decode(BinaryBitmap(bin), hints).text
                    break@loop
                } catch (_: Exception) {
                    reader.reset()
                }
            }
        }
        found?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    /** Scales big snips down and adds a white margin, so a code cropped tight to its edge still reads. */
    private fun prepare(bmp: Bitmap): Bitmap {
        val maxSide = 1400f
        val k = minOf(1f, maxSide / max(bmp.width, bmp.height))
        val w = (bmp.width * k).roundToInt().coerceAtLeast(1)
        val h = (bmp.height * k).roundToInt().coerceAtLeast(1)
        val m = (max(w, h) * 0.08f).roundToInt().coerceAtLeast(8)
        val out = Bitmap.createBitmap(w + 2 * m, h + 2 * m, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(bmp, null, android.graphics.Rect(m, m, m + w, m + h), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    fun isUrl(text: String): Boolean {
        val t = text.trim()
        if (t.contains(' ') || t.contains('\n')) return false
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return true
        return Patterns.WEB_URL.matcher(t).matches() && t.contains('.')
    }

    /** Opens a link in the default browser. Returns false if nothing could open it. */
    fun open(c: Context, text: String): Boolean {
        val t = text.trim()
        val uri = Uri.parse(if (t.contains("://")) t else "https://$t")
        val view = Intent(Intent.ACTION_VIEW, uri)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Ask for the browser itself, not an app that claims the link.
        val browser = Intent(view).apply {
            selector = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER)
        }
        return try {
            c.startActivity(browser)
            true
        } catch (_: Exception) {
            try {
                c.startActivity(view)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
