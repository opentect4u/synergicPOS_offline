package com.example.synergic_pos_offline.utils

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bill's lighter QR (white gutters between modules) must still scan, at its
 * drawn size and after being scaled down onto the paper the way a receipt is.
 */
@RunWith(AndroidJUnit4::class)
class UpiQrPrintTest {

    private val uri = UpiQr.payUri("sameer.pce-1@okaxis", "HOTEL PAYAL", 25.48, "Bill 82")

    private fun decode(b: Bitmap): String {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val src = RGBLuminanceSource(b.width, b.height, px)
        return QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(src)), mapOf(DecodeHintType.TRY_HARDER to true)
        ).text
    }

    private fun blackShare(b: Bitmap): Double {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return px.count { it == android.graphics.Color.BLACK }.toDouble() / px.size
    }

    private fun scans(b: Bitmap) = runCatching { decode(b) }.getOrNull() == uri

    @Test
    fun lighterQrScansAndUsesLessInk() {
        val failures = mutableListOf<String>()
        // The bill's own slot (150dp on this device) plus a spread either side.
        val billSize = (150 * androidx.test.platform.app.InstrumentationRegistry
            .getInstrumentation().targetContext.resources.displayMetrics.density).toInt()
        for (size in listOf(200, 250, 300, billSize, 375, 450, 600)) {
            val solid = UpiQr.bitmap(uri, size)!!
            val light = UpiQr.bitmap(uri, size, lighterForPrint = true)!!
            if (!scans(solid)) failures += "solid $size"
            if (!scans(light)) failures += "light $size"
            // Never more ink; at very small sizes (modules under 5 px) it is drawn solid.
            assertTrue("lighter must not use more ink at $size", blackShare(light) <= blackShare(solid))
            android.util.Log.i("UpiQrPrintTest", "size $size ink solid=${blackShare(solid)} light=${blackShare(light)}")
            // Scaled down the way a receipt is fitted to paper.
            for (factor in listOf(0.75, 0.6, 0.5)) {
                val w = (light.width * factor).toInt()
                if (!scans(Bitmap.createScaledBitmap(light, w, w, true))) failures += "light $size x$factor"
            }
        }
        assertTrue("did not scan: $failures", failures.isEmpty())
    }
}
