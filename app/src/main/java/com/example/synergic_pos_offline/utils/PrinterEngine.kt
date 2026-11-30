package com.example.synergic_pos_offline.utils

import android.content.Context

/**
 * Which SDK carries a receipt to a given ESC/POS printer.
 *
 *  - [STANDARD]: the original ESC/POS SDK (`print.Print`, ESC_SDK_V1.24.04) - the
 *    Balaji HOP-E801 and every printer set up before this existed.
 *  - [POS_SDK]: posprinterconnectandsendsdk ([PosSdkPrinter]) - the RPT-260IV UE Eco
 *    and other printers that SDK supports.
 *  - [AUTO] (no choice saved): POS SDK for a USB printer whose maker is on that SDK's
 *    own supported list and is not the HOP-E801; the standard SDK for everything else,
 *    so every existing printer keeps printing exactly as before.
 *
 * Kept per printer - connection type + address - in its own preferences file.
 */
object PrinterEngine {

    const val AUTO = "AUTO"
    const val STANDARD = "STANDARD"
    const val POS_SDK = "POS_SDK"

    /** The labels the Printer Model dropdown offers, in order, against their value. */
    val CHOICES = linkedMapOf(
        "Auto (recommended)" to AUTO,
        "Standard (HOP-E801 / others)" to STANDARD,
        "RPT-260IV (POS printer SDK)" to POS_SDK
    )

    private const val PREFS = "printer_engine"

    /**
     * USB vendor ids the POS SDK itself accepts (read from its CheckUsbVid): Prolific,
     * Winbond, 0x1CBE, ST, NXP, Atmel, 0x2D37 and Epson. Its USB port refuses anything
     * else, so only these are ever routed to it automatically.
     */
    private val POS_SDK_USB_VENDORS = setOf(0x067B, 0x0416, 0x1CBE, 0x0483, 0x1FC9, 0x03EB, 0x2D37, 0x04B8)

    /** The HOP-E801 (Hoin, 0456:0808) prints through the standard SDK. */
    private const val HOIN_VENDOR = 0x0456

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(connection: String, address: String) =
        "${connection.trim().uppercase()}:${address.trim().uppercase()}"

    /** The saved choice for a printer - [AUTO] when none was made. */
    fun choiceFor(context: Context, connection: String, address: String?): String =
        if (address.isNullOrBlank()) AUTO
        else prefs(context).getString(key(connection, address), AUTO) ?: AUTO

    fun save(context: Context, connection: String, address: String?, choice: String) {
        if (address.isNullOrBlank()) return
        val editor = prefs(context).edit()
        if (choice == AUTO) editor.remove(key(connection, address)) else editor.putString(key(connection, address), choice)
        editor.apply()
    }

    /** Whether [config]'s printer is printed through [PosSdkPrinter]. */
    fun usesPosSdk(context: Context, config: ThermalPrinter.Config): Boolean =
        when (choiceFor(context, config.connection, config.ip)) {
            POS_SDK -> true
            STANDARD -> false
            else -> config.isUsb && UsbPrinters.find(context, config.ip)?.vendorId?.let {
                it != HOIN_VENDOR && it in POS_SDK_USB_VENDORS
            } == true
        }
}
