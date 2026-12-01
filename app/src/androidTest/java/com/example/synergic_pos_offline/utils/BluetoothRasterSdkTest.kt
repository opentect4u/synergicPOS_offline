package com.example.synergic_pos_offline.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Bluetooth path must print the same dots as PrintBitmap. This checks that the
 * raw rows BluetoothRaster takes from the SDK are byte-for-byte the raster the SDK
 * itself sends (its GS v 0 block, minus the 8-byte header), and that unpacking our
 * bands gives those same rows back.
 */
@RunWith(AndroidJUnit4::class)
class BluetoothRasterSdkTest {

    private fun sample(): Bitmap {
        val bmp = Bitmap.createBitmap(576, 300, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt() }
        p.textSize = 14f; c.drawText("1 BASMATI RICE 1KG   2 KG  145.00   290.00", 4f, 30f, p)
        p.textSize = 32f; p.isFakeBoldText = true; c.drawText("GRAND TOTAL: 624.00", 10f, 120f, p)
        p.textSize = 18f; p.isFakeBoldText = false; c.drawText("SGST @ 2.50% : 10.90", 10f, 220f, p)
        return bmp
    }

    @Test
    fun sameDotsAsPrintBitmap() {
        val bmp = sample()
        val sdk = com.esc.PrinterDataCore().apply { HalftoneMode = 0; ScaleMode = 0; CompressMode = 1 }
            .PrintDataFormat(bmp, 0)
        val raw = com.esc.PrinterDataCore().apply { HalftoneMode = 0; ScaleMode = 0; CompressMode = 2 }
        val rows = raw.PrintDataFormat(bmp, 0)
        assertArrayEquals(sdk.copyOfRange(8, sdk.size), rows)

        // Unpack our band stream back into full rows and compare.
        val bpr = raw.BitmapWidth
        val out = BluetoothRaster.encode(bmp)!!
        val rebuilt = ByteArray(bpr * raw.PrintDataHeight)
        var i = 0
        var y = 0
        while (i < out.size) {
            val w = (out[i + 4].toInt() and 0xFF) or ((out[i + 5].toInt() and 0xFF) shl 8)
            val r = (out[i + 6].toInt() and 0xFF) or ((out[i + 7].toInt() and 0xFF) shl 8)
            i += 8
            repeat(r) {
                System.arraycopy(out, i, rebuilt, y * bpr, w)
                i += w; y++
            }
        }
        assertEquals(raw.PrintDataHeight, y)
        assertArrayEquals(rows, rebuilt)
    }
}
