package com.example.synergic_pos_offline.fragments

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.example.synergic_pos_offline.R
import com.example.synergic_pos_offline.database.OperatingPrinterDao
import com.example.synergic_pos_offline.database.PrinterDao
import com.example.synergic_pos_offline.utils.PrinterEngine
import com.example.synergic_pos_offline.utils.ThemeManager
import com.example.synergic_pos_offline.utils.ThermalPrinter
import com.example.synergic_pos_offline.utils.UsbPrinters
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * "Operating Printer" master screen - the [DatabaseHelper.Tables.MD_OPERATING_PRINTER]
 * counterpart of [PrinterSettingsFragment]'s BILL/KOT/OTHERS picker, rebuilt as
 * the standard [DataTableFragment] master: a searchable list with a "+" button
 * whose Add/Edit popup names a printer, picks a BILL/KOT connection from
 * [DatabaseHelper.Tables.MD_PRINTER] (shown as "BILL-WIFI", "KOT-BLUETOOTH",
 * etc., but saved as that row's sl_no), asks for the address that connection
 * needs - discovering and pairing a brand-new Bluetooth device in-app, or
 * picking a plugged-in USB device and getting permission for it, when that's
 * the chosen connection - and lets it be marked the default printer
 * for its purpose; [com.example.synergic_pos_offline.utils.ThermalPrinter]
 * prints BILL/KOT jobs through whichever row is marked default here.
 */
class OperatingPrinterFragment : DataTableFragment() {

    override val screenTitle = "Operating Printer"

    // Table columns. Cell layout per row: [name, printer, value, paper, default].
    // The Flag column is hidden; each row instead exposes a Test Print action.
    override val columns = listOf("Printer Name", "Printer", "Value", "Paper", "Default")

    // The Default column renders as an inline ON/OFF switch.
    override val switchColumn: Int? = COL_DEFAULT

    // A per-row "Test Print" button prints a sample slip to that printer.
    override val showsTestPrintAction: Boolean = true

    private companion object {
        const val COL_NAME = 0
        const val COL_PRINTER = 1
        const val COL_VALUE = 2
        const val COL_PAPER = 3
        const val COL_DEFAULT = 4

        /** The Printer Name dropdown's choices, and the md_printer purpose each one is. */
        val PRINTER_NAMES = linkedMapOf("Bill" to "BILL", "KOT" to "KOT", "Barcode" to "BARCODE")
    }

    private val dao: OperatingPrinterDao by lazy { OperatingPrinterDao(requireContext()) }
    private val printerDao: PrinterDao by lazy { PrinterDao(requireContext()) }

    /** Full entries keyed by sl_no (as string), for edit prefill. */
    private val entryCache = mutableMapOf<String, OperatingPrinterDao.OperatingPrinter>()

    /** Bluetooth picker labels ("Name (AA:BB:..)") mapped to the device address. */
    private val btLabelToAddress = mutableMapOf<String, String>()

    /** USB picker labels mapped to the "VVVV:PPPP" address the row is saved under. */
    private val usbLabelToAddress = mutableMapOf<String, String>()

    // The Bluetooth action (scan, pair, list) to resume once the runtime
    // permission prompt returns.
    private var pendingBtAction: (() -> Unit)? = null
    private val btPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val action = pendingBtAction
            pendingBtAction = null
            if (results.values.all { it }) action?.invoke()
            else toast("Bluetooth permission is needed to pair a printer")
        }

    /**
     * CONNECT+SCAN are the runtime permissions on Android 12+; on older versions
     * discovery instead needs location, and SCAN/CONNECT are install-time grants.
     */
    private fun requiredBtPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBtPermissions(): Boolean =
        requiredBtPermissions().all {
            ContextCompat.checkSelfPermission(requireContext(), it) == PackageManager.PERMISSION_GRANTED
        }

    /** Runs [action] once the permissions Bluetooth scanning/pairing need are granted. */
    private fun withBtPermissions(action: () -> Unit) {
        if (hasBtPermissions()) { action(); return }
        pendingBtAction = action
        btPermissionLauncher.launch(requiredBtPermissions())
    }

    /**
     * Purpose-type combos from md_printer, e.g. "BILL-WIFI" -> that md_printer row (its
     * sl_no is what gets saved).
     *
     * BARCODE is offered alongside BILL and KOT. It was filtered out - as OTHERS, which
     * is what it used to be called - while nothing in the app printed to it, and that
     * stopped being true when the Barcode screen started sending labels to a TSC. A
     * shop with a label printer had no way to tell the app about it from the screen
     * where every other printer is added.
     */
    private fun loadCombos(): LinkedHashMap<String, PrinterDao.Printer> =
        LinkedHashMap<String, PrinterDao.Printer>().apply {
            printerDao.getAll()
                .filter {
                    it.purpose.equals("BILL", true) || it.purpose.equals("KOT", true) ||
                        it.purpose.equals("BARCODE", true)
                }
                .forEach { put("${it.purpose.uppercase()}-${it.type.uppercase()}", it) }
        }

    // ---- Data --------------------------------------------------------------

    override fun loadRows(): MutableList<DataRow> {
        entryCache.clear()
        val entries = dao.getAll()
        for (e in entries) entryCache[e.slNo.toString()] = e
        val kotDefaultOff = departmentWisePrinterOn()
        return entries.map { it.toRow(kotDefaultOff) }.toMutableList()
    }

    /**
     * [kotDefaultOff]: Department Wise Printer is on, so a KOT row's Default shows Off -
     * it is not used (see showPrinterDialog's lockDefaultFor). Display only; the stored
     * flag is kept for when the switch is turned off again.
     */
    private fun OperatingPrinterDao.OperatingPrinter.toRow(kotDefaultOff: Boolean = false): DataRow = DataRow(
        slNo.toString(),
        listOf(
            printerName, printerLabel.ifBlank { "—" }, value.orEmpty().ifBlank { "—" },
            paperLabel,
            if (isDefault && !(kotDefaultOff && printFlag.equals("K", ignoreCase = true))) "On" else "Off"
        )
    )

    // ---- Custom Add / Edit popups -------------------------------------------

    override fun onAddRow() = showPrinterDialog(null)

    override fun onEditRow(row: DataRow) = showPrinterDialog(row)

    override fun onRowsDeleted(ids: Set<String>) {
        dao.delete(ids.mapNotNull { it.toLongOrNull() })
        // Its categories go back to the usual KOT printer, so a printer added later
        // that happens to reuse the same sl_no does not inherit them unasked.
        com.example.synergic_pos_offline.database.CategoryDao(requireContext())
            .clearKotPrinters(ids.mapNotNull { it.toLongOrNull() })
    }

    /** Restaurant mode with App Settings' Department Wise Printer on - cache first, table second. */
    private fun departmentWisePrinterOn(): Boolean {
        val ctx = requireContext()
        val mode = com.example.synergic_pos_offline.utils.SettingsCache.value(ctx, "G", "Mode")
        val restaurant = if (mode.isNullOrBlank())
            com.example.synergic_pos_offline.database.GeneralSettingsDao(ctx).load().mode ==
                com.example.synergic_pos_offline.database.GeneralSettingsDao.Mode.RESTAURANT
        else mode == "R"
        if (!restaurant) return false
        val on = com.example.synergic_pos_offline.utils.SettingsCache.value(
            ctx, "A", com.example.synergic_pos_offline.database.AppSettingsDao.KEY_DEPARTMENT_WISE_PRINTER
        )
        return if (on.isNullOrBlank())
            com.example.synergic_pos_offline.database.AppSettingsDao(ctx).load().departmentWisePrinter
        else on == "1" || on.equals("true", ignoreCase = true)
    }

    /** Inline row switch flips the default flag directly, without opening the form. */
    override fun onSwitchToggled(row: DataRow, isOn: Boolean) {
        val flag = entryCache[row.id]?.printFlag.orEmpty()
        // The same lock as the popup's: no KOT default while Department Wise Printer
        // is on. The switch snaps back and the operator is told why.
        if (flag.equals("K", ignoreCase = true) && departmentWisePrinterOn()) {
            toast("Default is off for KOT printers while Department Wise Printer is on")
            reload()
            return
        }
        dao.setDefault(row.id.toLong(), flag, isOn)
        reload()
    }

    /** Sends a sample slip to this row's printer, through the real print path. */
    override fun onTestPrintRow(row: DataRow) {
        val entry = entryCache[row.id] ?: run { toast("Printer not found"); return }
        val type = entry.printerType?.takeIf { it.isNotBlank() }
        val address = entry.value?.takeIf { it.isNotBlank() }
        when {
            type == null -> { toast("No connection type set for this printer"); return }
            address.isNullOrBlank() -> { toast("No address configured for this printer"); return }
        }
        val config = ThermalPrinter.Config(
            ip = address!!,
            port = ThermalPrinter.defaultPort(),
            paperMm = entry.paperMm,
            connection = type!!.uppercase()
        )
        toast("Sending test print…")
        ThermalPrinter.testPrint(
            requireContext(),
            entry.printerPurpose?.takeIf { it.isNotBlank() }
                ?: entry.printFlag.ifBlank { entry.printerName },
            config
        ) { result ->
            activity?.runOnUiThread {
                when (result) {
                    is ThermalPrinter.Result.Failure -> toast("Print failed: ${result.message}")
                    else -> toast("Test print sent")
                }
            }
        }
    }

    private fun showPrinterDialog(row: DataRow?) {
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)
        val existing = row?.let { entryCache[it.id] }

        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_operating_printer, null)
        com.example.synergic_pos_offline.utils.InputLimits.applyDefaults(view)
        val dialog = AlertDialog.Builder(ctx).setView(view).create().also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT); setGravity(android.view.Gravity.CENTER) }

        val tvTitle = view.findViewById<TextView>(R.id.tvDialogTitle)
        val etName = view.findViewById<MaterialAutoCompleteTextView>(R.id.etPrinterName)
        val actvCombo = view.findViewById<MaterialAutoCompleteTextView>(R.id.actvPrinterCombo)
        val tilIp = view.findViewById<TextInputLayout>(R.id.tilIpAddress)
        val etIp = view.findViewById<TextInputEditText>(R.id.etIpAddress)
        val tilBt = view.findViewById<TextInputLayout>(R.id.tilBtDevice)
        val actvBt = view.findViewById<MaterialAutoCompleteTextView>(R.id.actvBtDevice)
        val tilUsb = view.findViewById<TextInputLayout>(R.id.tilUsbDevice)
        val actvUsb = view.findViewById<MaterialAutoCompleteTextView>(R.id.actvUsbDevice)
        val tvUsbNote = view.findViewById<TextView>(R.id.tvUsbNote)
        val rb58mm = view.findViewById<RadioButton>(R.id.rb58mm)
        val rb80mm = view.findViewById<RadioButton>(R.id.rb80mm)
        val llPaperWidth = view.findViewById<View>(R.id.llPaperWidth)
        val swDefault = view.findViewById<SwitchMaterial>(R.id.swDefault)
        val tvDefaultState = view.findViewById<TextView>(R.id.tvDefaultState)
        val btnSave = view.findViewById<MaterialButton>(R.id.btnFormPositive)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnFormNegative)

        val comboMap = loadCombos()
        // The combos on offer, narrowed to the purpose the Printer Name dropdown names -
        // a printer called "Bill" is set up as a BILL printer, not a KOT one.
        var comboOptions = comboMap.keys.toList()
        fun offerCombosFor(name: String?) {
            // Case-blind: rows saved before the dropdown carry names typed by hand ("Kot").
            val purpose = PRINTER_NAMES.entries.firstOrNull { it.key.equals(name?.trim(), true) }?.value
            comboOptions = comboMap.filterValues { purpose == null || it.purpose.equals(purpose, true) }.keys.toList()
            actvCombo.setAdapter(com.example.synergic_pos_offline.utils.Dropdowns.adapter(ctx, comboOptions))
        }
        offerCombosFor(existing?.printerName)

        // The connection list depends on the name, so it stays shut until one is chosen.
        val tilCombo = view.findViewById<TextInputLayout>(R.id.tilPrinterCombo)
        tilCombo.isEnabled = !existing?.printerName.isNullOrBlank()

        // actvBt/actvUsb intentionally have no adapter of their own: tapping one opens
        // its device picker below instead of a plain dropdown list.
        actvBt.setOnClickListener { showBluetoothPickerDialog(actvBt) }
        actvUsb.setOnClickListener {
            // TEST: bill printer lock commented out - every USB printer is listed for Bill.
            // Uncomment the two lines below (and remove the plain call) to restore.
            // val isBill = etName.text?.toString()?.trim().equals("Bill", ignoreCase = true)
            // showUsbPickerDialog(actvUsb, approvedOnly = isBill)
            showUsbPickerDialog(actvUsb)
        }

        // Toggles which address field is shown for the chosen combo's connection type.
        fun showFieldsFor(type: String?) {
            tilIp.visibility = View.GONE
            tilBt.visibility = View.GONE
            tilUsb.visibility = View.GONE
            tvUsbNote.visibility = View.GONE
            when (type) {
                "WIFI", "LAN" -> tilIp.visibility = View.VISIBLE
                "BLUETOOTH" -> tilBt.visibility = View.VISIBLE
                "USB" -> {
                    tilUsb.visibility = View.VISIBLE
                    tvUsbNote.visibility = View.VISIBLE
                }
            }
        }

        /**
         * Paper width is a RECEIPT question. A label printer's stock is a width, a
         * height and the gap between labels, and those are asked on the Barcode screen
         * where the roll is actually loaded - so asking "2 inch or 3 inch" here would
         * be asking for a number that nothing reads and that cannot describe the stock
         * anyway.
         */
        // Printer Model - which SDK prints to it (see PrinterEngine). A receipt question,
        // like paper width: the barcode (TSC) printer has its own SDK.
        val tilModel = view.findViewById<TextInputLayout>(R.id.tilPrinterModel)
        val actvModel = view.findViewById<MaterialAutoCompleteTextView>(R.id.actvPrinterModel)
        val modelLabels = PrinterEngine.CHOICES.keys.toList()
        actvModel.setAdapter(com.example.synergic_pos_offline.utils.Dropdowns.adapter(ctx, modelLabels))
        val savedModel = PrinterEngine.choiceFor(ctx, existing?.printerType.orEmpty(), existing?.value)
        actvModel.setText(PrinterEngine.CHOICES.entries.firstOrNull { it.value == savedModel }?.key ?: modelLabels.first(), false)

        fun showPaperFor(purpose: String?) {
            llPaperWidth.visibility =
                if (OperatingPrinterDao.usesPaperWidth(purpose)) View.VISIBLE else View.GONE
            tilModel.visibility = llPaperWidth.visibility
        }

        actvCombo.setOnItemClickListener { _, _, position, _ ->
            val combo = comboMap[comboOptions.getOrNull(position)]
            val type = combo?.type?.uppercase()
            showFieldsFor(type)
            showPaperFor(combo?.purpose)
            // A freshly chosen combo has nothing selected yet; tapping the field opens the picker.
            if (type == "BLUETOOTH") actvBt.setText("", false)
            if (type == "USB") actvUsb.setText("", false)
        }

        // The bill printer is the HOP-E801 on USB - the only one the printer lock lets a
        // receipt reach (see ApprovedPrinter) - so a Bill printer is BILL-USB, fixed: the
        // connection is filled in and its dropdown stays shut. Returns false when there
        // is no BILL-USB row to fix it to, and the dropdown is left to the operator.
        fun lockToBillUsb(): Boolean {
            val usbCombo = comboOptions.firstOrNull {
                comboMap[it]?.purpose.equals("BILL", true) && comboMap[it]?.type.equals("USB", true)
            } ?: return false
            if (actvCombo.text?.toString()?.trim() != usbCombo) {
                actvCombo.setText(usbCombo, false)
                actvUsb.setText("", false)
            }
            showFieldsFor("USB")
            showPaperFor("BILL")
            tilCombo.isEnabled = false
            return true
        }

        etName.setAdapter(com.example.synergic_pos_offline.utils.Dropdowns.adapter(ctx, PRINTER_NAMES.keys.toList()))
        etName.setOnItemClickListener { _, _, position, _ ->
            val name = PRINTER_NAMES.keys.toList()[position]
            etName.error = null
            tilCombo.isEnabled = true
            offerCombosFor(name)
            // TEST: bill printer lock commented out - Bill can pick any connection.
            // if (PRINTER_NAMES[name] == "BILL" && lockToBillUsb()) return@setOnItemClickListener
            // A combo already picked for another purpose no longer fits the name.
            if (actvCombo.text?.toString()?.trim() !in comboOptions) {
                actvCombo.setText("", false)
                showFieldsFor(null)
            }
        }

        tvTitle.text = if (existing == null) "Add Operating Printer" else "Edit Operating Printer"
        // false: setting the text must not pop the list open or filter it to one entry.
        etName.setText(existing?.printerName.orEmpty(), false)
        // The saved row only carries the md_printer sl_no; find the combo label
        // whose row matches it so the dropdown can preselect it.
        val initialCombo = existing?.let { e -> comboMap.entries.firstOrNull { it.value.slNo == e.printerSlNo }?.key }
        val initialType = initialCombo?.let { comboMap[it]?.type?.uppercase() }
        if (initialCombo != null) actvCombo.setText(initialCombo, false)
        showFieldsFor(initialType)
        showPaperFor(initialCombo?.let { comboMap[it]?.purpose })
        if (initialType == "WIFI" || initialType == "LAN") etIp.setText(existing?.value.orEmpty())
        if (initialType == "BLUETOOTH") prefillBtField(actvBt, existing?.value)
        if (initialType == "USB") prefillUsbField(actvUsb, existing?.value)
        // An existing Bill printer opens fixed to USB as well - one saved on WiFi/LAN
        // before the lock could never print, so it is moved over and asks for the device.
        // TEST: bill printer lock commented out - uncomment to restore.
        // if (existing?.printerName?.trim().equals("Bill", ignoreCase = true)) lockToBillUsb()
        if ((existing?.paperMm ?: OperatingPrinterDao.DEFAULT_PAPER_MM) == 58) rb58mm.isChecked = true else rb80mm.isChecked = true
        swDefault.isChecked = existing?.isDefault ?: false
        tvDefaultState.text = if (swDefault.isChecked) "Default" else "Not default"
        btnSave.text = if (existing == null) "Add" else "Update"

        swDefault.setOnCheckedChangeListener { _, checked ->
            tvDefaultState.text = if (checked) "Default" else "Not default"
        }

        // ---- DEPARTMENT WISE PRINTER: the categories this KOT printer serves ----
        //
        // Only for a KOT printer, and only in Restaurant mode with App Settings'
        // Department Wise Printer on - a bill or barcode printer has no kitchen
        // counter to send dishes to, and with the switch off nothing reads this.
        val tilKotCategories = view.findViewById<TextInputLayout>(R.id.tilKotCategories)
        val actvKotCategories = view.findViewById<MaterialAutoCompleteTextView>(R.id.actvKotCategories)
        val deptWiseOn = departmentWisePrinterOn()
        val categoryDao = com.example.synergic_pos_offline.database.CategoryDao(ctx)
        // ONE CATEGORY, ONE KOT PRINTER. A category another KOT printer already serves
        // (Soup and Thali on the first counter, say) is left out of this printer's
        // list altogether, so it can never be ticked on two counters, or moved off
        // one by accident. What is offered is every free category plus the ones this
        // printer already has. A category still pointing at a printer that is no
        // longer a KOT printer (deleted, or renamed to Bill/Barcode) counts as free.
        val kotPrinterSlNos = dao.getAll().filter { it.printFlag.equals("K", ignoreCase = true) }
            .map { it.slNo }.toSet()
        val allCategories = if (deptWiseOn) {
            categoryDao.kotPrinterByCategory().filter { (_, sl) ->
                sl == null || sl == existing?.slNo || sl !in kotPrinterSlNos
            }
        } else emptyList()
        // Ticked = already printing on THIS printer.
        val chosenCategories = allCategories
            .filter { (_, sl) -> existing != null && sl == existing.slNo }
            .map { it.first.id }.toMutableSet()
        fun isKotName(name: String?) =
            PRINTER_NAMES.entries.firstOrNull { it.key.equals(name?.trim(), true) }?.value == "KOT"
        fun allChosen() = allCategories.isNotEmpty() && allCategories.all { it.first.id in chosenCategories }
        fun showCategoriesText() {
            actvKotCategories.setText(
                when {
                    allCategories.isEmpty() -> "None free - every category is on another KOT printer"
                    allChosen() -> "All"
                    else -> allCategories.filter { it.first.id in chosenCategories }
                        .joinToString(", ") { it.first.name }
                        .ifEmpty { "None - uses the default KOT printer" }
                },
                false
            )
        }
        // DEPARTMENT WISE PRINTER switches OFF the Default for a KOT printer. Each dish
        // already has its counter through its category, so "the one default kitchen
        // printer" no longer means anything - and left on, it would quietly catch
        // every KOT and hide that the categories were never set. The switch is shown
        // off and greyed, and the stored flag is NOT touched (see the save below): turn
        // Department Wise Printer off again and the shop's old default is back as it was.
        // Bill and barcode printers keep their Default exactly as before.
        var defaultLocked = false
        fun lockDefaultFor(name: String?) {
            val lock = deptWiseOn && isKotName(name)
            if (lock == defaultLocked) return
            defaultLocked = lock
            swDefault.isEnabled = !lock
            swDefault.alpha = if (lock) 0.4f else 1f
            tvDefaultState.alpha = if (lock) 0.6f else 1f
            if (lock) {
                swDefault.isChecked = false
                tvDefaultState.text = "Off - Department Wise Printer is on"
            } else {
                // Back from KOT to Bill/Barcode: show this printer's own saved state.
                swDefault.isChecked = existing?.isDefault ?: false
                tvDefaultState.text = if (swDefault.isChecked) "Default" else "Not default"
            }
        }
        fun showCategoriesFor(name: String?) {
            tilKotCategories.visibility = if (deptWiseOn && isKotName(name)) View.VISIBLE else View.GONE
            lockDefaultFor(name)
        }

        // The app's own dropdown (see Dropdowns.multiAdapter), "All" first and then
        // every category. Each row says where the category prints now, so moving one
        // off another counter is a choice made knowingly rather than a surprise later.
        // Only free categories and this printer's own reach this list (see above), so a
        // plain name is enough. "All" means all of THOSE - never another counter's.
        val categoryLabels = listOf("All") + allCategories.map { (cat, _) -> cat.name }
        val categoryAdapter =
            com.example.synergic_pos_offline.utils.Dropdowns.multiAdapter(ctx, categoryLabels) { position ->
                if (position == 0) allChosen() else allCategories[position - 1].first.id in chosenCategories
            }
        actvKotCategories.setAdapter(categoryAdapter)
        actvKotCategories.setOnItemClickListener { _, _, position, _ ->
            if (position == 0) {
                // All: ticks every category, or clears them all when all were ticked.
                if (allChosen()) chosenCategories.clear()
                else chosenCategories.addAll(allCategories.map { it.first.id })
            } else {
                val id = allCategories[position - 1].first.id
                if (!chosenCategories.remove(id)) chosenCategories += id
            }
            // The pick closed the menu and put the row's text in the field; put the
            // summary back and reopen it, so several rows can be ticked in one go.
            showCategoriesText()
            categoryAdapter.notifyDataSetChanged()
            actvKotCategories.post { actvKotCategories.showDropDown() }
        }
        showCategoriesText()
        showCategoriesFor(existing?.printerName)
        etName.setOnItemClickListener(etName.onItemClickListener?.let { previous ->
            android.widget.AdapterView.OnItemClickListener { parent, v, position, id ->
                previous.onItemClick(parent, v, position, id)
                showCategoriesFor(PRINTER_NAMES.keys.toList().getOrNull(position))
            }
        })
        /** Saves the ticked categories onto [slNo] - only when the field was offered. */
        fun saveCategories(slNo: Long, name: String) {
            if (!deptWiseOn) return
            if (isKotName(name)) categoryDao.setCategoriesForKotPrinter(slNo, chosenCategories)
            // A KOT printer renamed to Bill/Barcode no longer serves any counter.
            else categoryDao.clearKotPrinters(listOf(slNo))
        }

        ThemeManager.applyTheme(view)
        swDefault.thumbTintList = ColorStateList.valueOf(accent)
        btnSave.backgroundTintList = ColorStateList.valueOf(accent)
        // ThemeManager fills every MaterialButton's background; restore the
        // outlined (border) look for the negative/Cancel button.
        btnCancel.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        btnCancel.setTextColor(accent)
        btnCancel.strokeColor = ColorStateList.valueOf(accent)

        btnSave.setOnClickListener {
            val name = etName.text?.toString()?.trim().orEmpty()
            if (name.isEmpty()) {
                etName.error = "Choose Bill, KOT or Barcode"
                return@setOnClickListener
            }

            val combo = actvCombo.text?.toString()?.trim().orEmpty()
            val printer = comboMap[combo]
            if (printer == null) {
                toast("Choose a printer from the list")
                return@setOnClickListener
            }
            val type = printer.type.uppercase()

            val value: String? = when (type) {
                "WIFI", "LAN" -> {
                    val ip = etIp.text?.toString()?.trim().orEmpty()
                    if (ip.isEmpty()) {
                        etIp.error = "Enter the printer's IP address"
                        return@setOnClickListener
                    }
                    ip
                }
                "BLUETOOTH" -> {
                    val label = actvBt.text?.toString()?.trim().orEmpty()
                    val address = btLabelToAddress[label]
                    if (address.isNullOrBlank()) {
                        toast("Pick or pair a Bluetooth device")
                        return@setOnClickListener
                    }
                    address
                }
                "USB" -> {
                    val label = actvUsb.text?.toString()?.trim().orEmpty()
                    val address = usbLabelToAddress[label]
                    if (address.isNullOrBlank()) {
                        toast("Pick the USB printer")
                        return@setOnClickListener
                    }
                    address
                }
                else -> null
            }

            // A locked Default (KOT printer, Department Wise Printer on) saves what was
            // stored before, not the greyed-out "off" on screen - see lockDefaultFor.
            val isDefault = if (defaultLocked) existing?.isDefault ?: false else swDefault.isChecked
            val paperMm = if (rb58mm.isChecked) 58 else 80
            PrinterEngine.save(
                ctx, type, value,
                PrinterEngine.CHOICES[actvModel.text?.toString()?.trim()] ?: PrinterEngine.AUTO
            )

            if (existing == null) {
                val id = dao.insert(name, printer.slNo, printer.purpose, value, paperMm, isDefault)
                if (id == -1L) { toast("Save failed"); return@setOnClickListener }
                saveCategories(id, name)
                dialog.dismiss()
                reload()
                toast("Added $name")
            } else {
                dao.update(existing.slNo, name, printer.slNo, printer.purpose, value, paperMm, isDefault)
                saveCategories(existing.slNo, name)
                dialog.dismiss()
                reload()
                toast("Updated $name")
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }

        dialog.show()
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(android.view.Gravity.CENTER)
        }
    }

    /**
     * Shows the address already saved in [actvBt] without prompting for
     * permission or scanning - resolved to a friendly name only when the
     * device happens to already be bonded and the permission is already held.
     */
    private fun prefillBtField(actvBt: MaterialAutoCompleteTextView, address: String?) {
        if (address.isNullOrBlank()) return
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val bonded = try {
            if (hasBtPermissions() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                    ?.adapter?.bondedDevices?.firstOrNull { it.address == address }
            } else null
        } catch (_: SecurityException) {
            null
        }
        val label = if (bonded != null) "${safeName(bonded)}  ($address)" else address
        btLabelToAddress[label] = address
        actvBt.setText(label, false)
    }

    // ---- USB ---------------------------------------------------------------

    /**
     * Shows the USB printer already saved in [actvUsb].
     *
     * Resolved to the device's own name when it is plugged in; otherwise the saved
     * vendor/product pair stands in on its own, so editing a printer that is
     * currently unplugged shows what was chosen rather than an empty field.
     */
    private fun prefillUsbField(actvUsb: MaterialAutoCompleteTextView, address: String?) {
        if (address.isNullOrBlank()) return
        val attached = UsbPrinters.find(requireContext(), address)
        val label =
            if (attached != null) "${UsbPrinters.labelOf(attached)}  ($address)"
            else "$address  (not connected)"
        usbLabelToAddress[label] = address
        actvUsb.setText(label, false)
    }

    /**
     * Lists the USB devices plugged into the tablet and lets one be chosen.
     *
     * Tapping a device asks Android for permission to talk to it there and then, so
     * the printer is proven reachable at setup rather than at the first sale. The list
     * refreshes as devices are plugged and unplugged, which is what an operator
     * fumbling with an OTG adapter needs to see.
     */
    private fun showUsbPickerDialog(
        actvUsb: MaterialAutoCompleteTextView,
        /** Bill printers: list only the HOP-E801 (USB 0456:0808) - the one printer a
         *  bill can go to (see [com.example.synergic_pos_offline.utils.ApprovedPrinter]). */
        approvedOnly: Boolean = false
    ) {
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val density = resources.displayMetrics.density

        val printers = mutableListOf<UsbPrinters.Printer>()
        val items = mutableListOf<String>()
        val listAdapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, items)
        val statusText = TextView(ctx).apply {
            textSize = 13f
            setPadding(0, 0, 0, (10 * density).toInt())
        }

        fun refresh() {
            printers.clear()
            printers.addAll(UsbPrinters.list(ctx).filter {
                !approvedOnly || com.example.synergic_pos_offline.utils.ApprovedPrinter.accepts(
                    com.example.synergic_pos_offline.utils.ApprovedPrinter.Identity("USB", it.address, it.label)
                )
            })
            items.clear()
            printers.forEach { printer ->
                items.add(
                    "${printer.label}  (${printer.address})\n" +
                        if (printer.isPrinterClass) "USB printer - tap to select"
                        else "USB device - tap to select"
                )
            }
            listAdapter.notifyDataSetChanged()
            statusText.text =
                when {
                    printers.isEmpty() && approvedOnly ->
                        "No supported USB device found."
                    printers.isEmpty() ->
                        "No USB device found. Plug the printer in - through an OTG adapter if the tablet has no full-size port - and give it a moment."
                    else -> "Tap the printer to use it."
                }
        }
        refresh()

        val listView = ListView(ctx).apply {
            adapter = listAdapter
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (300 * density).toInt()
            )
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, 0)
            addView(statusText)
            addView(listView)
        }

        // Plugging a printer in while this is open should just show it.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) = refresh()
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("USB Printer")
            .setView(container)
            .setPositiveButton("Done", null)
            .setOnDismissListener { runCatching { ctx.unregisterReceiver(receiver) } }
            .create()

        fun select(printer: UsbPrinters.Printer) {
            val label = "${printer.label}  (${printer.address})"
            usbLabelToAddress[label] = printer.address
            actvUsb.setText(label, false)
            dialog.dismiss()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val printer = printers.getOrNull(position) ?: return@setOnItemClickListener
            if (UsbPrinters.hasPermission(ctx, printer.device)) {
                select(printer)
                return@setOnItemClickListener
            }
            statusText.text = "Waiting for permission to use ${printer.label}…"
            UsbPrinters.requestPermission(ctx, printer.device) { granted ->
                // The answer arrives from a system dialog, by which time the operator
                // may have walked away from this screen entirely.
                if (!isAdded) return@requestPermission
                if (granted) select(printer)
                else statusText.text = "Permission refused for ${printer.label}. Tap it to ask again."
            }
        }

        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ---- Bluetooth ---------------------------------------------------------

    /**
     * Lets the operator pick an already-paired printer or pair a brand-new one,
     * all in-app: lists bonded devices immediately, starts discovery for
     * anything nearby, and pairs on tap - no trip to Android's Bluetooth
     * settings needed. Selecting a bonded device fills [actvBt] and closes.
     */
    private fun showBluetoothPickerDialog(actvBt: MaterialAutoCompleteTextView) {
        withBtPermissions {
            val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
            val btAdapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (btAdapter == null) {
                toast("Bluetooth is not available on this device")
                return@withBtPermissions
            }
            if (!btAdapter.isEnabled) {
                toast("Turn on Bluetooth, then try again")
                return@withBtPermissions
            }

            // address -> (name, isBonded); bonded devices show immediately, scanning adds the rest.
            val devices = linkedMapOf<String, Pair<String, Boolean>>()
            try {
                btAdapter.bondedDevices?.forEach { devices[it.address] = safeName(it) to true }
            } catch (_: SecurityException) {
                // Permission was just confirmed by withBtPermissions; nothing to recover from here.
            }

            val items = mutableListOf<String>()
            fun itemLabel(address: String, name: String, bonded: Boolean) =
                if (bonded) "$name  ($address)\nPaired - tap to select" else "$name  ($address)\nTap to pair"
            fun rebuildItems() {
                items.clear()
                devices.forEach { (address, info) -> items.add(itemLabel(address, info.first, info.second)) }
            }
            rebuildItems()
            val listAdapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, items)

            val density = resources.displayMetrics.density
            val statusText = TextView(ctx).apply {
                text = "Scanning for nearby printers…"
                textSize = 13f
                setPadding(0, 0, 0, (10 * density).toInt())
            }
            val listView = ListView(ctx).apply {
                adapter = listAdapter
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (360 * density).toInt())
            }
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (20 * density).toInt()
                setPadding(pad, pad, pad, 0)
                addView(statusText)
                addView(listView)
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    when (intent.action) {
                        BluetoothDevice.ACTION_FOUND -> {
                            val device = intent.btDeviceExtra() ?: return
                            if (!devices.containsKey(device.address)) {
                                devices[device.address] = safeName(device) to false
                                rebuildItems()
                                listAdapter.notifyDataSetChanged()
                            }
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                            statusText.text = "Scan finished. Tap a device to select or pair it."
                        }
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                            val device = intent.btDeviceExtra() ?: return
                            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                                BluetoothDevice.BOND_BONDED -> {
                                    devices[device.address] = safeName(device) to true
                                    rebuildItems()
                                    listAdapter.notifyDataSetChanged()
                                    statusText.text = "Paired with ${safeName(device)}"
                                }
                                BluetoothDevice.BOND_NONE -> {
                                    statusText.text = "Pairing with ${safeName(device)} failed"
                                }
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            try {
                btAdapter.startDiscovery()
            } catch (_: SecurityException) {
                statusText.text = "Showing paired devices only (scan permission denied)"
            }

            val dialog = MaterialAlertDialogBuilder(ctx)
                .setTitle("Bluetooth Printer")
                .setView(container)
                .setPositiveButton("Done", null)
                .setOnDismissListener {
                    runCatching { btAdapter.cancelDiscovery() }
                    runCatching { ctx.unregisterReceiver(receiver) }
                }
                .create()

            listView.setOnItemClickListener { _, _, position, _ ->
                val entry = devices.entries.elementAtOrNull(position) ?: return@setOnItemClickListener
                val (address, info) = entry
                val (name, bonded) = info
                if (bonded) {
                    val label = "$name  ($address)"
                    btLabelToAddress[label] = address
                    actvBt.setText(label, false)
                    dialog.dismiss()
                } else {
                    statusText.text = "Pairing with $name…"
                    try {
                        btAdapter.getRemoteDevice(address).createBond()
                    } catch (_: SecurityException) {
                        toast("Pairing needs the Bluetooth permission")
                    } catch (_: IllegalArgumentException) {
                        toast("Could not pair with $name")
                    }
                }
            }

            dialog.show()
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    /** The device extra on a Bluetooth broadcast, across API levels. */
    @Suppress("DEPRECATION")
    private fun Intent.btDeviceExtra(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    /** A device's name, or its address when the name can't be read without permission. */
    private fun safeName(device: BluetoothDevice): String =
        try {
            device.name?.takeIf { it.isNotBlank() } ?: device.address
        } catch (_: SecurityException) {
            device.address
        }
}
