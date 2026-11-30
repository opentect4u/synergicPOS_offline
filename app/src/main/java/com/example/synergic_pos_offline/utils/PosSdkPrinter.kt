package com.example.synergic_pos_offline.utils

import android.content.Context
import android.graphics.Bitmap
import net.posprinter.utils.BitmapToByteData
import net.posprinter.utils.DataForSendToPrinterPos58
import net.posprinter.utils.DataForSendToPrinterPos80
import net.posprinter.utils.PosPrinterDev

/**
 * Prints a receipt through the POS printer SDK (posprinterconnectandsendsdk) - the
 * SDK supplied for the RPT-260IV UE Eco (80mm, ESC/POS, USB + Ethernet).
 *
 * Does what the SDK's own demo does for a picture, which is what a receipt is here
 * (the bill is drawn to a bitmap by BillReceiptRenderer, exactly as for the standard
 * SDK): initialise, send the image as raster strips, feed, cut. Strips of
 * [STRIP_ROWS] rows because the demo cuts tall images up that way for USB - a single
 * raster block the height of a long bill overruns the printer's buffer.
 *
 * Uses the SDK's port class ([PosPrinterDev]) directly and synchronously rather than
 * its background service: [ThermalPrinter] already runs every job on its own print
 * worker, one at a time, and handles retries, USB permission and logging around it.
 *
 * Which printers come here is [PrinterEngine]'s decision.
 */
object PosSdkPrinter {

    private const val TAG = "PosSdkPrinter"
    private const val STRIP_ROWS = 200

    /** Blank paper fed after the receipt so the cutter clears it (in dots, 8 per mm). */
    private const val FEED_DOTS = 80

    /** GS ( A - the printer's own self-test page. */
    private val SELF_TEST = byteArrayOf(0x1D, 0x28, 0x41, 0x02, 0x00, 0x00, 0x02)

    /**
     * Sends [receipt] - already scaled to the paper - to [config]'s printer.
     * Returns the result and whether it is safe to retry (only while nothing of the
     * receipt has been sent).
     */
    fun send(context: Context, receipt: Bitmap, config: ThermalPrinter.Config): Pair<ThermalPrinter.Result, Boolean> {
        // LAN / WiFi goes its own way - see sendLan. USB and Bluetooth carry on below.
        if (!config.isUsb && !config.isBluetooth) return sendLan(context, receipt, config)

        val dev = try {
            when {
                config.isUsb -> {
                    val device = UsbPrinters.find(context, config.ip)
                        ?: return ThermalPrinter.Result.Failure("USB printer not connected - plug it in and try again") to false
                    PosPrinterDev(PosPrinterDev.PortType.USB, context.applicationContext, device.deviceName)
                }
                config.isBluetooth -> PosPrinterDev(PosPrinterDev.PortType.Bluetooth, config.ip)
                else -> PosPrinterDev(PosPrinterDev.PortType.Ethernet, config.ip, config.port)
            }
        } catch (e: Exception) {
            PrintLog.d(context, TAG, "could not create port: ${e.javaClass.simpleName}: ${e.message}")
            return ThermalPrinter.Result.Failure("Printer SDK could not open the port: ${e.message}") to false
        }

        val where = if (config.isUsb) "USB ${config.ip}" else "${config.ip}:${config.port}"
        PrintLog.d(context, TAG, "POS SDK: opening $where")
        val opened = runCatching { dev.Open() }.getOrNull()
        if (opened?.GetErrorCode() != PosPrinterDev.ErrorCode.OpenPortSuccess) {
            PrintLog.d(context, TAG, "POS SDK: open failed - ${opened?.GetErrorCode()} ${opened?.GetErrorStrings().orEmpty()}")
            runCatching { dev.Close() }
            val hint = if (config.isUsb) " - this SDK only accepts some USB printer makers" else ""
            return ThermalPrinter.Result.Failure("Cannot reach printer at $where$hint") to true
        }

        try {
            val is58 = config.paperMm <= 58
            fun write(bytes: ByteArray, what: String): Boolean {
                val r = runCatching { dev.Write(bytes) }.getOrNull()
                val ok = r?.GetErrorCode() == PosPrinterDev.ErrorCode.WriteDataSuccess
                if (!ok) PrintLog.d(context, TAG, "POS SDK: write '$what' failed - ${r?.GetErrorCode()} ${r?.GetErrorStrings().orEmpty()}")
                return ok
            }

            val init = if (is58) DataForSendToPrinterPos58.initializePrinter() else DataForSendToPrinterPos80.initializePrinter()
            if (!write(init, "initialise")) {
                return ThermalPrinter.Result.Failure("Printer refused the connection") to true
            }

            if (config.selfTest) {
                write(SELF_TEST, "self test")
                Thread.sleep(4_000)
                return ThermalPrinter.Result.Sent to false
            }

            // Past here the receipt is going out: report, never retry.
            var top = 0
            var strips = 0
            while (top < receipt.height) {
                val h = minOf(STRIP_ROWS, receipt.height - top)
                val strip = Bitmap.createBitmap(receipt, 0, top, receipt.width, h)
                val bytes = if (is58) {
                    DataForSendToPrinterPos58.printRasterBmp(0, strip, BitmapToByteData.BmpType.Threshold, BitmapToByteData.AlignType.Left, config.paperDots)
                } else {
                    DataForSendToPrinterPos80.printRasterBmp(0, strip, BitmapToByteData.BmpType.Threshold, BitmapToByteData.AlignType.Left, config.paperDots)
                }
                if (strip !== receipt) strip.recycle()
                if (!write(bytes, "strip ${strips + 1}")) {
                    return ThermalPrinter.Result.Failure("Printer stopped part-way through the receipt") to false
                }
                top += h
                strips++
            }
            PrintLog.d(context, TAG, "POS SDK: sent ${receipt.width}x${receipt.height} in $strips strips")

            write(if (is58) DataForSendToPrinterPos58.printAndFeed(FEED_DOTS) else DataForSendToPrinterPos80.printAndFeed(FEED_DOTS), "feed")
            if (!is58) write(DataForSendToPrinterPos80.selectCutPagerModerAndCutPager(66, 1), "cut")

            // Let the printer drain before the port closes, or the tail of a long bill
            // is lost - roughly the time to print it at this printer's 230 mm/s, plus margin.
            val printMs = receipt.height / 8 * 1000L / 230
            Thread.sleep((printMs + 500).coerceIn(800, 6_000))
            return ThermalPrinter.Result.Sent to false
        } finally {
            runCatching { dev.Close() }
            PrintLog.d(context, TAG, "POS SDK: port closed")
        }
    }

    // ---- LAN / WiFi -----------------------------------------------------------

    /** Connect timeout for a LAN printer, and how long one write may stall. */
    private const val LAN_CONNECT_MS = 5_000
    private const val LAN_WRITE_MS = 10_000

    /**
     * The same receipt, as the same POS SDK commands, sent to a LAN printer over a
     * socket of our own.
     *
     * Why not the SDK's own Ethernet port: its `PosPrinterDev.Open()` connects on a
     * background thread and then spins on that thread's result field, which is not
     * volatile (`while (returnMessage == null) {}`). On a real device the compiled loop
     * need never see the result, so the job hangs at "opening" and nothing prints -
     * while USB, which does not go through that loop, prints fine. The commands below
     * are built by the SDK exactly as for USB; only the socket is ours.
     */
    private fun sendLan(context: Context, receipt: Bitmap, config: ThermalPrinter.Config): Pair<ThermalPrinter.Result, Boolean> {
        val where = "${config.ip}:${config.port}"
        PrintLog.d(context, TAG, "POS SDK (LAN): connecting to $where")
        val socket = java.net.Socket()
        try {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = LAN_WRITE_MS
                socket.connect(java.net.InetSocketAddress(config.ip, config.port), LAN_CONNECT_MS)
            } catch (e: Exception) {
                PrintLog.d(context, TAG, "POS SDK (LAN): connect failed - ${e.javaClass.simpleName}: ${e.message}")
                return ThermalPrinter.Result.Failure("Cannot reach printer at $where") to true
            }
            PrintLog.d(context, TAG, "POS SDK (LAN): connected")
            val out = socket.getOutputStream()
            val is58 = config.paperMm <= 58

            try {
                out.write(if (is58) DataForSendToPrinterPos58.initializePrinter() else DataForSendToPrinterPos80.initializePrinter())
                out.flush()
            } catch (e: Exception) {
                PrintLog.d(context, TAG, "POS SDK (LAN): initialise failed - ${e.message}")
                return ThermalPrinter.Result.Failure("Printer refused the connection") to true
            }

            if (config.selfTest) {
                out.write(SELF_TEST)
                out.flush()
                Thread.sleep(4_000)
                return ThermalPrinter.Result.Sent to false
            }

            // Past here the receipt is going out: report, never retry.
            try {
                var top = 0
                var strips = 0
                while (top < receipt.height) {
                    val h = minOf(STRIP_ROWS, receipt.height - top)
                    val strip = Bitmap.createBitmap(receipt, 0, top, receipt.width, h)
                    out.write(
                        if (is58) DataForSendToPrinterPos58.printRasterBmp(0, strip, BitmapToByteData.BmpType.Threshold, BitmapToByteData.AlignType.Left, config.paperDots)
                        else DataForSendToPrinterPos80.printRasterBmp(0, strip, BitmapToByteData.BmpType.Threshold, BitmapToByteData.AlignType.Left, config.paperDots)
                    )
                    if (strip !== receipt) strip.recycle()
                    top += h
                    strips++
                }
                out.write(if (is58) DataForSendToPrinterPos58.printAndFeed(FEED_DOTS) else DataForSendToPrinterPos80.printAndFeed(FEED_DOTS))
                if (!is58) out.write(DataForSendToPrinterPos80.selectCutPagerModerAndCutPager(66, 1))
                out.flush()
                PrintLog.d(context, TAG, "POS SDK (LAN): sent ${receipt.width}x${receipt.height} in $strips strips")
            } catch (e: Exception) {
                PrintLog.d(context, TAG, "POS SDK (LAN): send failed - ${e.javaClass.simpleName}: ${e.message}")
                return ThermalPrinter.Result.Failure("Printer stopped part-way through the receipt") to false
            }

            // Give the printer the bytes still in flight before the socket closes, or
            // the end of a long bill (and the cut) is lost.
            val printMs = receipt.height / 8 * 1000L / 230
            Thread.sleep((printMs + 800).coerceIn(1_200, 8_000))
            runCatching { socket.shutdownOutput() }
            return ThermalPrinter.Result.Sent to false
        } finally {
            runCatching { socket.close() }
            PrintLog.d(context, TAG, "POS SDK (LAN): socket closed")
        }
    }
}
