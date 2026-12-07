package com.example.synergic_pos_offline.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothRasterTest {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun blankRowsBecomeOneByteWideRaster() {
        val out = BluetoothRaster.pack(ByteArray(4 * 10), 4, 10)
        assertArrayEquals(b(0x1D, 0x76, 0x30, 0x00, 1, 0, 10, 0) + ByteArray(10), out)
    }

    @Test
    fun bandIsCroppedToRightMostInkAndBlankRowsKeepTheirHeight() {
        // 2 inked rows, 4 bytes wide, ink only in the first two bytes; then 3 blank rows.
        val rows = b(
            0xFF, 0x01, 0, 0,
            0x80, 0x00, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 0
        )
        val out = BluetoothRaster.pack(rows, 4, 5)
        assertArrayEquals(
            b(
                0x1D, 0x76, 0x30, 0x00, 2, 0, 2, 0,
                0xFF, 0x01,
                0x80, 0x00,
                0x1D, 0x76, 0x30, 0x00, 1, 0, 3, 0,
                0, 0, 0
            ),
            out
        )
    }

    @Test
    fun tallInkIsSplitIntoCappedBands() {
        val h = BluetoothRaster.MAX_BAND_ROWS + 4
        val out = BluetoothRaster.pack(ByteArray(h) { 0x0F }, 1, h)
        // Two GS v 0 headers (8 bytes each) plus one byte per row.
        assertEquals(8 + BluetoothRaster.MAX_BAND_ROWS + 8 + 4, out.size)
        assertEquals(BluetoothRaster.MAX_BAND_ROWS, out[6].toInt() and 0xFF)
        assertEquals(4, out[8 + BluetoothRaster.MAX_BAND_ROWS + 6].toInt())
    }

    @Test
    fun totalRowsSentEqualsImageHeight() {
        // Alternating ink and gaps of varying size: every row must be accounted for.
        val h = 300
        val rows = ByteArray(h * 3) { i -> if ((i / 3) % 7 < 3) 0x55 else 0 }
        val out = BluetoothRaster.pack(rows, 3, h)
        var i = 0
        var total = 0
        while (i < out.size) {
            val w = (out[i + 4].toInt() and 0xFF) or ((out[i + 5].toInt() and 0xFF) shl 8)
            val r = (out[i + 6].toInt() and 0xFF) or ((out[i + 7].toInt() and 0xFF) shl 8)
            total += r
            i += 8 + w * r
        }
        assertEquals(h, total)
        assertEquals(out.size, i)
    }
}
