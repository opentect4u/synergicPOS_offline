package com.example.synergic_pos_offline.utils

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Packs a receipt bitmap into ESC/POS for a BLUETOOTH printer, using as few bytes as
 * the picture allows.
 *
 * ## Why Bluetooth needs this
 *
 * The vendor SDK's PrintBitmap sends the whole receipt as ONE uncompressed GS v 0
 * raster: every dot row at the full head width (72 bytes a row on 80mm), blank rows
 * included. That is 150-250KB for an ordinary bill. USB moves that in a blink, and
 * WiFi nearly so. Bluetooth serial does not. A cheap SPP module carries perhaps
 * 10-30KB a second, while the head prints many times faster than that. So the printer
 * prints what has arrived, runs dry, stops, waits for more, and prints again. That is
 * the "print, break, print, break" the counter sees. Every stop also leaves a faint
 * line or gap across the paper where the motor halted mid-image.
 *
 * Most of what was being sent was white paper:
 *  - the gaps between text lines are blank rows, sent as 72 zero bytes each;
 *  - most lines end well short of the right edge, and the rest of the row is zeros.
 *
 * So, here:
 *  - a run of blank rows becomes a GS v 0 band one byte wide, so it costs one byte
 *    per row instead of 72;
 *  - printed rows go out in short GS v 0 bands, each only as wide as its
 *    right-most black dot. A band is left-aligned like the full raster was, so
 *    the receipt prints exactly the same, from a fraction of the bytes.
 *
 * Blank rows are NOT sent as ESC J feeds, though that would be smaller still. ESC J
 * moves the paper in the printer's "vertical motion unit", which is not one dot on
 * every model. A Bluetooth printer that took it as a smaller step printed the lines
 * of a bill on top of one another. A raster row is always one dot row, on every printer.
 *
 * Bands are capped at [MAX_BAND_ROWS] so no single block is larger than the small
 * receive buffers these modules have, and so the printer gets whole blocks it can
 * print in one smooth pass rather than half a raster it has to wait in.
 *
 * Only the Bluetooth path uses this - see ThermalPrinter.runJob. USB and WiFi keep the
 * SDK's PrintBitmap exactly as before; they never had the problem.
 */
object BluetoothRaster {

    /**
     * Rows per GS v 0 block (32 rows x 72 bytes is under 2.5KB). Kept short because
     * many printers print a GS v 0 only once the whole block has arrived: small blocks
     * keep a steady trickle of printable work reaching the head instead of long waits
     * for a big block followed by a burst.
     */
    const val MAX_BAND_ROWS = 32

    /**
     * The receipt as ESC/POS bytes, with EXACTLY the dots USB and WiFi print.
     *
     * Which pixel becomes a black dot is left to the vendor SDK itself: its own
     * PrinterDataCore, set up the way Print.PrintBitmap sets it up (threshold mode, no
     * scaling), but asked for the raw 1-bit rows (CompressMode 2) instead of one big
     * GS v 0 block. Only how those rows are SENT differs - see [pack]. An earlier
     * version made its own black/white decision, and small text such as the item rows
     * came out different from the other printers; this way the design cannot drift.
     *
     * Null when the SDK hands back nothing usable; the caller then prints the old way.
     */
    fun encode(bitmap: Bitmap): ByteArray? {
        val core = com.esc.PrinterDataCore().apply {
            HalftoneMode = 0
            ScaleMode = 0
            CompressMode = 2
        }
        val raw = core.PrintDataFormat(bitmap, 0) ?: return null
        val bytesPerRow = core.BitmapWidth
        val height = core.PrintDataHeight
        if (bytesPerRow <= 0 || height <= 0 || raw.size < bytesPerRow * height) return null
        return pack(raw, bytesPerRow, height)
    }

    /**
     * The ESC/POS stream for an already-packed 1-bit raster ([bytesPerRow] bytes per
     * row, MSB = left-most dot, a set bit prints). Separate from [encode] so the
     * packing can be tested on the JVM without a Bitmap.
     */
    fun pack(rows: ByteArray, bytesPerRow: Int, height: Int): ByteArray {
        // How many bytes of each row carry ink; 0 means the row is blank.
        val used = IntArray(height) { y ->
            var n = bytesPerRow
            val base = y * bytesPerRow
            while (n > 0 && rows[base + n - 1].toInt() == 0) n--
            n
        }
        val out = ByteArrayOutputStream(rows.size / 3 + 64)
        var y = 0
        while (y < height) {
            // A band is a run of rows that are all blank or all inked, never mixed, and
            // never taller than MAX_BAND_ROWS.
            val start = y
            val blank = used[y] == 0
            var width = 1
            while (y < height && (used[y] == 0) == blank && y - start < MAX_BAND_ROWS) {
                width = maxOf(width, used[y]); y++
            }
            val bandRows = y - start
            // GS v 0 m xL xH yL yH, then the band row by row at [width] bytes. A blank
            // band is one zero byte per row: the paper still moves exactly one dot row
            // per row, as in the full image.
            out.write(0x1D); out.write(0x76); out.write(0x30); out.write(0x00)
            out.write(width and 0xFF); out.write((width shr 8) and 0xFF)
            out.write(bandRows and 0xFF); out.write((bandRows shr 8) and 0xFF)
            if (blank) out.write(ByteArray(bandRows))
            else for (r in start until y) out.write(rows, r * bytesPerRow, width)
        }
        return out.toByteArray()
    }
}
