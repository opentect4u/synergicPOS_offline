package com.example.synergic_pos_offline.utils

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import android.graphics.Bitmap
import com.example.synergic_pos_offline.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * The product line popup: HSN / GST / CGST / SGST with an editable rate and
 * quantity, and a running taxable / tax / amount breakdown.
 *
 * Shared by the billing screen and the checkout screen so both present the same
 * dialog with the same arithmetic - a copy in each would be free to drift.
 */
object ProductEntryDialog {

    /** What the dialog needs to know about a product, independent of any screen. */
    data class Product(
        val id: String,
        val name: String,
        val sku: String,
        val category: String,
        val price: Double,
        val hsn: String = "0000",
        val unit: String = "pcs",
        /** Whether this product's unit allows fractional quantities (unit fraction_flag). */
        val allowFraction: Boolean = false,
        /**
         * The product's picture, already decoded by whichever screen is showing the
         * grid - those screens keep a cache of them for the tiles, and decoding the
         * same JPEG again to open a dialog would be work for nothing. Null where the
         * product has no image, and the slot then takes no space.
         */
        val photo: Bitmap? = null,
        val cgst: Double = 0.0,
        val sgst: Double = 0.0,
        val vat: Double = 0.0,
        /** The product's IGST rate - the inter-state shape of GST, never set alongside cgst/sgst. */
        val igst: Double = 0.0,
        /** The rate's own pre-configured discount (Tax Settings' item-wise discount).
         *  [discType] is "P"/"A" (percent/amount) or null when none is configured. */
        val discValue: Double = 0.0,
        val discType: String? = null,
        /** All sellable rates for this product; drives the rate dropdown when >1. */
        val rates: List<Rate> = emptyList(),
        /** Stock state for the badge - see [StockBadge]. "off" while untracked. */
        val stock: String = StockBadge.OFF,
        /** Quantity on hand. Meaningless unless [stock] is not "off". */
        val stockQty: Double = 0.0
    ) {
        val gst: Double get() = cgst + sgst
    }

    /** One named rate a product can be sold at, with its own GST/VAT split and discount. */
    data class Rate(
        val name: String,
        val rate: Double,
        val cgst: Double = 0.0,
        val sgst: Double = 0.0,
        val vat: Double = 0.0,
        val discValue: Double = 0.0,
        val discType: String? = null,
        /** The rate's IGST rate - the inter-state shape of GST, never set alongside cgst/sgst. */
        val igst: Double = 0.0
    )

    /**
     * @param startRate rate to open with, so an edit reopens on the line's own rate
     * @param startQty  quantity to open with
     * @param confirmLabel text for the confirm button ("Add to cart" / "Update")
     * @param onConfirm receives the validated quantity and rate
     */
    fun show(
        context: Context,
        inflater: LayoutInflater,
        product: Product,
        startRate: Double = product.price,
        startQty: Double = 1.0,
        confirmLabel: String = "Add to cart",
        focusQty: Boolean = false,
        focusRate: Boolean = false,
        rateEditable: Boolean = true,
        /** When false the quantity is fixed (to [startQty]) and can't be typed into -
         *  driven by the "Enter Quantity" general setting. */
        qtyEditable: Boolean = true,
        taxEnabled: Boolean = true,
        taxInclusive: Boolean = false,
        /** Tax Settings' Discount on and set to Item wise - each product's own
         *  pre-configured discount applies, priced per [discountPreTax]. */
        itemwiseDiscountActive: Boolean = false,
        discountPreTax: Boolean = true,
        /**
         * App Settings' Rupee Wise Quantity (grocery and restaurant): shows the Amount (₹) field, and
         * the quantity is worked out from what the customer wants to spend. Off for
         * every other caller, which see the popup exactly as before.
         */
        amountEntry: Boolean = false,
        onConfirm: (qty: Double, rate: Double) -> Unit
    ) {
        val accent = ThemeManager.getThemeColor(context)
        val view = inflater.inflate(R.layout.dialog_product_entry, null)

        view.findViewById<android.widget.ImageView>(R.id.ivDialogPhoto).apply {
            if (product.photo != null) {
                setImageBitmap(product.photo)
                visibility = android.view.View.VISIBLE
            } else {
                setImageDrawable(null)
                visibility = android.view.View.GONE
            }
        }
        view.findViewById<TextView>(R.id.tvDialogTitle).text = product.name
        view.findViewById<TextView>(R.id.tvDialogCategory).text = product.category
        // What is left, stated where the quantity is actually being chosen - the tile
        // said it, and the operator is now typing against it.
        StockBadge.apply(view.findViewById(R.id.tvDialogStock), product.stock, product.stockQty)
        view.findViewById<TextView>(R.id.tvDetSku).text = product.sku
        view.findViewById<TextView>(R.id.tvDetHsn).text = product.hsn
        view.findViewById<TextView>(R.id.tvDetUnit).text = product.unit
        val tvDetMrp = view.findViewById<TextView>(R.id.tvDetMrp)
        val llDetGst = view.findViewById<android.view.View>(R.id.llDetGst)
        val llDetCgst = view.findViewById<android.view.View>(R.id.llDetCgst)
        val llDetSgst = view.findViewById<android.view.View>(R.id.llDetSgst)
        val lblDetCgst = view.findViewById<TextView>(R.id.lblDetCgst)
        val tvDetGst = view.findViewById<TextView>(R.id.tvDetGst)
        val tvDetCgst = view.findViewById<TextView>(R.id.tvDetCgst)
        val tvDetSgst = view.findViewById<TextView>(R.id.tvDetSgst)
        val rowCgst = view.findViewById<android.view.View>(R.id.rowCgst)
        val rowSgst = view.findViewById<android.view.View>(R.id.rowSgst)
        val tvCgstLabel = view.findViewById<TextView>(R.id.tvCgstLabel)
        val tvSgstLabel = view.findViewById<TextView>(R.id.tvSgstLabel)
        tvDetMrp.text = money(product.price)

        // Which detail rows even apply depends on this PRODUCT's own regime - GST
        // shows all three (combined/CGST/SGST); VAT relabels the CGST slot and
        // drops SGST; NONE (the product carries neither, or tax is switched off
        // store-wide) drops the whole block. See GstCalculator.regimeOf.
        val taxRegime = if (taxEnabled) GstCalculator.regimeOf(product.cgst, product.sgst, product.vat)
        else GstCalculator.TaxRegime.NONE
        llDetGst.visibility = if (taxRegime == GstCalculator.TaxRegime.GST) android.view.View.VISIBLE else android.view.View.GONE
        llDetCgst.visibility = if (taxRegime == GstCalculator.TaxRegime.NONE) android.view.View.GONE else android.view.View.VISIBLE
        llDetSgst.visibility = if (taxRegime == GstCalculator.TaxRegime.GST) android.view.View.VISIBLE else android.view.View.GONE
        rowSgst.visibility = if (taxRegime == GstCalculator.TaxRegime.GST) android.view.View.VISIBLE else android.view.View.GONE
        rowCgst.visibility = if (taxRegime == GstCalculator.TaxRegime.NONE) android.view.View.GONE else android.view.View.VISIBLE
        lblDetCgst.text = if (taxRegime == GstCalculator.TaxRegime.VAT) "VAT" else "CGST"

        // The line's tax rate(s) can change with the selected rate row, so they are
        // held mutable. For VAT, [curCgst] carries the single VAT rate and [curSgst]
        // stays zero - one combined-rate code path serves both regimes.
        var curCgst = when (taxRegime) {
            GstCalculator.TaxRegime.VAT -> product.vat
            GstCalculator.TaxRegime.GST -> product.cgst
            GstCalculator.TaxRegime.NONE -> 0.0
        }
        var curSgst = if (taxRegime == GstCalculator.TaxRegime.GST) product.sgst else 0.0
        fun applyTaxLabels(cgst: Double, sgst: Double) {
            curCgst = cgst
            curSgst = sgst
            tvDetGst.text = pct(cgst + sgst)
            tvDetCgst.text = pct(cgst)
            tvDetSgst.text = pct(sgst)
            tvCgstLabel.text = "${lblDetCgst.text} (${pct(cgst)})"
            tvSgstLabel.text = "SGST (${pct(sgst)})"
        }
        applyTaxLabels(curCgst, curSgst)

        // The rate row's own pre-configured discount, held mutable so it can also
        // change with the selected rate in Multiple item-rate mode.
        var curDiscValue = product.discValue
        var curDiscType = product.discType
        val discMode = { if (curDiscType == "A") GstCalculator.DiscountMode.AMOUNT else GstCalculator.DiscountMode.PERCENT }
        val rowItemDiscount = view.findViewById<android.view.View>(R.id.rowItemDiscount)
        val tvItemDiscountLabel = view.findViewById<TextView>(R.id.tvItemDiscountLabel)
        val tvItemDiscountAmt = view.findViewById<TextView>(R.id.tvItemDiscountAmt)

        val etRate = view.findViewById<TextInputEditText>(R.id.etRate)
        val etQty = view.findViewById<TextInputEditText>(R.id.etQty)
        val tilQty = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilQty)
        val tvTaxable = view.findViewById<TextView>(R.id.tvTaxable)
        val tvCgstAmt = view.findViewById<TextView>(R.id.tvCgstAmt)
        val tvSgstAmt = view.findViewById<TextView>(R.id.tvSgstAmt)
        val tvAmount = view.findViewById<TextView>(R.id.tvLineAmount)

        etRate.setText(String.format("%.2f", startRate))
        etQty.setText(qtyText(startQty))
        // A unit that allows fractions accepts decimals; otherwise whole numbers only.
        //
        // THREE DECIMAL PLACES, and the field enforces it rather than the Add button
        // complaining afterwards. Three is what the trade weighs in: a gram is 0.001kg
        // and a millilitre 0.001L, so three places says everything a scale can, and a
        // fourth is a figure no shop can measure, no customer can check and no printed
        // slip has room for. Capped at entry so what is typed is what is charged -
        // rounding it later would price a line differently from the number on screen.
        etQty.inputType = if (product.allowFraction)
            (android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        else android.text.InputType.TYPE_CLASS_NUMBER
        if (product.allowFraction) {
            etQty.filters = arrayOf(DecimalPlacesFilter(QTY_DECIMALS))
            tilQty?.helperText = "Up to $QTY_DECIMALS decimals (${product.unit})"
        }

        // Manual rate off: the rate is fixed to the product's price and can't be edited.
        if (!rateEditable) {
            etRate.isFocusable = false
            etRate.isFocusableInTouchMode = false
            etRate.isCursorVisible = false
            etRate.keyListener = null
        }

        // Enter Quantity off: the quantity is fixed to what the dialog opened with
        // (1 for a fresh add) and can't be typed into.
        if (!qtyEditable) {
            etQty.isFocusable = false
            etQty.isFocusableInTouchMode = false
            etQty.isCursorVisible = false
            etQty.keyListener = null
        }

        fun refreshAmount() {
            val rate = etRate.text?.toString()?.toDoubleOrNull() ?: 0.0
            val qty = etQty.text?.toString()?.toDoubleOrNull() ?: 0.0
            val mrp = rate * qty
            val combinedRate = curCgst + curSgst

            if (itemwiseDiscountActive && curDiscValue > 0.0 && curDiscType != null) {
                val pricing = GstCalculator.priceItem(mrp, combinedRate, taxInclusive, discountPreTax, discMode(), curDiscValue)
                val discAgainstBase = GstCalculator.itemDiscountAgainstRawBase(
                    mrp, combinedRate, taxInclusive, discountPreTax, discMode(), curDiscValue
                )
                rowItemDiscount.visibility = android.view.View.VISIBLE
                tvItemDiscountLabel.text = if (discMode() == GstCalculator.DiscountMode.PERCENT) {
                    "Discount (${pct(curDiscValue)})"
                } else {
                    "Discount"
                }
                tvItemDiscountAmt.text = "-${money(discAgainstBase)}"
                tvTaxable.text = money(pricing.taxable)
                tvCgstAmt.text = money(GstCalculator.taxAmount(pricing.taxable, curCgst))
                tvSgstAmt.text = money(GstCalculator.taxAmount(pricing.taxable, curSgst))
                tvAmount.text = money(pricing.salePrice)
            } else {
                rowItemDiscount.visibility = android.view.View.GONE
                val taxable = GstCalculator.taxableBase(mrp, combinedRate, taxInclusive)
                val cgst = GstCalculator.taxAmount(taxable, curCgst)
                val sgst = GstCalculator.taxAmount(taxable, curSgst)
                tvTaxable.text = money(taxable)
                tvCgstAmt.text = money(cgst)
                tvSgstAmt.text = money(sgst)
                tvAmount.text = money(taxable + cgst + sgst)
            }
        }
        etRate.addTextChangedListener(watcher { refreshAmount() })
        etQty.addTextChangedListener(watcher { refreshAmount() })
        refreshAmount()

        // ---- Rupee Wise Quantity: Amount (₹) -> quantity ----------------------------
        //
        // What a line costs for [qty] at [rate] - the same figure refreshAmount puts in
        // the Amount row, so "₹50 of sugar" means the customer pays ₹50 whatever the
        // shop's tax and discount settings are, not ₹50 before GST.
        fun lineTotal(rate: Double, qty: Double): Double {
            val mrp = rate * qty
            val combinedRate = curCgst + curSgst
            return if (itemwiseDiscountActive && curDiscValue > 0.0 && curDiscType != null) {
                GstCalculator.priceItem(mrp, combinedRate, taxInclusive, discountPreTax, discMode(), curDiscValue).salePrice
            } else {
                val taxable = GstCalculator.taxableBase(mrp, combinedRate, taxInclusive)
                taxable + GstCalculator.taxAmount(taxable, curCgst) + GstCalculator.taxAmount(taxable, curSgst)
            }
        }

        /**
         * The quantity [amount] buys at [rate], or the reason it buys none. The rules:
         *  - a unit with fractions OFF comes out in QUARTER steps - 0.25, 0.5, 0.75, 1,
         *    1.25... Rice at ₹100/kg: ₹25 is 250 g and goes in, ₹50 is half a kilo, but
         *    ₹26 (260 g) is refused, not rounded. A quarter (paav), a half and three
         *    quarters are what a counter weighs out by hand without a fraction-enabled
         *    unit; a figure like 0.26 means the unit really should allow fractions;
         *  - a weighed / measured unit is rounded to the field's 3 decimals (a gram,
         *    a millilitre) and must be at least 0.001 of the unit;
         *  - either way the line must come back to the amount asked for, to the paisa
         *    for a whole unit and within half of the smallest step for a weighed one -
         *    a price that cannot make that amount is refused rather than overcharged.
         */
        fun qtyForAmount(amount: Double, rate: Double): Pair<Double?, String?> {
            val perUnit = lineTotal(rate, 1.0)
            if (perUnit <= 0.0) return null to "This item has no price to work the quantity out from"
            // Exact for a straight price; a few corrections take care of an amount-type
            // discount, which does not scale with the quantity.
            var q = amount / perUnit
            repeat(4) {
                val t = lineTotal(rate, q)
                if (t > 0.0) q *= amount / t
            }
            if (!product.allowFraction) {
                val quarter = Math.round(q * 4) / 4.0
                if (quarter < QUARTER || kotlin.math.abs(lineTotal(rate, quarter) - amount) > 0.01) {
                    val perQuarter = lineTotal(rate, QUARTER)
                    return null to "${money(amount)} is not a quarter ${product.unit} step at " +
                        "${money(perUnit)} per ${product.unit} - enter a multiple of ${money(perQuarter)}"
                }
                return quarter to null
            }
            val rounded = java.math.BigDecimal(q).setScale(QTY_DECIMALS, java.math.RoundingMode.HALF_UP).toDouble()
            val smallest = Math.pow(10.0, -QTY_DECIMALS.toDouble())
            if (rounded < smallest) {
                return null to "${money(amount)} is less than $smallest ${product.unit} - too little to sell"
            }
            val tolerance = maxOf(0.01, perUnit * smallest / 2 + 0.005)
            if (kotlin.math.abs(lineTotal(rate, rounded) - amount) > tolerance) {
                return null to "${money(amount)} cannot be made from this item's price"
            }
            return rounded to null
        }

        val tilAmount = view.findViewById<TextInputLayout>(R.id.tilAmount)
        val etAmount = view.findViewById<TextInputEditText>(R.id.etAmount)
        // True while the amount is writing the quantity, so that write is not taken for
        // the operator typing a quantity by hand.
        var qtyFromAmount = false
        fun applyAmount(): Double? {
            tilAmount.error = null
            val amount = etAmount.text?.toString()?.toDoubleOrNull()
            val rate = etRate.text?.toString()?.toDoubleOrNull() ?: 0.0
            if (amount == null || amount <= 0.0) {
                tilAmount.helperText = "Type what the customer wants to spend"
                return null
            }
            val (qty, problem) = qtyForAmount(amount, rate)
            if (qty == null) {
                tilAmount.error = problem
                return null
            }
            qtyFromAmount = true
            etQty.setText(qtyText(qty))
            qtyFromAmount = false
            tilAmount.helperText = "= ${qtyText(qty)} ${product.unit}"
            return qty
        }
        if (amountEntry) {
            tilAmount.visibility = android.view.View.VISIBLE
            tilAmount.helperText = "Type what the customer wants to spend"
            etAmount.filters = arrayOf(DecimalPlacesFilter(2))
            etAmount.addTextChangedListener(watcher { applyAmount() })
            // A rate changed (typed, or another rate picked) re-works the quantity.
            etRate.addTextChangedListener(watcher {
                if (!etAmount.text.isNullOrBlank()) applyAmount()
            })
            // A quantity typed by hand takes over: the amount no longer drives it.
            etQty.addTextChangedListener(watcher {
                if (!qtyFromAmount && etQty.hasFocus() && !etAmount.text.isNullOrBlank()) {
                    etAmount.setText("")
                    tilAmount.error = null
                }
            })
        }

        // Live weight from a USB weighing scale - only for a fraction-enabled unit,
        // and only once General Settings' Weighing Scale is switched on. The field
        // is a display, not an input: "Use" is what actually moves a reading into
        // the quantity, so a jittery scale never overwrites what the operator typed.
        val llScaleWeight = view.findViewById<android.view.View>(R.id.llScaleWeight)
        val etScaleWeight = view.findViewById<TextInputEditText>(R.id.etScaleWeight)
        val btnUseScaleWeight = view.findViewById<MaterialButton>(R.id.btnUseScaleWeight)
        val scaleEnabled = product.allowFraction && UsbScaleManager.isEnabled(context)
        llScaleWeight.visibility = if (scaleEnabled) android.view.View.VISIBLE else android.view.View.GONE
        var lastWeight: Double? = null
        if (scaleEnabled) {
            // THE READING GOES STRAIGHT INTO QUANTITY, which is the whole point of
            // having a scale wired in: the operator puts the goods on the pan and the
            // till has the weight. It used to land only in the display box above, and
            // "Use" was the one thing that moved it down - so a counter that did not
            // know about that button weighed everything and then typed it in by hand.
            //
            // ...UNTIL THE OPERATOR TYPES A QUANTITY THEMSELVES. That was the reason
            // for the button, and it is a real one: a scale still settling sends a
            // stream of readings, and one landing a moment after someone keyed in 1.5
            // would wipe it. So typing hands the field over, and the live stream stops
            // writing to it - the same rule the split-payment boxes follow. "Use" is
            // still there to take it back.
            var qtyTypedByHand = false
            var fillingQty = false
            etQty.addTextChangedListener(watcher { if (!fillingQty) qtyTypedByHand = true })

            fun applyWeight(weight: Double) {
                fillingQty = true
                etQty.setText(qtyText(weight))
                etQty.setSelection(etQty.text?.length ?: 0)
                fillingQty = false
                refreshAmount()
            }

            UsbScaleManager.connect(
                context,
                onWeight = { weight ->
                    lastWeight = weight
                    etScaleWeight.setText(qtyText(weight))
                    if (!qtyTypedByHand) applyWeight(weight)
                },
                onError = { message ->
                    etScaleWeight.setText("")
                    etScaleWeight.hint = message
                }
            )
            btnUseScaleWeight.setOnClickListener {
                val weight = lastWeight
                if (weight == null) {
                    toast(context, "No weight received from the scale yet")
                } else {
                    // Takes the field back for the scale as well as filling it, so the
                    // stream resumes following the pan after a hand-typed quantity.
                    qtyTypedByHand = false
                    applyWeight(weight)
                }
            }
        }

        // Multiple rates: a dropdown swaps the rate and its own tax split. The rate
        // is chosen from the list, so manual entry into the Rate field is disabled.
        if (product.rates.size > 1) {
            val til = view.findViewById<TextInputLayout>(R.id.tilRateSelect)
            val act = view.findViewById<MaterialAutoCompleteTextView>(R.id.actRateSelect)
            til.visibility = android.view.View.VISIBLE
            etRate.isFocusable = false
            etRate.isFocusableInTouchMode = false
            etRate.isCursorVisible = false
            etRate.keyListener = null
            val labels = product.rates.map { r ->
                "${r.name.ifBlank { "Rate" }} (${money(r.rate)})"
            }
            act.setAdapter(com.example.synergic_pos_offline.utils.Dropdowns.adapter(context, labels))
            // Open on whichever rate matches the starting rate, else the first.
            val startIdx = product.rates.indexOfFirst { it.rate == startRate }.coerceAtLeast(0)
            act.setText(labels[startIdx], false)
            act.setOnItemClickListener { _, _, pos, _ ->
                val r = product.rates[pos]
                etRate.setText(String.format("%.2f", r.rate))
                tvDetMrp.text = money(r.rate)
                curDiscValue = r.discValue
                curDiscType = r.discType
                val rowRegime = if (taxEnabled) GstCalculator.regimeOf(r.cgst, r.sgst, r.vat)
                else GstCalculator.TaxRegime.NONE
                when (rowRegime) {
                    GstCalculator.TaxRegime.VAT -> applyTaxLabels(r.vat, 0.0)
                    GstCalculator.TaxRegime.GST -> applyTaxLabels(r.cgst, r.sgst)
                    GstCalculator.TaxRegime.NONE -> applyTaxLabels(0.0, 0.0)
                }
                refreshAmount()
            }
        }

        val dialog = AlertDialog.Builder(context).setView(view).create()
        dialog.setCanceledOnTouchOutside(false)
        // Whichever way the popup closes - Add, Cancel, or the back press - the scale
        // connection goes with it rather than lingering for the next popup to inherit.
        if (scaleEnabled) dialog.setOnDismissListener { UsbScaleManager.disconnect() }
        // Show the custom card (its own rounded background), centred - the same look as
        // every other popup, not the default Material dialog panel.
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(android.view.Gravity.CENTER)
        }

        val btnCancel = view.findViewById<MaterialButton>(R.id.btnDialogCancel)
        val btnAdd = view.findViewById<MaterialButton>(R.id.btnDialogAdd)
        btnAdd.text = confirmLabel
        styleOutlined(btnCancel, accent)
        btnAdd.backgroundTintList = ColorStateList.valueOf(accent)
        btnAdd.setTextColor(Color.WHITE)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnAdd.setOnClickListener {
            val rate = etRate.text?.toString()?.toDoubleOrNull()
            // An amount typed in is checked again here, against the rate as it stands
            // now - and a quantity it cannot make by the rules is NOT added: the popup
            // stays open with the reason under the field.
            val fromAmount = amountEntry && !etAmount.text.isNullOrBlank()
            if (fromAmount) {
                if (applyAmount() == null) {
                    if (tilAmount.error.isNullOrBlank()) tilAmount.error = "Enter a valid amount"
                    toast(context, tilAmount.error.toString())
                    return@setOnClickListener
                }
            }
            val qty = etQty.text?.toString()?.toDoubleOrNull()
            when {
                rate == null || rate <= 0 -> toast(context, "Enter a valid rate")
                qty == null || qty <= 0 -> toast(context, "Enter a valid quantity")
                // A quarter step worked out from the amount is allowed on a unit with
                // fractions off (see qtyForAmount); a typed quantity stays whole-only.
                !product.allowFraction && qty % 1.0 != 0.0 &&
                    !(fromAmount && (qty * 4) % 1.0 == 0.0) ->
                    toast(context, "Whole quantity only for ${product.unit}")
                else -> {
                    onConfirm(qty, rate)
                    dialog.dismiss()
                }
            }
        }
        // Open focused (keyboard up) on whichever field the operator is expected to
        // fill in. Rate wins when both apply, since it comes first on the form.
        if (focusRate || focusQty) {
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
        }
        dialog.show()
        when {
            focusRate -> { etRate.requestFocus(); etRate.selectAll() }
            // Selling by amount: the amount is what the operator types first.
            amountEntry -> {
                dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
                etAmount.requestFocus()
            }
            focusQty -> { etQty.requestFocus(); etQty.selectAll() }
        }
    }

    /** Whole quantities show without decimals; fractional ones keep up to 3 places. */
    /**
     * How many decimal places a fractional quantity may carry.
     *
     * Three, because that is what the trade weighs in: a gram is 0.001kg and a
     * millilitre 0.001L. A fourth place is a figure no shop can measure, no customer
     * can check, and no slip has the width to print.
     */
    /** The places the quantity field accepts - the same number [Quantity] prints. */
    const val QTY_DECIMALS = Quantity.DECIMALS

    /** Rupee Wise Quantity's step on a unit with fractions off - a quarter (250 g of a kg). */
    private const val QUARTER = 0.25

    /**
     * Stops a decimal field taking more than [max] places.
     *
     * At the FIELD rather than on the way out. A quantity rounded after it was typed
     * charges a line at a number the operator never saw, and a quantity refused only
     * when Add is pressed makes them delete digits they were allowed to type. Here,
     * the fourth keystroke simply does not land.
     *
     * Whole numbers, a lone ".", and pasted text are all handled by measuring what the
     * field WOULD hold after the edit rather than the keystroke on its own.
     */
    class DecimalPlacesFilter(private val max: Int) : android.text.InputFilter {
        override fun filter(
            source: CharSequence, start: Int, end: Int,
            dest: android.text.Spanned, dstart: Int, dend: Int
        ): CharSequence? {
            val result = dest.substring(0, dstart) + source.subSequence(start, end) + dest.substring(dend)
            val dot = result.indexOf('.')
            // No decimal point yet, or nothing after it - nothing to limit.
            if (dot < 0 || result.length - dot - 1 <= max) return null
            return ""   // reject this edit, leave the field as it was
        }
    }

    private fun qtyText(v: Double): String = Quantity.text(v)

    private fun money(v: Double): String = "₹" + String.format("%.2f", v)

    private fun pct(v: Double): String =
        (if (v % 1.0 == 0.0) v.toInt().toString() else v.toString()) + "%"

    private fun toast(context: Context, msg: String) =
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    private fun styleOutlined(btn: MaterialButton, accent: Int) {
        btn.backgroundTintList = ColorStateList.valueOf(Color.WHITE)
        btn.setTextColor(accent)
        btn.strokeColor = ColorStateList.valueOf(accent)
        btn.strokeWidth = (btn.resources.displayMetrics.density * 1.5f).toInt()
    }

    private fun watcher(onChange: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = onChange()
        override fun afterTextChanged(s: Editable?) {}
    }
}
