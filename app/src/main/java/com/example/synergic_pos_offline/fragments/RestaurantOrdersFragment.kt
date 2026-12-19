package com.example.synergic_pos_offline.fragments

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import com.example.synergic_pos_offline.R
import com.example.synergic_pos_offline.database.TableDao
import com.example.synergic_pos_offline.database.TaxSettingsDao
import com.example.synergic_pos_offline.utils.AppLanguage
import com.example.synergic_pos_offline.utils.BillRounding
import com.example.synergic_pos_offline.utils.CartDensity
import com.example.synergic_pos_offline.utils.GstCalculator
import com.example.synergic_pos_offline.utils.ProductEntryDialog
import com.example.synergic_pos_offline.utils.SettingsCache
import com.example.synergic_pos_offline.utils.ThemeManager
import com.example.synergic_pos_offline.utils.Quantity
import java.util.concurrent.Executors

/**
 * The longest gap between two keys that still counts as one barcode - see
 * [RestaurantOrdersFragment.ScanState]. Same value the grocery sale screen's own
 * search box uses: a gun in HID mode puts characters out 5-20ms apart, a fast
 * typist manages about 80ms at a sprint, and 50ms sits in the gap between the
 * two with room on both sides.
 */
private const val SCAN_GAP_MS = 50L

/**
 * How long after the last key a scan is resolved when no Enter arrives - see
 * [RestaurantOrdersFragment.ScanState]. Comfortably longer than the gap between
 * a gun's own characters, so it never fires mid-code.
 */
private const val SCAN_FLUSH_MS = 120L

/**
 * A row of the counter settlement dialog's item list - `item_quick_pay_line.xml`,
 * being 14sp of text plus 5dp of padding either side.
 */
private const val QP_LIST_ROW_DP = 30

/** How many lines of a counter order the settlement dialog shows before it scrolls. */
private const val QP_LIST_ROWS_BEFORE_SCROLL = 7

/**
 * The height the settlement dialog's item list is given for [itemCount] lines, in
 * pixels, or [ViewGroup.LayoutParams.WRAP_CONTENT] when the whole order fits.
 *
 * ## Why a fixed number of rows and not a fraction of the screen
 *
 * Everything that takes the money - the pay tiles, the tendered box, Confirm - sits
 * BELOW this list and none of it can shrink. Left to wrap, a thirty-line QSR ticket made
 * the dialog half again as tall as the display and pushed the buttons off the bottom, so
 * there was no way to settle the order or to leave the dialog. [MaxHeightScrollView] is
 * no help here either: its cap is a fraction of the screen, which is right when the
 * scrolling part is most of a dialog and wrong when it is the top third of one.
 *
 * Seven rows is about what a counter ticket runs to, so the common case is the whole
 * order visible and no scrolling at all. Font scale is pinned by `FixedFontScale`, so a
 * row is a known height and this does not drift.
 *
 * Top-level, and internal, so the layout test can drive the rule the dialog actually
 * uses. The first version of that test re-implemented the filling, applied no cap at
 * all, and reported a dialog two and a half screens tall while the real one was fine - a
 * test measuring its own mistake.
 */
internal fun quickPayListHeight(itemCount: Int, density: Float): Int =
    if (itemCount > QP_LIST_ROWS_BEFORE_SCROLL) {
        (QP_LIST_ROW_DP * QP_LIST_ROWS_BEFORE_SCROLL * density).toInt()
    } else {
        ViewGroup.LayoutParams.WRAP_CONTENT
    }

/**
 * Restaurant "Sale" screen — an Orders workspace (order list + live order detail
 * + summary). Opened in place of the grocery POS billing when Mode = Restaurant.
 *
 * This is the design pass: the layout is populated with representative
 * placeholder data. The data and actions are wired in a follow-up.
 */
class RestaurantOrdersFragment : Fragment(), TitledScreen {

    override val screenTitle = "Sale"

    // One line in an order's cart (backed by td_running_order_items).
    private data class CartItem(
        val productId: Long, val name: String, var qty: Double, var rate: Double,
        var dbItemId: Long = 0, var kotQty: Double = 0.0,
        val cgstRate: Double = 0.0, val sgstRate: Double = 0.0,
        /**
         * The product's VAT rate, off the master.
         *
         * A restaurant cart used to carry GST alone, so a VAT-rated dish arrived at
         * the bill rated at nothing and was charged nothing - see BillPricing, which
         * charges whatever rates the line actually has.
         */
        val vatRate: Double = 0.0,
        /**
         * The product's own discount, snapshotted when the line was added - Tax
         * Settings' item-wise discount. Snapshotted for the same reason the rates
         * beside it are: a table sits open across a price change, and the bill has to
         * be the one that was sold.
         */
        val discValue: Double = 0.0,
        /** "A" for a flat amount, otherwise a percentage; null when there is none. */
        val discType: String? = null,
        /** The product's IGST rate - the inter-state shape of GST, never set alongside cgstRate/sgstRate. */
        val igstRate: Double = 0.0
    ) {
        /** Quantity not yet sent to the kitchen. */
        val pending: Double get() = (qty - kotQty).coerceAtLeast(0.0)
    }

    private data class OrderCard(
        // phone is a var: a take-away's customer is attached as the order is started,
        // and an empty token that gets reused takes the next customer's number.
        // section is a var for the same reason id is: Transfer can move a table order
        // to another section - see performSectionTransfer.
        val dbId: Long, var id: String, val type: String, var section: String, var phone: String,
        val time: String, var amount: String, val cashier: String,
        var status: String, var selected: Boolean, var note: String = "",
        /**
         * Tables folded into this bill by a merge. A var because a merge adds to it
         * while the screen is open, and the name shown for the table has to follow.
         */
        var merged: List<String> = emptyList(),
        /**
         * The whole-bill discount typed against THIS table, and how it is read.
         *
         * On the order, not on the screen. A restaurant prints the bill and settles it
         * later, and other tables are served in between - so a discount held in one
         * field on the fragment was wiped by the next table opened, and the settlement
         * priced the bill without it while the guest held a slip that had it. Kept
         * here, and written through to the running order, the printed bill and the
         * settlement are computed from the same figure.
         */
        var discountValue: Double = 0.0,
        var discountMode: com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode =
            com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT,
        // Each order keeps its own cart, so switching tables shows its own items.
        val items: MutableList<CartItem> = mutableListOf()
    ) {
        val completed: Boolean get() = status.equals("COMPLETED", ignoreCase = true)

        /**
         * Parked by the counter, to be picked back up - see [STATUS_HOLD].
         *
         * A held order is a real running order and nothing about it is copied
         * anywhere: it keeps its token, its items, its discount and its customer, and
         * it is still a row in the database - so a held order survives the app being
         * killed, the battery dying, or the tablet being put down for an hour. It is
         * simply not counted among the ACTIVE orders while it waits, which is the only
         * thing the status changes.
         */
        val held: Boolean get() = status.equals(STATUS_HOLD, ignoreCase = true)

        /** A counter order settled at the counter - "Print & Settlement" in one press. */
        val takeAway: Boolean get() = type.equals(TYPE_TAKE_AWAY, ignoreCase = true)

        /**
         * Quick service: rung up at the counter like a take-away, billed and settled
         * like a table.
         *
         * Between the two rather than beside them. It has no table, so everything about
         * seating, KOTs and table actions folds away as it does for a take-away - but
         * it is not paid where it is rung up either: the bill is printed, then
         * Settlement opens the checkout page, which is the grocery till's flow.
         */
        val qsr: Boolean get() = type.equals(TYPE_QSR, ignoreCase = true)

        /**
         * Whether this order has NO TABLE - a take-away token or a QSR one.
         *
         * The question nearly every "is it a take-away?" test was really asking. They
         * were written when a take-away was the only order without a table, so the type
         * and the absence of a table were the same fact; QSR splits them, and a check
         * left naming the type would put a table label, a Transfer and a floor status
         * on a counter order.
         */
        val counter: Boolean get() = takeAway || qsr

        /** How [discountMode] is stored - "A" for a flat amount, else a percentage. */
        val discountType: String?
            get() = when {
                discountValue <= 0.0 -> null
                discountMode == com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT -> "A"
                else -> "P"
            }
    }

    // Running orders — loaded from / persisted to the database (survive restarts).
    private val orders = mutableListOf<OrderCard>()

    /**
     * Set only while the Mobile Reports server uses this screen off-screen - see
     * [headlessBilledTables] and [headlessSettle]. Null on the till's own screen.
     */
    private var headlessContext: Context? = null

    /**
     * The context the settlement path reads the database through: the screen's own,
     * or the server's when run off-screen, where requireContext() would throw.
     */
    private val dataContext: Context get() = headlessContext ?: requireContext()

    private val roDao by lazy { com.example.synergic_pos_offline.database.RunningOrderDao(dataContext) }
    private val stockDao by lazy { com.example.synergic_pos_offline.database.StockDao(dataContext) }

    /** Whether stock is tracked, as of the last catalogue read. Gates the ceiling below. */
    private var stockTrackingOn = false

    /**
     * The shop's own product names for the master's current language, read once per
     * catalogue load - see [RegionalName.map]. Empty in English, or wherever nothing
     * has been written, in which case [RegionalName.forScreen] falls back to the
     * usual on-screen respelling.
     */
    private var regionalNames: Map<String, String> = emptyMap()

    /**
     * The catalogue behind the Add Item grid, kept on the fragment so the stock
     * ceiling can be checked from the order rows too - a table restored from the
     * database has quantities to step up before that dialog has ever been opened.
     */
    private var allProducts: List<GridProduct> = emptyList()

    /**
     * Reads the catalogue off the main thread on first opening this screen - see
     * [loadProductsFromDbAsync]. Scoped to the view, not the fragment: a fresh one
     * is handed out in [onViewCreated], since the one from a previous view on this
     * same fragment instance was already shut down in [onDestroyView] and cannot
     * take more work - see grocery's own [PosBillingFragment.catalogExecutor] for
     * the crash that pattern otherwise causes.
     */
    private var productCatalogExecutor = Executors.newSingleThreadExecutor()

    /** Bumped on every [loadProductsFromDbAsync] call - a result for a generation
     *  other than the current one is a stale load a newer one has overtaken. */
    private var productCatalogGeneration = 0

    /**
     * What the catalogue in [allProducts] was read from - see [catalogueSignature].
     * Null until the first read lands. Kept on the fragment, not the view, so coming
     * back to this screen from the back stack can tell the menu is unchanged too.
     */
    private var catalogueSignatureRead: String? = null

    private val tableDao by lazy { com.example.synergic_pos_offline.database.TableDao(dataContext) }
    private val subTableDao by lazy { com.example.synergic_pos_offline.database.SubTableDao(dataContext) }
    private var suppressNoteWatcher = false   // guards programmatic note-field updates

    /**
     * Whether the note + tax breakdown are pulled up. Folded away to start with, so a
     * long order scrolls in the whole panel rather than a letterbox above the totals -
     * the figures those rows carry are all in the Total and on Settlement anyway.
     */
    private var summaryExpanded = false

    /** Whether Transfer/Merge/Split apply to the selected order (dine-in only). */
    private var dineInActionsEnabled = true

    /**
     * App Settings' Direct Add to Cart, read at [onResume]. Reading it per tap meant
     * re-parsing the settings JSON in the middle of the one interaction that has to
     * feel instant.
     */
    private var directAddToCart = false

    /**
     * App Settings' Table Shift / Table Merge / Table Split, read alongside
     * [directAddToCart] at [onResume].
     *
     * A shop that has switched one of these off does not do it at all - one room, one
     * bill per table - so the menu item stays greyed rather than working anyway. Read
     * here for the same reason as above: the only way they change is a trip to App
     * Settings, which comes back through onResume.
     */
    private var tableShiftOn = false
    private var tableMergeOn = false
    private var tableSplitOn = false

    private fun currentOrder(): OrderCard? = orders.firstOrNull { it.selected }
    private fun currentCart(): MutableList<CartItem>? = currentOrder()?.items

    /**
     * Whether [order] is the order on THIS table. Table codes restart at 1 in every
     * section, so a code on its own names one table per room - matching an order by
     * code alone picks up the AC room's table 1 while the operator is looking at the
     * non-AC room's. Section is part of a table's name everywhere it is compared.
     *
     * A blank [section] matches on code alone, for a store with no sections set up.
     */
    private fun sameTable(order: OrderCard, code: String, section: String): Boolean =
        order.id.equals(code, ignoreCase = true) &&
            (section.isBlank() || order.section.equals(section, ignoreCase = true))

    /**
     * The order a merged-away table is now billed on, or null when it is not merged.
     *
     * Merge leaves no order against the table itself - the items moved - and records
     * the code on the kept order's merged_tables instead, which is where this looks.
     */
    private fun orderMergedInto(code: String): OrderCard? = orders.firstOrNull { o ->
        runCatching { roDao.mergedTablesOf(o.dbId) }.getOrDefault(emptyList())
            .any { it.equals(code, ignoreCase = true) }
    }

    /**
     * What this order's table is CALLED once tables have been merged into it.
     *
     * A merged bill is not table 1 any more, it is tables 1 and 3 A - and the guests
     * are sitting at both. Naming it after the kept table alone left the other one
     * with nothing to say it was part of anything, so a waiter reading either the
     * panel or the order list could not tell that the two were one bill.
     *
     * The kept table comes first, because that is the one the bill is filed under
     * everywhere else - the KOT, the printed slip, Bill History.
     */
    private fun tableDisplayName(order: OrderCard): String =
        if (order.merged.isEmpty()) order.id
        else (listOf(order.id) + order.merged).joinToString(" + ")

    /**
     * Whether this table has actually sent food to the kitchen.
     *
     * True once a KOT has gone out and what it covered is still on the bill. The cart
     * carries no zero-quantity lines - those are removals waiting for a cancellation
     * ticket, and are filtered out as the order loads - so a line holding a `kot_qty`
     * here is a line the kitchen is cooking right now.
     *
     * The moment this turns true is the hinge the two table actions turn on, in
     * opposite directions: Merge opens ([onMerge]) and Split closes ([onSplit]).
     */
    private fun kotSent(order: OrderCard): Boolean = order.items.any { it.kotQty > 0.0 }

    /** The active order on one table, or null when it is free. */
    private fun orderFor(code: String, section: String): OrderCard? =
        orders.firstOrNull { sameTable(it, code, section) }

    /** Reloads the running orders (and their items) from the database into [orders]. */
    private fun loadRunningOrders() {
        orders.clear()
        roDao.allRunning().forEach { ro ->
            val card = OrderCard(
                dbId = ro.id, id = ro.tableCode, type = ro.orderType, section = ro.section,
                phone = ro.phone, time = ro.time, amount = "₹ ${money(0.0)}",
                cashier = ro.cashier, status = ro.status, selected = false, note = ro.note,
                merged = ro.mergedTables,
                discountValue = ro.discount,
                discountMode = if (ro.discountType.equals("A", ignoreCase = true))
                    com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT
                else com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT
            )
            // qty 0 lines are removed items awaiting a cancellation KOT — hide from the cart.
            roDao.itemsFor(ro.id).filter { it.qty > 0.0 }.forEach { ri ->
                card.items.add(CartItem(ri.productId, ri.name, ri.qty, ri.rate, ri.id, ri.kotQty, ri.cgstRate, ri.sgstRate, ri.vatRate, ri.discValue, ri.discType, ri.igstRate))
            }
            card.amount = "₹ ${money(payableTotal(computeBill(card).total))}"
            orders.add(card)
        }
    }

    /** Reloads one order's items from the database (after a DB mutation). */
    private fun reloadItems(order: OrderCard) {
        order.items.clear()
        roDao.itemsFor(order.dbId).filter { it.qty > 0.0 }.forEach { ri ->
            order.items.add(CartItem(ri.productId, ri.name, ri.qty, ri.rate, ri.id, ri.kotQty, ri.cgstRate, ri.sgstRate, ri.vatRate, ri.discValue, ri.discType, ri.igstRate))
        }
    }

    private val sectionDao by lazy { com.example.synergic_pos_offline.database.SectionDao(dataContext) }

    /** A bill breakdown computed from per-product GST plus the section's service charge. */
    private data class BillBreakdown(
        val subtotal: Double, val service: Double, val cgst: Double, val sgst: Double, val total: Double,
        /** VAT, where a line carries a VAT rate - see CartMath. */
        val vat: Double = 0.0,
        /** IGST - the inter-state shape of GST, never charged alongside CGST/SGST on the same line. */
        val igst: Double = 0.0,
        /** What tax was charged on, once any pre-tax discount came off. */
        val taxable: Double = 0.0,
        /**
         * The discount this order's lines are actually PRICED against - the bill-wise
         * figure typed on the cart page, or the sum of the lines' own under item-wise
         * discount, ALWAYS against the lines' raw pre-tax base. This is what a caller
         * spreads per line with (see the per-line figure sent alongside it at each
         * call site) - never what gets shown or written as the bill's headline
         * discount; see [discountDisplay] for that.
         */
        val discount: Double = 0.0,
        /**
         * What the customer was actually discounted, in listed-price terms - one
         * number, correct under item-wise or bill-wise and either tax position (see
         * [CartMath.Totals.discount]). This is what is shown on the panel AND what is
         * written to the bill, per bill as `tot_discount_amount` - so the screen, the
         * printed slip and every report that reads that column agree on one figure.
         * NOT what a line is priced against - see [discount] for that; the two used
         * to be conflated, which is why the printed DISCOUNT line and this panel's
         * own figure could disagree for a post-tax item-wise discount.
         */
        val discountDisplay: Double = discount,
        /** How that discount was entered, for the record written to the bill. */
        val discountIsPercent: Boolean = true,
        /**
         * The percentage this discount COMES TO, derived from the amount - what the
         * bill stores in `tot_discount_percentage` for reports to read.
         *
         * NOT what the slip prints beside DISCOUNT. That is [discountRateGiven]: a
         * discount entered as a flat figure still has a percentage, and printing it
         * would state a rate the shop never quoted.
         */
        val discountPercent: Double = 0.0,
        /**
         * The rate the operator actually TYPED, or 0 where they typed an amount -
         * the slip's "DISCOUNT @5%" and nothing else.
         *
         * Zero under item-wise too: that discount belongs to the lines, each with its
         * own rate, so the bill has no single one to show.
         */
        val discountRateGiven: Double = 0.0,
        /**
         * The shop's own extra charges for this order - see the Extra Charges master.
         *
         * Held on the breakdown rather than worked out again wherever it is printed,
         * so the panel, the slip and the saved bill all quote one set of figures.
         */
        val charges: List<com.example.synergic_pos_offline.database.ChargeDao.Applied> = emptyList()
    ) {
        /** What [charges] adds to the order. */
        val chargesTotal: Double get() = charges.sumOf { it.amount }

        /** [charges]' own Parcel Charge share, for the bill's own column - see
         *  ChargeDao.Kind.PARCEL. */
        val parcelChargeTotal: Double get() =
            charges.filter { it.kind == com.example.synergic_pos_offline.database.ChargeDao.Kind.PARCEL }
                .sumOf { it.amount }
    }

    /**
     * Flat service-charge amount (₹) for a section, from the Section master.
     *
     * Held per section for as long as the screen is open: the totals are recomputed on
     * every tap of the menu, and a rate that changes about once a year does not need a
     * query behind each one.
     */
    private val serviceRates = mutableMapOf<String, Double>()
    private fun serviceRateFor(sectionName: String): Double =
        serviceRates.getOrPut(sectionName) { sectionDao.serviceChargeForName(sectionName) }

    /**
     * Bills each line by its own CGST/SGST rate — honouring the store Tax Settings
     * (GST on/off, inclusive vs exclusive) via the same [BillPricing] the saved bill
     * uses — and adds the section's service charge as a flat rupee amount. For an
     * inclusive regime the tax is already within the rate, so it isn't added again.
     */
    /**
     * One order's bill, priced with that order's OWN discount.
     *
     * The overload every caller should use. The primitive below used to read the
     * discount off two fields on the fragment, which made a table's total depend on
     * whatever was in the box at the moment it was worked out - so the active-orders
     * list priced every card with the selected table's discount, and the settlement
     * priced a billed table with whatever had been typed since.
     */
    private fun computeBill(order: OrderCard?): BillBreakdown = computeBill(
        items = order?.items ?: emptyList(),
        serviceChargeAmt = serviceRateFor(order?.section.orEmpty()),
        orderType = order?.type,
        discount = order?.discountValue ?: 0.0,
        discountMode = order?.discountMode
            ?: com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT
    )

    private fun computeBill(
        items: List<CartItem>,
        serviceChargeAmt: Double,
        orderType: String? = null,
        discount: Double = 0.0,
        discountMode: com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode =
            com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT
    ): BillBreakdown {
        val lines = items.map { it.toMathLine() }
        val subtotal = com.example.synergic_pos_offline.utils.CartMath.subtotal(lines)
        // Flat section service charge, applied only to a non-empty order.
        val service = if (subtotal > 0.0) serviceChargeAmt else 0.0
        // The shop's extra charges, on the ITEM LINES before tax - the same base and
        // the same rule the grocery till uses, so a 5% charge on 300 of food is 15
        // whichever screen rang it up. Worked out on the gross subtotal, not on the
        // service charge, which is itself an addition rather than something sold.
        //
        // Filtered by applicability against this order's own mode - see
        // ChargeDao.Applicability. A charge ticked for nothing never comes back here.
        val chargeOrderType = chargeModeOf(orderType)
        if (chargeCache.size > 256) chargeCache.clear()
        val charges = chargeCache.getOrPut(subtotal to chargeOrderType) {
            runCatching {
                com.example.synergic_pos_offline.database.ChargeDao(dataContext).amountsOn(subtotal, chargeOrderType)
            }.getOrDefault(emptyList())
        }
        // THE WHOLE CALCULATION, in the one place that does it - see CartMath, which
        // is the grocery till's arithmetic restated so both modules bill alike.
        //
        // It replaces a sum that could only ever do one of the eight cases: it priced
        // every line with discountAmount = 0, then added tax unless the till was
        // inclusive. Nothing here knew about a discount at all, so item-wise
        // discounts configured on the products were ignored, a bill-wise discount had
        // nowhere to be entered, and the pre-tax/post-tax choice changed nothing.
        val totals = com.example.synergic_pos_offline.utils.CartMath.totals(
            lines = lines,
            cfg = cartConfig(),
            mode = discountMode,
            value = discount,
            service = service,
            charges = charges
        )
        return BillBreakdown(
            subtotal = totals.subtotal,
            service = totals.service,
            cgst = totals.cgst,
            sgst = totals.sgst,
            total = totals.total,
            vat = totals.vat,
            igst = totals.igst,
            taxable = totals.taxable,
            // Under item-wise this is what the lines' own discounts came to, always
            // against their raw pre-tax base - matching the per-line discountAmount
            // sent to checkout/the slip below, so a post-tax bill's stored total
            // still equals the sum of what each line stored, and the receipt does
            // not gross the same discount up twice (once per line, again here).
            // Under bill-wise it is [CartMath.Totals.billWiseDiscount] - not
            // totals.discount, which is a different (listed) denomination for a
            // post-tax bill-wise discount and would spread the wrong figure.
            discount = if (itemwiseDiscountActive) itemwiseDiscountTotal(lines) else totals.billWiseDiscount,
            // The customer-facing figure, correct under every combination already -
            // see CartMath.Totals.discount - so nothing further to branch on here.
            discountDisplay = totals.discount,
            discountIsPercent = discountMode == com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT,
            discountPercent = com.example.synergic_pos_offline.utils.CartMath
                .discountPercent(lines, cartConfig(), totals.discount),
            discountRateGiven =
                if (!itemwiseDiscountActive &&
                    discountMode == com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT
                ) discount else 0.0,
            charges = charges
        )
    }

    /**
     * An order type as [ChargeDao.amountsOn] names it.
     *
     * QSR IS ITS OWN MODE HERE, and was briefly folded into TAKEAWAY - both are counter
     * orders, so at the time the two were interchangeable. They are not: a shop that
     * puts a packing charge on take-away parcels and not on a quick-service tray needs
     * the two told apart, and the charge master now asks about all three separately.
     * Folding them meant a QSR bill quietly carried whatever the counter was charged.
     */
    private fun chargeModeOf(orderType: String?): String = when {
        orderType?.equals(TYPE_TAKE_AWAY, ignoreCase = true) == true -> "TAKEAWAY"
        orderType?.equals(TYPE_QSR, ignoreCase = true) == true -> "QSR"
        else -> "DINE_IN"
    }

    /** This cart line, in the shape the calculation takes it. */
    private fun CartItem.toMathLine() = com.example.synergic_pos_offline.utils.CartMath.Line(
        qty = qty, rate = rate,
        cgstRate = cgstRate, sgstRate = sgstRate, vatRate = vatRate, igstRate = igstRate,
        discValue = discValue, discType = discType
    )

    /** Tax Settings as the calculation needs them. */
    private fun cartConfig() = com.example.synergic_pos_offline.utils.CartMath.Config(
        taxEnabled = taxEnabled,
        inclusive = taxInclusive,
        discountPreTax = discountPreTax,
        itemwiseDiscount = itemwiseDiscountActive,
        billwiseDiscount = billwiseDiscountActive
    )

    /**
     * What the lines' own item-wise discounts come to for STORAGE/SPREADING - the sum
     * of each line's own [CartMath.lineDiscount], always against its raw pre-tax base,
     * the same shape [BillDao] stores against the line and a GST bill reports a
     * discount in. Used for BOTH tax positions: whichever position is active, the
     * per-line stored `discount_amount` is always this raw figure - only the
     * CUSTOMER-FACING total ([CartMath.Totals.discount], via [BillBreakdown.discountDisplay])
     * differs between the two.
     *
     * NOT the gap between the full taxed line and what it actually sells for. Under a
     * pre-tax discount that gap is bigger than the discount itself by the tax the
     * discount also saved - 10% off a 240.00 line at 5% GST sells for 5.34 less than
     * the discount alone would suggest (216.00 taxed vs. 228.00 taxed), so reading the
     * discount back that way reports 112.34 for a bill where 107.00 was actually
     * configured and charged. [CartMath.lineDiscount] is exact regardless, since it is
     * the pre-tax figure everything else - the taxable value, the tax, the row sent to
     * checkout - is already built from.
     */
    private fun itemwiseDiscountTotal(lines: List<com.example.synergic_pos_offline.utils.CartMath.Line>): Double {
        val cfg = cartConfig()
        val sub = com.example.synergic_pos_offline.utils.CartMath.subtotal(lines)
        return com.example.synergic_pos_offline.utils.BillRounding.toPaise(
            lines.sumOf { com.example.synergic_pos_offline.utils.CartMath.lineDiscount(it, cfg, sub, 0.0) }
        )
    }

    /**
     * Bill Settings' Round Off switch - the one and only say in whether a restaurant
     * bill rounds. On, every payable total is rounded to the whole rupee regardless
     * of what is in the order; off, the exact taxed total stands. Read once per visit
     * (cleared in onResume) rather than on every tap - Bill Settings is its own
     * screen, so a setting changed mid-shift still takes effect on the next bill.
     */
    private var roundOffCache: Boolean? = null
    private fun roundOffOn(): Boolean = roundOffCache ?: runCatching {
        com.example.synergic_pos_offline.database.BillSettingsDao(dataContext).load().roundOff
    }.getOrDefault(false).also { roundOffCache = it }

    /**
     * The charges worked out per (items total, order mode) - the active-orders list
     * prices every open table on each redraw, and the charge master does not change
     * while this screen is up. Cleared in onResume.
     */
    private val chargeCache =
        HashMap<Pair<Double, String>, List<com.example.synergic_pos_offline.database.ChargeDao.Applied>>()

    /** [total] as the customer actually pays - see [roundOffOn]. */
    private fun payableTotal(total: Double): Double =
        if (roundOffOn()) BillRounding.payable(total) else BillRounding.toPaise(total)

    /** The adjustment [payableTotal] applied to reach the rounded figure - 0 when off. */
    private fun roundOffAmount(total: Double): Double =
        if (roundOffOn()) BillRounding.roundOff(total) else 0.0

    // Tax configuration, resolved the same way the grocery billing screen does.
    private val taxSettings by lazy { TaxSettingsDao(dataContext).load() }
    private val discountPreTax by lazy { taxSettings.discountPosition == TaxSettingsDao.DiscountPosition.PRE_TAX }
    private val itemwiseDiscountActive by lazy {
        taxSettings.discountEnabled && taxSettings.discountType == TaxSettingsDao.DiscountType.ITEM_WISE
    }

    /**
     * Whether the cart takes a whole-bill discount - Tax Settings' Discount on and set
     * to Bill wise. Mutually exclusive with [itemwiseDiscountActive]: a product's own
     * discount and a figure typed against the bill are two answers to one question.
     */
    private val billwiseDiscountActive by lazy {
        taxSettings.discountEnabled && taxSettings.discountType == TaxSettingsDao.DiscountType.BILL_WISE
    }

    /**
     * Guards the discount box while it is being filled in from the order.
     *
     * The box writes what is typed in it straight onto the order, so filling it from
     * that same order fires the watcher and writes the value back over itself - and
     * the radio pair's listener goes further and CLEARS the box when the mode is set.
     * Selecting a table with 5% on it would have wiped the 5%. Same guard, same
     * reason, as [suppressNoteWatcher].
     */
    private var suppressDiscountWatcher = false
    /** Whether tax is switched on at all. Which of GST/VAT a product carries is not
     *  a store-wide choice any more - see [GstCalculator.regimeOf]. */
    private val taxEnabled by lazy { taxSettings.taxEnabled }
    private val taxInclusive by lazy { taxSettings.taxMode == TaxSettingsDao.GstMode.INCLUSIVE }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_restaurant_orders, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // A fresh executor for this view - see [productCatalogExecutor]. The one
        // from a previous view on this same fragment instance, if any, was already
        // shut down in onDestroyView and cannot take more work.
        productCatalogExecutor = Executors.newSingleThreadExecutor()
        val accent = ThemeManager.getThemeColor(requireContext())

        // Read off the main thread - see [loadProductsFromDbAsync]. Nothing below
        // this call reads [allProducts]: the floor plan and the order list are
        // built from [orders] alone, and every place that DOES read the catalogue
        // (Add Item, a barcode scan, stepping up a restored line's quantity
        // against its stock ceiling) is behind a tap that comes well after this
        // screen has already drawn, not before it.
        //
        // The grid and its tabs are drawn when the read lands - see
        // [onCatalogueLoaded]. [setupProductSection] below draws them from whatever is
        // already in hand, and no longer reads the catalogue itself.
        //
        // ONCE PER PAGE, NOT ONCE PER VIEW. Coming back from Checkout builds this view
        // again on the same fragment, which still holds the menu it read - so that is
        // drawn at once and only re-read if it has changed since (see
        // [reloadProductsIfChanged]). It used to re-read the whole catalogue on every
        // return, seconds of work on 5,000 products.
        //
        // AND ONCE PER LOGIN, NOT ONCE PER SCREEN. The header's Sale button opens a
        // brand-new screen every time, which used to mean the whole catalogue read
        // again from nothing. The catalogue last read this session is kept in [Shared]
        // and a new screen starts from it - checked, and the stock counts refreshed, in
        // the background (see [reloadProductsIfChanged], [refreshStockOnly]).
        catalogueReadThisView = true
        if (allProducts.isEmpty() || catalogueSignatureRead == null) Shared.take()?.let { held ->
            allProducts = held.products
            stockTrackingOn = held.stockTrackingOn
            regionalNames = held.regionalNames
            catalogueSignatureRead = held.signature
        }
        if (allProducts.isEmpty() || catalogueSignatureRead == null) {
            loadProductsFromDbAsync { onCatalogueLoaded?.invoke() }
        } else {
            view.post { if (isAdded) { reloadProductsIfChanged(); refreshStockOnly() } }
        }

        // The next token's lookup, done once now in the background so no mode switch
        // waits on it. Under Monthly or Continue token reset it is a pass over every
        // bill in the period - a lakh and more on a busy counter - and it used to run
        // on the first Take Away / QSR tap. After this, TokenNumberDao remembers it and
        // each switch only looks at bills written since. See TokenNumberDao.maxBillToken.
        val appCtx = requireContext().applicationContext
        productCatalogExecutor.execute {
            runCatching { com.example.synergic_pos_offline.database.TokenNumberDao(appCtx).nextSequence() }
        }

        loadRunningOrders()          // restore open tables from the database
        // A split left finished-with by an earlier session is given back here, before
        // the screen is drawn from it - otherwise a table stuck as 1 A and 1 B survives
        // every restart until the floor plan happens to be opened. See
        // [collapseFinishedSplits].
        collapseFinishedSplits()
        populateOrders(view, accent)
        clearDetail(view)
        watchCartHeight(view)

        // The order-type segment fills the selected side (handled by a state list).
        val segOrderType =
            view.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.segOrderType)
        // Choose Table is a dine-in action: a take-away order has no table to pick, so
        // the button stays disabled for as long as the segment sits on Take Away. Hung
        // off the segment rather than off the order, so it holds however the type was
        // set - the Take Away button, a take-away order selected from the list, or a
        // restored one.
        segOrderType.addOnButtonCheckedListener { _, checkedId, isChecked ->
            // Neither counter mode has a table to pick.
            if (isChecked) setChooseTableEnabled(
                view, checkedId != R.id.btnTakeAway && checkedId != R.id.btnQsr
            )
        }
        segOrderType.check(R.id.btnDineIn)
        // ...and then drop whichever modes this restaurant does not serve, which moves
        // that selection off Dine In in a place that has no tables. No order is open on
        // this paint, so nothing is kept back and the bar shows the settings exactly.
        applyEnabledModes(segOrderType, R.id.btnDineIn, R.id.btnTakeAway, R.id.btnQsr)

        // Take Away needs no table — tapping it opens a take-away order: if one is
        // already active, just select it (no duplicate token); otherwise start a new one.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnTakeAway)
            .setOnClickListener { openTakeAway() }
        // QSR needs no table either - tapping it opens a QSR order the same way.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnQsr)
            .setOnClickListener { openCounterOrder(TYPE_QSR) }
        // Park the counter order, and the list of what is parked - QSR only, and only
        // raised on the panel for a QSR order. See [onQsrHold].
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnQsrHold)
            .setOnClickListener { onQsrHold() }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnQsrHeld)
            .setOnClickListener { showQsrHeldDialog() }
        // Dine In switches the segment and opens the floor plan.
        //
        // The two halves of this control now answer the same way. Take Away above
        // needs no table, so tapping it opens the order itself; Dine In DOES need a
        // table, so tapping it opens the picker to choose one - rather than quietly
        // selecting whichever dine-in order happened to be open, which is what it used
        // to do and which answered a question nobody had asked. A waiter reaching for
        // Dine In is starting to serve a table, and the first thing they need is the
        // floor.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnDineIn).setOnClickListener {
            view.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.segOrderType)
                .check(R.id.btnDineIn)
            showChooseTableDialog()
        }

        // Order note: persist per-order as it's typed (guarded against programmatic sets).
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderNote)
            .addTextChangedListener {
                if (suppressNoteWatcher) return@addTextChangedListener
                val o = currentOrder() ?: return@addTextChangedListener
                if (o.completed) return@addTextChangedListener   // billed order is locked
                o.note = it?.toString().orEmpty()
                roDao.setNote(o.dbId, o.note)
            }

        // No New Order button any more - Choose Table below starts a dine-in order and
        // Take Away starts its own, which is both kinds. [showNewOrderDialog] is what
        // it opened and is kept for now, unreferenced, in case that modal is wanted
        // back on a control somewhere else.

        // Choose Table → table-picker grid (sections as tabs, tables as cards).
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnChooseTable).setOnClickListener {
            showChooseTableDialog()
        }
        setChooseTableEnabled(
            view,
            segOrderType.checkedButtonId != R.id.btnTakeAway &&
                segOrderType.checkedButtonId != R.id.btnQsr
        )

        // More → the whole order in a roomy popup, since this panel is narrow.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnMoreItems)
            .setOnClickListener { showOrderItemsDialog() }

        setUpDiscountBox(view)

        // The note + tax rows fold away and pull back up.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleSummary)
            .setOnClickListener { setSummaryExpanded(view, !summaryExpanded) }
        setSummaryExpanded(view, summaryExpanded, animate = false)

        // The active-order list slides in over the menu and back off it.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleOrders)
            .setOnClickListener { setOrdersPanelOpen(!ordersPanelOpen) }
        view.findViewById<View>(R.id.vOrdersScrim).setOnClickListener { setOrdersPanelOpen(false) }
        // Starts closed - the menu covers the page until the list is asked for. Posted
        // so the panel has been measured and its own width is what it slides by.
        view.findViewById<View>(R.id.panelOrders).post {
            if (isAdded) setOrdersPanelOpen(ordersPanelOpen, animate = false)
        }

        // The menu sits on the page itself - see setupProductSection - so there is no
        // Add Item button to open a grid in a popup.
        setupProductSection(view)

        // Print KOT → resolve the kitchen printer, then cut a ticket for the new items.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPrintKot).setOnClickListener {
            // No Take Away refusal here any more. It used to turn one away with "KOT
            // prints on payment", which was true when payment cut the ticket itself -
            // that was removed, and this refusal outlived it, leaving take-away with
            // an enabled button that answered every press by declining. A take-away
            // has food to cook and sends its ticket like any other order.
            val order = currentOrder() ?: return@setOnClickListener toast("Select an order first")
            if (order.completed) return@setOnClickListener toast("Order already billed")
            if (!roDao.hasPendingKot(order.dbId)) {
                toast("No new or cancelled items to send to kitchen"); return@setOnClickListener
            }
            resolveKotPrinterThenPrint(order)
        }

        // Add / Edit Customer → attach somebody to the open take-away token.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAddCustomer)
            .setOnClickListener { onAddCustomer() }

        // Table Actions → Transfer, Merge, Split and Cancel Order, behind one control.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnTableActions)
            .setOnClickListener { showTableActionsMenu(it) }

        // Bill & Print → print the bill on the default BILL printer (or choose one), then lock the table.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPrint).setOnClickListener {
            val order = currentOrder() ?: return@setOnClickListener toast("Select a table order first")
            when {
                order.items.isEmpty() -> toast("Add items before printing the bill")
                order.completed -> toast("Table already billed")
                // Belt and braces behind the greying in [setBillPrintEnabled], and it
                // asks the same question that does. Only a TABLE reaches here - both
                // counter modes hide this button - so the KOT rule holds with no
                // exception to carve out.
                !kotSent(order) ->
                    toast("Send the KOT first — the bill goes to the table after the kitchen has the order")
                else -> resolveBillPrinterThenPrint(order)
            }
        }

        // When checkout confirms payment, settle the table: save the bill and close it
        // (in the DB too). No receipt is printed here - see [settlePaidOrder].
        parentFragmentManager.setFragmentResultListener(
            RestaurantCheckoutFragment.RESULT_PAID, viewLifecycleOwner
        ) { _, bundle ->
            // The running order's own id, not its table code: two sections can both
            // have a table 1, and settling one must not settle the other's bill.
            val paidId = bundle.getLong(RestaurantCheckoutFragment.ARG_ORDER_ID, -1L)
            // Resolve the order first — settlePaidOrder removes it from the list, so a
            // second lookup afterwards would find nothing and the bill would never save
            // or print.
            val order = orders.firstOrNull { it.dbId == paidId } ?: return@setFragmentResultListener
            // The account a credit settlement was billed to - named on the checkout
            // screen, since a table usually has no customer until it is put on credit.
            bundle.getString(RestaurantCheckoutFragment.ARG_CUSTOMER_PHONE)
                ?.takeIf { it.isNotBlank() }
                ?.let { attachCustomer(order, it) }
            // NO STOCK IS MOVED HERE. It used to be, on the grounds that "Restaurant
            // checkout does not write a bill" - which stopped being true when
            // settlePaidOrder started persisting one. The result was every restaurant
            // sale deducted TWICE, once from here against the table label and once
            // from BillDao against the bill number, so selling one took two off the
            // shelf. The device's own movement rows showed the pair, a second apart,
            // for the same product and quantity.
            //
            // BillDao.createBill is the right place and the only place: it deducts
            // inside the bill's own transaction, so the sale and the stock it moved
            // land together or not at all - which this call, running before and
            // outside that transaction, could never promise.
            val payMethod = bundle.getString(RestaurantCheckoutFragment.ARG_PAY_METHOD).orEmpty()
            val tendered = bundle.getDouble(RestaurantCheckoutFragment.ARG_TENDERED, 0.0)
            // A part-paid settlement, if the checkout screen took one: the modes it was
            // split across and what each took. Empty on an ordinary one-mode payment,
            // which settles exactly as it always has.
            val splitModes = bundle.getStringArray(RestaurantCheckoutFragment.ARG_SPLIT_MODES)
                ?.toList().orEmpty()
            val splitAmounts = bundle.getDoubleArray(RestaurantCheckoutFragment.ARG_SPLIT_AMOUNTS)
                ?.toList().orEmpty()
            // Persists the bill (with the payment mode), closes & frees the table(s)
            // and refreshes the list. Nothing is printed.
            settlePaidOrder(order, payMethod, tendered, splitModes.zip(splitAmounts))
            // Grid product counts have moved after the sale - only they are re-read,
            // not the whole menu. See [refreshStockOnly].
            refreshStockOnly()
        }

        // Bill & Pay → restaurant checkout with the selected order's items.
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPay).setOnClickListener {
            val order = orders.firstOrNull { it.selected }
            when {
                order == null -> toast("Select a table order first")
                order.items.isEmpty() -> toast("Add items before billing")
                // A COUNTER ORDER IS SETTLED WHERE IT WAS RUNG UP, not on a screen of
                // its own - take-away and QSR alike. One press prints and settles, so
                // the customer is standing there paying as it happens; listing the
                // order back to them is a page to get past on the way to taking the
                // money, and it costs the counter the order it was working on and a
                // trip back.
                //
                // The checkout page below is for a TABLE, where the bill is read,
                // queried and argued over minutes before it is paid. QSR was routed
                // there at first, on the reasoning that it bills like the grocery till;
                // it does not, because nobody sits down. It is a counter.
                order.counter ->
                    showQuickPayment(order)
                else -> {
                    val names = ArrayList(order.items.map { it.name })
                    val qtys = order.items.map { it.qty }.toDoubleArray()
                    val rates = order.items.map { it.rate }.toDoubleArray()
                    val cgsts = order.items.map { it.cgstRate }.toDoubleArray()
                    val sgsts = order.items.map { it.sgstRate }.toDoubleArray()
                    val vats = order.items.map { it.vatRate }.toDoubleArray()
                    val igsts = order.items.map { it.igstRate }.toDoubleArray()
                    // Off the catalogue, same as buildBillDraft() - a cart line does not
                    // carry its own HSN or unit, the product it was sold from does.
                    val hsns = ArrayList(order.items.map { line ->
                        allProducts.firstOrNull { it.product.id == line.productId.toString() }
                            ?.product?.hsn.orEmpty()
                    })
                    // The unit of the RATE each line went on at - a section's Rate 2 may
                    // be a half plate where the default is a full one. See [unitForLine].
                    val units = ArrayList(order.items.map { line ->
                        unitForLine(line)
                    })
                    // The shop's own extra charges - Parcel Charge among them - worked
                    // out and filtered by this order's type right here, the same call
                    // the fold-out panel and the printed bill both use, so Checkout
                    // shows and charges exactly what they do.
                    // The one calculation, read once: its charges AND its discount both
                    // travel to the checkout so that screen shows the same money.
                    val b = computeBill(order)
                    val charges = b.charges
                    requireActivity().supportFragmentManager.beginTransaction()
                        .replace(
                            R.id.fragment_container,
                            RestaurantCheckoutFragment.newInstance(
                                order.dbId, order.id, order.section,
                                order.phone.ifBlank { "Walk-in" }, names, qtys, rates,
                                cgsts, sgsts, serviceRateFor(order.section),
                                taxEnabled = taxSettings.taxEnabled, inclusive = taxInclusive,
                                hsns = hsns, vats = vats,
                                units = units,
                                igsts = igsts,
                                chargeNames = ArrayList(charges.map { it.name }),
                                chargeAmounts = charges.map { it.amount }.toDoubleArray(),
                                chargeTypes = ArrayList(charges.map { it.type.name }),
                                // The rate behind a percentage charge, so Checkout can
                                // name it "Packing (5%)" the way the panel above does.
                                chargeValues = charges.map { it.value }.toDoubleArray(),
                                // Which kind of discount b.discount is. Under item-wise
                                // it is only the SUM of the line shares, already inside
                                // the lines, and Checkout must not take it off again.
                                itemwiseDiscount = itemwiseDiscountActive,
                                // What kind of order this is, rather than leaving the
                                // checkout to read it off the token code - QSR and
                                // Take Away share that sequence.
                                orderType = order.type,
                                // Tax Settings' discount, worked out ONCE here and
                                // carried across. The checkout used to price every
                                // line with no discount and a hard-coded post-tax
                                // flag, so a discounted table was quoted one total on
                                // the cart page and charged another at the till - and
                                // the pre-tax / post-tax choice did nothing on the
                                // screen the customer actually pays from.
                                discount = b.discount,
                                discountDisplay = b.discountDisplay,
                                discountRate = b.discountRateGiven,
                                lineDiscounts = order.items.map { line ->
                                    com.example.synergic_pos_offline.utils.CartMath.lineDiscount(
                                        line.toMathLine(), cartConfig(),
                                        com.example.synergic_pos_offline.utils.CartMath
                                            .subtotal(order.items.map { it.toMathLine() }),
                                        b.discount
                                    )
                                }.toDoubleArray(),
                                discountPreTax = discountPreTax,
                                // THE WHOLE CALCULATION, again - CGST/SGST/VAT and the
                                // final payable, pasted from this same b rather than
                                // re-priced on the checkout screen. That screen used
                                // to run every line back through BillPricing itself,
                                // and its own copy never learned about a post-tax
                                // item-wise discount's further deduction, so a table
                                // quoted 1067 here was asked to pay 1073 there - two
                                // additions of the one calculation, free to disagree
                                // the moment either gained a rule the other had not.
                                cgst = b.cgst,
                                sgst = b.sgst,
                                vat = b.vat,
                                igst = b.igst,
                                payableTotal = payableTotal(b.total),
                                roundOffAmount = roundOffAmount(b.total)
                            )
                        )
                        .addToBackStack(null)
                        .commit()
                }
            }
        }

        // MainActivity re-themes the whole tree on resume (by button name), which
        // would clobber our button styling — re-apply ours after that pass.
        view.post { if (isAdded) restyle(view, accent) }

        // Opening the sale screen asks which table first: that is the decision every
        // restaurant order starts with, so the picker comes up rather than waiting to
        // be asked for. Only on a fresh open - a rotation keeps whatever was on screen.
        if (savedInstanceState == null) {
            view.post { if (isAdded) showChooseTableDialog() }
        }

        // A table paid from the mobile app comes off this screen as it happens.
        com.example.synergic_pos_offline.lanreport.TableEvents.addListener(remoteTableListener)
    }

    override fun onResume() {
        super.onResume()
        // Connect to a Bluetooth bill printer now, while items are rung up, rather than
        // after Print is pressed - see ThermalPrinter.warmUp.
        com.example.synergic_pos_offline.utils.ThermalPrinter.warmUp(requireContext())
        // Bill Settings and the charge master are edited on their own screens, which
        // come back through here - so a change still lands on the next tap.
        roundOffCache = null
        chargeCache.clear()
        // Re-read once here rather than on every tap: the only way this changes is a
        // trip to App Settings, which comes back through onResume.
        directAddToCart =appSettingOn(com.example.synergic_pos_offline.database.AppSettingsDao.KEY_DIRECT_ADD_TO_CART)
        tableShiftOn = appSettingOn(com.example.synergic_pos_offline.database.AppSettingsDao.KEY_TABLE_SHIFT)
        tableMergeOn = appSettingOn(com.example.synergic_pos_offline.database.AppSettingsDao.KEY_TABLE_MERGE)
        tableSplitOn = appSettingOn(com.example.synergic_pos_offline.database.AppSettingsDao.KEY_TABLE_SPLIT)
        val accent = ThemeManager.getThemeColor(requireContext())
        view?.let { v -> v.post { if (isAdded) restyle(v, accent) } }
        // The menu is on the page now, so it has to be current whenever the page is:
        // a product edited, or stock moved by a settled bill, shows on the way back.
        //
        // LOADED ONCE, THEN ONLY WHEN IT CHANGED. A cheap fingerprint of the menu is
        // compared with the one it was read from, and the full read happens only if
        // they differ - see [reloadProductsIfChanged]. Every return used to re-read
        // the whole catalogue, which on 5,000 products is seconds of work behind the
        // next tap.
        //
        // Not on the resume that follows opening the screen: onViewCreated has just
        // started that read, and a second one here - synchronous, as it used to be -
        // was the few seconds the sale page took to appear, spent reading every
        // product and its photo on the thread the screen draws on.
        if (catalogueReadThisView) catalogueReadThisView = false
        else reloadProductsIfChanged()

        // The search box holds focus the moment this screen is reached, so a scan
        // is read the instant the operator turns to the menu rather than after a
        // tap to wake the field up first - see its own click/focus listeners for
        // why that focus stays silent rather than raising the keyboard.
        view?.post {
            if (isAdded) view?.findViewById<View>(R.id.etProductSearch)?.requestFocus()
        }
    }

    /**
     * One App Settings toggle ('A'), out of the login cache. Named by the DAO's own
     * key so the toggle that writes it and the screen that obeys it cannot drift onto
     * two spellings of the same setting.
     */
    private fun appSettingOn(key: String): Boolean =
        SettingsCache.value(requireContext(), "A", key) == "1"

    override fun onDestroyView() {
        com.example.synergic_pos_offline.lanreport.TableEvents.removeListener(remoteTableListener)
        livePickerRefresh = null
        // A ListPopupWindow is a window, not a child of this view: left showing, it
        // would float over whatever replaces this screen.
        suggestions?.release()
        suggestions = null
        suggestionsName?.release()
        suggestionsName = null
        // A load already queued or running has nothing left to apply its result
        // to; shutdownNow() drops what is queued and interrupts what is running
        // rather than leaving it to finish into a torn-down screen.
        productCatalogExecutor.shutdownNow()
        super.onDestroyView()
    }

    /** Called by MainActivity when the palette colour changes — recolour instantly. */
    fun onThemeChanged() {
        val v = view ?: return
        val accent = ThemeManager.getThemeColor(requireContext())
        v.post { if (isAdded) recolorAll(v, accent) }
    }

    /** Re-applies every accent that isn't handled by ThemeManager (cards, tabs, statuses). */
    private fun recolorAll(v: View, accent: Int) {
        populateOrders(v, accent)   // re-renders cards with the new accent + selection
        restyle(v, accent)
    }

    private fun restyle(view: View, accent: Int) {
        applyAccents(view, accent)
        styleSeg(view, accent)
        // The accent pass repaints these two by name, which is what a returning theme
        // pass does on every resume - so the lock is re-stated after it. Without this
        // a billed table came back from Settings or a rotation with both buttons lit
        // again, and the panel disagreed with the order.
        setBilledLock(view, billed = currentOrder()?.completed == true)
    }

    /**
     * The segment recolors by *checked state* via a ColorStateList, so toggling
     * Dine In / Take Away / QSR updates automatically and every side stays consistent.
     *
     * Walks the group's own children rather than a list of ids. Named one by one, a
     * segment added to the layout came out unpainted - white on white against its
     * neighbours - and the list here had to be remembered as a second place to edit.
     * The group knows what is in it; this asks it.
     */
    private fun styleSeg(view: View, accent: Int) {
        styleSeg(
            view.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
                R.id.segOrderType
            ) ?: return,
            accent
        )
    }

    /**
     * The same colouring, for any segmented group.
     *
     * Taken off the id so the table picker's own mode group is painted by this rather
     * than by a second copy of it - the picker is meant to read as the sales page it
     * opens from, and two definitions of "how a segment looks" is how that stops being
     * true after the next change to one of them.
     */
    private fun styleSeg(
        seg: com.google.android.material.button.MaterialButtonToggleGroup,
        accent: Int
    ) {
        val white = android.graphics.Color.WHITE
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)
        )
        val bg = ColorStateList(states, intArrayOf(accent, white))
        val text = ColorStateList(states, intArrayOf(white, accent))
        for (i in 0 until seg.childCount) {
            (seg.getChildAt(i) as? com.google.android.material.button.MaterialButton)?.apply {
                backgroundTintList = bg
                setTextColor(text)
                strokeColor = ColorStateList.valueOf(accent)
            }
        }
    }

    private fun populateOrders(root: View, accent: Int) {
        val list = root.findViewById<LinearLayout>(R.id.llOrderList)
        val inflater = LayoutInflater.from(requireContext())
        val soft = ColorUtils.setAlphaComponent(accent, 0x14)   // ~8% accent tint
        list.removeAllViews()

        // AN ORDER WITH NOTHING ON IT IS NOT AN ACTIVE ORDER - whatever kind it is.
        //
        // Nothing has been ordered and nothing is owed, so there is no work on it to
        // come back to. A dine-in table belongs on the floor plan until it has items,
        // where it has a tile of its own; a take-away token that was opened and never
        // used is simply a number nobody spent.
        //
        // This began as a rule for split parts alone, and the case that forced it was
        // theirs: settle one part and its untouched neighbour stayed behind reading
        // "5 B - Available", an entry in the active list for a table with no order on
        // it. Parts must survive settlement - closing them is what once erased live
        // tables - so the answer was never to close them but to stop calling them
        // active. That reasoning was never about splits. A table opened by a mistap
        // and a token opened for a customer who walked away leave exactly the same
        // thing behind, and the list filled with them.
        //
        // THE SELECTED ONE IS ALWAYS SHOWN. It is what the detail panel is pointed at
        // and what the next item will land on, so a list that leaves out the row being
        // worked on reads as if the pick had not registered. It drops off by itself the
        // moment the operator moves to another order - see [selectOrder], which
        // rebuilds this list - so an empty order is visible for exactly as long as
        // somebody is standing on it.
        // A HELD ORDER IS NOT AN ACTIVE ONE either, and for the same reason: nobody is
        // working on it. It was put down on purpose and is waiting under Held (n),
        // which is where the counter goes to find it - leaving it in the active list
        // as well would show one order in two places and make the active count read
        // as more work outstanding than there is.
        val shown = orders.filter { !it.held && (it.items.isNotEmpty() || it.selected) }

        // Active-orders count badge, and the same count on the button that slides the
        // list in - with the list closed that button is the only place it shows.
        root.findViewById<TextView>(R.id.tabActive).setTextColor(accent)
        root.findViewById<TextView>(R.id.badgeActive).apply {
            text = shown.size.toString(); backgroundTintList = ColorStateList.valueOf(accent)
        }
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleOrders)?.text =
            if (shown.isEmpty()) "Active Orders" else "Active Orders (${shown.size})"

        // Empty state: no orders yet.
        val emptyView = root.findViewById<TextView>(R.id.tvNoOrders)
        emptyView?.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE

        shown.forEach { o ->
            val card = inflater.inflate(R.layout.item_order_card, list, false)
                    as com.google.android.material.card.MaterialCardView
            val counter = o.counter
            card.findViewById<TextView>(R.id.tvOrderId).apply {
                text = if (counter) o.id.replace("TA-", "Token #") else tableDisplayName(o)
                setTextColor(accent)
            }
            card.findViewById<TextView>(R.id.tvOrderType).text = o.type
            card.findViewById<TextView>(R.id.tvOrderGuests).text =
                if (counter) "—" else o.section.ifBlank { "—" }
            card.findViewById<TextView>(R.id.tvOrderTime).apply { text = o.time; setTextColor(accent) }
            card.findViewById<TextView>(R.id.tvOrderCashier).text = o.cashier
            card.findViewById<TextView>(R.id.tvOrderAmount).text = o.amount
            card.findViewById<TextView>(R.id.tvOrderStatus).apply {
                text = orderStatusLabel(o)
                setTextColor(accent)
                backgroundTintList = ColorStateList.valueOf(soft)
            }
            if (o.selected) {
                card.setCardBackgroundColor(soft)
                card.strokeColor = accent
                card.strokeWidth = (card.resources.displayMetrics.density * 1.5f).toInt()
            } else {
                card.setCardBackgroundColor(android.graphics.Color.WHITE)
                card.strokeWidth = 0
            }
            card.setOnClickListener { selectOrder(o) }
            card.tag = o.dbId          // so its total can be patched without a rebuild
            list.addView(card)
        }
    }

    /**
     * How far along an order is, in the words the Active Orders cards use.
     *
     * [STATUS_AVAILABLE] is the odd one: an empty split sub-table reads as Available
     * until it gets items - it is a seat of a split nobody has used yet, not an order
     * in progress.
     *
     * One definition because it is now read in two places - the cards on the sales
     * screen and the summary panel in the Choose Table popup - and two orders of the
     * same shop showing different words for the same state is exactly what that panel
     * was added to avoid.
     */
    private fun orderStatusLabel(order: OrderCard): String = when {
        order.completed -> "Completed • Billed"
        order.id.contains(" ") && order.items.isEmpty() -> STATUS_AVAILABLE
        else -> "In Progress"
    }

    /** Marks [order] active, repaints the list, and loads its own cart into the detail panel. */
    /**
     * The segment button that stands for an order [type].
     *
     * One definition for the two places that light the segment from an order - showing
     * one, and creating one. Written out twice they drifted the moment a third type
     * arrived: a QSR order restored from the list would have lit Dine In, and the
     * screen would then have offered it a table.
     *
     * Dine In is the fallback rather than a case of its own, so an order carrying some
     * older or unknown type still lands somewhere rather than leaving the segment on
     * whatever was last lit.
     */
    private fun segmentFor(type: String): Int = when {
        type.equals(TYPE_TAKE_AWAY, ignoreCase = true) -> R.id.btnTakeAway
        type.equals(TYPE_QSR, ignoreCase = true) -> R.id.btnQsr
        else -> R.id.btnDineIn
    }

    /**
     * Shows only the ways this restaurant actually serves - App Settings' Restaurant
     * Mode card.
     *
     * Applied to both segments that offer the choice: the one on this page, and the
     * band across the top of the table picker. They ask the same question, so a place
     * that has turned its counter off must not still be offered QSR in the picker.
     *
     * ## A mode with an order OPEN in it is never hidden
     *
     * A button stays if the currently selected order is of that type, whatever the
     * setting says. Switching Take Away off while a take-away order is running would
     * otherwise take its own segment button off the screen, and with it the way back to
     * an order with money on it. The setting decides what can be STARTED; it does not
     * reach back and strand what is already open. The button goes as soon as the
     * operator moves off that order, which is the moment it stops being needed.
     *
     * The test is the selected ORDER, deliberately, and not the lit button: the segment
     * is checked programmatically for defaults too, and reading that made a default
     * look like a running order on the first paint.
     *
     * ## One mode left is not a choice
     *
     * With a single way of serving there is nothing for a segment of one to ask, so the
     * whole group goes. Its checked state stays correct underneath - everything else on
     * this screen reads `checkedButtonId` to decide what an order is - so hiding it
     * changes what is shown and nothing about what happens.
     */
    private fun applyEnabledModes(
        group: com.google.android.material.button.MaterialButtonToggleGroup,
        dineInId: Int,
        takeAwayId: Int,
        qsrId: Int
    ) {
        val s = com.example.synergic_pos_offline.database.AppSettingsDao(requireContext()).load()

        // THE ORDER ON SCREEN, not the button that happens to be lit.
        //
        // This used to keep whichever button was CHECKED, which is wrong on the one
        // paint that matters most: onViewCreated checks Dine In and then calls this, so
        // "checked" was a default nobody had chosen, and a counter-only shop opened
        // showing Dine In beside QSR. The exception is for an order that is genuinely
        // open - there is no such order on the first paint - so it asks the order list,
        // which is the thing it was always about.
        val openType = orders.firstOrNull { it.selected }?.type
        val keepId = when {
            openType == null -> View.NO_ID
            openType.equals(TYPE_TAKE_AWAY, ignoreCase = true) -> takeAwayId
            openType.equals(TYPE_QSR, ignoreCase = true) -> qsrId
            else -> dineInId
        }

        // Ordered, so "the first one still on" below is Dine In, then Take Away, then
        // QSR - the order the segment reads in.
        val allowed = linkedMapOf(
            dineInId to s.modeDineIn,
            takeAwayId to s.modeTakeaway,
            qsrId to s.modeQsr
        )
        val onScreen = allowed.keys.filter { allowed[it] == true || it == keepId }
        allowed.keys.forEach { id ->
            group.findViewById<View>(id)?.visibility =
                if (id in onScreen) View.VISIBLE else View.GONE
        }
        // Whatever is checked has to be something the operator can see. After a mode is
        // switched off that leaves the group pointing at a hidden button, and the screen
        // would go on acting on a mode that is no longer on the bar.
        if (group.checkedButtonId !in onScreen) onScreen.firstOrNull()?.let { group.check(it) }
        // Counted over what is actually on screen rather than over the settings: a kept
        // running-order button is a second choice on the segment, and the control has to
        // stay up to offer the way back off it.
        group.visibility = if (onScreen.size > 1) View.VISIBLE else View.GONE
    }

    private fun selectOrder(order: OrderCard) {
        orders.forEach { it.selected = (it === order) }
        val root = view ?: return
        // Reflect the selected order's type on the top segment (programmatic check
        // doesn't fire the Take Away click listener, so it won't open a new order).
        root.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.segOrderType).let { seg ->
            seg.check(segmentFor(order.type))
            // Re-applied after the check. The order's own type may be one the shop has
            // since switched off, and that mode's button has to come back while this
            // order is the one on screen - which it can, because the selected flag was
            // set on the line above. See applyEnabledModes.
            applyEnabledModes(seg, R.id.btnDineIn, R.id.btnTakeAway, R.id.btnQsr)
        }
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        showOrderDetail(order)
        renderCart()   // show this table's own items + totals
        // The table has been chosen, so the list slides back off and hands the page
        // to the menu - which is what the operator wants next.
        setOrdersPanelOpen(false)
    }

    /** Updates the detail-panel header for the given order. */
    private fun showOrderDetail(order: OrderCard) {
        val root = view ?: return
        // The menu is priced at THIS order's section's rate - see [sectionPriced].
        applySectionPricing(order)
        showDiscountFor(order)
        val accent = ThemeManager.getThemeColor(requireContext())
        val counter = order.counter
        // A counter order has no table - show it as what it is, not "Table: …".
        root.findViewById<TextView>(R.id.tvDetailTableLabel).visibility = if (counter) View.GONE else View.VISIBLE
        root.findViewById<TextView>(R.id.tvDetailTable).apply {
            text = if (counter) order.type else tableDisplayName(order); setTextColor(accent)
        }
        root.findViewById<TextView>(R.id.tvDetailCustomer).text = order.phone.ifBlank { "Walk-in" }
        // HOW AN ORDER GETS A CUSTOMER, and it is optional. Beside the tag it edits,
        // because reading "Walk-in" is what prompts the change.
        //
        // Every order type - dine-in, take-away and QSR. A table is still identified by
        // its table, but the guest at it may want the bill in their name, or to put it
        // on their credit account, and the bill, settlement and ledger all read the
        // order's phone whatever its type.
        //
        // One button, two states. "Add Customer" while the tag reads Walk-in, "Edit"
        // once somebody is on the order, so a number taken down wrongly at the counter
        // can be corrected instead of the order having to be cancelled.
        //
        // GENERAL SETTINGS' CUSTOMER INFO DOES NOT GATE THIS, and briefly did.
        //
        // That setting belongs to the grocery till, where it decides whether the sale
        // screen stops to ask for a customer before a bill. Nothing here stops to ask:
        // this button is the only route, and pressing it is already the operator
        // saying they want one. Reading the setting only meant a counter that had
        // switched off the grocery prompt found the restaurant's button missing too,
        // with nothing on either screen connecting the two.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAddCustomer)
            .apply {
                visibility = View.VISIBLE
                val none = order.phone.isBlank()
                text = if (none) "Add Customer" else "Edit"
                setIconResource(if (none) R.drawable.ic_plus else R.drawable.ic_edit)
            }
        // TAKE AWAY HAS ONE BUTTON, NOT TWO. A table is billed and paid as two acts,
        // minutes apart: the bill goes out, the guests read it, and they settle when
        // they are ready - so Print Bill and Settlement are two controls because they
        // happen at two moments. At a counter they are one moment. The customer is
        // standing there paying, and the slip they are handed is the receipt for the
        // payment just taken, so asking the counter to press two buttons in a row is
        // asking it to split an act that is not divided.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPrint)
            .visibility = if (counter) View.GONE else View.VISIBLE
        // QSR HAS ONE BUTTON, and it is Print & Settlement.
        //
        // Quick service is rung up and handed over across the same counter. There is no
        // ticket to send ahead to a kitchen standing at that counter, so Print KOT has
        // nothing to do; and the slip handed over IS the receipt for the money just
        // taken, so a separate Print Bill would print the same bill twice - once
        // unpaid, once as part of settling.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPrintKot)
            .visibility = if (order.qsr) View.GONE else View.VISIBLE
        // HOLD BELONGS TO QSR, and takes the row the two prints just vacated.
        //
        // Quick service is the one mode where a customer can stall mid-order - they
        // change their mind at the counter, or step aside to find their money - with a
        // queue behind them and nothing to park the order ON. Dine-in has the table and
        // take-away has the token: both are already a place to leave an order and come
        // back to it. QSR is rung up and settled in one go, so without this the counter
        // has to either hold the queue or lose what was typed.
        val qsrHold = order.qsr && !order.completed
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnQsrHold)
            .visibility = if (qsrHold) View.VISIBLE else View.GONE
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnQsrHeld).apply {
            visibility = if (qsrHold) View.VISIBLE else View.GONE
            // The count is on the button because it is the only place it shows - there
            // is no badge for it, and a counter needs to know something is waiting
            // without opening the list to find out.
            text = "Held (${heldQsrOrders().size})"
        }
        root.findViewById<TextView>(R.id.tvDetailGuests).text =
            if (counter) order.id.replace("TA-", "Token #")
            else if (order.section.isNotBlank()) "${order.section}  ·  ${order.type}" else order.type
        root.findViewById<TextView>(R.id.tvDetailOrderTime).text =
            "Order Time: ${order.time.ifBlank { "—" }}"
        setNoteField(root, order.note)
        // Take Away has no table to transfer, merge or split; those fold away. It does
        // have food to cook, so Print KOT stays available - see setDineInActionsEnabled.
        setDineInActionsEnabled(root, !order.counter)
        // After the type rule, so a billed order stays locked whatever type it is.
        setBilledLock(root, order.completed)
    }

    /**
     * Folds the note and the tax breakdown away, or pulls them back up to the full
     * height the panel used to have. The items list above is the view that flexes, so
     * whatever this releases goes straight to it.
     */
    private fun setSummaryExpanded(root: View, expanded: Boolean, animate: Boolean = true) {
        summaryExpanded = expanded
        val detail = root.findViewById<LinearLayout>(R.id.llSummaryDetail)
        if (animate) {
            // Lays the change out in one pass with the items list growing into it,
            // rather than the panel jumping.
            android.transition.TransitionManager.beginDelayedTransition(
                detail.parent as ViewGroup,
                android.transition.AutoTransition().apply { duration = 160 }
            )
        }
        detail.visibility = if (expanded) View.VISIBLE else View.GONE
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleSummary).apply {
            text = if (expanded) "Hide note & tax details" else "Note & tax details"
            setIconResource(if (expanded) R.drawable.ic_expand_more else R.drawable.ic_expand_less)
        }
        // The handle carries the Total only while the fold is shut. Open, the full
        // Total row is showing a few lines below it, and the same number twice - one
        // above the other - reads as two figures to reconcile rather than one to read.
        root.findViewById<TextView>(R.id.tvTotalBar).visibility =
            if (expanded) View.GONE else View.VISIBLE
    }

    /**
     * The table's occasional actions, on one menu rather than four more buttons in a
     * row that already carries the order's own. Each item is greyed the same way its
     * button was, so what cannot be done still shows itself rather than disappearing.
     *
     * Three things can grey one: the order (Take Away has no table to do any of this
     * to), App Settings, where a shop switches off the ones it does not work by, and -
     * for Merge alone - whether the kitchen has been told about this table yet.
     */
    private fun showTableActionsMenu(anchor: View) {
        val menu = android.widget.PopupMenu(requireContext(), anchor)
        // The KOT turns these two opposite ways, and Transfer not at all.
        //
        // Merge WAITS for it: it joins what the kitchen is already cooking, so there is
        // nothing to join until the ticket has gone - see [onMerge].
        //
        // Split is CLOSED by it: it breaks one table into sub-tables that each get
        // their own bill, and once a KOT has gone out the kitchen is cooking against
        // one order that the items cannot be dealt back out of - see [onSplit].
        //
        // Transfer is unaffected either way. Moving a party to another table changes
        // where they sit, not what was ordered or who is billed for it, and is wanted
        // just as often after the food is on its way as before.
        val sentToKitchen = currentOrder()?.let { kotSent(it) } == true

        // A GREYED ROW SAYS WHY, ON THE LABEL.
        //
        // A disabled menu item cannot be tapped, so the refusals written in [onMerge]
        // and [onSplit] never reach the operator from this menu - a waiter sees grey
        // and no reason, and reports the button as broken. The reason is four words
        // and fits where they are already looking.
        //
        // Only when the KOT is the thing blocking it. Take Away, or a setting switched
        // off in App Settings, is a different refusal and one the operator already has
        // the context for; captioning those with a KOT they cannot print would send
        // them to the kitchen over a rule about tables.
        val mergeBlockedByKot = dineInActionsEnabled && tableMergeOn && !sentToKitchen
        val splitBlockedByKot = dineInActionsEnabled && tableSplitOn && sentToKitchen

        menu.menu.add(0, MENU_TRANSFER, 0, "Transfer").isEnabled = dineInActionsEnabled && tableShiftOn
        menu.menu.add(
            0, MENU_MERGE, 1, if (mergeBlockedByKot) "Merge (print KOT first)" else "Merge"
        ).isEnabled = dineInActionsEnabled && tableMergeOn && sentToKitchen
        menu.menu.add(
            0, MENU_SPLIT, 2, if (splitBlockedByKot) "Split (KOT already sent)" else "Split"
        ).isEnabled = dineInActionsEnabled && tableSplitOn && !sentToKitchen
        // Lettered in red: it throws the order away, and it is the one item on here
        // that cannot be undone.
        menu.menu.add(0, MENU_CANCEL, 3, android.text.SpannableString("Cancel Order").apply {
            setSpan(
                android.text.style.ForegroundColorSpan(0xFFD93025.toInt()),
                0, length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        })
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_TRANSFER -> onTransfer()
                MENU_MERGE -> onMerge()
                MENU_SPLIT -> onSplit()
                MENU_CANCEL -> onCancelOrder()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        menu.show()
    }

    /**
     * Puts a customer on the open take-away token, or changes the one on it.
     *
     * The counter could only be asked for a customer at two moments: as the token was
     * opened, where Skip is offered because a queue does not wait for an address, and
     * again at the bill, where it is insisted on. Between those two there was nowhere
     * to put a name - a customer who gave their number after ordering had to be held
     * in the operator's head until the bill, and one whose number was taken down wrong
     * could not be corrected at all.
     *
     * The same prompt either way, so the counter answers one form wherever it is
     * reached from. It is the customer master's own picker, so an existing customer is
     * looked up rather than re-typed, and a new one is created once.
     */
    private fun onAddCustomer() {
        val order = currentOrder() ?: return toast("Select an order first")
        // A printed bill already carries the customer it was printed with. Changing it
        // now would leave the slip in the customer's hand naming somebody else.
        if (order.completed) return toast("Order already billed — the customer cannot be changed")

        val none = order.phone.isBlank()
        com.example.synergic_pos_offline.utils.CustomerPrompt.showDetails(
            context = requireContext(),
            title = if (none) "Customer details" else "Change customer",
            positiveText = "Save",
            // No skip: this form was ASKED for. Skip is offered where the prompt
            // interrupts something - the order being started - and here it is the
            // errand itself, so backing out is the back press, which lands on nothing.
            showSkip = false,
            // Edit opens on the customer already on the order, so the form arrives
            // filled in - their number, and their name and address off the master.
            phone = order.phone,
            onPicked = { c ->
                // Kept on the running order, not just in memory: the bill is written
                // from the order, reprints read it back, and the number has to survive
                // the screen being left and come back with the order.
                order.phone = c.phone
                roDao.setPhone(order.dbId, c.phone)
                showOrderDetail(order)          // the tag and this button's label follow
                toast(if (c.phone.isBlank()) "Customer removed" else "Customer saved")
            }
        )
    }

    /** Transfer: move this order to another available table, in its own section or another. */
    private fun onTransfer() {
        if (!tableShiftOn) return toast("Table Shift is switched off in App Settings")
        val order = currentOrder() ?: return toast("Select a table order first")
        if (order.counter)
            return toast("Not available for a counter order")
        if (order.completed) return toast("Table already billed — cannot transfer")
        showTransferDialog(order)
    }

    /**
     * Merge: fold other tables of this room into the selected table's bill.
     *
     * Guarded the way Transfer and Split are, and for the same reason - the dialog now
     * opens with the selected table already in it, so what can be merged FROM has to
     * be settled before it opens rather than discovered inside it.
     *
     * ## Why the KOT comes first
     *
     * A merge is the answer to a question the guests ask at the END of a meal: two
     * tables that have been eating separately want one bill. That only happens once
     * both have ordered and the kitchen has been cooking for both - table 1 sends its
     * KOT, table 2 sends its KOT, and the merge comes when the bill is asked for.
     *
     * Before a KOT there is nothing of the table in the kitchen, and a merge at that
     * point is nearly always a mis-tap: a waiter part-way through keying table 2's
     * order folds it into table 1 and the two orders become one that nobody meant to
     * join, with no way back but re-keying it. Waiting for the KOT costs a real merge
     * nothing - the ticket goes to the kitchen first in every restaurant - and takes
     * the accident off the table.
     */
    private fun onMerge() {
        if (!tableMergeOn) return toast("Table Merge is switched off in App Settings")
        val order = currentOrder() ?: return toast("Select a table order first")
        if (order.counter)
            return toast("Not available for a counter order")
        if (order.completed) return toast("Table already billed — cannot merge")
        if (!kotSent(order))
            return toast("Print this table's KOT first — merge joins tables the kitchen is already cooking for")
        showMergeDialog()
    }

    /**
     * Split: break the selected table into sub-tables (101 A, 101 B, …).
     *
     * ## Why the KOT closes this
     *
     * A split has to happen before the order does. The first part keeps this order's
     * items and the rest start empty, so splitting is only meaningful while there is
     * still a decision to make about who is ordering what.
     *
     * Once a KOT has gone out that decision has been made and acted on: the kitchen is
     * cooking against one order, and the items on it cannot be dealt back out to
     * separate bills without the tickets and the bills disagreeing about what was
     * ordered for whom. The first part would silently inherit everything the kitchen
     * was told, and the other parts would open empty beside a table that had already
     * eaten - which is not a split of the bill, it is a copy of it.
     *
     * So the window is: split first, then order, then send. A table that needs
     * separate bills after the food is away is a job for Settlement, not for this.
     */
    private fun onSplit() {
        if (!tableSplitOn) return toast("Table Split is switched off in App Settings")
        val order = currentOrder() ?: return toast("Select a table order first")
        if (order.counter)
            return toast("Not available for a counter order")
        if (order.completed) return toast("Table already billed — cannot split")
        if (order.id.contains(" ")) return toast("This is already a split sub-table")
        if (kotSent(order))
            return toast("KOT already sent — split this table before its order goes to the kitchen")
        showSplitDialog(order)
    }

    /**
     * Cancel Order: clear the selected active table (removes the order + items). Only
     * allowed before any KOT is sent, or once all sent items are cancelled.
     */
    private fun onCancelOrder() {
        val order = currentOrder() ?: return toast("Select an order first")
        if (roDao.hasSentActiveItems(order.dbId)) {
            return toast("Can't cancel — items already sent to kitchen. Remove them (and Print KOT to cancel) first.")
        }
        val label = if (order.counter)
            "${order.type} ${order.id.replace("TA-", "Token #")}" else "Table ${order.id}"
        // An empty split part is not an order being thrown away - it is a seat of a
        // split nobody used, and cancelling it is how the operator gives that seat
        // back. Asking "remove all its items?" about a part with no items reads as a
        // warning about losing something, when the opposite is true.
        val emptyPart = order.id.contains(" ") && order.items.isEmpty()
        com.example.synergic_pos_offline.utils.DialogUtils.showConfirm(
            requireContext(),
            title = if (emptyPart) "Remove this part?" else "Clear this order?",
            message = if (emptyPart)
                "Give up $label? It has no items. The table goes back to whole once its last part is removed."
            else "Remove $label and all its items? This can't be undone.",
            positiveText = if (emptyPart) "Remove" else "Clear",
            destructive = true
        ) { clearActiveOrder(order) }
    }

    /**
     * Switches to Take Away and puts an order on screen: the one already running if
     * there is one, a new token if there is not.
     *
     * Reused by the Take Away button and by closing the table picker without choosing
     * a table - see [showChooseTableDialog]. One definition, so the two cannot drift
     * into starting a second token for a counter that already has one open.
     */
    private fun openTakeAway() = openCounterOrder(TYPE_TAKE_AWAY)

    /**
     * Opens whichever counter order this restaurant actually serves, or none.
     *
     * For the paths that reach a counter order WITHOUT the operator naming its type -
     * dismissing the table picker having declined a table. Take Away is preferred
     * because that is what that path has always opened; QSR stands in where the shop
     * runs a quick-service counter instead; and a dine-in-only place gets nothing,
     * because there is no counter for the order to belong to.
     */
    private fun fallbackCounterOrder() {
        val s = com.example.synergic_pos_offline.database.AppSettingsDao(requireContext()).load()
        when {
            s.modeTakeaway -> openCounterOrder(TYPE_TAKE_AWAY)
            s.modeQsr -> openCounterOrder(TYPE_QSR)
        }
    }

    /**
     * Opens a counter order of [type] - a take-away token or a QSR one.
     *
     * The two start identically: no table to choose, no customer to ask for, a token
     * cut from the shop's own numbering, and an empty one reused rather than piled on.
     * Where they part is at the other end - how they are billed and settled - so they
     * share this and differ in [setBillPrintEnabled] and [setSettlementEnabled] rather
     * than in two copies of the same opening.
     */
    /**
     * [announce] is false when the order is started by tapping a dish - see
     * [startCounterOrderForItem] - where the dish landing on it says more than a toast.
     */
    private fun openCounterOrder(type: String, announce: Boolean = true) {
        val root = view ?: return
        root.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.segOrderType)
            .check(segmentFor(type))
        // NO CUSTOMER PROMPT. The order starts, and the customer is added afterwards
        // if there is one - see [onAddCustomer], the Add Customer button beside the
        // token on the panel.
        //
        // A form used to stand between Take Away and the order, with Skip on it. That
        // is the wrong way round for a counter: most orders have no customer to record,
        // so the usual answer was Skip, and a question whose usual answer is "no" is a
        // tap charged to every order to catch the few that say yes. Asking afterwards
        // costs nothing on the orders that have nobody, and the ones that do can be
        // filled in while the food is being made rather than with a queue waiting.
        //
        // An EMPTY order OF THIS TYPE already open is reused rather than adding a
        // second token beside it - tapping Take Away twice should not leave a trail of
        // TA-1, TA-2, TA-3 with nothing on any of them. One with items on it is a real
        // order being served and is left alone.
        //
        // Matched on the type as well as on being empty, so an untouched take-away is
        // not quietly handed back when QSR was asked for. They are different modes with
        // different buttons at the far end, and reusing across them would put an order
        // in front of the operator that bills the other way.
        // A HELD order is never reused, whatever is on it. It was parked deliberately
        // and is waiting to be picked back up by name; handing it back as "a fresh
        // order" would put someone else's items in front of the next customer.
        val reusable = orders.firstOrNull {
            it.type.equals(type, ignoreCase = true) && !it.completed && !it.held &&
                it.items.isEmpty()
        }
        if (reusable != null) {
            // RENUMBERED to whatever Token Numbering says now.
            //
            // An empty token that is reused kept whatever code it was cut with, so
            // a counter that changed the start number, the prefix or the reset
            // period saw the old token again and nothing appear to happen. The
            // number is worked out fresh here, with this order left out of the
            // count so it is not compared against itself and climbing on every
            // look. Unchanged settings therefore produce the same code and the
            // token sits still, which is the point of reusing it.
            val fresh = nextTakeAwayCode(excludeOrderId = reusable.dbId)
            if (!fresh.equals(reusable.id, ignoreCase = true)) {
                roDao.transferTable(reusable.dbId, fresh)
                reusable.id = fresh
            }
            // Its customer is left alone. A token reused is the same token, and
            // clearing whoever was put on it would undo an Add Customer done a moment
            // before by tapping the button that opened it.
            selectOrder(reusable)
        } else {
            openNewOrder(nextTakeAwayCode(), section = "", phone = "", type = type)
        }
        // ONE TOKEN SEQUENCE FOR BOTH counter modes - see [nextTakeAwayCode]. A shop
        // has one counter and one pile of tokens on it, so a QSR order and a take-away
        // sharing a number would be two customers holding the same slip. The numbering
        // counts every order, so the codes stay unique across the two.
        if (announce) toast(
            if (type.equals(TYPE_QSR, ignoreCase = true))
                "QSR order started — add items, then Print Bill"
            else "Take-away order started — add items, then Settlement"
        )
    }

    // ---- QSR hold ----------------------------------------------------------

    /**
     * Parks the open QSR order and opens a fresh one for the next customer.
     *
     * The counter case this is for: a customer stalls half way through ordering -
     * changes their mind, steps aside to find their money - with a queue behind them.
     * Dine-in can leave it on the table and take-away can leave it on the token, both
     * of which are already somewhere to put an order down. QSR is rung up and settled
     * in one press, so without this the counter either holds the queue or throws away
     * what was typed.
     *
     * NOTHING IS COPIED. The order is already a row in `td_running_order` with its
     * items, its discount and its customer on it, so holding it is a change of status
     * and nothing more - which is why a held order survives the app being killed,
     * where the grocery till's held bills (kept in memory, see CheckoutSession) do not.
     *
     * An EMPTY order is refused. There is nothing on it to come back to, and it would
     * sit in the Held list as a token with no items - the same reasoning that keeps
     * empty orders out of the active list.
     */
    private fun onQsrHold() {
        val order = currentOrder() ?: return
        if (!order.qsr) return toast("Hold is for QSR orders")
        if (order.completed) return toast("Order already billed")
        if (order.items.isEmpty()) return toast("Nothing to hold - add items first")

        roDao.setStatus(order.dbId, STATUS_HOLD)
        order.status = STATUS_HOLD
        val token = order.id.replace("TA-", "Token #")
        // Straight into the next customer, the way the grocery till's Hold clears the
        // cart and starts a new sale. The held order drops out of the active list on
        // this rebuild, since it is no longer the selected one.
        openCounterOrder(TYPE_QSR)
        toast("$token put on hold")
    }

    /** The parked QSR orders - what Held (n) counts and lists. */
    private fun heldQsrOrders(): List<OrderCard> = orders.filter { it.qsr && it.held }

    /**
     * The parked orders, listed by token; picking one puts it back on the screen.
     *
     * Deliberately the same shape as the grocery till's held-bills picker - token,
     * what is on it, when it was parked, what it comes to - so an operator who works
     * both modes reads one list.
     */
    private fun showQsrHeldDialog() {
        val held = heldQsrOrders()
        if (held.isEmpty()) return toast("No QSR orders on hold")

        val items = held.map { o ->
            com.example.synergic_pos_offline.utils.DialogUtils.ListItem(
                title = o.id.replace("TA-", "Token #"),
                subtitle = listOfNotNull(
                    "${o.items.size} item(s)",
                    o.phone.takeIf { it.isNotBlank() },
                    "held ${o.time}"
                ).joinToString(" - "),
                trailing = "₹ ${money(payableTotal(computeBill(o).total))}"
            )
        }
        com.example.synergic_pos_offline.utils.DialogUtils.showList(
            requireContext(),
            title = "Held QSR Orders",
            items = items,
            subtitle = "Tap an order to bring it back"
        ) { index -> held.getOrNull(index)?.let { resumeQsrHeld(it) } }
    }

    /**
     * Brings a held order back to the counter.
     *
     * No confirmation, unlike the grocery till's restore. There it has to ask, because
     * restoring REPLACES whatever is in the cart and the parked sale is the only copy
     * of itself. Here the order on screen is its own running order and is not touched:
     * bringing this one forward leaves it exactly where it was, so there is nothing to
     * warn about and nothing to undo.
     */
    private fun resumeQsrHeld(order: OrderCard) {
        roDao.setStatus(order.dbId, "RUNNING")
        order.status = "RUNNING"
        selectOrder(order)
        toast("${order.id.replace("TA-", "Token #")} restored")
    }

    /**
     * Fills the Choose Table popup's right-hand panel: what is already running on the
     * floor, and what it comes to.
     *
     * READ ONLY, deliberately. Nothing in it is tappable - an order is opened from the
     * Active Orders list behind this popup, and a row that looks like a control but
     * answers to nothing is worse than plain text. It is here to be glanced at while a
     * table is being chosen, which is the moment the question "what is already out
     * there, and for how much" actually comes up. Reading it used to mean closing the
     * picker and going back to the list this popup covers.
     *
     * Built from [orders], the list the screen behind is already holding, and priced
     * through the same [computeBill]/[payableTotal] pair the order panel and the bill
     * itself use - so a figure here and the same figure anywhere else cannot disagree.
     *
     * What counts as active is what the Active Orders list counts, down to the same
     * filter and the same status words - see [orderStatusLabel]. An empty order is a
     * token nobody has spent and a held one is deliberately put aside; a BILLED one is
     * still a table sitting there owing the money on it, so it stays.
     */
    private fun fillActiveSummary(root: View, accent: Int) {
        val rows = root.findViewById<LinearLayout>(R.id.llActiveSummaryRows) ?: return
        val empty = root.findViewById<TextView>(R.id.tvActiveSummaryEmpty)
        val count = root.findViewById<TextView>(R.id.tvActiveSummaryCount)
        val total = root.findViewById<TextView>(R.id.tvActiveSummaryTotal)
        val scroller = rows.parent as? View

        // THE SAME ORDERS THE ACTIVE ORDERS LIST SHOWS - see [refreshOrders], which
        // filters the cards on the screen behind this popup exactly this way.
        //
        // A BILLED order is included, and deliberately. Its slip has been printed but
        // it has not been settled - settlement is what deletes the running order - so
        // it is a table still sitting there owing the money on it, which is precisely
        // what this panel is for. It was excluded before, and a table that had asked
        // for its bill dropped out of the summary while still occupying the floor.
        //
        // A HELD order stays out: it was put aside on purpose and is waiting under
        // Held, not standing on the floor.
        val active = orders.filter { it.items.isNotEmpty() && !it.held }
        rows.removeAllViews()
        count.text = active.size.toString()
        count.backgroundTintList = ColorStateList.valueOf(accent)

        // The panel shows EITHER its rows or its empty note, never a scroller of
        // nothing above a line that says there is nothing.
        scroller?.visibility = if (active.isEmpty()) View.GONE else View.VISIBLE
        empty?.visibility = if (active.isEmpty()) View.VISIBLE else View.GONE

        var sum = 0.0
        active.forEach { order ->
            val amount = payableTotal(computeBill(order).total)
            sum += amount
            rows.addView(activeSummaryRow(order, amount, accent, summaryStatus(order)))
        }
        total.text = "₹ ${money(sum)}"
        total.setTextColor(accent)
    }

    /**
     * How many tables are free, taken and waiting to be paid - read with the same
     * [lookOf] the grid paints its cards with, so these three numbers can never name
     * a state the legend under the grid does not.
     *
     * Every table in the building, not just the room the chips currently show: the
     * count sits beside the choice of order kind, made before a room is picked, so it
     * answers for the floor as a whole rather than for whichever room happens to be
     * showing when the picker opens.
     */
    private fun fillTableStatusCounts(root: View, tables: List<TableTile>) {
        val looks = tables.map { lookOf(it.status).label }
        root.findViewById<TextView>(R.id.tvCountAvailable)?.text =
            "${looks.count { it == "Available" }} Available"
        root.findViewById<TextView>(R.id.tvCountOccupied)?.text =
            "${looks.count { it == "Occupied" }} Occupied"
        root.findViewById<TextView>(R.id.tvCountBillPending)?.text =
            "${looks.count { it == "Bill Pending" }} Bill Pending"
    }

    /**
     * One line of the panel: which order, and what it stands at.
     *
     * The name on the left is the one the operator uses for it - a table with its
     * room, a token with its number - and the amount sits hard right, so a column of
     * them can be read down as figures rather than hunted for at the end of each
     * line. The order type goes underneath in small text: a take-away and a table can
     * both be "5" to look at, and the money means something different for each.
     */
    /**
     * The status to show against one row of the panel - or null to show none.
     *
     * ## Billed first, and in the list's own words
     *
     * Whether the bill has gone out is the thing worth knowing about an order on this
     * floor, so it is asked first and answered in exactly the words the Active Orders
     * cards use - [orderStatusLabel], shared with them. A shop should not have to
     * learn two vocabularies for one state because it read it on two screens.
     *
     * Both colours are the floor plan's OWN, not a palette of this panel's choosing:
     * blue for billed is Bill Pending's blue, and red for one still in progress is
     * Occupied's red - the same two the table's own card wears behind this popup.
     * A row here and the card it is reporting on were briefly two colours for one
     * fact (green here, red there), which is the mismatch this keys against instead.
     *
     * [STATUS_AVAILABLE] returns NULL rather than a label. It means an order with
     * nothing on it, and every row here has something on it - so the word could only
     * ever be wrong, and printing it would put a column of the same untrue thing down
     * the panel.
     *
     * ## The counter's own line
     *
     * A take-away or QSR ticket that has not been billed has no floor status to
     * report, so it says whether the kitchen has it - the thing that actually decides
     * what happens to it next. Spelled out rather than folded into the floor palette,
     * since it is not a floor status.
     */
    private fun summaryStatus(order: OrderCard): StatusLook? {
        val label = orderStatusLabel(order)
        return when {
            label == STATUS_AVAILABLE -> null
            order.completed -> StatusLook(label, 0xFF2563EB.toInt())
            order.counter && kotSent(order) -> StatusLook("Sent to kitchen", 0xFF2563EB.toInt())
            order.counter -> StatusLook("Not sent yet", 0xFFB45309.toInt())
            // Occupied's own red - see the note above on why this is no longer green.
            else -> StatusLook(label, 0xFFDC2626.toInt())
        }
    }

    private fun activeSummaryRow(
        order: OrderCard,
        amount: Double,
        accent: Int,
        /** Null where there is nothing worth saying - see [summaryStatus]. */
        status: StatusLook?
    ): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        // The strip IS the row's own floor colour, the same red/blue [lookOf] paints
        // the table's card with - so telling occupied from billed on this panel takes
        // one glance at the edge, the way it already does on the floor plan beside it.
        // Grey where there is no status to key it to (a counter order not yet sent
        // has its own amber/blue via [status], so this only falls back on the rare
        // row [summaryStatus] itself returns null for).
        val stripColor = status?.color ?: 0xFFB0B6BE.toInt()

        lateinit var details: LinearLayout
        lateinit var chevron: TextView

        val header = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            val ripple = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            background = androidx.core.content.ContextCompat.getDrawable(context, ripple.resourceId)
            setPadding(0, dp(9), dp(16), dp(9))
            addView(
                View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT)
                    setBackgroundColor(stripColor)
                }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12)
                    }
                    addView(
                        TextView(context).apply {
                            // The section too, for a dine-in row - a table's own
                            // number repeats across sections (every room has its own
                            // "1"), and this panel is read at a glance rather than
                            // tapped open to find out which "1" a figure belongs to.
                            text = if (order.counter) order.id.replace("TA-", "Token #")
                            else tableDisplayName(order).let {
                                if (order.section.isBlank()) it else "$it (${order.section})"
                            }
                            textSize = 16f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setTextColor(resources.getColor(R.color.text_main, null))
                        }
                    )
                    addView(
                        TextView(context).apply {
                            // Type and time: which kind of order, and how long it has
                            // been standing - the two things that decide whether a
                            // figure on this panel is worth walking over to.
                            text = listOfNotNull(order.type, order.time.takeIf { it.isNotBlank() })
                                .joinToString("  ·  ")
                            textSize = 12.5f
                            maxLines = 1
                            setTextColor(resources.getColor(R.color.text_secondary, null))
                        }
                    )
                }
            )
            // Amount over status, both hard right. The money is what the panel is
            // read for, so it takes the top line where the eye lands; the status sits
            // under it in the smaller type, as the type and time do on the left.
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = android.view.Gravity.END
                    addView(
                        TextView(context).apply {
                            text = "₹ ${money(amount)}"
                            textSize = 16f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            setTextColor(accent)
                        }
                    )
                    // Left off entirely rather than drawn blank: an empty line under
                    // the amount would leave that row taller than its neighbours for
                    // nothing.
                    if (status != null) {
                        addView(
                            TextView(context).apply {
                                text = status.label
                                textSize = 12.5f
                                maxLines = 1
                                // The status's own colour, keyed to the floor plan's -
                                // a row reading billed in the same blue as the card is
                                // one fact stated twice, not two to reconcile.
                                setTextColor(status.color)
                            }
                        )
                    }
                }
            )
            // What opens on a tap: this order's own items, priced the same plain
            // qty-x-rate way the cart panel behind this popup already totals a group
            // by (see renderCart) - a quick answer to "what is on this bill", without
            // leaving the picker to find the order and open it.
            addView(
                TextView(context).apply {
                    text = "▸"
                    textSize = 13f
                    setPadding(dp(10), 0, 0, 0)
                    setTextColor(resources.getColor(R.color.text_secondary, null))
                }.also { chevron = it }
            )
            setOnClickListener {
                val expand = details.visibility != View.VISIBLE
                details.visibility = if (expand) View.VISIBLE else View.GONE
                chevron.text = if (expand) "▾" else "▸"
            }
        }

        details = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(0xFFF0F2F5.toInt())
            setPadding(dp(16) + dp(4) + dp(12), dp(6), dp(16), dp(10))
            if (order.items.isEmpty()) {
                addView(
                    TextView(context).apply {
                        text = "No items yet"
                        textSize = 12.5f
                        setPadding(0, dp(4), 0, dp(4))
                        setTextColor(resources.getColor(R.color.text_secondary, null))
                    }
                )
            } else {
                order.items.forEach { item -> addView(activeSummaryItemRow(item)) }
            }
        }

        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(details)
        }
    }

    /** One product of an expanded [activeSummaryRow] - its name, quantity and
     *  subtotal, priced the same plain qty x rate way [renderCart] totals a group. */
    private fun activeSummaryItemRow(item: CartItem): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            addView(
                TextView(context).apply {
                    text = "${item.name}  ×${qtyText(item.qty)}"
                    textSize = 12.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(resources.getColor(R.color.text_main, null))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            addView(
                TextView(context).apply {
                    text = "₹ ${money(item.qty * item.rate)}"
                    textSize = 12.5f
                    setTextColor(resources.getColor(R.color.text_secondary, null))
                }
            )
        }
    }

    /** Choose Table, greyed out the same way the other dine-in-only actions are. */
    private fun setChooseTableEnabled(root: View, enabled: Boolean) {
        // Dine In off takes the button off the bar altogether, rather than greying it.
        // Greyed says "not now" - it is how this button already reports a counter order
        // selected, which IS a not-now, since moving to Dine In brings it back. A shop
        // with no table service is a never, and a permanently grey button is a control
        // the operator has to learn to stop reaching for.
        val servesDineIn = com.example.synergic_pos_offline.database.AppSettingsDao(requireContext())
            .load().modeDineIn
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnChooseTable).apply {
            visibility = if (servesDineIn) View.VISIBLE else View.GONE
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.4f
        }
    }

    /**
     * Enables/disables the dine-in-only actions - Transfer, Merge and Split, which are
     * items on the Table Actions menu and so are held as a flag until that menu is
     * built.
     *
     * Also un-greys Print KOT unconditionally, for the reason in the body.
     */
    private fun setDineInActionsEnabled(root: View, enabled: Boolean) {
        dineInActionsEnabled = enabled
        // PRINT KOT IS NOT ONE OF THEM, and used to be.
        //
        // Transfer, Merge and Split all act on a TABLE, so a take-away order has
        // nothing for them to do. A KOT is not about the table at all - it is the
        // kitchen's copy of what to cook - and a take-away has food to cook like any
        // other order. Disabling it left take-away with no way to reach the kitchen:
        // the ticket used to be cut for it at payment instead, which arrived after the
        // food was paid for and has since been removed.
        //
        // Left enabled for every order type. Whether there is anything to send is a
        // separate question, and the button answers it when pressed - "No new items to
        // send to kitchen" - rather than being greyed on a rule about tables.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPrintKot).apply {
            isEnabled = true; alpha = 1f
        }
    }

    /**
     * Greys Print KOT and Print Bill once the order has been billed.
     *
     * A billed order is closed to changes - completeTable locks it, and the cart's
     * steppers go with it - so neither button has anything left to do. Print KOT would
     * be a ticket for food already cooked, served and charged for; Print Bill would be
     * a second copy of a bill the customer is holding, cut from an order that can no
     * longer change. Both used to sit there fully lit and refuse on the tap, which
     * tells the operator only after they have tried.
     *
     * Settlement stays live. It is the one thing a billed order is still waiting for.
     *
     * MUST BE APPLIED AFTER [setDineInActionsEnabled], which lights Print KOT
     * unconditionally for every order type - a take-away has food to cook like any
     * other. That rule is about the TYPE of order; this one is about its STATE, and
     * the state has the last word.
     */
    private fun setBilledLock(root: View, billed: Boolean) {
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPrintKot)?.apply {
            isEnabled = !billed
            alpha = if (billed) 0.4f else 1f
        }
        // Print Bill has a rule of its own on top of the lock - see below - so it is
        // set from the order rather than from `billed` alone.
        setBillPrintEnabled(root, currentOrder())
        setDiscountEntryEnabled(root, billed)
        setSettlementEnabled(root, currentOrder())
    }

    /**
     * Locks the whole-bill discount box once the bill has been printed.
     *
     * The discount is part of what the bill SAYS. Once it is printed the guest is
     * holding a slip with a figure on it, and the only thing left to do is take that
     * amount - so a discount box still live at that point is a box that can change the
     * total after the customer has agreed it. Typing 50 into it between the print and
     * the settlement charges them something the paper in their hand does not say, and
     * nothing on the screen would look wrong while it happened.
     *
     * It is the same lock the cart steppers already have on a billed order, applied to
     * the one remaining control that moves the total. Greyed rather than hidden, so the
     * discount that WAS given is still readable on the panel while the table is settled.
     *
     * The radio buttons go with it. Percent and Amount read the same typed figure two
     * different ways, so leaving the pair live would let the total move without a
     * keystroke - which is the same fault by a quieter route.
     */
    private fun setDiscountEntryEnabled(root: View, billed: Boolean) {
        if (!billwiseDiscountActive) return
        val enabled = !billed

        root.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilOrderDiscount)
            ?.isEnabled = enabled
        root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderDiscount)
            ?.apply {
                isEnabled = enabled
                // Focus as well as taps: a field left focused holds the keyboard up and
                // the caret blinking in a box that no longer accepts anything.
                isFocusable = enabled
                isFocusableInTouchMode = enabled
                if (!enabled) clearFocus()
            }
        root.findViewById<android.widget.RadioGroup>(R.id.rgOrderDiscountMode)?.let { group ->
            // A RadioGroup does not pass its enabled state down to the buttons inside
            // it, so they are set one by one - otherwise the group greys and the two
            // radios stay perfectly tappable.
            group.isEnabled = enabled
            for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = enabled
        }
        root.findViewById<View>(R.id.sectionOrderDiscount)?.alpha = if (enabled) 1f else 0.4f
    }

    /**
     * Print Bill is live once the kitchen has the order, and until the bill is printed.
     *
     * A bill goes to the table after the food has been ordered, not before. Until the
     * KOT is out nothing has been committed to: the order is still being keyed at the
     * till and can be emptied, cancelled or walked away from, and a bill printed at
     * that point is a slip for a meal the kitchen has never heard of - handed to guests
     * who are still choosing. It also skips the order of events the rest of the screen
     * is built on: KOT, then bill, then Settlement, which is what
     * [setSettlementEnabled] holds the last step to.
     *
     * So the three buttons come alive in the order they are used, each waiting on the
     * one before it, and the panel reads as the sequence a table actually goes through.
     *
     * Greyed rather than hidden, for the reason on [setSettlementEnabled]: this is the
     * next thing that happens to the table, and a gap where it sits reads as the screen
     * having lost it.
     *
     * A COUNTER ORDER NEVER REACHES THIS. Take-away and QSR both hide Print Bill
     * outright ([showOrderDetail]), because "Print & Settlement" is their bill - so
     * this is a table rule, and the KOT it waits for is one a table actually sends.
     */
    private fun setBillPrintEnabled(root: View, order: OrderCard?) {
        val ready = order != null && !order.completed && kotSent(order)
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPrint)?.apply {
            isEnabled = ready
            alpha = if (ready) 1f else 0.4f
        }
    }

    /**
     * Settlement is only live once a DINE-IN order has been through the two steps that
     * come before it: the ticket to the kitchen, and the bill to the table.
     *
     * A table is settled last, not first. Money is taken after the food has been
     * ordered and after the guests have been given the bill and read it - so a
     * Settlement that is live on an untouched table is a button that can only be
     * pressed by mistake, and pressing it closes the table and writes a paid bill for
     * an order the kitchen never saw.
     *
     * THE KITCHEN COMES FIRST FOR BOTH. Nothing is settled before the ticket has gone
     * to the pass - taking money for food nobody has been told to cook is the one
     * order of events a counter cannot recover from.
     *
     * The printed bill is required for DINE-IN ONLY. A take-away's button IS the bill
     * - "Print & Settlement" prints and settles in one press (see printThenSettle) -
     * so requiring a printed bill first would require the button to have been pressed
     * before it can be pressed.
     *
     * Greyed rather than hidden: unlike a control that never applies, this one is
     * coming - it is the next thing that happens to this table - and a gap where it
     * sits would read as the screen having lost it.
     */
    private fun setSettlementEnabled(root: View, order: OrderCard?) {
        // Sent, not merely typed: kotQty is what actually went to the pass.
        val kotSent = order?.items?.any { it.kotQty > 0.0 } == true
        val ready = order != null && order.items.isNotEmpty() && when {
            // Take-away settles where it was rung up, so the ticket having gone is the
            // only step before it - the one press prints and settles together.
            order.takeAway -> kotSent
            // QSR settles the same way, and waits for nothing but something to sell.
            // It sends no KOT, and Print & Settlement IS its bill, so there is no
            // earlier step for this to wait on - requiring one would leave the mode
            // with a button that never lights.
            order.qsr -> true
            // A table: the ticket to the kitchen, then the bill to the table, then
            // money. Both steps, in that order.
            else -> kotSent && order.completed
        }
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPay)?.apply {
            isEnabled = ready
            alpha = if (ready) 1f else 0.4f
        }
    }

    /** Sets the order-note field without triggering the persist watcher. */
    private fun setNoteField(root: View, note: String) {
        suppressNoteWatcher = true
        root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderNote).setText(note)
        suppressNoteWatcher = false
    }

    /** Neutral detail panel when no order is selected: empty cart + zeroed totals. */
    private fun clearDetail(root: View) {
        // No order, no section: the menu shows its default prices.
        applySectionPricing(null)
        root.findViewById<TextView>(R.id.tvDetailTableLabel).visibility = View.VISIBLE
        root.findViewById<TextView>(R.id.tvDetailTable).text = "—"
        root.findViewById<TextView>(R.id.tvDetailCustomer).text = "Walk-in"
        // Nothing selected, so there is no order to put a customer on.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAddCustomer)
            .visibility = View.GONE
        root.findViewById<TextView>(R.id.tvDetailGuests).text = "—"
        root.findViewById<TextView>(R.id.tvDetailOrderTime).text = "Order Time: —"
        setDineInActionsEnabled(root, true)   // neutral state: actions available again
        setBilledLock(root, billed = false)   // nothing selected → nothing locked
        setNoteField(root, "")
        // Empty, because the box belongs to an order and there is no longer one. With
        // the discount on the order this is the only place it is cleared - showing an
        // order fills it in from that order instead. See [showDiscountFor].
        showDiscountFor(null)
        root.findViewById<LinearLayout>(R.id.llOrderItems).removeAllViews()
        val zero = "₹ ${money(0.0)}"
        root.findViewById<TextView>(R.id.tvSubtotal).text = zero
        root.findViewById<TextView>(R.id.tvService).text = zero
        root.findViewById<TextView>(R.id.tvCgst).text = zero
        root.findViewById<TextView>(R.id.tvSgst).text = zero
        root.findViewById<TextView>(R.id.tvOrderTotal).text = zero
        root.findViewById<TextView>(R.id.tvTotalBar).text = zero
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPay).text =
            "Settlement  ( $zero )"
        // Back to the two-button layout: with nothing selected the panel shows what a
        // table order offers, which is what the next selection most often is.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPrint)
            .visibility = View.VISIBLE
    }

    /**
     * What the settlement button says. A take-away's does both jobs, and says so - the
     * counter should not have to know that the button which takes the money also cuts
     * the slip.
     */
    private fun settlementLabel(order: OrderCard?, total: Double): String {
        // A COUNTER ORDER SETTLES WHERE IT WAS RUNG UP, and its one press does both:
        // the slip the customer is handed IS the receipt for the payment just taken.
        // A table is billed and paid as two acts minutes apart, so its button is the
        // second of two and says only what it does.
        val what = if (order?.counter == true) "Print & Settlement" else "Settlement"
        return "$what  ( ₹ ${money(total)} )"
    }

    /** Accent the filled buttons, headers and the active tab (avoids ThemeManager's name rules). */
    private fun applyAccents(root: View, accent: Int) {
        val white = android.graphics.Color.WHITE
        val strokePx = (root.resources.displayMetrics.density * 1.5f).toInt()
        fun filled(id: Int) = root.findViewById<com.google.android.material.button.MaterialButton>(id).apply {
            backgroundTintList = ColorStateList.valueOf(accent); setTextColor(white)
            iconTint = ColorStateList.valueOf(white); strokeWidth = 0
        }
        fun outlined(id: Int) = root.findViewById<com.google.android.material.button.MaterialButton>(id).apply {
            // Reset the background too — ThemeManager may have filled it green already.
            backgroundTintList = ColorStateList.valueOf(white); setTextColor(accent)
            strokeColor = ColorStateList.valueOf(accent); strokeWidth = strokePx
            iconTint = ColorStateList.valueOf(accent)
        }
        // A plain text control: label and chevron only, no pill behind them.
        // ThemeManager fills every MaterialButton it walks, so the fill it puts on
        // has to be taken back off here.
        fun textOnly(id: Int) = root.findViewById<com.google.android.material.button.MaterialButton>(id).apply {
            backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(accent); iconTint = ColorStateList.valueOf(accent); strokeWidth = 0
            rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 0x1A))
        }
        filled(R.id.btnBillPay)
        textOnly(R.id.btnToggleSummary); textOnly(R.id.btnAddCustomer)
        outlined(R.id.btnPrintKot); outlined(R.id.btnChooseTable)
        outlined(R.id.btnToggleOrders)
        outlined(R.id.btnTableActions); outlined(R.id.btnBillPrint)

        // Segment toggle colours - every button in the group, for the reason on
        // [styleSeg]: a segment added to the layout must not need a second edit here
        // to be painted like its neighbours.
        root.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
            R.id.segOrderType
        )?.let { seg ->
            for (i in 0 until seg.childCount) {
                (seg.getChildAt(i) as? com.google.android.material.button.MaterialButton)
                    ?.strokeColor = ColorStateList.valueOf(accent)
            }
        }

        // Active-orders tab + count badge + detail accents.
        root.findViewById<TextView>(R.id.tabActive).setTextColor(accent)
        root.findViewById<TextView>(R.id.badgeActive).backgroundTintList = ColorStateList.valueOf(accent)
        root.findViewById<TextView>(R.id.tvDetailTable).setTextColor(accent)
        root.findViewById<TextView>(R.id.tvOrderTotal).setTextColor(accent)
        root.findViewById<TextView>(R.id.tvTotalBar).setTextColor(accent)
        root.findViewById<TextView>(R.id.tvDetailCustomer).apply {
            setTextColor(accent)
            backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 0x14))
        }
    }

    // ---- New Order: table + customer modal (dine-in) -----------------------

    private fun showNewOrderDialog() {
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_new_order, null)
        com.example.synergic_pos_offline.utils.InputLimits.applyDefaults(v)
        val dialog = AlertDialog.Builder(ctx).setView(v).create().also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT); setGravity(android.view.Gravity.CENTER) }

        val etTable = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etTableNo)
        val etSection = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etSection)
        val etWaiter = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etWaiter)
        val etPhone = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etPhone)
        val btnSave = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormPositive)
        val btnCancel = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormNegative)

        // Entering a table code fills in its section and assigned waiter. A code the
        // master holds in more than one section cannot be resolved from the number
        // alone, so the section is left for the operator to say which room they mean -
        // by tapping the field, or when they Save.
        var sectionChoices = emptyList<String>()
        fun applySection(section: String) {
            etSection.setText(section)
            val info = if (section.isBlank()) null
            else TableDao(ctx).lookupByCode(etTable.text?.toString()?.trim().orEmpty(), section)
            etWaiter.setText(info?.waiterName ?: if (info != null) "—" else "")
        }
        fun chooseSection(onPicked: (String) -> Unit) {
            AlertDialog.Builder(ctx)
                .setTitle("Which section?")
                .setItems(sectionChoices.toTypedArray()) { _, which ->
                    applySection(sectionChoices[which]); onPicked(sectionChoices[which])
                }
                .show()
        }
        etSection.setOnClickListener { if (sectionChoices.size > 1) chooseSection {} }
        etTable.addTextChangedListener {
            val code = it?.toString()?.trim().orEmpty()
            sectionChoices = if (code.isEmpty()) emptyList() else TableDao(ctx).sectionsForCode(code)
            // One section - filled in for them; several - blank until one is picked.
            applySection(sectionChoices.singleOrNull().orEmpty())
        }

        ThemeManager.applyTheme(v)
        btnSave.backgroundTintList = ColorStateList.valueOf(accent)
        btnSave.setTextColor(Color.WHITE)
        btnCancel.setTextColor(accent)
        btnCancel.strokeColor = ColorStateList.valueOf(accent)

        btnCancel.setOnClickListener { dialog.dismiss() }

        // Save, once the room is known. Split out so an ambiguous code can ask which
        // section first and come back here with the answer.
        fun save(table: String, section: String) {
            val phone = etPhone.text?.toString()?.trim().orEmpty()
            // Don't open a second order for a table that already has an active one.
            if (orderFor(table, section) != null) {
                etTable.error = "Table $table in $section already has an active order"
                return
            }
            // Nor for a table that isn't free (occupied/billing/merged into another order).
            val status = TableDao(ctx).statusOf(table, section)
            if (status != null && !status.equals("Available", ignoreCase = true)) {
                etTable.error = "Table $table in $section is $status"
                return
            }
            dialog.dismiss()
            openNewOrder(table, section, phone, type = "Dine In")
            toast("Order created for table $table in $section")
        }

        btnSave.setOnClickListener {
            val table = etTable.text?.toString()?.trim().orEmpty()
            if (table.isEmpty()) { etTable.error = "Enter a table no"; return@setOnClickListener }
            val section = etSection.text?.toString()?.trim().orEmpty()
            when {
                section.isNotEmpty() -> save(table, section)
                // The code names a table in several rooms: ask which, then carry on.
                sectionChoices.size > 1 -> chooseSection { picked -> save(table, picked) }
                else -> etTable.error = "No such table — pick a table that has a section"
            }
        }

        dialog.show()
    }

    /** Next unused take-away token (TA-1, TA-2, …) among the active orders. */
    /**
     * The code the next take-away order takes, under Bill Settings ▸ Token Numbering.
     *
     * It used to be the lowest "TA-n" no OPEN order was using, which meant a token was
     * handed back the moment its order was settled: take token 1, serve it, and the
     * next customer was token 1 again. Two people at one counter holding the same
     * number is the one thing a token has to prevent.
     *
     * [TokenNumberDao] now answers instead - counting settled orders as used, and
     * applying the shop's start number, reset period and prefix. Falls back to the old
     * scan only if that query fails outright, so a counter is never left unable to
     * start an order because a setting could not be read.
     */
    private fun nextTakeAwayCode(excludeOrderId: Long? = null): String =
        runCatching {
            com.example.synergic_pos_offline.database.TokenNumberDao(requireContext())
                .nextCode(excludeOrderId)
        }
            .getOrElse {
                val active = orders.map { it.id }.toSet()
                var n = 1
                while (active.contains("TA-$n")) n++
                "TA-$n"
            }

    /** Persists a new running order, selects it, and starts it with a fresh empty cart. */
    private fun openNewOrder(table: String, section: String, phone: String, type: String) {
        val root = view ?: return
        val now = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.getDefault()).format(java.util.Date())
        // The PERSON's name, not their login id - it is stamped onto the running order
        // and printed on the table's bill. See SessionManager.cashierName.
        val cashier = com.example.synergic_pos_offline.utils.SessionManager.cashierName

        // The table's own assigned waiter (Database Settings › Table), where this
        // order has a table at all - a Take Away order opens with section blank and
        // carries none. Read here, at order creation, because this is a bill's only
        // chance to record who served it: nothing later ever revisits waiter_id.
        val waiterId = if (section.isNotBlank()) tableDao.waiterIdForTable(table, section) else null
        val dbId = roDao.createOrder(table, section, waiterId, type, phone, cashier)
        if (dbId == -1L) { toast("Could not create order"); return }
        // THE TABLE IS NOT MARKED OCCUPIED HERE.
        //
        // Opening a table is not seating anyone at it. A waiter taps a table to see it,
        // to check it, or by mistake, and the order that gets created is an empty shell
        // waiting for a first item - so marking it Occupied on the tap turned the floor
        // plan red for tables with nobody at them, and left the next waiter unable to
        // take that table because the picker refuses one that is not Available.
        //
        // The status moves when the ORDER does: addToCart sets Occupied as the first
        // item goes on, which is the moment the table genuinely is. Tapping the table
        // again before then just re-selects this empty order rather than creating a
        // second one, so nothing is lost by waiting.

        orders.forEach { it.selected = false }
        val order = OrderCard(
            dbId = dbId, id = table, type = type, section = section, phone = phone, time = now,
            amount = "₹ ${money(0.0)}", cashier = cashier, status = "RUNNING", selected = true
        )
        orders.add(0, order)                                  // newest on top
        // The top segment shows what the NEW order is, the way [selectOrder] does for
        // one being re-opened. It was only done there, so an order created here left
        // the segment on whatever was last lit - a take-away token opening with Dine In
        // still selected, which reads as the wrong kind of order on the one control
        // that says which kind it is.
        //
        // Set AFTER the order exists rather than before, so nothing between here and
        // the screen settling can put it back. A programmatic check does not fire the
        // buttons' own click listeners, so this cannot re-enter and open a second order.
        root.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.segOrderType).check(
            segmentFor(type)
        )
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        showOrderDetail(order)
        renderCart()   // this order's (empty) cart + zeroed totals
    }

    // ---- Table Transfer ----------------------------------------------------

    /**
     * Transfer popup: From is the selected table (read-only); To is a dropdown of
     * AVAILABLE tables in the SAME section. Validation: a target must be picked, be
     * in the same section, and be currently available.
     */
    private fun showTransferDialog(order: OrderCard) {
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)

        // Valid targets in [section]: its available tables, minus any that already hold
        // an active order in memory (defensive, in case a status drifted). The order's
        // own table is left out only in its own section - table codes restart in every
        // section, so "1" elsewhere is a different table and a perfectly good target.
        fun targetsIn(section: String): List<String> {
            val own = section.equals(order.section, ignoreCase = true)
            val activeCodes = orders.filter { it.section.equals(section, ignoreCase = true) }
                .map { it.id.lowercase() }.toSet()
            return tableDao.availableTablesSameSection(section, if (own) order.id else "")
                .filter { it.lowercase() !in activeCodes }
        }

        // ANOTHER SECTION is offered only to a plain table order. A merged bill holds a
        // list of its own room's tables, and a split part (101 A) belongs to its parent
        // table - neither can leave the section without those links pointing at tables
        // the order is no longer in. They keep the same-section transfer they had.
        val crossSection = order.section.isNotBlank() && order.merged.isEmpty() && !order.id.contains(" ")
        val otherSections = if (crossSection) {
            tableDao.sections().map { it.name }.filter { it.isNotBlank() && !it.equals(order.section, ignoreCase = true) }
        } else emptyList()

        val ownTargets = targetsIn(order.section)
        if (ownTargets.isEmpty() && otherSections.none { targetsIn(it).isNotEmpty() }) {
            toast("No available table in ${order.section.ifBlank { "this section" }}"); return
        }

        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_transfer_table, null)
        val dialog = AlertDialog.Builder(ctx).setView(v).create().also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT); setGravity(android.view.Gravity.CENTER) }

        val etFrom = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etFromTable)
        val tilSection = v.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilTransferSection)
        val actSection = v.findViewById<android.widget.AutoCompleteTextView>(R.id.actTransferSection)
        val tilTo = v.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilToTable)
        val actTo = v.findViewById<android.widget.AutoCompleteTextView>(R.id.actToTable)
        val btnSave = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormPositive)
        val btnCancel = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormNegative)

        etFrom.setText(order.id)

        // The section the dialog is currently offering tables from, and those tables.
        var toSection = order.section
        var targets = ownTargets
        fun showTargets() {
            actTo.setText("", false)
            actTo.error = null
            actTo.setAdapter(android.widget.ArrayAdapter(ctx, android.R.layout.simple_list_item_1, targets))
            tilTo.helperText = if (targets.isEmpty())
                "No available table in ${toSection.ifBlank { "this section" }} - choose another section" else null
        }

        actSection.setText(order.section.ifBlank { "—" }, false)
        if (otherSections.isEmpty()) {
            // Same-section only, as the box always was: shown, not choosable.
            actSection.isEnabled = false
            tilSection.endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_NONE
        } else {
            val choices = listOf(order.section) + otherSections
            actSection.setAdapter(android.widget.ArrayAdapter(ctx, android.R.layout.simple_list_item_1, choices))
            actSection.setOnClickListener { actSection.showDropDown() }
            actSection.setOnItemClickListener { _, _, position, _ ->
                toSection = choices[position]
                targets = targetsIn(toSection)
                showTargets()
            }
        }
        showTargets()
        actTo.setOnClickListener { actTo.showDropDown() }

        ThemeManager.applyTheme(v)
        btnSave.backgroundTintList = ColorStateList.valueOf(accent); btnSave.setTextColor(Color.WHITE)
        btnCancel.setTextColor(accent); btnCancel.strokeColor = ColorStateList.valueOf(accent)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val to = actTo.text?.toString()?.trim().orEmpty()
            val sameSection = toSection.equals(order.section, ignoreCase = true)
            when {
                to.isEmpty() -> actTo.error = "Select a table"
                sameSection && to.equals(order.id, ignoreCase = true) -> actTo.error = "Choose a different table"
                !targets.contains(to) -> actTo.error = "Not an available table in this section"
                sameSection -> { dialog.dismiss(); performTransfer(order, to) }
                else -> { dialog.dismiss(); performSectionTransfer(order, to, toSection) }
            }
        }
        dialog.show()
    }

    /** Applies the transfer: move the order, free the old table, occupy the new one. */
    private fun performTransfer(order: OrderCard, to: String) {
        val from = order.id
        roDao.transferTable(order.dbId, to)
        // Both tables are in the order's own section — this path is only taken for a
        // same-section target; another section goes through performSectionTransfer.
        updateTableStatus(from, order.section, "Available")   // old table freed
        // The new table inherits what the old one WAS. An order transferred before its
        // KOT went out has taken nobody's table yet, and marking the target Occupied
        // would take one - the same thing adding an item used to do, in the one place
        // it was left. Sent already: the guests have moved and the new table is theirs.
        val sentAlready = order.items.any { it.kotQty > 0.0 }
        updateTableStatus(to, order.section, if (sentAlready) "Occupied" else "Available")
        order.id = to
        val root = view ?: return
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        showOrderDetail(order)                         // refresh the detail header
        toast("Order moved from table $from to $to")
    }

    /**
     * Applies a transfer to a table in ANOTHER section.
     *
     * [performTransfer] with the section changed as well: each table's status is set
     * against its OWN section, because table codes restart in every section - freeing
     * table 1 under the new section's name would free somebody else's table.
     *
     * Once the order carries its new section, everything worked out from the section
     * follows by itself: showOrderDetail points the menu at the new section's price
     * list (lines already on the order keep the price they went on at), and the bill
     * takes the new section's service charge. The waiter is unchanged - see
     * [com.example.synergic_pos_offline.database.RunningOrderDao.transferTableToSection].
     */
    private fun performSectionTransfer(order: OrderCard, to: String, toSection: String) {
        val from = order.id
        val fromSection = order.section
        roDao.transferTableToSection(order.dbId, to, toSection)
        updateTableStatus(from, fromSection, "Available")   // old table freed, in its own section
        // The same rule as [performTransfer]: the new table inherits what the old one was.
        val sentAlready = order.items.any { it.kotQty > 0.0 }
        updateTableStatus(to, toSection, if (sentAlready) "Occupied" else "Available")
        order.id = to
        order.section = toSection
        val root = view ?: return
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        showOrderDetail(order)                         // header and menu prices follow
        // The service charge is the section's, so unlike a same-section move the total
        // itself changes - redrawn now rather than on the next tap of the cart.
        updateTotals()
        toast("Order moved from table $from ($fromSection) to $to ($toSection)")
    }

    // ---- Table Merge -------------------------------------------------------

    /**
     * Merge popup — the tables that have sent a KOT, plus the free tables of the same
     * room. The FIRST one added is kept and the rest merge into it. Once a table is
     * added, the section locks and the dropdown only offers same-section tables.
     * Needs at least two tables.
     */
    private fun showMergeDialog() {
        if (!tableMergeOn) return toast("Table Merge is switched off in App Settings")
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)

        // Every DINE-IN table that is not billed and HAS SENT ITS KOT. A table whose
        // order is still only on this screen has nothing in the kitchen for another
        // table's bill to join, and offering it here is how one gets merged away
        // half-keyed - see [onMerge]. Take Away orders have no table to merge at all.
        val activeTables = orders.filter {
            !it.completed && !it.counter && kotSent(it)
        }
        // No "two active tables" check any more: a free table can be merged in now, so
        // one running order and an empty table beside it is a perfectly good merge -
        // and is the case this is most often wanted for.
        if (activeTables.isEmpty()) {
            toast("No table has sent a KOT yet — print the KOT first, then merge"); return
        }

        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_merge_table, null)
        val dialog = AlertDialog.Builder(ctx).setView(v).create().also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT); setGravity(android.view.Gravity.CENTER) }

        val etSection = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etMergeSection)
        val actWith = v.findViewById<android.widget.AutoCompleteTextView>(R.id.actMergeWith)
        val btnAdd = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAddMergeTable)
        val llTables = v.findViewById<LinearLayout>(R.id.llMergeTables)
        val tvEmpty = v.findViewById<TextView>(R.id.tvMergeEmpty)
        val tilPayer = v.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilMergePayer)
        val actPayer = v.findViewById<android.widget.AutoCompleteTextView>(R.id.actMergePayer)
        val btnSave = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormPositive)
        val btnCancel = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormNegative)

        // Queued candidates, not queued table codes: two sections can both have a
        // table 1 and the dropdown may well offer both, so each entry has to say which
        // table in which room it stands for.
        val added = mutableListOf<MergeCandidate>()   // first = kept

        // A table reads as "1 (AC)" here, since the number alone no longer identifies
        // it once a second section has the same number.
        fun label(c: MergeCandidate) = if (c.section.isBlank()) c.code else "${c.code} (${c.section})"

        /**
         * What may be added: tables that have sent a KOT, and nothing else.
         *
         * FIRST PICK: one of those. It is the table that is kept, and a bill has to be
         * kept - a table with nothing on it has nothing for the others to fold into.
         *
         * AFTER THAT: the rest of the same room, on the same terms.
         *
         * FREE TABLES ARE NOT OFFERED, and were until this rule came in. The case they
         * covered is real - a party grows and takes the empty table beside it - but a
         * merge is now defined as joining what the kitchen is already cooking, and an
         * empty table is not that. A table that has genuinely joined the party will
         * have food ordered for it, and it becomes mergeable the moment that KOT goes
         * out; until then there is nothing on it to put on anyone's bill.
         *
         * Still one room. Merging across sections would put one bill on two floors.
         */
        fun candidates(): List<MergeCandidate> {
            if (added.isEmpty()) return activeTables.map { MergeCandidate(it.id, it.section, it) }
            val room = added.first().section
            return activeTables
                .filter { it.section.equals(room, ignoreCase = true) }
                .map { MergeCandidate(it.id, it.section, it) }
                .filter { cand ->
                    added.none {
                        it.code.equals(cand.code, ignoreCase = true) &&
                            it.section.equals(cand.section, ignoreCase = true)
                    }
                }
        }
        fun refreshDropdown() {
            actWith.setAdapter(
                android.widget.ArrayAdapter(
                    ctx, android.R.layout.simple_list_item_1, candidates().map { label(it) }
                )
            )
            actWith.setText("", false)
        }
        // WHICH TABLE PAYS. Defaults to the table the merge was started from - the one
        // already in the list - so the old behaviour is what happens when the operator
        // does not touch this, and moving it is one tap.
        var payer: MergeCandidate? = null

        /**
         * Rebuilds the Bill to dropdown from what is queued.
         *
         * Hidden while there is nothing to choose between: with one table there is no
         * question, and a dropdown holding a single answer is a control that can only
         * be got wrong. It appears with the second table, which is the point at which
         * whose bill it is becomes a decision.
         */
        fun refreshPayer() {
            val names = added.map { label(it) }
            tilPayer.visibility = if (added.size > 1) View.VISIBLE else View.GONE
            // A payer removed from the list is no longer a payer; fall back to the
            // first queued table rather than merging onto a table that is not there.
            if (payer == null || added.none {
                    it.code.equals(payer!!.code, true) && it.section.equals(payer!!.section, true)
                }
            ) payer = added.firstOrNull()
            actPayer.setAdapter(
                android.widget.ArrayAdapter(ctx, android.R.layout.simple_list_item_1, names)
            )
            actPayer.setText(payer?.let { label(it) }.orEmpty(), false)
        }

        fun renderAdded() {
            llTables.removeAllViews()
            tvEmpty.visibility = if (added.isEmpty()) View.VISIBLE else View.GONE
            etSection.setText(if (added.isEmpty()) "" else added.first().section.ifBlank { "—" })
            added.forEach { o ->
                val row = LayoutInflater.from(ctx).inflate(R.layout.item_merge_table, llTables, false)
                val pays = payer?.let {
                    it.code.equals(o.code, true) && it.section.equals(o.section, true)
                } == true
                row.findViewById<TextView>(R.id.tvMergeTableName).text =
                    if (pays) "Table ${label(o)}  (Pays bill)" else "Table ${label(o)}"
                val count = o.order.items.size
                row.findViewById<TextView>(R.id.tvMergeTableInfo).text =
                    "$count item${if (count == 1) "" else "s"}"
                row.findViewById<android.widget.ImageView>(R.id.btnRemoveMergeTable).setOnClickListener {
                    added.removeAll {
                        it.code.equals(o.code, true) && it.section.equals(o.section, true)
                    }
                    refreshPayer(); renderAdded(); refreshDropdown()
                }
                llTables.addView(row)
            }
        }

        actWith.setOnClickListener { actWith.showDropDown() }
        actPayer.setOnClickListener { actPayer.showDropDown() }
        actPayer.setOnItemClickListener { _, _, pos, _ ->
            payer = added.getOrNull(pos)
            // The list re-renders so "(Pays bill)" moves with the choice - the row and
            // the dropdown are two views of one decision and must not disagree.
            renderAdded()
        }
        btnAdd.setOnClickListener {
            val pick = actWith.text?.toString()?.trim().orEmpty()
            val picked = candidates().firstOrNull { label(it) == pick }
            when {
                pick.isEmpty() -> actWith.error = "Select a table"
                picked == null -> actWith.error = "Not a table in this section"
                else -> { added.add(picked); refreshPayer(); renderAdded(); refreshDropdown() }
            }
        }

        ThemeManager.applyTheme(v)
        btnAdd.setTextColor(accent); btnAdd.strokeColor = ColorStateList.valueOf(accent); btnAdd.iconTint = ColorStateList.valueOf(accent)
        btnSave.backgroundTintList = ColorStateList.valueOf(accent); btnSave.setTextColor(Color.WHITE)
        btnCancel.setTextColor(accent); btnCancel.strokeColor = ColorStateList.valueOf(accent)

        // THE TABLE THE MERGE WAS STARTED FROM IS ALREADY IN THE LIST.
        //
        // Table Actions acts on the selected table, so choosing table 3 and pressing
        // Merge has already said which table this is about - asking for it again as
        // the first of two picks is asking a question that was just answered, and it
        // let the operator start from a different table than the one they had open.
        //
        // Seeded as the KEPT table, which is what starting from it means: its bill is
        // the one the others join. With the room settled by that first entry, the
        // dropdown below opens on the rest of that room - see candidates().
        //
        // Removable, like any other row: taking it out empties the list and the dialog
        // falls back to asking for a first table, which is what it did before.
        val startFrom = currentOrder()
        if (startFrom != null && !startFrom.completed &&
            !startFrom.counter && kotSent(startFrom)
        ) {
            added.add(MergeCandidate(startFrom.id, startFrom.section, startFrom))
        }

        refreshDropdown()
        refreshPayer()
        renderAdded()

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            if (added.size < 2) { toast("Add at least two tables to merge"); return@setOnClickListener }
            // The chosen table pays; everything else queued folds into it. Falls back
            // to the first added, which is the table the merge was started from - so a
            // merge where the operator never opened Bill to behaves as it always did.
            val keep = payer ?: added.first()
            val sources = added.filterNot {
                it.code.equals(keep.code, true) && it.section.equals(keep.section, true)
            }
            if (sources.isEmpty()) {
                toast("Choose a different table to pay, or add another"); return@setOnClickListener
            }
            dialog.dismiss()
            performMerge(keep.order, sources)
        }
        dialog.show()
    }

    /**
     * Applies the merge: every source table's items fold into [target]'s bill, and the
     * source tables go back to the floor.
     *
     * ## The tables are freed here, not at settlement
     *
     * They used to stay Occupied until the kept bill was paid, on the model that the
     * party is spread across both tables and one of them merely carries the bill. The
     * model a merge is actually used for is the other one: the guests consolidate onto
     * one table, one bill is asked for, and the table they left is empty from that
     * moment. Holding it until settlement meant a free table nobody could seat, for as
     * long as the party sat over their coffee.
     *
     * The tables are still recorded on the kept order's `merged_tables`, so the bill,
     * the panel and the order list all go on naming it "1 + 2" - what is given back is
     * the FLOOR STATUS, not the record of whose food is on the bill.
     *
     * That is why settlement no longer frees them blindly: by then table 2 may have
     * new guests on it, and marking it Available underneath them would hand their
     * table to somebody else. See [settlePaidOrder].
     */
    private fun performMerge(target: OrderCard, sources: List<MergeCandidate>) {
        sources.forEach { source ->
            val order = source.order
            roDao.mergeOrders(target.dbId, order.dbId)   // records the merged table on the kept bill
            orders.removeAll { it.dbId == order.dbId }   // its own card is gone (shares the kept bill)
            // Back to the floor immediately - its guests are on the kept table now.
            updateTableStatus(source.code, source.section, "Available")
            // A merged-away SPLIT PART may have been the last of its split; giving the
            // parent back is the same act as freeing a whole table.
            freeParentIfSplitDone(source.code, source.section)
        }
        // The kept card learns what it now covers, so the panel and the order list
        // name the merged group without waiting for a reload.
        target.merged = runCatching { roDao.mergedTablesOf(target.dbId) }.getOrDefault(target.merged)
        reloadItems(target)                                       // pull the combined items
        orders.forEach { it.selected = it.dbId == target.dbId }   // focus the kept table
        val root = view ?: return
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        showOrderDetail(target)
        renderCart()                                           // combined items + totals
        toast("${sources.size} table${if (sources.size == 1) "" else "s"} merged into ${target.id}")
    }

    // ---- Table Split -------------------------------------------------------

    /**
     * Split popup: choose how many parts (2–6); shows the sub-tables that will be
     * created (e.g. 101 A, 101 B). On Split the first part keeps this order's items;
     * the rest start empty. All parts share the parent table until each is settled.
     */
    private fun showSplitDialog(order: OrderCard) {
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)
        // Built from the same bounds the save clamps to, so the dropdown can never
        // offer a number that is then quietly reduced. See MAX_SPLIT_PARTS.
        val counts = (MIN_SPLIT_PARTS..MAX_SPLIT_PARTS).map { it.toString() }

        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_split_table, null)
        val dialog = AlertDialog.Builder(ctx).setView(v).create().also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT); setGravity(android.view.Gravity.CENTER) }

        val etTable = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etSplitTable)
        val actCount = v.findViewById<android.widget.AutoCompleteTextView>(R.id.actSplitCount)
        val tvPreview = v.findViewById<TextView>(R.id.tvSplitPreview)
        val btnSave = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormPositive)
        val btnCancel = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormNegative)

        etTable.setText(order.id)
        fun preview(count: Int) {
            tvPreview.text = (0 until count).joinToString(",  ") { "${order.id} ${('A' + it)}" }
        }
        actCount.setAdapter(android.widget.ArrayAdapter(ctx, android.R.layout.simple_list_item_1, counts))
        actCount.setText("2", false)
        preview(2)
        actCount.setOnClickListener { actCount.showDropDown() }
        actCount.setOnItemClickListener { _, _, pos, _ -> preview(counts[pos].toInt()) }

        ThemeManager.applyTheme(v)
        btnSave.backgroundTintList = ColorStateList.valueOf(accent); btnSave.setTextColor(Color.WHITE)
        btnCancel.setTextColor(accent); btnCancel.strokeColor = ColorStateList.valueOf(accent)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val count = actCount.text?.toString()?.trim()?.toIntOrNull() ?: 2
            dialog.dismiss()
            performSplit(order, count.coerceIn(MIN_SPLIT_PARTS, MAX_SPLIT_PARTS))
        }
        dialog.show()
    }

    /** Applies the split: first part keeps the order/items, the rest are new empties. */
    private fun performSplit(order: OrderCard, count: Int) {
        val parent = order.id
        val section = order.section
        val waiterId = roDao.findByTable(parent, section)?.waiterId
        // The PERSON's name, not their login id - it is stamped onto the running order
        // and printed on the table's bill. See SessionManager.cashierName.
        val cashier = com.example.synergic_pos_offline.utils.SessionManager.cashierName

        // Part A keeps the existing order, so it is occupied if that order has been
        // SENT to the kitchen - the same rule as everywhere else. Items merely typed
        // in do not take a table, so a split made before the KOT goes out leaves part A
        // free like the rest, and it is taken when the ticket is cut.
        val sentAlready = order.items.any { it.kotQty > 0.0 }
        val firstCode = subTableDao.create(
            parent, section, "A",
            status = if (sentAlready) "Occupied" else "Available"
        )
        roDao.transferTable(order.dbId, firstCode)
        // The remaining parts (B onward, up to F) start empty → Available until items
        // are added.
        for (i in 1 until count) {
            val code = subTableDao.create(parent, section, ('A' + i).toString(), status = "Available")
            roDao.createOrder(code, section, waiterId, order.type, order.phone, cashier)
        }
        updateTableStatus(parent, section, "Occupied")   // parent stays occupied by its parts

        loadRunningOrders()
        val root = view ?: return
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        orderFor(firstCode, section)?.let { selectOrder(it) } ?: clearDetail(root)
        toast("Table $parent split into $count")
    }

    /**
     * A split is over once NOTHING of it is left - no part still has a running order.
     * Then, and only then, the parent table goes back to being one table: it is freed
     * and its sub-table records are dropped.
     *
     * The test used to be "every remaining part is empty", and that was wrong in a way
     * that lost live tables. An empty part is not a finished part - it is a seat that
     * has not ordered yet, which is exactly what every part except A is the moment a
     * table is split. So settling the parts that HAD ordered swept away the ones that
     * had not: split a table four ways, bill parts 1 and 2, and parts 3 and 4 were
     * closed underneath the guests still sitting at them, their orders deleted and
     * their sub-tables cleared. Reproduced against the device's own database - the
     * second settlement is the one that did it, because that is when the last part
     * holding items left the list and the untouched parts became "all empty".
     *
     * A part therefore leaves a split only when it is settled or when the operator
     * cancels it (see [clearActiveOrder]) - never as a side effect of what its
     * neighbours did. Dropping the last part is what ends the split.
     */
    private fun freeParentIfSplitDone(code: String, section: String) {
        if (!code.contains(" ")) return
        val parent = code.substringBeforeLast(" ").trim()
        // Only this section's parts: another section's table 1 can be split too, and
        // its parts carry the very same sub-codes.
        val parts = orders.filter {
            it.id.startsWith("$parent ") &&
                (section.isBlank() || it.section.equals(section, ignoreCase = true))
        }
        // A PART MERGED INTO ANOTHER TABLE IS STILL IN USE, even though it no longer
        // has an order of its own.
        //
        // Merge moves the items across and closes the source order, so 5 A vanishes
        // from this list the moment it is merged into table 10 - and if 5 B happened
        // to be empty, the split would be torn down underneath a part whose guests are
        // sitting there on table 10's bill. Table 5 would read Available while it was
        // being served, and the release recorded against table 10 (merged_tables)
        // would later have nothing left to release.
        //
        // So a parent is only given back once none of its parts is carried on any live
        // order either.
        val merged = mergedPartsInUse()
        val partMerged = merged.any { it.startsWith("$parent ", ignoreCase = true) }

        // THE SPLIT COLLAPSES ONCE NOTHING IS ON ANY PART.
        //
        // Either there are no parts left at all, or the ones left are empty - no
        // items, so nothing ordered, nothing owed, nothing waiting on the kitchen.
        // A table whose parts are all free is not really split any more, and leaving
        // 3 A and 3 B sitting on the floor plan means the next party of four cannot be
        // given table 3 without somebody first taking the split apart by hand.
        //
        // EMPTY, not merely Available. That distinction is what keeps the earlier
        // fault fixed: a part with items on it survives, whatever its status, so
        // billing two parts of a four-way split can never again close the two that
        // are still being served. What goes is only what is holding nothing.
        //
        // A part merged onto another bill is not empty in that sense either - its
        // items moved, and it is released when that bill settles.
        val allFree = parts.isNotEmpty() && parts.all { it.items.isEmpty() }
        if (!partMerged && (parts.isEmpty() || allFree)) {
            // Close the empty parts before dropping their sub-tables, or their orders
            // would be left pointing at tables that no longer exist.
            val partIds = parts.map { it.dbId }.toSet()
            parts.forEach { roDao.close(it.dbId) }
            orders.removeAll { it.dbId in partIds }
            updateTableStatus(parent, section, "Available")
            subTableDao.clearForParent(parent, section)
        }
    }

    /**
     * Gives back every table whose split is over, wherever it was finished.
     *
     * [freeParentIfSplitDone] does this at the moment a part is settled or cancelled,
     * which is the right moment and covers the ordinary case. What it cannot do is
     * repair a table that already got past it - a part settled before that rule
     * existed, or by some path that does not call it. Those tables stay split for
     * good: [loadTables] draws a parent as its parts for as long as the sub-table rows
     * are there, so the floor plan goes on showing 1 A and 1 B, both holding nothing,
     * and table 1 can never be given to the next party as one table again.
     *
     * So the same rule is also applied as a sweep, each time the floor plan is read.
     * It costs one query the plan was about to make anyway, and it means the stuck
     * state cannot survive being looked at - including on tables already in it.
     *
     * ## What it will not collapse
     *
     * A SPLIT NOBODY HAS USED YET. Splitting a table before anything is ordered leaves
     * every part holding an empty order, which by items alone looks exactly like a
     * split whose parts have all been settled - and collapsing that would undo the
     * split between the operator making it and the first dish going on.
     *
     * What tells them apart is whether a part has been CONSUMED. Settling or
     * cancelling a part takes its order away and leaves its sub-table row behind, so a
     * part with a row and no order is one that has been finished with. At least one of
     * those has to exist before a split counts as over: a fresh split has none, every
     * part still holding the order it was created with, and is left alone.
     *
     * The other two guards are [freeParentIfSplitDone]'s, for its reasons - a part
     * carried on another bill by a merge is still in use, and a part still holding
     * items is still being served.
     *
     * @return whether anything was given back, so the caller can redraw.
     */
    private fun collapseFinishedSplits(): Boolean {
        val tiles = runCatching { loadTables() }.getOrDefault(emptyList())
            .filter { it.code.contains(" ") }
        if (tiles.isEmpty()) return false
        val merged = mergedPartsInUse()
        var changed = false

        tiles.groupBy { it.code.substringBeforeLast(" ").trim() to it.section }
            .forEach { (key, group) ->
                val (parent, section) = key
                // A sub-table row that outlived its order: that part has been settled
                // or cancelled, which is what marks this split as used rather than new.
                val consumed = group.any { tile -> orders.none { sameTable(it, tile.code, section) } }
                if (!consumed) return@forEach
                if (merged.any { it.startsWith("$parent ", ignoreCase = true) }) return@forEach

                val live = orders.filter {
                    it.id.startsWith("$parent ") &&
                        (section.isBlank() || it.section.equals(section, ignoreCase = true))
                }
                // Anything still ordered means guests are still being served on a part.
                if (live.any { it.items.isNotEmpty() }) return@forEach

                // Close the empty parts before dropping their sub-tables, or their
                // orders would be left pointing at tables that no longer exist.
                val ids = live.map { it.dbId }.toSet()
                live.forEach { roDao.close(it.dbId) }
                orders.removeAll { it.dbId in ids }
                updateTableStatus(parent, section, "Available")
                subTableDao.clearForParent(parent, section)
                changed = true
            }
        return changed
    }

    /**
     * Every table code currently carried on some other order's bill through a merge.
     *
     * These are tables with no order of their own that are nonetheless occupied: their
     * items were moved onto the table they were merged with, and they are released when
     * THAT order is settled - see settlePaidOrder.
     */
    private fun mergedPartsInUse(): Set<String> =
        orders.flatMap { o ->
            runCatching { roDao.mergedTablesOf(o.dbId) }.getOrDefault(emptyList())
                // A code that has since picked up an order of ITS OWN is not being
                // carried by this bill any more. Merged tables are handed back to the
                // floor as the merge happens, so one of them can be seated again while
                // the bill it used to be on is still open - and it stays on that bill's
                // merged_tables for ever, because that is what keeps the bill named
                // "1 + 2". Counting it here would hold a split open on the strength of
                // a part that has moved on, and no later settlement would release it.
                .filter { code -> orderFor(code, o.section) == null }
        }
            .filter { it.isNotBlank() }
            .toSet()

    /**
     * One table queued in the merge dialog.
     *
     * [order] is not nullable: only a table that has sent a KOT can be queued, and a
     * table that has sent a KOT has an order by definition. It was nullable while free
     * tables could join a bill, and the type is what now says they cannot.
     *
     * Still a candidate rather than a bare [OrderCard], because the code and section
     * are what the dialog compares and de-duplicates on - two rooms can each have a
     * table 1, and the dropdown will offer both.
     */
    private data class MergeCandidate(val code: String, val section: String, val order: OrderCard)

    /** A grid entry: the popup product plus its restaurant attributes (food type + spice). */
    /**
     * The search dropdown over the menu. Held on the fragment so it can be dismissed
     * when the screen goes away - a popup window outlives the view that anchored it.
     */
    private var suggestions: com.example.synergic_pos_offline.utils.SearchSuggestions? = null

    /** The Name box's own dropdown - [suggestions] is the Product ID box's. */
    private var suggestionsName: com.example.synergic_pos_offline.utils.SearchSuggestions? = null

    /**
     * One menu item as a suggestion row.
     *
     * The line under the name is what tells two similar dishes apart on a menu:
     * which course it belongs to and how long the kitchen needs for it - the second
     * being a restaurant's own question, and the reason this mapping is not shared
     * with the grocery screen's.
     */
    /**
     * The whole menu as suggestion rows, built once per catalogue read rather than on
     * every keystroke - see the search box's watcher. [suggestionPoolOf] is the
     * catalogue it was built from, so a fresh read builds it again.
     */
    private var suggestionPool: List<com.example.synergic_pos_offline.utils.SearchSuggestions.Item> = emptyList()
    private var suggestionPoolOf: List<GridProduct>? = null

    private fun suggestionPool(): List<com.example.synergic_pos_offline.utils.SearchSuggestions.Item> {
        if (suggestionPoolOf !== allProducts) {
            suggestionPool = allProducts.map(::suggestionOf)
            suggestionPoolOf = allProducts
        }
        return suggestionPool
    }

    private fun suggestionOf(gp: GridProduct): com.example.synergic_pos_offline.utils.SearchSuggestions.Item {
        return com.example.synergic_pos_offline.utils.SearchSuggestions.Item(
            id = gp.product.id,
            name = gp.displayName,
            meta = listOfNotNull(
            gp.product.category.takeIf { it.isNotBlank() },
            gp.prepTime.takeIf { it.isNotBlank() }?.let { t -> if (t.contains("min", true)) t else "$t min" },
            gp.product.sku.takeIf { it.isNotBlank() }?.let { "#$it" }
            // HSN deliberately left out - SearchSuggestions.rank() matches against
            // meta too, so anything printed here is also searchable by it. Search is
            // name / serial no. / barcode only, the same as grocery - see [codes].
        ).joinToString("  ·  "),
        // At the selected order's section rate - the pool is rebuilt when that changes.
        price = "₹ ${money(sectionPriced(gp).price)}",
        codes = listOfNotNull(
            gp.product.sku.takeIf { it.isNotBlank() },
            gp.barcode.takeIf { it.isNotBlank() }
        ),
        barcode = gp.barcode,
        // Whatever the grid has already decoded; a dish not yet scrolled past shows its
        // initial rather than a database read per keystroke.
        photoProductId = gp.product.id.toLongOrNull(),
        photoStamp = gp.imageKey
        )
    }

    private data class GridProduct(
        val product: ProductEntryDialog.Product, val foodType: String, val spice: String,
        /** The scanned code, kept beside the product now that its SKU is its own id
         *  - both are searched on, so a scan into the search box still finds it. */
        val barcode: String = "",
        /** Preparation time from the master (e.g. "15" / "15 min"); shown on the tile. */
        val prepTime: String = "",
        /**
         * The name as the tile shows it - the shop's own regional name, or the app
         * language's transliteration. Worked out once, with the catalogue read, rather
         * than on every bind of every tile and every keystroke's suggestion list.
         */
        val displayName: String = product.name,
        /**
         * The photo's stamp - its size and last edit, "" for a dish without one; see
         * [ThumbnailCache.productStamp]. A changed picture is a new stamp, so the cache
         * never has to be cleared to stay right.
         *
         * The catalogue used to carry every dish's image BYTES, and fingerprint them by
         * hashing the whole of each - at 5,000 dishes, ~700 MB read into memory and
         * hashed on every catalogue load. The tile now reads its own photo when shown.
         */
        val imageKey: String = "",
        /**
         * The dish's price under each Rate Name master row, keyed by its id - Rate 1,
         * Rate 2, Rate 3 - so a section billing at one of them can price the dish at
         * it (see [sectionPriced]). [product] itself stays priced at the default rate,
         * which is what an order with no section, or no price list, uses.
         */
        val ratesByName: Map<Long, PricedRate> = emptyMap()
    )

    /** One of a dish's rates, whole - price, taxes, discount and unit - see [GridProduct.ratesByName]. */
    private data class PricedRate(
        val rate: Double, val cgst: Double, val sgst: Double, val vat: Double, val igst: Double,
        val discValue: Double, val discType: String?, val unit: String, val allowFraction: Boolean
    )

    /**
     * The catalogue this login last read, kept past the screen that read it.
     *
     * Every trip to this screen by the header's Sale button, the menu or Home builds
     * a new one, and each used to read all 5,000 products again before its grid could
     * fill. Held here, the next screen draws at once from what the last one read and
     * only reads again if [CatalogueSignature] says the masters changed. Plain data -
     * no views, no photos (tiles fetch those by id) - so holding it costs little.
     * Only reused within the login that read it - see [CatalogueSignature.session].
     */
    private object Shared {
        class Held(
            val products: List<GridProduct>, val stockTrackingOn: Boolean,
            val regionalNames: Map<String, String>, val signature: String?, val session: Int
        )
        @Volatile private var held: Held? = null

        fun store(products: List<GridProduct>, stockOn: Boolean, names: Map<String, String>, signature: String?) {
            held = if (signature == null) null
            else Held(products, stockOn, names, signature, com.example.synergic_pos_offline.utils.CatalogueSignature.session)
        }

        fun take(): Held? = held?.takeIf {
            it.session == com.example.synergic_pos_offline.utils.CatalogueSignature.session
        }
    }

    /** What reading the catalogue off the main thread comes back with - see
     *  [buildProductsFromDb] and [loadProductsFromDbAsync]. */
    private data class ProductCatalogueResult(
        val products: List<GridProduct>,
        val stockTrackingOn: Boolean,
        val regionalNames: Map<String, String>
    )

    /**
     * Reads the catalogue OFF the main thread, then applies the result back on it.
     * Every read of it goes through here - opening the screen, coming back to it,
     * and after a settled sale has moved stock - see [onViewCreated] and
     * [reloadProductsAndRefresh].
     *
     * It used to be only the first, with the rest synchronous on the grounds that
     * the read was cheap. It is not: it is every product with its photo, and done on
     * the main thread - twice more on every open, once more after every sale - it
     * was the few seconds the sale page took to appear, on the thread the floor plan
     * and every button on this screen are waiting on to draw.
     */
    private fun loadProductsFromDbAsync(onLoaded: () -> Unit = {}) {
        val ctx = requireContext()
        val generation = ++productCatalogGeneration
        productCatalogExecutor.execute {
            // Taken BEFORE the read, so an edit landing mid-read makes the next check
            // see a difference rather than being folded into a signature it missed.
            val signature = runCatching { catalogueSignature(ctx) }.getOrNull()
            val result = runCatching { buildProductsFromDb(ctx) }
                .onFailure { android.util.Log.e("RestaurantOrdersFragment", "Catalogue read failed", it) }
                .getOrNull()
            view?.post {
                // Dropped rather than applied: either this screen is gone, or a
                // newer load has already started and this one's result is exactly
                // what that one is about to overwrite anyway.
                if (!isAdded || generation != productCatalogGeneration) return@post
                if (result != null) {
                    // The cached tile photos are NOT thrown away here. Each is held
                    // under its photo's own fingerprint - see [GridProduct.imageKey] -
                    // so a dish whose picture was changed looks up a new key and is
                    // decoded again, and every other one is still there. Clearing on
                    // every read made each return to this screen decode the whole menu
                    // again as it scrolled.
                    allProducts = result.products
                    stockTrackingOn = result.stockTrackingOn
                    regionalNames = result.regionalNames
                    catalogueSignatureRead = signature
                    // Kept for the next sale screen this session opens - see [Shared].
                    Shared.store(result.products, result.stockTrackingOn, result.regionalNames, signature)
                }
                onLoaded()
            }
        }
    }

    /**
     * A fingerprint of everything the menu grid is built from - the products, their
     * rates, categories, units and regional names, and the settings that change how
     * they are read. Any edit to any of them moves it.
     *
     * One aggregate query per table: counts, highest ids, last edits and running
     * totals of the fields a screen shows, never a row. Microseconds against a full
     * read, which on 5,000 products is a second or more - so it can be asked every
     * time the screen comes back, and the menu re-read only when this says it moved.
     */
    private fun catalogueSignature(ctx: Context): String =
        com.example.synergic_pos_offline.utils.CatalogueSignature.of(ctx)

    /**
     * Re-reads the menu only if something it is built from has changed since it was
     * last read - see [catalogueSignature]. The check runs off the main thread; when
     * nothing moved, the grid is left exactly as it is, photos and scroll included.
     *
     * For coming back to this screen. A trip to Products or Settings is the only way
     * the menu changes, and most returns are from Checkout or a report, where it has
     * not - and re-reading 5,000 products on each of those was the pause on return.
     */
    private fun reloadProductsIfChanged() {
        if (view == null) return
        val ctx = requireContext()
        val before = catalogueSignatureRead
        productCatalogExecutor.execute {
            val now = runCatching { catalogueSignature(ctx) }.getOrNull()
            if (now != null && now == before) return@execute
            view?.post { if (isAdded) reloadProductsAndRefresh() }
        }
    }

    /**
     * After a sale: the stock counts on the tiles are the only thing a sale changes,
     * so only they are re-read - one query - and laid onto the menu already in hand.
     * Nothing at all when stock is not tracked, since then a sale changes nothing on
     * the grid. It used to re-read the whole catalogue after every settled order.
     */
    private fun refreshStockOnly() {
        if (view == null || !stockTrackingOn) return
        val ctx = requireContext()
        val menu = allProducts
        productCatalogExecutor.execute {
            val levels = runCatching {
                val db = com.example.synergic_pos_offline.database.DatabaseHelper.getInstance(ctx).readableDatabase
                com.example.synergic_pos_offline.database.StockDao(ctx).levels(currentStoreId(db)?.toInt() ?: 0)
            }.getOrNull() ?: return@execute
            val updated = menu.map { gp ->
                val level = gp.product.id.toLongOrNull()?.let { levels[it] }
                val state = com.example.synergic_pos_offline.utils.StockBadge.stateOf(level)
                val qty = level?.quantity ?: 0.0
                if (state == gp.product.stock && qty == gp.product.stockQty) gp
                else gp.copy(product = gp.product.copy(stock = state, stockQty = qty))
            }
            // Nothing on the grid moved - leave it, scroll position and all.
            if (updated.indices.none { updated[it] !== menu[it] }) return@execute
            view?.post {
                // Only onto the menu it was worked out from: a full read that landed in
                // the meantime already carries the new counts.
                if (!isAdded || allProducts !== menu) return@post
                allProducts = updated
                Shared.store(updated, stockTrackingOn, regionalNames, catalogueSignatureRead)
                refreshProducts?.invoke()
                // New counts are new suggestion rows (the Low/Out badge) - built now,
                // not on the next key typed.
                view?.post {
                    if (isAdded) {
                        suggestions?.prepare(suggestionPool())
                        suggestionsName?.prepare(suggestionPool())
                    }
                }
            }
        }
    }

    /**
     * The actual catalogue read - everything [loadProductsFromDbAsync] runs off
     * the main thread. Touches [ctx] and the database only; nothing here reads or
     * writes a fragment field, which is what makes it safe to run on another
     * thread at all - see [PosBillingFragment.buildCatalogue], the grocery sale
     * screen's own version of the same split.
     */
    private fun buildProductsFromDb(ctx: Context): ProductCatalogueResult {
        val db = com.example.synergic_pos_offline.database.DatabaseHelper.getInstance(ctx).readableDatabase
        // One query for the whole catalogue's regional names, same as the Products
        // master's own table and the grocery sale screen - see [RegionalName.map].
        val regionalNames = com.example.synergic_pos_offline.utils.RegionalName.map(ctx)
        val store = currentStoreId(db)
        val cats = com.example.synergic_pos_offline.database.CategoryDao(ctx)
            .getAll().associate { it.id to it.name }
        val multipleRates = SettingsCache.value(ctx, "G", "Item Rate") == "M"
        val language = AppLanguage.of(ctx)

        // Read once for the whole grid, and only while stock is tracked - with the
        // flag off this screen never asks the stock tables anything, exactly as the
        // grocery sale screen does not.
        val stockOn = com.example.synergic_pos_offline.database.GeneralSettingsDao.isStockEnabled(ctx)
        val levels = if (stockOn) {
            com.example.synergic_pos_offline.database.StockDao(ctx).levels(store?.toInt() ?: 0)
        } else emptyMap()

        val productSort = com.example.synergic_pos_offline.database.GeneralSettingsDao.productSort(ctx)

        // Every product's rate and every unit, read once each rather than a rate
        // query and a unit query PER PRODUCT - see [loadRateMaps] and
        // [loadUnitCache]. A shop with a few hundred dishes used to turn opening
        // this screen into a few hundred extra round trips to SQLite; reading both
        // tables whole, up front, is what actually keeps this screen opening at
        // once regardless of how large the menu has grown.
        val nameRates = HashMap<Long, MutableMap<Long, RateRow>>()
        val (defaultRates, ratesByProduct) = loadRateMaps(db, multipleRates, nameRates)
        val unitCache = loadUnitCache(db)

        val out = mutableListOf<GridProduct>()
        db.query(
            "md_products",
            // The photo's size and last edit, never the photo - see GridProduct.imageKey.
            arrayOf("id", "product_name", "bar_code", "hsn_code", "category_id", "food_type", "spice_level", "availability", "prep_time",
                "COALESCE(length(product_image), 0)", "modified_at"),
            (if (store != null) "store_id = ?" else null),
            store?.let { arrayOf(it.toString()) },
            null, null, productSort.orderBy
        ).use { c ->
            while (c.moveToNext()) {
                // Only sellable items reach the Add Item grid: a product explicitly set
                // Unavailable in the master is hidden. Unset (blank) counts as available.
                if (c.getString(7)?.equals("Unavailable", ignoreCase = true) == true) continue
                val idLong = c.getLong(0)
                val id = idLong.toString()
                val name = c.getString(1).orEmpty()
                // The SKU is the product's own id; the barcode is searched on too.
                val sku = id
                val barcode = c.getString(2).orEmpty()
                val hsn = c.getString(3)?.takeIf { it.isNotBlank() } ?: "0000"
                val catName = cats[c.getLong(4)].orEmpty()
                val foodType = c.getString(5).orEmpty()
                val spice = c.getString(6).orEmpty()
                val prepTime = c.getString(8).orEmpty()
                val photoStamp = com.example.synergic_pos_offline.utils.ThumbnailCache
                    .productStamp(c.getLong(9), c.getString(10))

                val rate = defaultRates[idLong]
                val (unitSymbol, allowFraction) = unitCache[rate?.unitId] ?: ("" to false)
                val rates = if (multipleRates) ratesByProduct[idLong].orEmpty() else emptyList()
                val level = if (stockOn) levels[idLong] else null
                out.add(
                    GridProduct(
                        ProductEntryDialog.Product(
                            id = id, name = name, sku = sku, category = catName, price = rate?.rate ?: 0.0,
                            hsn = hsn, unit = unitSymbol, allowFraction = allowFraction,
                            cgst = rate?.cgst ?: 0.0, sgst = rate?.sgst ?: 0.0, vat = rate?.vat ?: 0.0,
                            igst = rate?.igst ?: 0.0,
                            discValue = rate?.discValue ?: 0.0, discType = rate?.discType, rates = rates,
                            stock = com.example.synergic_pos_offline.utils.StockBadge.stateOf(level),
                            stockQty = level?.quantity ?: 0.0
                        ),
                        foodType = foodType, spice = spice, barcode = barcode,
                        prepTime = prepTime,
                        displayName = com.example.synergic_pos_offline.utils.RegionalName.forScreen(
                            regionalNames, language, name
                        ),
                        imageKey = photoStamp,
                        ratesByName = nameRates[idLong].orEmpty().mapValues { (_, r) ->
                            val (sym, frac) = unitCache[r.unitId] ?: (unitSymbol to allowFraction)
                            PricedRate(
                                r.rate, r.cgst, r.sgst, r.vat, r.igst,
                                r.discValue, r.discType, sym, frac
                            )
                        }
                    )
                )
            }
        }
        return ProductCatalogueResult(out, stockOn, regionalNames)
    }

    /** One product's default rate row - the fields [buildProductsFromDb] used to
     *  read with a per-product query. */
    private data class RateRow(
        val rate: Double, val cgst: Double, val sgst: Double, val vat: Double,
        val discValue: Double, val discType: String?, val unitId: Long?,
        val igst: Double = 0.0
    )

    /**
     * Every product's default rate, and (in Multiple-rate mode) every rate on it,
     * in one pass over md_product_rates instead of one query per product.
     *
     * Ordered `product_id ASC, "default" DESC, id ASC` - the same tie-break the old
     * per-product query used (`"default" DESC, id ASC` with a `product_id = ?`
     * filter) - so the first row seen for a product is exactly the row that query
     * would have returned.
     */
    private fun loadRateMaps(
        db: android.database.sqlite.SQLiteDatabase,
        multipleRates: Boolean,
        /**
         * Filled with every product's rate under each Rate Name master id - the first
         * row per (product, rate name) in the same default-first order. What a
         * section's price list prices a dish at; see [sectionPriced].
         */
        nameRates: MutableMap<Long, MutableMap<Long, RateRow>> = HashMap()
    ): Pair<Map<Long, RateRow>, Map<Long, List<ProductEntryDialog.Rate>>> {
        val defaults = linkedMapOf<Long, RateRow>()
        val allByProduct = if (multipleRates) linkedMapOf<Long, MutableList<ProductEntryDialog.Rate>>() else null
        // A rate carrying only its NAME as text (an older upload) is matched to the
        // master row of that name, ignoring case, spaces and underscores - "Rate 2",
        // "rate2", "RATE_2" - so it prices by section like a linked one.
        val masterIdByName = HashMap<String, Long>()
        runCatching {
            db.rawQuery(
                "SELECT id, rate_name FROM ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_RATE_NAME} " +
                    "ORDER BY is_active DESC, id ASC", null
            ).use { m ->
                while (m.moveToNext()) {
                    val key = normalizedRateName(m.getString(1))
                    if (key.isNotEmpty()) masterIdByName.putIfAbsent(key, m.getLong(0))
                }
            }
        }
        db.query(
            "md_product_rates",
            arrayOf(
                "product_id", "rate_name", "rate", "cgst_rate", "sgst_rate",
                "vat_rate", "discount", "discount_type", "unit_id", "igst_rate", "rate_name_id"
            ),
            null, null, null, null, "product_id ASC, \"default\" DESC, id ASC"
        ).use { c ->
            while (c.moveToNext()) {
                if (c.isNull(0)) continue
                val pid = c.getLong(0)
                val rate = if (c.isNull(2)) 0.0 else c.getDouble(2)
                val cgst = if (c.isNull(3)) 0.0 else c.getDouble(3)
                val sgst = if (c.isNull(4)) 0.0 else c.getDouble(4)
                val vat = if (c.isNull(5)) 0.0 else c.getDouble(5)
                val discValue = if (c.isNull(6)) 0.0 else c.getDouble(6)
                val discType = c.getString(7)
                val unitId = if (c.isNull(8)) null else c.getLong(8)
                val igst = if (c.isNull(9)) 0.0 else c.getDouble(9)

                val row = RateRow(rate, cgst, sgst, vat, discValue, discType, unitId, igst)
                if (!defaults.containsKey(pid)) defaults[pid] = row
                val rateNameId = if (!c.isNull(10)) c.getLong(10)
                    else masterIdByName[normalizedRateName(c.getString(1))]
                if (rateNameId != null) nameRates.getOrPut(pid) { HashMap() }.putIfAbsent(rateNameId, row)
                if (allByProduct != null) {
                    val list = allByProduct.getOrPut(pid) { mutableListOf() }
                    list.add(
                        ProductEntryDialog.Rate(
                            name = c.getString(1)?.takeIf { it.isNotBlank() } ?: "Rate ${list.size + 1}",
                            rate = rate, cgst = cgst, sgst = sgst, vat = vat,
                            discValue = discValue, discType = discType, igst = igst
                        )
                    )
                }
            }
        }
        return defaults to (allByProduct ?: emptyMap())
    }

    /** A rate name reduced to what "Rate 2", "rate2" and "RATE_2" share. */
    private fun normalizedRateName(name: String?): String =
        name.orEmpty().lowercase().replace(" ", "").replace("_", "")

    // ---- Section price lists -----------------------------------------------------
    //
    // A section bills at the rate its Price List names (Section master): AC at Rate 2,
    // Cabin at Rate 3. So the menu on screen, and what a tap puts on the order, follow
    // the SELECTED order's section. A dish with no price under that rate falls back to
    // its Rate 1 price, and one with neither keeps its default. An order with no
    // section - Take Away, QSR - or a section with no price list bills at the default,
    // exactly as before. Lines already on an order keep the price they went on at.

    /** The Rate Name master id the selected order's section bills at, or null. */
    private var activeRateNameId: Long? = null

    /** This store's "Rate 1" - where a dish without the section's rate falls back to. */
    private var rate1RateNameId: Long? = null

    /**
     * [gp] priced for the selected order's section - see the note above. The whole
     * rate comes with the price: its taxes, discount and unit, so the order line, the
     * KOT and the bill all carry that rate rather than the default one's figures.
     */
    private fun sectionPriced(gp: GridProduct): ProductEntryDialog.Product {
        val want = activeRateNameId ?: return gp.product
        // A rate at ZERO counts as BLANK. A Rate 2 left empty in the product form is
        // saved as 0, and so is a sheet's RATE_2 cell of "0" - and pricing the dish at
        // that put it on the tile, and on the order, at ₹0. So the section's rate is
        // used only when it has a real price; otherwise Rate 1's, and where that is
        // blank too, the dish's default price.
        fun priced(id: Long?) = id?.let { gp.ratesByName[it] }?.takeIf { it.rate > 0.0 }
        val r = priced(want) ?: priced(rate1RateNameId) ?: return gp.product
        return gp.product.copy(
            price = r.rate, cgst = r.cgst, sgst = r.sgst, vat = r.vat, igst = r.igst,
            discValue = r.discValue, discType = r.discType,
            unit = r.unit.ifBlank { gp.product.unit }, allowFraction = r.allowFraction
        )
    }

    /**
     * Points the menu at [order]'s section's price list, redrawing the tiles and the
     * search pool only when that actually changes the rate - switching between two
     * tables of one section costs nothing.
     *
     * The section master is read here, not with the catalogue, so a price list changed
     * in the Section master applies the next time an order is opened.
     */
    private fun applySectionPricing(order: OrderCard?) {
        val ctx = context ?: return
        val section = order?.section?.trim().orEmpty()
        val wanted = if (section.isEmpty()) null else runCatching {
            com.example.synergic_pos_offline.database.SectionDao(ctx).getAll()
                .firstOrNull { it.name.trim().equals(section, ignoreCase = true) }?.priceListId
        }.getOrNull()
        if (wanted != null && rate1RateNameId == null) rate1RateNameId = findRate1Id()
        if (wanted == activeRateNameId) return
        activeRateNameId = wanted
        // The tiles print the price, and the suggestion rows carry it - both redrawn.
        suggestionPoolOf = null
        view?.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvProductGrid)
            ?.adapter?.notifyDataSetChanged()
    }

    /**
     * The unit of the rate [line] was put on the order at.
     *
     * An order line keeps its price and taxes but not its unit, which the checkout
     * and the bill read off the dish. The dish's default unit is right for a line
     * added at the default rate, and wrong for one added at a section's Rate 2 when
     * that rate is a half plate. So the dish's rates are searched for the one priced
     * as this line is - the rate it can only have come from - and its unit used; with
     * no such rate (a price typed by hand, or a rate since edited) the default unit.
     */
    private fun unitForLine(line: CartItem): String {
        val gp = allProducts.firstOrNull { it.product.id == line.productId.toString() } ?: return ""
        val match = gp.ratesByName.values.firstOrNull {
            kotlin.math.abs(it.rate - line.rate) < 0.005 && it.unit.isNotBlank()
        }
        return match?.unit ?: gp.product.unit
    }

    /** This store's "Rate 1" master row, matched as [normalizedRateName] matches. */
    private fun findRate1Id(): Long? = runCatching {
        val db = com.example.synergic_pos_offline.database.DatabaseHelper
            .getInstance(requireContext()).readableDatabase
        db.rawQuery(
            "SELECT id FROM ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_RATE_NAME} " +
                "WHERE replace(replace(lower(rate_name), ' ', ''), '_', '') = 'rate1' " +
                "ORDER BY is_active DESC, id ASC LIMIT 1", null
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    }.getOrNull()

    /** Every unit's symbol and fraction flag, read once rather than a query per
     *  product - md_units is a short master list, not something worth asking
     *  again for every row that names one. */
    private fun loadUnitCache(db: android.database.sqlite.SQLiteDatabase): Map<Long, Pair<String, Boolean>> {
        val out = mutableMapOf<Long, Pair<String, Boolean>>()
        db.query(
            "md_units", arrayOf("id", "unit_symbol", "fraction_flag", "unit_name"),
            null, null, null, null, null
        ).use { c ->
            while (c.moveToNext()) {
                // Resolved the way the printed bill resolves it, so the screen and
                // the slip never name the same unit differently.
                out[c.getLong(0)] = com.example.synergic_pos_offline.database.UnitDao
                    .shortNameOf(c.getString(1), c.getString(3)) to (c.getInt(2) == 1)
            }
        }
        return out
    }

    private fun currentStoreId(db: android.database.sqlite.SQLiteDatabase): Long? {
        com.example.synergic_pos_offline.utils.SessionManager.currentUser?.storeId
            ?.takeIf { it != 0 }?.let { return it.toLong() }
        db.query(
            com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_REGISTRATION,
            arrayOf("store_id"), null, null, null, null, "store_id ASC", "1"
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0) }
        return null
    }

    // ---- Products: the menu, on the page itself -----------------------------

    /** Redraws the product grid for the current search text and category. */
    private var refreshProducts: (() -> Unit)? = null

    /** Redraws the category tabs and the grid from [allProducts]; set up by [setupProductSection]. */
    private var onCatalogueLoaded: (() -> Unit)? = null

    /** onViewCreated has started this view's first catalogue read - see [onResume]. */
    private var catalogueReadThisView = false

    // ---- The slide-over order list ------------------------------------------

    /** Whether the active-order list is currently slid in over the menu. */
    private var ordersPanelOpen = false

    /** How long the list takes to slide in or out. */
    private val SLIDE_MS_VALUE = 220L

    /**
     * Slides the active-order list in over the page, or off it.
     *
     * Closed is the resting state: the list sits one panel-width to the left of the
     * screen and the menu has the whole page. Open brings it back to 0 with a dimmed
     * backdrop behind it. [animate] is false for the first pass, where there is nothing
     * to animate from.
     */
    private fun setOrdersPanelOpen(open: Boolean, animate: Boolean = true) {
        val root = view ?: return
        val panel = root.findViewById<View>(R.id.panelOrders) ?: return
        val scrim = root.findViewById<View>(R.id.vOrdersScrim) ?: return
        ordersPanelOpen = open

        // Before the first layout the panel has no width yet; its declared 320dp is
        // the same distance, so it stands in rather than leaving the panel on screen.
        val width = (if (panel.width > 0) panel.width else dp(320)).toFloat()
        val target = if (open) 0f else -width

        if (open) {
            scrim.alpha = 0f
            scrim.visibility = View.VISIBLE
        }
        if (animate) {
            panel.animate().translationX(target).setDuration(SLIDE_MS_VALUE)
                .withEndAction { if (!open) scrim.visibility = View.GONE }
                .start()
            scrim.animate().alpha(if (open) 1f else 0f).setDuration(SLIDE_MS_VALUE).start()
        } else {
            panel.translationX = target
            scrim.alpha = if (open) 1f else 0f
            scrim.visibility = if (open) View.VISIBLE else View.GONE
        }
    }

    /**
     * The menu section that sits beside the order: a search box, the categories as
     * tabs, and the products as a grid. Tapping a tile puts that item on the selected
     * table's order - the same add the Add Item popup used to do, without the popup.
     *
     * The catalogue is read once here rather than per tap; [reloadProductsAndRefresh]
     * re-reads it when something that changes it (a settled bill moving stock) happens.
     */
    private fun setupProductSection(root: View) {
        val ctx = requireContext()
        val accent = ThemeManager.getThemeColor(ctx)

        // TWO BOXES, THE GROCERY SALE SCREEN'S SPLIT. [etSearch] is the Product ID box
        // (id/SKU and barcode), [etSearchName] the Name box (name and barcode). Both
        // narrow the menu together while either holds text, and focusing one empties
        // the other - see PosBillingFragment's own [applyFilter]/[attachScanner], which
        // this mirrors so the two trades search the same way.
        val etSearch = root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etProductSearch)
        val etSearchName = root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etProductSearchName)
        val llCats = root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvProductCategories)
        val rv = root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvProductGrid)

        var selectedCat = "All"
        /** The Product ID box's text - matched against id, SKU and barcode. */
        var query = ""
        /** The Name box's text - matched against name and barcode. */
        var queryName = ""

        // Only when there is something TO clear. setText() fires the watcher below
        // whether or not the text actually changes, and that watcher refilters the
        // whole grid - see [refreshProducts]. Tapping a tile is overwhelmingly a
        // browse, not a search, so the box is already empty and every one of those
        // taps was paying for a refilter (a full re-sort of the whole menu, under
        // "All") that changed nothing on screen - which is exactly why adding felt
        // slower there than in one course.
        fun clearSearchIfAny() {
            if (!etSearch.text.isNullOrEmpty()) etSearch.setText("")
            if (!etSearchName.text.isNullOrEmpty()) etSearchName.setText("")
        }

        // Resolves a scanned code to one dish and puts it on the order - the same
        // Direct Add to Cart rule and quantity popup a tapped tile goes through,
        // via [onProductPicked]. Barcode first, then SKU, each matching EXACTLY
        // ONE dish - two sharing a code is a data problem, and guessing between
        // them would put the wrong one on the order without saying so. Used by
        // [ScanState] below. Returns whether it found one.
        fun resolveScannedCode(code: String): Boolean {
            val q = com.example.synergic_pos_offline.utils.SearchSuggestions.normalizeCode(code)
            if (q.isEmpty()) return false
            val hit = allProducts.singleOrNull {
                it.barcode.isNotBlank() &&
                    com.example.synergic_pos_offline.utils.SearchSuggestions.normalizeCode(it.barcode) == q
            } ?: allProducts.singleOrNull {
                it.product.sku.isNotBlank() &&
                    com.example.synergic_pos_offline.utils.SearchSuggestions.normalizeCode(it.product.sku) == q
            } ?: return false
            onProductPicked(sectionPriced(hit)) { clearSearchIfAny() }
            return true
        }

        val adapter = ProductAdapter(accent) { picked -> onProductPicked(picked) { clearSearchIfAny() } }
        // Seven to a row AT LEAST, and more wherever the width allows - the same rule
        // as the grocery sale screen's shelf, so the menu shows as much of itself as it
        // can at once and the same card comes out the same size in both trades.
        com.example.synergic_pos_offline.utils.ProductGrid.attach(rv)
        rv.adapter = adapter
        // Only a page of the menu is drawn at a time; the rest arrives as the grid is
        // scrolled. See GridPager - the filtered list itself is whole, so searching and
        // the category tabs still see every dish.
        val pager = com.example.synergic_pos_offline.utils.GridPager<GridProduct>(rv) { page ->
            adapter.submit(page)
        }

        // Category tabs, rebuilt whenever the catalogue is re-read so a newly added
        // category cannot be missing from the tabs until the screen is reopened.
        // The tabs are their own little list now, so the strip can be dragged into a
        // new order the same way the grocery screen's is. `catNames` IS the order -
        // the adapter reads it, the drag reorders it, and [rebuildTabs] refills it.
        val catNames = mutableListOf<String>()
        val catAdapter = ProductsCategoryTabs(catNames, accent, { selectedCat }) { picked ->
            selectedCat = picked
            refreshProducts?.invoke()
        }
        llCats.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(
            ctx, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false
        )
        llCats.adapter = catAdapter

        // Seeded once here, at the screen's own setup - not from inside [rebuildTabs],
        // which runs again on every catalogue reload - from whatever this shop last
        // dragged and saved. See [CategoryOrder.restore]'s own note on why.
        com.example.synergic_pos_offline.utils.CategoryOrder.restore(ctx)

        // Hold a tab to pick it up and drag it along the strip. Wired once, here -
        // not per rebuild - because the RecyclerView outlives the tabs in it.
        // "All" moves with the rest - it was held at position 0 while it could not be
        // dragged, which is no longer a reason for anything.
        com.example.synergic_pos_offline.utils.CategoryOrder.attach(
            recycler = llCats,
            onMove = { from, to ->
                catNames.add(to, catNames.removeAt(from))
                catAdapter.notifyItemMoved(from, to)
            },
            onDropped = {
                // The whole strip, "All" among them - dragged like any other tab, so
                // remembered like any other tab - and saved, so it survives a
                // logout too, not only this session.
                com.example.synergic_pos_offline.utils.CategoryOrder.persist(ctx, catNames)
            }
        )

        fun rebuildTabs() {
            // The menu hands these back in whatever order the dishes loaded in; the
            // shop may have dragged them into a selling order since. Applying it here
            // means re-reading the menu cannot quietly undo a drag - see [CategoryOrder].
            // "All" goes INTO the ordering rather than in front of it: it is draggable
            // like the rest, so wherever it was dropped is where a menu re-read has to
            // put it back.
            val fresh = com.example.synergic_pos_offline.utils.CategoryOrder.ordered(
                listOf("All") +
                    allProducts.map { it.product.category }.filter { it.isNotBlank() }.distinct()
            )
            if (fresh.none { it == selectedCat }) selectedCat = "All"
            catNames.clear()
            catNames.addAll(fresh)
            catAdapter.notifyDataSetChanged()
        }

        // The whole menu in tab order - see the note on "All" below - worked out once per
        // menu read and per tab order, not on every refilter. Filtering it keeps that
        // order, so a search under All never has to sort its matches again.
        var sortedAllOf: List<GridProduct>? = null
        var sortedAllTabs: List<String> = emptyList()
        var sortedAllCache: List<GridProduct> = emptyList()
        fun sortedAll(): List<GridProduct> {
            if (sortedAllOf !== allProducts || sortedAllTabs != catNames) {
                val rank = catNames.withIndex().associate { (i, name) -> name to i }
                sortedAllCache = allProducts.sortedBy { rank[it.product.category] ?: Int.MAX_VALUE }
                sortedAllOf = allProducts
                sortedAllTabs = catNames.toList()
            }
            return sortedAllCache
        }

        refreshProducts = {
            val q = query.trim().lowercase()
            val qn = queryName.trim().lowercase()
            val source = if (selectedCat == "All") sortedAll() else allProducts
            val matching = if (q.isEmpty() && qn.isEmpty() && selectedCat == "All") source else source.filter {
                (selectedCat == "All" || it.product.category == selectedCat) &&
                    // The ID box: SKU (serial number) and barcode - no name, no HSN.
                    (q.isEmpty() || it.product.sku.contains(q) || it.barcode.contains(q)) &&
                    // The Name box: name and barcode. ignoreCase rather than a
                    // lower-cased copy of every name on every refilter - 5,000 new
                    // strings a pass on a big menu. Barcode in both, since a scan is
                    // not something the operator chose a box for.
                    (qn.isEmpty() || it.product.name.contains(qn, ignoreCase = true) || it.barcode.contains(qn))
            }
            // UNDER "ALL", THE MENU IS GROUPED BY COURSE - in the tab order.
            //
            // "All" is the whole menu at once, and the whole menu in catalogue order is
            // a list nobody reads: starters, a sweet, a curry, another starter, in
            // whatever order the products happened to be entered. Ordering it by the
            // tabs above puts every drink together and every rice together, and puts
            // those blocks in the order the shop dragged its tabs into - so All reads
            // as the sections one after another rather than as an unsorted heap.
            //
            // Sorted only, never filtered: every dish that matched is still shown, in
            // the same one grid. And sortedBy is stable, so within a course the dishes
            // keep the order they already had.
            //
            // A dish whose category is blank, or names one no tab does, sorts last -
            // it belongs to no block, and putting it at the end is the one place it
            // does not break one. (Already so: [matching] came from [sortedAll].)
            pager.set(matching)
        }

        // ONE BOX'S WIRING, run once for each of the two boxes. Everything below used
        // to be written out for the single combined box; it is the same code, now
        // given the box, its own dropdown mode, the OTHER box, and which query it
        // feeds - exactly the shape of PosBillingFragment#wireSearchField.
        fun wireBox(
            field: com.google.android.material.textfield.TextInputEditText,
            mode: com.example.synergic_pos_offline.utils.SearchSuggestions.Mode,
            other: com.google.android.material.textfield.TextInputEditText,
            setQuery: (String) -> Unit
        ): com.example.synergic_pos_offline.utils.SearchSuggestions {
            // Typing does two things at once: it narrows the menu behind, as it always
            // has, and it drops the best few matches out of the box itself. The grid is
            // still the answer; the list is the shortcut to the top of it, which matters
            // on a menu deep enough that a match can be three rows below the fold.
            // The dropdown keeps to the box's own rule - see [SearchSuggestions.Mode] -
            // so a number in a dish's NAME cannot surface it in the ID box.
            val box = com.example.synergic_pos_offline.utils.SearchSuggestions(
                ctx, field, accent, mode
            ) { picked ->
                // Picking a suggestion does exactly what tapping its tile does - the same
                // Direct Add to Cart rule, the same quantity popup when it is off - so an
                // item cannot come onto the order by a different route than the grid's.
                allProducts.firstOrNull { it.product.id == picked.id }?.let { gp ->
                    onProductPicked(sectionPriced(gp)) { clearSearchIfAny() }
                }
            }

            // A scanned barcode that names one item goes straight onto the order, down the
            // same path a tapped tile takes - Direct Add to Cart and the quantity popup
            // both apply exactly as they do off the grid. Posted, because it fires from
            // inside the search box's own watcher and empties that box as its first act.
            box.onExactCode = { scanned ->
                allProducts.firstOrNull { it.product.id == scanned.id }?.let { gp ->
                    field.post { onProductPicked(sectionPriced(gp)) { clearSearchIfAny() } }
                }
            }
            // Named, not a bare trailing lambda, so the gun's own key handling below
            // can detach it around the buffer-management clears it does internally -
            // see [ScanState.clearFieldQuietly].
            // The grid follows the typing once it pauses, not on every key. Refiltering
            // re-lays every tile on screen, and doing that between one key and the next is
            // what held each letter back from appearing in the box.
            val refilter = Runnable { if (view != null) refreshProducts?.invoke() }
            val watcher = field.addTextChangedListener {
                val text = it?.toString().orEmpty()
                setQuery(text)
                field.removeCallbacks(refilter)
                field.postDelayed(refilter, SEARCH_REFILTER_DELAY_MS)
                // Suggested from the WHOLE menu, not the open category: someone who types
                // a dish name has named the dish, and hiding it because a different course
                // is selected would be answering a question they did not ask. The rows are
                // built once per menu read, not once per key - see [suggestionPool].
                box.update(text, suggestionPool())
            }
            // FOCUS WITHOUT THE KEYBOARD, the same split the grocery sale screen's own
            // search box makes - see PosBillingFragment.attachScanner's own note. This
            // screen holds the ID box focused from the moment it is reached (see
            // onResume), and focus alone raising a keyboard over the floor plan and
            // the menu on every visit is not what that focus is for; a deliberate tap
            // on the field still asks for one.
            field.showSoftInputOnFocus = false
            field.setOnClickListener {
                field.showSoftInputOnFocus = true
                (ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager)
                    ?.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
            field.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    // The two boxes never both hold a query - a leftover one in the
                    // other box would go on narrowing the menu invisibly. Focusing
                    // this one is the switch to it, so the other empties now.
                    other.takeIf { it.text?.isNotEmpty() == true }?.setText("")
                } else {
                    // A search that has been left behind must not float over the next
                    // screen, and back to silent so the NEXT visit is as quiet as this one.
                    field.showSoftInputOnFocus = false
                    box.dismiss()
                }
            }
            // The gun, read before the field - see [ScanState]. Left alone, its
            // thirteen digits would land in the box one at a time, refiltering the
            // whole menu on every one of them; this reads them at the key-event level
            // instead, the same way the grocery sale screen's own search box does.
            val scanState = ScanState(field, watcher, setQuery, ::resolveScannedCode, box)
            field.setOnKeyListener { _, keyCode, event ->
                if (event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                // Up/down steers the dropdown instead of moving the cursor through
                // empty air - see PosBillingFragment.attachScanner's own note. Enter
                // picks whatever row that left highlighted first, and only falls
                // through to the gun's own Enter handling when nothing is highlighted.
                when (keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> box.moveSelection(1)
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> box.moveSelection(-1)
                    android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        box.confirmSelection() || scanState.onKeyDown(keyCode, event)
                    else -> scanState.onKeyDown(keyCode, event)
                }
            }
            // The keyboard's Search key, and the Enter a hardware scanner sends after a
            // barcode: the query is finished either way, so the keyboard goes and the menu
            // - filtered to what was asked for - is left uncovered.
            field.setOnEditorActionListener { _, actionId, event ->
                val done = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                    actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                    event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
                if (done) { box.dismiss(); box.hideKeyboard() }
                done
            }
            return box
        }

        suggestions = wireBox(
            etSearch, com.example.synergic_pos_offline.utils.SearchSuggestions.Mode.CODES_ONLY, etSearchName
        ) { query = it }
        suggestionsName = wireBox(
            etSearchName, com.example.synergic_pos_offline.utils.SearchSuggestions.Mode.NAME_ONLY, etSearch
        ) { queryName = it }

        // Drawn from the catalogue already in hand - none on a first open, the last
        // one read when the screen comes back from the back stack - and redrawn when
        // the read onViewCreated started comes in. Reading it here, on the main thread,
        // is what used to hold the sale page up.
        // The search boxes' pools and indexes are built a moment after the menu is
        // drawn, not on the first key typed - see SearchSuggestions.prepare.
        val prepareSearch = {
            rv.post {
                if (isAdded) {
                    suggestions?.prepare(suggestionPool())
                    suggestionsName?.prepare(suggestionPool())
                }
            }
        }
        onCatalogueLoaded = {
            rebuildTabs()
            refreshProducts?.invoke()
            prepareSearch()
        }
        rebuildTabs()
        refreshProducts?.invoke()
        if (allProducts.isNotEmpty()) prepareSearch()
    }

    /** Shared clock for the search box's flush timer - see [ScanState]. */
    private val scanIdle = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Reads the gun straight off the key stream, so its digits never land in the
     * search box one at a time - the same mechanism the grocery sale screen's own
     * search box uses (see PosBillingFragment.ScanState), ported here because this
     * screen had none of it: every character of a scan was reaching the box's text
     * watcher untouched, refiltering the whole menu and rebuilding the suggestion
     * ranking once per digit - worse than the grocery screen ever was, since
     * nothing here was swallowing the burst at all. [onKeyDown] returns true for
     * the events it consumes.
     *
     * A gun in HID mode puts characters out 5-20ms apart; a person typing manages
     * nowhere near that. The first key of a burst is always let through, since at
     * that point it reads the same as someone typing - only a follow-on faster
     * than a hand switches this on and takes that first character back out.
     */
    private inner class ScanState(
        private val field: com.google.android.material.textfield.TextInputEditText,
        private val watcher: android.text.TextWatcher,
        private val onQueryChanged: (String) -> Unit,
        /** Resolves a finished scan to a product and puts it on the order, the
         *  same way [addScannedCode] does for the grocery sale screen - built
         *  locally in [setupProductSection] so it can reuse that scope's own
         *  [onProductPicked]/`clearSearchIfAny` rather than this class reaching
         *  back into it. Returns whether it found one. */
        private val resolveCode: (String) -> Boolean,
        /** This field's dropdown, dismissed when a scan empties the field - the
         *  burst's first digit has already queued it to open, and left alone it
         *  pops up over an item already on the order. See the grocery
         *  ScanState.clearFieldQuietly's own note. */
        private val box: com.example.synergic_pos_offline.utils.SearchSuggestions? = null
    ) {
        private val scanBuffer = StringBuilder()
        private var lastKeyTime = 0L
        private var scanning = false
        private var scanFlush: Runnable? = null

        fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
            if (keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
            ) {
                // The gun's terminator. Only ours to act on if we were mid-scan;
                // otherwise it is the operator pressing Enter and belongs to the
                // editor-action handler.
                return finishScan()
            }

            val ch = event.unicodeChar
            if (ch == 0) return false

            val gap = event.eventTime - lastKeyTime
            lastKeyTime = event.eventTime
            scheduleScanFlush()

            if (gap <= SCAN_GAP_MS && scanBuffer.isNotEmpty()) {
                // Too fast for a hand: this is a gun, and the burst started one
                // character ago - take that one back out of the field.
                if (!scanning) { scanning = true; clearFieldQuietly() }
                scanBuffer.append(ch.toChar())
                return true
            }

            // First key of a burst, or a human pace: keep it, show it, and wait to
            // see what follows.
            scanBuffer.setLength(0)
            scanBuffer.append(ch.toChar())
            scanning = false
            return false
        }

        /**
         * Resolves whatever the gun has spelled out. Returns whether it handled it.
         *
         * Guns that send no terminator are covered by [scheduleScanFlush], which
         * calls this once the keys stop; the buffer is cleared either way, so a
         * code cannot be resolved twice or bleed into the next scan.
         */
        fun finishScan(): Boolean {
            scanFlush?.let { scanIdle.removeCallbacks(it) }
            val code = scanBuffer.toString()
            scanBuffer.setLength(0)
            val wasScanning = scanning
            scanning = false
            if (!wasScanning || code.length < com.example.synergic_pos_offline.utils.SearchSuggestions.SCAN_MIN) return false
            clearFieldQuietly()
            // Not found is worth saying out loud: the code was swallowed, so a
            // silent failure would leave the operator with a beep, an unchanged
            // order and no idea which of the two happened.
            if (!resolveCode(code)) toast("No product with code $code")
            return true
        }

        /**
         * Empties the field without running the box's own text watcher - the gun
         * is managing its own buffer here, not asking to see a different menu, so
         * the refilter and the suggestion re-rank that watcher normally does for a
         * cleared box would be pure waste run for every character of every scan.
         * [onQueryChanged] still runs on its own, cheaply, so the screen's own
         * query state still ends up "" - the watcher is skipped only for the
         * expensive parts it would otherwise do on the way there.
         */
        private fun clearFieldQuietly() {
            field.removeTextChangedListener(watcher)
            field.setText("")
            field.addTextChangedListener(watcher)
            onQueryChanged("")
            box?.dismiss()
        }

        /** Resolves a scan that stopped without an Enter, shortly after the keys stop. */
        private fun scheduleScanFlush() {
            scanFlush?.let { scanIdle.removeCallbacks(it) }
            val flush = Runnable { if (scanning) finishScan() }
            scanFlush = flush
            scanIdle.postDelayed(flush, SCAN_FLUSH_MS)
        }
    }

    /**
     * A product tapped on the grid. Refuses politely when there is no order to put it
     * on, or the table is already billed; otherwise honours App Settings' Direct Add to
     * Cart - straight in at its default rate, or through the quantity popup.
     *
     * ONE EXCEPTION: A WEIGHED PRODUCT WITH A SCALE WIRED IN.
     *
     * A fractional unit used to force the popup open regardless, so the one setting whose
     * whole purpose is "do not stop and ask" stopped and asked on exactly the products a
     * busy counter taps most. That was removed, and a weighed item went on as 1 to be
     * corrected from its cart line (see editCartLine) afterwards.
     *
     * That holds only where the weight has to be TYPED. With a scale connected the popup
     * is not a question but the reading itself, arriving as the goods settle on the pan -
     * and the tap that opened it was the operator saying they are about to weigh
     * something. Adding 1 and making them go back to the line is the longer road.
     *
     * Narrow deliberately: no scale, or a dish not sold by weight, and the
     * straight-through add is exactly as it was.
     */
    private fun onProductPicked(picked: ProductEntryDialog.Product, onAdded: () -> Unit) {
        val order = currentOrder() ?: startCounterOrderForItem() ?: return
        if (order.completed) { toast("Table already billed — cannot add items"); return }
        val weighHere = picked.allowFraction &&
            com.example.synergic_pos_offline.utils.UsbScaleManager.isEnabled(requireContext())
        // Rupee Wise Quantity does not force the popup open - the same rule as grocery.
        // Direct Add on: the dish goes on as 1, and the amount is put in by tapping its
        // line in the cart (editCartLine's popup has the Amount box). Direct Add off:
        // the popup opens, with the Amount box when Rupee Wise is on.
        if (directAddToCart && !weighHere) {
            addToCart(picked, 1.0, picked.price)
            onAdded()
        } else {
            showProductEntry(picked) { onAdded() }
        }
    }

    /**
     * The order a dish tapped with NO order on screen goes onto, or null when there is
     * none it can go onto without asking.
     *
     * A counter serves the customer in front of it, so a dish tapped at the counter is
     * that customer's first item: the counter order starts on the tap and the dish
     * goes on it. This used to refuse with "select a table order first", and on a till
     * running QSR alone that was a dead end - the order-type bar hides itself when
     * there is only one mode to choose, the table picker stays shut with Dine In off,
     * and so nothing on the screen could start the order the refusal asked for. The
     * same after every settled QSR sale, which leaves nothing selected.
     *
     * Which counter: the one the bar is on, if that mode is still served, else the
     * first counter mode that is - Take Away, then QSR, as [fallbackCounterOrder]
     * reads them. A table cannot be guessed, so a dine-in-only shop, or a bar left on
     * Dine In, still asks for one and opens the picker to choose it.
     */
    private fun startCounterOrderForItem(): OrderCard? {
        val s = com.example.synergic_pos_offline.database.AppSettingsDao(requireContext()).load()
        val checked = view?.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
            R.id.segOrderType
        )?.checkedButtonId
        val type = when {
            checked == R.id.btnQsr && s.modeQsr -> TYPE_QSR
            checked == R.id.btnTakeAway && s.modeTakeaway -> TYPE_TAKE_AWAY
            // On Dine In with table service on: that is a table order, and only the
            // operator knows which table.
            s.modeDineIn -> null
            s.modeTakeaway -> TYPE_TAKE_AWAY
            s.modeQsr -> TYPE_QSR
            else -> null
        }
        if (type == null) {
            toast("Choose a table first")
            showChooseTableDialog()
            return null
        }
        openCounterOrder(type, announce = false)
        return currentOrder()
    }

    /**
     * Re-reads the catalogue off the main thread, then redraws the tabs and grid.
     * A newer read supersedes one still running - see [loadProductsFromDbAsync].
     */
    private fun reloadProductsAndRefresh() {
        if (view == null) return
        loadProductsFromDbAsync { onCatalogueLoaded?.invoke() }
    }

    // ---- Choose Table: table-grid modal ------------------------------------

    private data class TableTile(
        val code: String,
        val section: String,
        val status: String,
        val capacity: Int = 0,
        val waiter: String = ""
    )

    /**
     * The table picker: the same grid modal as Add Item, but tables as cards and their
     * sections as the category tabs. Tapping a table selects its order if it already has
     * one, or starts a new dine-in order on it when it is free.
     */
    private fun showChooseTableDialog() {
        // NO DINE IN, NO FLOOR PLAN.
        //
        // The picker is a grid of tables and the only thing it can do is start or open
        // a dine-in order. A restaurant that has switched Dine In off has no table
        // service to offer, so the modal would be a page of cards that cannot lead
        // anywhere - and on a counter-only till it would be covering the screen the
        // operator is actually trying to work on.
        //
        // The guard is HERE rather than at the seven places that call this. Some of
        // those are buttons, and some are follow-ups that raise the picker after
        // something else finished - a table freed, a bill settled, a split collapsed.
        // Gating each one would mean finding all seven and then remembering the eighth;
        // gating the picker itself is one rule that no caller can get around.
        if (!com.example.synergic_pos_offline.database.AppSettingsDao(requireContext())
                .load().modeDineIn
        ) return

        // Before the plan is drawn, not after: a split whose parts are all finished
        // with is table 1 again, and it has to be table 1 on the grid the operator is
        // about to read - not 1 A and 1 B that turn back into 1 the next time they
        // open it. See [collapseFinishedSplits].
        if (collapseFinishedSplits()) {
            view?.let { populateOrders(it, ThemeManager.getThemeColor(requireContext())) }
        }
        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_choose_table, null)
        val dialog = AlertDialog.Builder(ctx).setView(v).create()
        // Everything BELOW THE HEADER, not the whole display.
        //
        // The floor plan still takes every pixel it is given, but the app's own header
        // is not one of them: covering it left the operator inside a full-screen sheet
        // with no title, no menu and no way back showing - the picker looked like a
        // different app rather than a panel of this one. See [fitBelowHeader].
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.TOP)
            // AND THE HEADER STAYS LIVE while it is open.
            //
            // Uncovering it was only half of it. A dialog dims everything behind it
            // and swallows every touch on the screen, not just the touches inside its
            // own bounds - so the header was showing through greyed and dead, which
            // reads as a header that has been disabled rather than one left available.
            //
            // NOT_TOUCH_MODAL hands touches outside the window to whatever is behind,
            // which here is only ever the header strip; clearing DIM_BEHIND paints it
            // at full strength. The hamburger, the back arrow and the rest work while
            // the plan is up.
            //
            // It also settles something that was wrong before: a tap outside used to
            // dismiss the picker, and dismissing without a table starts a take-away -
            // so reaching for the menu abandoned the floor plan and opened a token.
            // The picker is now left by its own close button or the back press, both
            // of which still work; the header does what the header does.
            addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        fitBelowHeader(dialog)

        val llCats = v.findViewById<LinearLayout>(R.id.llTableSections)
        val rv = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvTables)
        val emptyNote = v.findViewById<TextView>(R.id.tvNoTables)

        // A var: re-read when a table changes from the mobile app - see livePickerRefresh.
        var tables = loadTables()
        // The floor as it stands, beside the plan itself - see [fillActiveSummary].
        fillActiveSummary(v, accent)
        // The floor in three numbers, beside the choice of order kind - see the
        // layout's own note on [R.id.llTableStatusCounts]. Read off every table
        // [lookOf] would paint the same colour for, split parts included, so a count
        // here never disagrees with what the grid below is actually showing.
        fillTableStatusCounts(v, tables)
        // The rooms themselves, and nothing else: AC, Non AC, Terrace. There is no
        // All chip - a floor plan is read one room at a time, because that is how a
        // room is stood in, and "every table in the building at once" is a view of
        // the plan nobody serves from. It also cost the grid its shape: eight cards
        // to a row lays out AS the room only while the row belongs to one.
        val catNames = loadSectionNames().distinct()
        var selectedCat = catNames.firstOrNull().orEmpty()

        // Closing the picker without choosing a table means the next order is not a
        // table order - so it becomes a take-away one rather than leaving the screen
        // on nothing. See the dismiss listener below for the one case it does not.
        var pickedATable = false

        // Set when the action band below has already answered for this picker - by
        // starting an order of its own, or by handing over to Table Actions. The
        // dismiss listener's take-away fallback then stands aside: it is for a picker
        // closed with no answer given, and the band is an answer. Without it, tapping
        // QSR would start a QSR order and the dismiss would start a take-away on top
        // of it, and choosing Transfer would abandon the table being transferred.
        var bandHandled = false

        // A CLEANING OR BLOCKED TABLE KEEPS THE PLAN OPEN. Every other tap closes it,
        // as it always has.
        //
        // Those two are the states a table passes THROUGH rather than sits in: a table
        // being wiped down or taken out of service is one the operator will pick a
        // different table instead of, there and then. Dismissing on the refusal shut
        // the floor plan and dropped them on the sale screen, so choosing the next
        // table meant opening the plan again.
        //
        // Reserved and Occupied are left exactly as they were. They are answers about a
        // table that is somebody's, and the operator's next move after one of those is
        // not necessarily another table on this plan.
        val adapter = TableAdapter(accent) { t ->
            // Named with its room in every message: the number on its own belongs to
            // one table per section.
            val named = if (t.section.isBlank()) t.code else "${t.code} (${t.section})"

            // A SPLIT PART reads its status off the tile. Its status lives in
            // md_subtable, not md_table, so asking TableDao about "4 B" comes back
            // with nothing - which read as "no status recorded", i.e. free, and let
            // a part that was already taken start a second order on itself.
            val status = if (t.code.contains(" ")) t.status
            else TableDao(requireContext()).statusOf(t.code, t.section)
            val free = status.isNullOrBlank() || status.equals("Available", ignoreCase = true)

            // A FREE TABLE IS A FREE TABLE, even one that was merged away earlier.
            //
            // [performMerge] hands the merged-away tables straight back to the floor, so
            // table 2 is empty and seatable the moment its food moved onto table 1's
            // bill. But the kept order goes on naming it in merged_tables - that is how
            // the bill still reads "1 + 2" - and tapping table 2 followed that record
            // and re-opened table 1's bill. New guests at table 2 got the previous
            // party's bill, and their first dish went onto it.
            //
            // The floor status decides, not the record: free means a new order on this
            // table, and from there it is an ordinary separate table with its own KOT,
            // its own bill and nothing to do with the merge it used to be part of.
            val own = orderFor(t.code, t.section)
            if (own == null && free) {
                pickedATable = true
                dialog.dismiss()
                openNewOrder(t.code, t.section, "", "Dine In")
                toast("Order created for table $named")
                return@TableAdapter
            }

            // A MERGED TABLE THAT IS STILL HELD OPENS THE BILL IT WAS MERGED INTO.
            //
            // Merges made before tables were freed at merge time keep theirs Occupied
            // with no order of their own, and the one thing such a table is tapped for
            // is the bill its guests are on. Answering "Table 5 A is Occupied" is true
            // and useless.
            val existing = own ?: orderMergedInto(t.code)
            if (existing != null) {
                pickedATable = true
                dialog.dismiss()
                selectOrder(existing)
                toast(
                    if (existing.id.equals(t.code, ignoreCase = true)) "Table $named selected"
                    else "Table $named is merged into ${existing.id} — showing that bill"
                )
            } else {
                // No bill to open and no order to start. Cleaning and Blocked hold the
                // plan up so the next table can be picked straight away; anything else
                // closes it, which is what every refusal used to do. See the note on
                // the adapter above.
                //
                // Each of the two says what the state MEANS and what to do about it,
                // rather than reading the status field back. "Table 4 is Cleaning" is
                // the database's sentence, not an answer: it leaves the operator to
                // work out whether they are being told to wait, to pick another table,
                // or to go and change something.
                val cleaning = status.equals("Cleaning", ignoreCase = true)
                val blocked = status.equals("Blocked", ignoreCase = true)
                if (!cleaning && !blocked) {
                    pickedATable = true
                    dialog.dismiss()
                }
                toast(
                    when {
                        cleaning ->
                            "Table $named is being cleaned — pick another table, or take it once it is ready"
                        blocked ->
                            "Table $named is blocked and cannot take an order — change its status in the Table master"
                        else -> "Table $named is $status"
                    },
                    // The floor plan is still up behind these two, so the message has
                    // the room to be read without holding anything up.
                    long = cleaning || blocked
                )
            }
        }
        // Eight across: a floor is read as a plan, and eight to a row fits a whole
        // section on screen without scrolling - which is what makes it look like the
        // room rather than a list of tables.
        rv.layoutManager = androidx.recyclerview.widget.GridLayoutManager(ctx, 8)
        rv.adapter = adapter

        fun refresh() {
            // The room whose chip is lit, and nothing else. The search that used to
            // lift the section is gone, and with it the case where a card had to name
            // its own room - every card on screen now belongs to the room named above
            // it, so the section line on the card would only repeat the chip.
            val shown = tables.filter { catNames.isEmpty() || it.section == selectedCat }
            adapter.submit(shown, showSection = false)
            emptyNote.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        }

        // While this plan is up, a table settled from the mobile app redraws it: the
        // statuses, the counts and the active-orders summary, read fresh.
        livePickerRefresh = {
            tables = loadTables()
            fillActiveSummary(v, accent)
            fillTableStatusCounts(v, tables)
            refresh()
        }

        // Sections read as chips across the top - the categories of this grid. A store
        // with none set up gets no strip at all, rather than an empty band of padding
        // above the grid.
        v.findViewById<View>(R.id.svTableSections).visibility =
            if (catNames.isEmpty()) View.GONE else View.VISIBLE
        val tabViews = linkedMapOf<String, TextView>()
        catNames.forEach { c ->
            val tv = TextView(ctx).apply {
                text = c
                textSize = 16f
                setPadding(dp(16), dp(9), dp(16), dp(9))
                setOnClickListener {
                    selectedCat = c
                    styleSectionChips(tabViews, selectedCat, accent)
                    refresh()
                }
            }
            (tv.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2, -2)).let {
                it.marginEnd = dp(8); tv.layoutParams = it
            }
            tabViews[c] = tv
            llCats.addView(tv)
        }
        styleSectionChips(tabViews, selectedCat, accent)

        // ---- The order band: what kind of order, and who for ---------------------
        //
        // Dine In is what this dialog already IS - the grid below is the dine-in flow -
        // so it starts checked and choosing it only says so. The other two have no
        // table to pick, so they do not wait for one: they start the order and the
        // picker gets out of the way, which is the whole reason a counter mode is
        // reached from here rather than through a floor plan it will never use.
        //
        // Both go through [openCounterOrder], the same path the Take Away and QSR
        // buttons on the sales page take, so an order started from the picker is the
        // same order started the other way - one token sequence, one reuse rule, one
        // set of buttons enabled at the far end.
        val segMode = v.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
            R.id.segPickerMode
        )
        // OPENS ON THE MODE ALREADY SELECTED, mirrored off the sales page's own
        // segment rather than always starting on Dine In.
        //
        // The band and the segment behind it answer the same question, so the picker
        // opening on Dine In while the screen underneath said Take Away made the two
        // disagree about what the operator had already chosen - and the mode the
        // picker showed was the one it had decided for itself, not the one in force.
        // Reflecting it means the band always reports before it collects.
        //
        // THAT MIRRORING IS WITHDRAWN: THE PICKER ALWAYS OPENS ON DINE IN.
        //
        // The picker is raised on its own after a KOT is sent, a bill is settled or the
        // screen is opened, and by then the page behind may still be sitting on Take
        // Away or QSR from the order just finished. Mirroring that lit Take Away/QSR on
        // the band while the grid underneath listed dine-in tables - a band and a plan
        // that contradicted each other, with the wrong button shown as chosen. The grid
        // here is always the dine-in floor, so the band says Dine In; Take Away and QSR
        // are still one tap away and start their order when pressed. (Picker is only
        // ever shown when Dine In is enabled - see the guard at the top.)
        segMode.check(R.id.btnModeDineIn)
        // The band offers the same three modes as the page behind it, so it hides the
        // same ones. Without this a shop that had switched its counter off would still
        // be offered Take Away here - the one place the choice is most likely to be
        // made, since this is the dialog that starts an order.
        applyEnabledModes(segMode, R.id.btnModeDineIn, R.id.btnModeTakeAway, R.id.btnModeQsr)

        /** Starts a counter order of [type] and lets the picker go. */
        fun startCounter(type: String, then: (() -> Unit)? = null) {
            bandHandled = true
            dialog.dismiss()
            openCounterOrder(type)
            then?.invoke()
        }

        // CLICKS, not the group's checked-change.
        //
        // Now that the band can open with Take Away or QSR already lit, a checked
        // listener would go deaf on exactly the button the operator is most likely to
        // press: tapping the mode that is already checked changes nothing, so it
        // reports nothing, and the tap would do nothing at all.
        //
        // A click always arrives. The group still owns the lit state, so the two do
        // not fight - it decides what the band LOOKS like, these decide what it DOES.
        v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnModeTakeAway)
            .setOnClickListener { startCounter(TYPE_TAKE_AWAY) }
        v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnModeQsr)
            .setOnClickListener { startCounter(TYPE_QSR) }
        // Dine In: stay on the floor plan and pick a table. Nothing to do but light up,
        // which the group has already done.

        // NO ADD CUSTOMER ON THE PICKER. It used to start a take-away and ask for the
        // customer straight after; it was taken off the table list. A customer is added
        // from the order panel's own Add Customer button once an order is open - see
        // [onAddCustomer].

        v.findViewById<ImageButton>(R.id.btnCloseChooseTable).setOnClickListener { dialog.dismiss() }

        // Closed without picking a table -> Take Away. Always.
        //
        // The picker is the only way into a dine-in order, so closing it without
        // choosing is the operator saying this order has no table - which is what a
        // take-away is. It opens by itself on the way into this screen, when Dine In is
        // tapped, and again after a KOT goes out, so "close it" is the answer to the
        // same question every time and gets the same reply.
        //
        // Unconditional on purpose. It was briefly limited to the case where no order
        // was selected, so that opening the floor plan mid-service to look at it and
        // closing it again did not abandon the table being served. That is a real
        // trade, and it is settled the other way: one rule the counter can predict
        // beats a rule that depends on what happened to be selected. Nothing is lost
        // either way - the table keeps its order, and it is one tap away in the list.
        //
        // Covers every way out at once: the close button, the back press, a tap
        // outside.
        // ...and not when the action band has already started one - see
        // ANY HEADER CONTROL CLOSES THE PICKER.
        //
        // The header is live while the plan is up (see the window flags above), so a
        // tap on it now does what it says - opens the drawer, goes back, goes home.
        // What it must not do is leave the floor plan hanging over the screen the
        // operator has just asked for.
        //
        // Hung on each control rather than on the bar itself: a ViewGroup's touch
        // listener only runs for touches its children did not take, which is every
        // touch except the ones that matter here.
        //
        // ACTION_DOWN, and returning false. The picker is gone by the time the finger
        // lifts, and the control still receives the whole gesture - so the tap both
        // closes the plan and does the thing it was aimed at, rather than being spent
        // on the closing.
        //
        // [bandHandled] because leaving by the header is not "closed without picking a
        // table": the operator is going somewhere else, and starting a take-away token
        // on their way out is not what reaching for the menu asked for.
        val headerBar = activity?.findViewById<ViewGroup>(R.id.headerBar)
        val headerControls = headerBar?.let { bar ->
            (0 until bar.childCount).map { bar.getChildAt(it) }
        }.orEmpty()
        val closeOnHeaderTouch = View.OnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && dialog.isShowing) {
                bandHandled = true
                dialog.dismiss()
            }
            false
        }
        headerControls.forEach { it.setOnTouchListener(closeOnHeaderTouch) }

        // [bandHandled]. Tapping QSR is an answer, so the fallback for "no answer
        // given" must not fire on top of it.
        dialog.setOnDismissListener {
            livePickerRefresh = null
            // Handed back before anything else: the listeners hold this dialog, and a
            // header that outlives it would go on trying to close one already gone.
            headerControls.forEach { it.setOnTouchListener(null) }
            // Closing the picker without choosing a table means "not a dine-in after
            // all", and the fallback opens a counter order instead. WHICH counter
            // order depends on what this restaurant serves: a place that has switched
            // Take Away off would otherwise be handed one here, by a dismiss rather
            // than by any button, and end up with a running order of a type it does
            // not sell. A dine-in-only place gets no order at all, which is the honest
            // answer when the one thing the picker was for has been declined.
            if (!pickedATable && !bandHandled && isAdded) fallbackCounterOrder()
        }

        ThemeManager.applyTheme(v)
        // After the theme pass, so it cannot repaint the chips out from under us.
        styleSectionChips(tabViews, selectedCat, accent)
        // AFTER THE THEME PASS, for the same reason the chips are - and it matters
        // more here. ThemeManager.applyTheme walks every MaterialButton and paints it
        // one flat colour; a segmented button needs TWO, a checked and an unchecked,
        // which is what [styleSeg] sets as a state list. Run before the pass, the
        // state list was flattened and the chosen mode came back looking like the
        // other two - no accent fill, no white label - which is the whole way a
        // segment says which one is selected.
        //
        // The sales page does this in [restyle], which is likewise its after-the-pass
        // pass. Same function, same moment, so the two bands match.
        styleSeg(segMode, accent)
        refresh()
        dialog.show()
        // Re-applied after show, which is where the window would otherwise fall back to
        // the theme's own sizing. Measured again too rather than reusing the first
        // answer: before show() the header may not have been laid out, and its height
        // is what the offset is made of.
        fitBelowHeader(dialog)
        stretchToWindow(v)
    }

    /**
     * Sizes and places [dialog] to fill everything under the app's header - the bar
     * carrying the hamburger, the back arrow and the screen title.
     *
     * The picker is still as big as it can be, because it is a floor plan and wants
     * the room. It just starts where the app's own content starts instead of over the
     * top of the header, so the menu and the way back stay where they always are while
     * it is open.
     *
     * ## Measured in ONE coordinate space
     *
     * Both the header and the content frame are read with getLocationOnScreen and then
     * subtracted, so the answer is the header's bottom edge expressed as an offset
     * INTO the content area - which is the space a dialog window's `y` is an offset
     * into. Reading the header in window coordinates and the height off the decor
     * view, as this first did, mixes two origins that differ by the status bar: the
     * dialog would be pushed down by that much again and hang off the bottom.
     *
     * Off the header itself rather than a fixed dp, because it carries a title, a
     * subtitle and a row of buttons, and its height follows the font scale.
     *
     * Falls back to filling the content area when the header is missing, hidden or not
     * yet laid out - which is the behaviour this replaces, so it is a safe thing to
     * land on rather than a broken one.
     */
    private fun fitBelowHeader(dialog: android.app.Dialog) {
        val window = dialog.window ?: return
        val content = activity?.findViewById<View>(android.R.id.content)
        val available = content?.height?.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels

        val header = activity?.findViewById<View>(R.id.headerBar)
        var top = 0
        if (content != null && header != null && header.height > 0 &&
            header.visibility == View.VISIBLE
        ) {
            val onScreen = IntArray(2)
            header.getLocationOnScreen(onScreen)
            val headerBottom = onScreen[1] + header.height
            content.getLocationOnScreen(onScreen)
            top = (headerBottom - onScreen[1]).coerceIn(0, available)
        }

        window.attributes = window.attributes.apply { y = top }
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, available - top)
    }

    /**
     * A full-screen window is not enough on its own: AlertDialog drops the root's own
     * height when it takes the view, and nests it in panels that are each only as tall
     * as what they hold - which is why the card stopped halfway down the screen. Walks
     * the chain from the card up to the window's content frame making every step as
     * tall as it can be, so the dialog fills the display however little is on it.
     */
    private fun stretchToWindow(root: View) {
        var view: View? = root
        while (view != null) {
            view.layoutParams?.let { lp ->
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                if (lp is LinearLayout.LayoutParams) lp.weight = 1f
                view!!.layoutParams = lp
            }
            if (view.id == android.R.id.content) return
            view = view.parent as? View
        }
    }

    /**
     * The section chips: the chosen one filled in the accent, the rest outlined.
     *
     * Chips rather than the underlined tabs the product grid uses - a floor is a place
     * and reads as a button you press, and it keeps the two grids visibly different.
     */
    private fun styleSectionChips(tabs: Map<String, TextView>, selected: String, accent: Int) {
        tabs.forEach { (name, tv) ->
            val on = name == selected
            tv.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                if (on) setColor(accent)
                else { setColor(Color.WHITE); setStroke(dp(1), 0xFFDDE1E6.toInt()) }
            }
            tv.setTextColor(if (on) Color.WHITE else 0xFF6B7280.toInt())
            tv.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    /**
     * The colour a table's status is drawn in: the card's border and label, and the
     * tint of its icon. [fill] is the same colour as the card's wash behind it.
     *
     * 'Billing' is the app's name for a table that has been billed and is waiting to
     * pay, which reads as Bill Pending on the floor plan.
     */
    private data class StatusLook(val label: String, val color: Int)

    /**
     * How much of [tableCode]'s order has already gone to the kitchen - the quantity,
     * summed across its lines, not the number of lines.
     *
     * Quantity is what a kitchen and a floor both count in: two of one dish is two
     * plates to cook and two to carry, and a card reading "1" for them would be
     * counting something nobody in the building counts.
     *
     * Read from `kotQty` - the part of a line that has been sent - which is the same
     * figure Print KOT acts on, so the count on a card and that button agree.
     *
     * This is all the floor plan says about the kitchen now: a number, and no colour.
     * The card's fill was refined by the same reading and is not any more - see the
     * note in the adapter's bind.
     */
    private fun kotSentQty(tableCode: String, section: String): Double =
        orderFor(tableCode, section)?.items?.sumOf { it.kotQty } ?: 0.0


    /**
     * The same colour taken down towards black, for the border of a card filled with
     * it. Blended rather than listed as a seventh palette entry per status: it is the
     * one colour that is only ever an edge, and a table of hand-picked shades is a
     * table to keep in step every time a status colour moves.
     */
    private fun darken(color: Int, factor: Float = 0.72f): Int =
        ColorUtils.blendARGB(color, Color.BLACK, 1f - factor)

    /** The same colour lifted towards white - the top of a card's gradient. */
    private fun lighten(color: Int, amount: Float = 0.13f): Int =
        ColorUtils.blendARGB(color, Color.WHITE, amount)

    /** The active category tab's own fill - a warm gold, not derived from the
     *  theme colour, so the pressed-in tab reads the same on every theme. */
    private val ACTIVE_TAB_COLOR = 0xFFFFB300.toInt()

    /** The stored status behind a label the strip shows - the inverse of [lookOf]. */
    private fun statusFor(label: String): String =
        if (label == "Bill Pending") "Billing" else label

    private fun lookOf(status: String): StatusLook = when (status.trim().lowercase()) {
        "", "available" -> StatusLook("Available", 0xFF16A34A.toInt())
        "occupied" -> StatusLook("Occupied", 0xFFDC2626.toInt())
        // Written by older builds when a KOT was sent. The table was in use then and is
        // in use now, so it reads as occupied rather than as anything of its own.
        "kot printed" -> StatusLook("Occupied", 0xFFDC2626.toInt())
        // Kept for a table an older build left Reserved, though nothing sets it now
        // and neither the tally nor the legend carries it. Reading it back honestly
        // is still better than showing a table that was held as one that is free;
        // editing its section in the Table master settles it to Available.
        //
        // Violet rather than the amber it used to be: amber now says Cleaning, and two
        // statuses sharing a colour is the fault being fixed below.
        "reserved" -> StatusLook("Reserved", 0xFF7C3AED.toInt())
        "billing" -> StatusLook("Bill Pending", 0xFF2563EB.toInt())
        // CLEANING AND BLOCKED USED TO READ AS ONE COLOUR.
        //
        // Cleaning was a muted cyan (#0891B2) and Blocked a slate grey (#6B7280).
        // Different values, but at the size of a floor-plan card, under a gradient and
        // at a glance across a room, a desaturated cyan and a grey are the same colour -
        // and the cyan sat close to Bill Pending's blue as well, so three of the six
        // keys were competing in the same corner of the wheel.
        //
        // They are now at opposite ends of it, and each says something about the state:
        // amber is a table being turned around and about to come back, dark slate is
        // one deliberately out of service. Amber also matches how the rest of the app
        // marks something to wait for.
        "cleaning" -> StatusLook("Cleaning", 0xFFF59E0B.toInt())
        "blocked" -> StatusLook("Blocked", 0xFF475569.toInt())
        // Never fall back to Available: a status this does not know is still not proof
        // the table is free, and showing a taken table as free is the costly mistake.
        // A lighter grey than Blocked, so an unknown status does not pass for one.
        else -> StatusLook(status, 0xFF6B7280.toInt())
    }

    /** Every active section name for the Choose Table tabs. */
    private fun loadSectionNames(): List<String> {
        val db = com.example.synergic_pos_offline.database.DatabaseHelper.getInstance(requireContext()).readableDatabase
        val store = currentStoreId(db)
        val out = mutableListOf<String>()
        val where = if (store != null) "WHERE store_id = ? AND is_active = 1" else "WHERE is_active = 1"
        val args = store?.let { arrayOf(it.toString()) }
        db.rawQuery("SELECT section_name FROM md_section $where ORDER BY section_name", args).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
        }
        return out
    }

    /**
     * Every table with its section and current status, for the Choose Table grid -
     * with a SPLIT TABLE STANDING AS ITS PARTS rather than as itself.
     *
     * A split table is not one table any more. Its parts are what a waiter serves,
     * bills and settles, so they are what the floor plan has to offer: split table 4
     * three ways and the grid shows 4 A, 4 B and 4 C where the single card used to be,
     * each with its own colour for its own status. Before this the parts were not on
     * the plan at all - they existed only in the Active Orders list, so the one screen
     * a waiter picks a table from could not reach them, and table 4 sat there as a
     * single card whose colour spoke for parts that were doing different things.
     *
     * The parts take the parent's place in the order, so the plan still reads as the
     * room: they appear where table 4 was, lettered in turn, not appended at the end.
     */
    private fun loadTables(): List<TableTile> {
        val db = com.example.synergic_pos_offline.database.DatabaseHelper.getInstance(requireContext()).readableDatabase
        val store = currentStoreId(db)
        val out = mutableListOf<TableTile>()
        val where = if (store != null) "WHERE t.store_id = ?" else ""
        val args = store?.let { arrayOf(it.toString()) }
        val parts = loadSplitParts(db, store)
        db.rawQuery(
            "SELECT t.table_code, COALESCE(s.section_name,'') AS section, COALESCE(t.table_status,'Available'), " +
                "COALESCE(t.seating_capacity, 0), COALESCE(w.waiter_name, ''), t.id " +
                "FROM ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_TABLE} t " +
                "LEFT JOIN ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_SECTION} s ON s.id = t.section_id " +
                "LEFT JOIN ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_WAITERS} w ON w.id = t.waiter_id " +
                "$where ORDER BY s.section_name COLLATE NOCASE, CAST(t.table_code AS INTEGER), t.table_code",
            args
        ).use { c ->
            while (c.moveToNext()) {
                val code = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                val section = c.getString(1).orEmpty()
                val waiter = c.getString(4).orEmpty()
                // Parts are keyed by the table's own row id where they have one, and
                // by the parent code where they do not - parts split before the id was
                // recorded carry no table_id. Same fallback SubTableDao scopes by.
                val mine = parts[c.getLong(5).toString()] ?: parts[code]
                if (mine.isNullOrEmpty()) {
                    out.add(
                        TableTile(
                            code = code, section = section,
                            status = c.getString(2).orEmpty(),
                            capacity = c.getInt(3), waiter = waiter
                        )
                    )
                } else {
                    // NO SEAT COUNT ON A PART. The parent's capacity is the whole
                    // table's; printing it on each of four parts would say the table
                    // seats four times what it does. How a split table's seats divide
                    // is not recorded, so the honest answer is to say nothing.
                    mine.sortedBy { it.second }.forEach { (subCode, _, status) ->
                        out.add(
                            TableTile(
                                code = subCode, section = section,
                                status = status, capacity = 0, waiter = waiter
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    /**
     * Live split parts for the store, grouped by the parent they belong to. Each entry
     * is (sub_code, suffix, status).
     *
     * KEYED UNDER ONE KEY EACH, and that is the whole point of this function. A part
     * that knows its parent's table id is filed under that id ALONE; only a part with
     * no id recorded falls back to being filed under the parent's code.
     *
     * Filing every part under both keys is what made splitting Ac's table 1 appear to
     * split table 1 in every other room. Table codes repeat across rooms - Ac, No Ac
     * and Cabin each have a table 1 - so the code "1" is not a name for one table, and
     * a No Ac table 1 that found nothing under its own id fell through to the code and
     * picked up Ac's parts. The rooms then all showed 1 A and 1 B for a split that had
     * happened in one of them.
     */
    private fun loadSplitParts(
        db: android.database.sqlite.SQLiteDatabase, store: Long?
    ): Map<String, List<Triple<String, String, String>>> {
        val byKey = mutableMapOf<String, MutableList<Triple<String, String, String>>>()
        val where = if (store != null) "WHERE store_id = ?" else ""
        val args = store?.let { arrayOf(it.toString()) }
        db.rawQuery(
            "SELECT sub_code, suffix, COALESCE(table_status,'Available'), parent_code, table_id " +
                "FROM ${com.example.synergic_pos_offline.database.DatabaseHelper.Tables.MD_SUBTABLE} $where",
            args
        ).use { c ->
            while (c.moveToNext()) {
                val sub = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                val row = Triple(sub, c.getString(1).orEmpty(), c.getString(2).orEmpty())
                val key = if (!c.isNull(4)) c.getLong(4).toString()
                else c.getString(3)?.takeIf { it.isNotBlank() } ?: continue
                byKey.getOrPut(key) { mutableListOf() }.add(row)
            }
        }
        return byKey
    }

    private inner class TableAdapter(
        private val accent: Int,
        private val onPick: (TableTile) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<TableAdapter.VH>() {
        private val items = mutableListOf<TableTile>()
        /** Set while the grid is showing more than one room, so a repeated table
         *  number can still be told apart. */
        private var showSection = false
        fun submit(list: List<TableTile>, showSection: Boolean) {
            items.clear(); items.addAll(list)
            this.showSection = showSection
            notifyDataSetChanged()
        }
        inner class VH(v: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_table_tile, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            // One colour drives the whole card, and it is the TABLE'S OWN STATUS -
            // free, taken, waiting to pay. Nothing else.
            //
            // The fill used to be refined by where the order stood with the kitchen,
            // turning an occupied table purple while something was waiting to go and
            // teal once it had gone. That is a second thing to learn from the same
            // patch of colour, and it split "occupied" - the one state the floor plan
            // exists to show - across three shades that all mean the table is taken.
            // The kitchen's business is on the ticket and on the order panel; the
            // floor plan answers whether a table is free.
            val look = lookOf(t.status)

            // The card IS the status: filled with the colour outright, edged in a
            // darker cut of the same so it still has a shape against the white sheet
            // behind it. A pale wash of the colour read as decoration; a solid one
            // reads as the floor, from further away and at a glance.
            //
            // The edge is only a shade down (0.88) rather than the cut the border used
            // to take. At 1dp on a raised card it is there to stop the fill bleeding
            // into the sheet, not to draw a frame around it - a dark line that reads as
            // a frame turns a floor of cards into a floor of boxes.
            (holder.itemView as com.google.android.material.card.MaterialCardView).apply {
                setCardBackgroundColor(look.color)
                strokeColor = darken(look.color, 0.88f)
            }
            // The fill is laid on the body rather than the card, as a gradient: a
            // shade up at the top, a shade down at the foot. The range is deliberately
            // narrow - the card has to stay one colour to the legend, and a wide ramp
            // would make green-on-top read as a different key from green-at-the-foot -
            // but it is enough to give the card a body instead of a flat rectangle.
            //
            // The drawable carries the card's own corner radius as well as the colour.
            // The card would clip it to that shape anyway; matching it here means the
            // corners are right whether the clip happens or not.
            holder.itemView.findViewById<LinearLayout>(R.id.llTableBody).background =
                android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(lighten(look.color, 0.13f), darken(look.color, 0.90f))
                ).apply { cornerRadius = dp(16).toFloat() }
            // The number alone, set large - the card is already labelled "table" by
            // being on this grid. A coded one (a take-away token, a split part like
            // "5 A") is already a name, so it stands as it is, a size down to fit.
            holder.itemView.findViewById<TextView>(R.id.tvTableCode).apply {
                val numbered = t.code.all { it.isDigit() }
                text = t.code
                textSize = if (numbered) 30f else 20f
                setTextColor(Color.WHITE)
            }
            // Which room, and how many seats. The room shows while a search is crossing
            // rooms: table numbers restart in every section, so two cards can both say
            // "1" and the line under the number is what tells them apart.
            //
            // INVISIBLE when there is nothing to say, never GONE. A card that collapses
            // this line is shorter than the card beside it, and a row of eight that
            // steps up and down reads as if the steps meant something.
            holder.itemView.findViewById<TextView>(R.id.tvTableSeats).apply {
                val bits = mutableListOf<String>()
                if (showSection && t.section.isNotBlank()) bits.add(t.section)
                if (t.capacity > 0) bits.add("${t.capacity} seats")
                text = bits.joinToString("  ·  ")
                visibility = if (bits.isEmpty()) View.INVISIBLE else View.VISIBLE
                setTextColor(ColorUtils.setAlphaComponent(Color.WHITE, 0xB3))
            }
            // Tinted white and held back by the layout's own alpha - see the note on
            // it there: out at the corner it says "table" at a distance, and the
            // number in the body says which.
            holder.itemView.findViewById<android.widget.ImageView>(R.id.ivTableIcon)
                .imageTintList = ColorStateList.valueOf(Color.WHITE)
            // Nothing on the card spells the status out: [look] IS the card, kitchen
            // and all, and the legend under the grid keys it.
            //
            // What a fill cannot give is a number, so the count of what has gone to the
            // kitchen stays. Its digits take the card's own colour a shade down rather
            // than a fixed teal: on a white pill that reads against every fill, and it
            // ties the count to the card it is counting for.
            holder.itemView.findViewById<TextView>(R.id.tvKotCount).apply {
                val sent = kotSentQty(t.code, t.section)
                setTextColor(darken(look.color, 0.85f))
                if (sent <= 0.0) visibility = View.GONE
                else {
                    text = qtyText(sent)
                    visibility = View.VISIBLE
                }
            }
            holder.itemView.setOnClickListener { onPick(t) }
        }
        override fun getItemCount() = items.size
    }

    /**
     * The menu's category tabs.
     *
     * Built as a list rather than as views dropped into a row so the strip can be
     * reordered by holding a tab - see [com.example.synergic_pos_offline.utils.CategoryOrder].
     * The tabs themselves are made exactly as they were when this was a LinearLayout,
     * down to the padding and the underline, so only the way they are held changed.
     *
     * [names] is the live order: the drag reorders that list, and the strip follows.
     */
    private inner class ProductsCategoryTabs(
        private val names: List<String>,
        private val accent: Int,
        private val selected: () -> String,
        private val onPick: (String) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<ProductsCategoryTabs.VH>() {

        inner class VH(val tv: TextView) :
            androidx.recyclerview.widget.RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH =
            VH(TextView(parent.context).apply {
                textSize = 15f
                setPadding(dp(7), dp(7), dp(7), dp(9))
                layoutParams = android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })

        /** Every tab filled in the theme colour, white text throughout; the active
         *  one a shade darker rather than a colour of its own, so the strip still
         *  reads as one set with the one tab pressed in. */
        override fun onBindViewHolder(holder: VH, position: Int) {
            val name = names[position]
            val on = name == selected()
            holder.tv.text = name
            holder.tv.setTextColor(Color.WHITE)
            holder.tv.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            holder.tv.setBackgroundColor(if (on) ACTIVE_TAB_COLOR else accent)
            holder.tv.setOnClickListener {
                onPick(name)
                notifyDataSetChanged()
            }
        }

        override fun getItemCount() = names.size
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    private fun initials(name: String): String =
        name.split(" ").filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }

    private inner class ProductAdapter(
        private val accent: Int,
        private val onPick: (ProductEntryDialog.Product) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<ProductAdapter.VH>() {

        private val items = mutableListOf<GridProduct>()

        /**
         * Shows [list]. When it is the current list with more on the end - the next
         * page of the same menu, which is what [GridPager] hands over on a scroll -
         * only the new tiles are added. Redrawing the whole grid for that rebound
         * every tile already on screen, once per page, in the middle of the scroll.
         */
        fun submit(list: List<GridProduct>) {
            val appended = items.isNotEmpty() && list.size > items.size &&
                items.indices.all { list[it] === items[it] }
            if (appended) {
                val start = items.size
                items.addAll(list.subList(start, list.size))
                notifyItemRangeInserted(start, list.size - start)
            } else {
                items.clear(); items.addAll(list); notifyDataSetChanged()
            }
        }

        /** The tile's views, found once when it is made rather than on every bind. */
        inner class VH(v: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.tvName)
            val price: TextView = v.findViewById(R.id.tvPrice)
            val sku: TextView = v.findViewById(R.id.tvSku)
            val photo: android.widget.ImageView = v.findViewById(R.id.ivProductPhoto)
            val foodType: android.widget.ImageView = v.findViewById(R.id.ivFoodType)
            val spice: LinearLayout = v.findViewById(R.id.llSpice)
            val prep: TextView = v.findViewById(R.id.tvPrepBadge)
            val stock: TextView = v.findViewById(R.id.tvStock)
            /** Which photo this tile is waiting on, so a late decode cannot land on
             *  a tile that has since been recycled for another dish. */
            // Read by the photo decoder thread too, to skip a tile scrolled away.
            @Volatile var photoKey: String = ""
        }

        // The grocery sale screen's own tile, so the menu here and the shelf there are
        // one design rather than two that drift apart. What is particular to a
        // restaurant - the veg marker, the spice, the prep time - is laid on the photo,
        // where a grocery tile carries nothing and shows the same card it always did.
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_pos_product, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val gp = items[position]
            // Priced at the selected order's section rate (Rate 1 where the dish has no
            // price under it) - the same product a tap then puts on the order.
            val p = sectionPriced(gp)
            holder.name.text = gp.displayName
            holder.price.text = "₹ ${money(p.price)}"
            holder.sku.text = p.sku

            // Recycled tiles: a dish with no photo has to clear the one before it rather
            // than inherit it - the "no photo" caption behind shows through instead.
            //
            // THROUGH THE CACHE, SAMPLED DOWN, AND OFF THE MAIN THREAD. A photo already
            // decoded goes straight on; one that is not is decoded in the background
            // and set when it lands, if this tile is still showing that dish. Decoding
            // it here, in the bind, cost a frame or more per tile - on an eight-across
            // grid, a whole row of them at a time - and that was the scroll's stutter.
            //
            // Read FOR THIS DISH ALONE, when its tile is on screen - the catalogue no
            // longer carries any photo bytes. A tile flung past before its turn is
            // skipped unread - see ThumbnailCache.loadProduct.
            val stamp = gp.imageKey
            val idLong = p.id.toLongOrNull()
            val key = "${p.id}:$stamp"
            holder.photoKey = key
            val tile = com.example.synergic_pos_offline.utils.ThumbnailCache.TILE_PX
            val held = if (stamp.isEmpty() || idLong == null) null
                else com.example.synergic_pos_offline.utils.ThumbnailCache.cachedProduct(idLong, stamp, tile)
            when {
                stamp.isEmpty() || idLong == null -> {
                    holder.photo.setImageDrawable(null); holder.photo.visibility = View.INVISIBLE
                }
                held != null -> {
                    holder.photo.setImageBitmap(held); holder.photo.visibility = View.VISIBLE
                }
                else -> {
                    holder.photo.setImageDrawable(null); holder.photo.visibility = View.VISIBLE
                    com.example.synergic_pos_offline.utils.ThumbnailCache.loadProduct(
                        holder.itemView.context, idLong, stamp, tile,
                        wanted = { holder.photoKey == key }
                    ) { bmp ->
                        if (holder.photoKey != key) return@loadProduct
                        if (bmp != null) holder.photo.setImageBitmap(bmp)
                        else holder.photo.visibility = View.INVISIBLE
                    }
                }
            }

            bindFoodType(holder.foodType, gp.foodType)
            bindSpice(holder.spice, gp.spice)
            holder.prep.apply {
                val value = gp.prepTime.trim()
                if (value.isEmpty()) visibility = View.GONE
                else {
                    text = if (value.all { it.isDigit() }) "$value min" else value
                    visibility = View.VISIBLE
                }
            }

            com.example.synergic_pos_offline.utils.StockBadge.apply(holder.stock, p.stock, p.stockQty)
            holder.itemView.alpha =
                if (p.stock == com.example.synergic_pos_offline.utils.StockBadge.OUT) 0.5f else 1f
            holder.itemView.setOnClickListener { onPick(p) }
        }

        override fun getItemCount() = items.size
    }

    /** Veg / Non-Veg / Egg marker (hidden when the product has no food type set). */
    private fun bindFoodType(iv: android.widget.ImageView, foodType: String) {
        val res = when (foodType.lowercase()) {
            "veg" -> R.drawable.ic_food_veg
            "non-veg", "nonveg", "non veg" -> R.drawable.ic_food_nonveg
            "egg" -> R.drawable.ic_food_egg
            else -> 0
        }
        if (res == 0) iv.visibility = View.GONE
        else { iv.visibility = View.VISIBLE; iv.setImageResource(res) }
    }

    /**
     * Spice level as 1–3 chili icons (Mild / Medium / Hot).
     *
     * A tile's three chilies are made the first time it needs them and only shown or
     * hidden after that. They used to be taken down and built again on every bind,
     * which is three new views per tile per scroll for no change in what is drawn.
     */
    private fun bindSpice(container: LinearLayout, spice: String) {
        val count = when (spice.lowercase()) { "mild" -> 1; "medium" -> 2; "hot" -> 3; else -> 0 }
        // The badge is a chip on the photo now, so an unspiced dish has to take it off
        // the tile rather than leave an empty white square sitting there.
        container.visibility = if (count > 0) View.VISIBLE else View.GONE
        if (count == 0) return
        // Sized for the seven-across tile - three of these and their chip have to sit
        // in a corner of a photo barely 100dp wide.
        if (container.childCount != MAX_CHILIES) {
            container.removeAllViews()
            val size = dp(9)
            repeat(MAX_CHILIES) { i ->
                container.addView(android.widget.ImageView(container.context).apply {
                    layoutParams = LinearLayout.LayoutParams(size, size).also { it.marginStart = if (i == 0) 0 else dp(1) }
                    setImageResource(R.drawable.ic_chili)
                })
            }
        }
        for (i in 0 until MAX_CHILIES) {
            container.getChildAt(i).visibility = if (i < count) View.VISIBLE else View.GONE
        }
    }

    /**
     * Preparation time on the tile (clock icon + minutes). Hidden when the product has
     * no prep time set. A bare number is shown as "N min"; text already carrying a unit
     * (e.g. "15 min") is shown as entered.
     */
    private fun bindPrepTime(container: LinearLayout, label: TextView, prepTime: String) {
        val value = prepTime.trim()
        if (value.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        label.text = if (value.all { it.isDigit() }) "$value min" else value
        container.visibility = View.VISIBLE
    }

    // ---- Item detail popup + cart ------------------------------------------

    /** Opens the shared grocery product popup; on confirm the item joins the cart. */
    private fun showProductEntry(p: ProductEntryDialog.Product, onAdded: (() -> Unit)? = null) {
        // "Enter Quantity" (General Settings) decides whether the quantity can be
        // TYPED on this popup:
        //
        //   on  - the box is open, and opens on 1 with that 1 selected, so typing a
        //         figure replaces it and confirming without typing still adds one.
        //   off - the box is fixed at 1. The dish goes on as a single, and quantity is
        //         adjusted afterwards with the cart line's own steppers.
        //
        // NO FRACTION EXCEPTION HERE. Adding from the menu puts the dish on as a
        // single and nothing more; a fractional unit is weighed afterwards, by tapping
        // the line in the cart and typing the figure there - see editCartLine, which
        // does carry the exception.
        //
        // Splitting it that way keeps the menu grid quick. Ordering is mostly tapping
        // tiles, and a popup that stops for a decimal on every dish priced by weight
        // would slow the common case down for the sake of the uncommon one - the more
        // so with Enter Quantity deliberately switched off, which is a shop saying it
        // does not want to be asked.
        val quantityStatusOn = com.example.synergic_pos_offline.utils.SettingsCache
            .value(requireContext(), "G", "Quantity Status") == "1"
        val qtyEditable = quantityStatusOn
        // Manual Rate (App Settings) governs the rate box the same way it does in
        // grocery. It was not being passed at all, so the restaurant let a rate be
        // re-typed on every dish whatever the shop had set.
        val manualRateOn = com.example.synergic_pos_offline.utils.SettingsCache
            .value(requireContext(), "A", "Manual Rate") == "1"
        ProductEntryDialog.show(
            context = requireContext(),
            inflater = layoutInflater,
            product = p,
            startRate = p.price,
            // Always 1, never 0. Opening at zero makes an untouched confirm add
            // nothing, and the common case at a counter is one of something.
            startQty = 1.0,
            confirmLabel = "Add to cart",
            qtyEditable = qtyEditable,
            // Cursor in the quantity with the 1 selected, so the first key typed
            // replaces it rather than making 11.
            focusQty = qtyEditable,
            focusRate = manualRateOn,
            rateEditable = manualRateOn,
            taxEnabled = taxEnabled,
            taxInclusive = taxInclusive,
            itemwiseDiscountActive = itemwiseDiscountActive,
            discountPreTax = discountPreTax,
            amountEntry = rupeeWiseOn()
        ) { qty, rate ->
            addToCart(p, qty, rate)
            onAdded?.invoke()
        }
    }

    /**
     * App Settings' Rupee Wise Quantity - the Amount (₹) box on the product popup, in
     * restaurant mode as in grocery (see PosBillingFragment). Cache first, the table
     * when the cache has never held it; off unless a shop switched it on.
     */
    private fun rupeeWiseOn(): Boolean =
        com.example.synergic_pos_offline.utils.SettingsCache
            .value(requireContext(), "A", com.example.synergic_pos_offline.database.AppSettingsDao.KEY_RUPEE_WISE_QUANTITY)
            ?.let { it == "1" }
            ?: com.example.synergic_pos_offline.database.AppSettingsDao(requireContext()).load().rupeeWiseQuantity

    /**
     * Reopens a cart line in the product popup so its quantity or rate can be changed.
     *
     * [pendingOnly] follows the list the tap came from. The order panel shows the round
     * that has NOT gone to the kitchen, and states that round's quantity - so the popup
     * opens on the same figure the row showed, and what comes back is added to what was
     * already sent rather than replacing it. The More popup lists whole lines, so there
     * it is the whole line that opens.
     *
     * Without that, tapping a line reading "1" on a table that had already been sent 2
     * would open on 3 and, on confirm, silently cancel two plates the kitchen was
     * cooking.
     */
    private fun editCartLine(item: CartItem, pendingOnly: Boolean) {
        val order = currentOrder() ?: return
        if (order.completed) return toast("Table already billed")
        // The popup is built from the MENU entry, which carries the photo, the unit,
        // the fraction rule and the tax rates it needs. A line whose dish has since
        // been removed from the menu has no such entry - the line stays on the order
        // and stays billable, it just cannot be reopened here.
        val p = allProducts.firstOrNull { it.product.id == item.productId.toString() }?.product
            ?: return toast("${item.name} is no longer on the menu")

        val quantityStatusOn = com.example.synergic_pos_offline.utils.SettingsCache
            .value(requireContext(), "G", "Quantity Status") == "1"
        val shown = if (pendingOnly) item.pending else item.qty
        ProductEntryDialog.show(
            context = requireContext(),
            inflater = layoutInflater,
            product = p,
            startRate = item.rate,
            startQty = shown,
            confirmLabel = "Update",
            // THE SAME RULE AS THE ADD POPUP. "Enter Quantity" is about whether a
            // quantity is ever typed on this till, not about which popup is open - so
            // with it off the box is fixed here too, and the cart line's steppers are
            // how a quantity moves. Left open, this popup was a way round the setting:
            // tap the line, type anything.
            //
            // A fractional unit still opens it, for the reason it does on the add.
            qtyEditable = quantityStatusOn || p.allowFraction,
            focusQty = quantityStatusOn || p.allowFraction,
            // Manual Rate still governs the rate, the same as on the add above - a
            // line's price is no more re-typeable after the fact than it was when the
            // dish went on.
            rateEditable = com.example.synergic_pos_offline.utils.SettingsCache
                .value(requireContext(), "A", "Manual Rate") == "1",
            taxEnabled = taxEnabled,
            taxInclusive = taxInclusive,
            itemwiseDiscountActive = itemwiseDiscountActive,
            discountPreTax = discountPreTax,
            // Rupee Wise Quantity: the amount works out this round's quantity, which
            // comes back below exactly like a typed one.
            amountEntry = rupeeWiseOn()
        ) { qty, rate ->
            // Back to a whole-line quantity: on the panel the figure typed is the new
            // pending round, and what the kitchen already has stays on top of it.
            val newQty = if (pendingOnly) item.kotQty + qty else qty
            if (newQty > item.qty && exceedsStock(item.productId.toString(), newQty, item.dbItemId)) {
                return@show
            }
            roDao.setItemLine(item.dbItemId, newQty, rate)
            reloadItems(order)
            renderCart()
            fillAgain()   // the More popup, if it is the one open behind this
        }
    }

    /**
     * Whether putting [wantedQty] of [productId] on this order would sell stock that
     * is not there, counting what the order already holds of it.
     *
     * Scoped to the order being served, matching how the grocery cart is checked.
     * Stock is only taken off the shelf when an order is paid, so two tables can
     * still each be promised the last one - covering that would mean reserving
     * stock the moment it is ordered, which is a different thing from a ceiling.
     */
    private fun exceedsStock(productId: String, wantedQty: Double, ignoreItemId: Long = 0L): Boolean {
        if (!stockTrackingOn) return false
        // NEGATIVE STOCK ALLOWED: the count is kept, and the sale is let through
        // anyway. General Settings' own switch - see
        // GeneralSettingsDao.allowsNegativeStock, which is read here rather than
        // cached in a field so a change made in Settings takes effect on the next tap
        // rather than on the next visit to this screen.
        //
        // The count still moves; it is simply allowed to go below zero, which is the
        // honest record of a shop whose paperwork is behind its shelves.
        if (com.example.synergic_pos_offline.database.GeneralSettingsDao
                .allowsNegativeStock(requireContext())
        ) return false
        val gp = allProducts.firstOrNull { it.product.id == productId } ?: return false
        val onOrder = currentOrder()?.items.orEmpty()
            .filter { it.dbItemId != ignoreItemId && it.productId.toString() == productId }
            .sumOf { it.qty }
        if (onOrder + wantedQty <= gp.product.stockQty + 0.0001) return false

        val remaining = (gp.product.stockQty - onOrder).coerceAtLeast(0.0)
        toast(
            if (remaining <= 0.0) "${gp.product.name}: no stock left to add"
            else "${gp.product.name}: only ${com.example.synergic_pos_offline.database.StockDao.trim(remaining)} left in stock"
        )
        return true
    }

    private fun addToCart(p: ProductEntryDialog.Product, qty: Double, rate: Double) {
        val order = currentOrder() ?: run { toast("Select a table order first"); return }
        if (exceedsStock(p.id, qty)) return
        // The VAT rate goes on with the GST ones. Without it a VAT-rated dish was
        // stored on the order rated at zero, and no later step could recover it.
        // The product's own discount goes on with the rates, for the same reason: an
        // item-wise discount is a fact about what was sold, and reading it off the
        // master at billing time would bill a table at a discount it never had.
        roDao.addItem(
            order.dbId, p.id.toLongOrNull() ?: 0L, p.name, qty, rate,
            p.cgst, p.sgst, p.vat, p.discValue, p.discType, p.igst
        )
        // ADDING AN ITEM NO LONGER TAKES THE TABLE.
        //
        // It used to mark the table Occupied on its first item. The moment is now the
        // KOT going out (see doPrintKot): until then the order is still being built at
        // the till and can be emptied, cancelled or abandoned without anybody having
        // been served, and a table showing red for a basket nobody committed to is a
        // table the next waiter cannot take. Once the kitchen has the ticket, food is
        // being cooked for that table and it genuinely is taken.
        reloadItems(order)
        renderCart()
        // The line just added renders at the top of the panel - see renderCart's own
        // note - so the panel is scrolled back up to show it, the same way the
        // grocery sale screen's cart scrolls to its own top on every add. Posted,
        // since the new row has to be laid out before there is anything to scroll to.
        view?.findViewById<android.widget.ScrollView>(R.id.svOrderItems)?.let { scroller ->
            scroller.post { scroller.scrollTo(0, 0) }
        }
    }

    /**
     * Keeps cart rows sized to whatever height the panel currently has.
     *
     * The target is ten lines visible at once. How much room ten lines have is not a
     * constant: it differs between a phone and a 12" tablet, and on one device it
     * changes as the tax fold opens and closes beneath the list. So rather than pick a
     * row height in XML and hope, the panel is measured as it is laid out and the rows
     * are squeezed to suit - see CartDensity for what gives way first.
     *
     * A layout listener rather than a one-off measure at startup, because the height
     * that matters is not the one the panel has when the screen is built. Rows already
     * on screen are re-sized in place, so an order taken with the fold shut does not
     * have to be redrawn from scratch when it opens.
     */
    private fun watchCartHeight(root: View) {
        val scroller = root.findViewById<View>(R.id.svOrderItems) ?: return
        val container = root.findViewById<LinearLayout>(R.id.llOrderItems)
        scroller.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            val scale = CartDensity.scaleFor(
                v.height - v.paddingTop - v.paddingBottom,
                v.resources.displayMetrics.density
            )
            if (kotlin.math.abs(scale - cartRowScale) < 0.01f) return@addOnLayoutChangeListener
            cartRowScale = scale
            for (i in 0 until container.childCount) {
                CartDensity.apply(container.getChildAt(i), scale)
            }
            container.requestLayout()
        }
    }

    /** Rebuilds the order-item rows from the SELECTED order's cart and recomputes totals. */
    private fun renderCart() {
        val root = view ?: return
        val container = root.findViewById<LinearLayout>(R.id.llOrderItems)
        val inflater = LayoutInflater.from(requireContext())
        val accent = ThemeManager.getThemeColor(requireContext())
        val order = currentOrder()
        val locked = order?.completed == true      // billed → read-only
        val all = order?.items ?: emptyList<CartItem>()

        // THE PANEL SHOWS WHAT HAS NOT GONE TO THE KITCHEN YET.
        //
        // Once a round is sent, the cart becomes the NEXT round. A waiter standing at
        // a table that has already ordered is taking what comes after it, and a list
        // that keeps every course already cooking pushes the two or three lines they
        // are actually working on off the bottom of a narrow panel.
        //
        // One rule covers both states rather than a flag: a line shows while it has
        // quantity that has not been sent. Before any KOT every line qualifies, so a
        // fresh order builds up exactly as it always did; after one, only what was
        // added since. A line whose quantity was raised after its KOT still shows,
        // because part of it is still waiting to go.
        //
        // NOTHING IS HIDDEN FROM THE BILL. The totals below, the KOT, the printed bill
        // and the More popup all read order.items - the whole order, in the order it
        // was rung up in, which those never have reason to disturb - and only this
        // list is narrowed AND reversed: the panel is what a waiter is watching while
        // they build the next round, and the line they just added is the one they
        // want to find without hunting for it at the bottom.
        val cart = (if (locked) all else all.filter { it.pending > 0.0 }).asReversed()
        val sentOnly = all.size - cart.size

        // Says where the rest of the order is, on the header and in the list's own
        // empty space, so a short list under a busy table never reads as lost items.
        root.findViewById<TextView>(R.id.tvOrderItemsHeader).text =
            if (sentOnly > 0) "ORDER ITEMS  ·  $sentOnly SENT" else "ORDER ITEMS"

        // Same reading as the grocery cart's header: distinct products and total
        // quantity, over the WHOLE order - what the bill will carry - not just the
        // unsent lines the list below is narrowed to.
        val totalQty = all.sumOf { it.qty }
        val productCount = all.map { it.productId }.distinct().size
        root.findViewById<TextView>(R.id.tvOrderItemCount).text =
            "ITEM :- $productCount   QTY :- ${qtyText(totalQty)}"
        root.findViewById<TextView>(R.id.tvCartAllSent).visibility =
            if (cart.isEmpty() && all.isNotEmpty() && !locked) View.VISIBLE else View.GONE

        // Rows are re-bound in place rather than thrown away and inflated again. Every
        // tap on the menu redraws this list, and inflating each line afresh - each one
        // a card, five text views and three buttons, themed - is what put a wait
        // between the tap and the quantity moving. Adding one more of something
        // already on the order now costs a handful of setText calls.
        while (container.childCount > cart.size) {
            container.removeViewAt(container.childCount - 1)
        }
        cart.forEachIndexed { index, item ->
            val row = container.getChildAt(index) ?: newOrderRow(
                inflater, container, R.layout.item_order_line_compact
            ).also { container.addView(it) }
            // showPending only while the order is live. A billed one has no next round
            // to build, so its panel states the whole line the bill was made from.
            bindOrderRow(row, item, locked, accent, showPending = !locked) { renderCart() }
        }
        updateTotals()
    }

    /**
     * One cart line, built the same way wherever it is shown.
     *
     * [layoutRes] is the narrow row for the order panel or the wide one for the More
     * popup - both carry the same ids, so this fills either. [onChanged] is called
     * after a quantity or a removal has been written, for the caller to redraw itself.
     */
    private fun orderRow(
        inflater: LayoutInflater,
        parent: LinearLayout,
        item: CartItem,
        layoutRes: Int,
        locked: Boolean,
        accent: Int,
        onChanged: () -> Unit
    ): View = newOrderRow(inflater, parent, layoutRes)
        // No showPending: this builds the More popup's rows, which state the whole
        // order because that is what the bill is made from.
        .also { bindOrderRow(it, item, locked, accent, onChanged = onChanged) }

    /**
     * An empty row of [layoutRes], themed once. A row's colours come from the theme
     * and its numbers from the item, so the theme pass belongs here - with the
     * inflate, which happens once per line - and not in the bind, which happens on
     * every tap.
     */
    private fun newOrderRow(inflater: LayoutInflater, parent: LinearLayout, layoutRes: Int): View =
        inflater.inflate(layoutRes, parent, false).also {
            ThemeManager.applyTheme(it)
            // Only the panel's own narrow row is squeezed; the More popup is roomy by
            // definition and its wide row has no business being compressed.
            if (layoutRes == R.layout.item_order_line_compact) CartDensity.apply(it, cartRowScale)
        }

    /** Fills a row (new or reused) with one cart line and wires its steppers. */
    private fun bindOrderRow(
        row: View,
        item: CartItem,
        locked: Boolean,
        accent: Int,
        /**
         * Whether this row states the line's PENDING quantity rather than its total.
         *
         * True on the order panel, which is the next round to go to the kitchen: send
         * one biryani, add another, and the panel says 1 - the one still to go - not 2.
         * Two would be counting the plate already on the pass, and a waiter reading the
         * panel to see what the kitchen still owes them would send it again.
         *
         * False in the More popup, which is the WHOLE order and has to add up to the
         * bill. The same line reads 2 there, marked as one sent and one new.
         */
        showPending: Boolean = false,
        onChanged: () -> Unit
    ) {
        val order = currentOrder()
        // What this row is about: the outstanding part on the panel, the whole line
        // everywhere else. The amount follows the quantity, so a line always reads as
        // its own qty × rate rather than quoting a total for a quantity not shown.
        val shownQty = if (showPending) item.pending else item.qty
        row.findViewById<TextView>(R.id.tvLineName).text = item.name
        row.findViewById<TextView>(R.id.tvLineQty).text = qtyText(shownQty)
        row.findViewById<TextView>(R.id.tvLineRate).text = money(item.rate)
        row.findViewById<TextView>(R.id.tvLineAmount).text = money(shownQty * item.rate)
        row.findViewById<TextView>(R.id.tvLineNote).apply {
            when {
                // On the panel the quantity IS the pending count, so "NEW ×n" would
                // say it twice. What it cannot show is the part already gone, and on a
                // line that was topped up that is the thing worth knowing.
                showPending && item.kotQty > 0.0 -> {
                    text = "${qtyText(item.kotQty)} sent"; setTextColor(0xFF9AA0A6.toInt())
                }
                showPending -> { text = "NEW"; setTextColor(accent) }
                // In the popup the quantity is the whole line, so the split is spelled out.
                item.pending > 0.0 -> { text = "NEW ×${qtyText(item.pending)}"; setTextColor(accent) }
                else -> { text = "✓ Sent"; setTextColor(0xFF9AA0A6.toInt()) }
            }
        }
        val btnPlus = row.findViewById<ImageButton>(R.id.btnPlus)
        val btnMinus = row.findViewById<ImageButton>(R.id.btnMinus)
        val btnRemove = row.findViewById<ImageButton>(R.id.btnRemoveLine)
        // Set both ways round, not just the hiding one: this row may have been bound
        // to a billed order a moment ago and is being reused for a live one.
        val editing = if (locked) View.GONE else View.VISIBLE
        btnPlus.visibility = editing
        btnMinus.visibility = editing
        btnRemove.visibility = editing
        // TAP THE LINE TO OPEN IT, the way the grocery cart does. The steppers move a
        // quantity by one; this is for the rest - a quantity typed rather than tapped
        // to, and a rate priced by hand where App Settings allows it. Same popup the
        // menu tile opens, so a line is corrected in the screen it was created in.
        //
        // Off on a billed order, which is read-only, and off on the row's own controls:
        // the stepper and the bin sit inside the row, and a tap on either must not also
        // open the popup behind it.
        row.setOnClickListener(if (locked) null else View.OnClickListener {
            editCartLine(item, showPending)
        })
        row.isClickable = !locked

        if (!locked) {
            btnPlus.setOnClickListener {
                // Only a step up can outrun the shelf; stepping down never can.
                if (exceedsStock(item.productId.toString(), item.qty + 1.0, item.dbItemId)) {
                    return@setOnClickListener
                }
                roDao.setItemQty(item.dbItemId, item.qty + 1.0); order?.let { reloadItems(it) }; onChanged()
            }
            btnMinus.setOnClickListener {
                // The panel steps down only as far as what has been sent. Below that
                // it would start cancelling food the kitchen is already cooking, and
                // the panel is where the NEXT round is built - cancelling a sent dish
                // is a deliberate act that belongs in the More popup.
                val floor = if (showPending) item.kotQty else 0.0
                roDao.setItemQty(item.dbItemId, (item.qty - 1.0).coerceAtLeast(floor))
                order?.let { reloadItems(it) }; onChanged()
            }
            btnRemove.setOnClickListener {
                if (showPending) {
                    // Drops what has not gone yet and leaves what has. On a wholly new
                    // line that is a quantity of zero, which deletes the row outright -
                    // so one call covers both without asking which kind this is.
                    roDao.setItemQty(item.dbItemId, item.kotQty)
                } else {
                    // The popup removes the line entirely, sent quantity included, and
                    // keeps it at zero so the cancellation can be printed.
                    roDao.removeItem(item.dbItemId)
                }
                order?.let { reloadItems(it) }; onChanged()
            }
        }
    }

    /**
     * The whole order in a popup, opened from "More" beside ORDER ITEMS.
     *
     * The panel on the page is narrow by design - the menu takes the width - so this
     * is the same order in a proper table, with the same steppers. Editing here redraws
     * both this and the panel behind it, so the two never disagree.
     */
    private fun showOrderItemsDialog() {
        val order = currentOrder() ?: run { toast("Select a table order first"); return }
        val (dialog, v) = com.example.synergic_pos_offline.utils.DialogUtils
            .buildCustom(requireContext(), R.layout.dialog_order_items)
        val accent = ThemeManager.getThemeColor(requireContext())
        val inflater = LayoutInflater.from(requireContext())
        val container = v.findViewById<LinearLayout>(R.id.llDialogOrderItems)
        val empty = v.findViewById<TextView>(R.id.tvOrderItemsEmpty)

        val label = if (order.counter)
            "${order.type} ${order.id.replace("TA-", "Token #")}" else "Table ${order.id}"
        v.findViewById<TextView>(R.id.tvOrderItemsTitle).text = "Order Items — $label"

        fun fill() {
            val current = currentOrder()
            // Newest first, the same order the panel behind this dialog reads in -
            // see renderCart's own note.
            val items = current?.items.orEmpty().asReversed()
            val locked = current?.completed == true
            container.removeAllViews()
            items.forEach { item ->
                container.addView(
                    orderRow(inflater, container, item, R.layout.item_order_line, locked, accent) {
                        renderCart()   // keep the panel behind in step
                        // Re-fill after the change; the dialog closes if nothing is left
                        // to show, since an empty order has nothing to correct.
                        if (currentOrder()?.items.isNullOrEmpty()) dialog.dismiss() else fillAgain()
                    }
                )
            }
            empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            v.findViewById<TextView>(R.id.tvOrderItemsCount).text =
                "${items.size} item(s)  ·  ${qtyText(items.sumOf { it.qty })} qty"
            v.findViewById<TextView>(R.id.tvOrderItemsTotal).text =
                "₹ ${money(items.sumOf { it.qty * it.rate })}"
        }
        // Held so a row's callback can call back into the fill above it.
        refillOrderItemsDialog = { fill() }
        fill()

        v.findViewById<ImageButton>(R.id.btnOrderItemsClose).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { refillOrderItemsDialog = null }
        dialog.show()
    }

    /** Redraws the open More popup, or does nothing when it is closed. */
    /**
     * How tightly cart rows are drawn, 1 roomy … 0 tight - see CartDensity. Recomputed
     * whenever the panel changes height, which is both at first layout and every time
     * the tax fold opens or closes underneath it.
     */
    private var cartRowScale = 1f

    private var refillOrderItemsDialog: (() -> Unit)? = null

    private fun fillAgain() { refillOrderItemsDialog?.invoke() }

    /**
     * Picks the kitchen (KOT) printer from the Operating Printer master (print_flag = 'K'):
     * a default one prints straight away; otherwise the operator chooses a counter.
     */
    private fun resolveKotPrinterThenPrint(order: OrderCard) {
        val kotPrinters = com.example.synergic_pos_offline.database.OperatingPrinterDao(requireContext())
            .getAll().filter { it.printFlag.equals("K", ignoreCase = true) }
        // DEPARTMENT WISE PRINTER: no default and no "Select kitchen counter" up front.
        // Each dish goes to its category's counter; only a dish whose category has none
        // needs a printer chosen, and printKotByDepartment asks for that itself, after
        // the ticket is cut - so a fully mapped menu prints with no question at all.
        if (departmentWisePrinterOn() && kotPrinters.isNotEmpty()) {
            doPrintKot(order, null)
            return
        }
        val default = kotPrinters.firstOrNull { it.isDefault }
        when {
            kotPrinters.isEmpty() ->
                toast("No KOT printer set up — add one in Settings ▸ Operating Printer")
            default != null -> doPrintKot(order, default)
            else -> showPrinterChooser(kotPrinters, "Select kitchen counter") { doPrintKot(order, it) }
        }
    }

    /**
     * Picks the bill (BILL) printer from the Operating Printer master (print_flag = 'B'):
     * a default one prints straight away; otherwise the operator chooses one.
     */
    /**
     * Settles a take-away order in place: how it was paid, what was handed over, done.
     *
     * The same settlement the checkout screen performs - it ends in [settlePaidOrder]
     * exactly as the checkout's result listener does, so the bill is written, the
     * token closed and the stock moved by the one path that has always done it. What
     * is different is only where the operator stands while answering.
     *
     * ## It lists what is being paid for
     *
     * This once showed the total alone, on the reasoning that the order was on the panel
     * behind the dialog and had been rung up moments earlier in front of the person
     * paying. That holds right up until the counter is busy: the dialog covers the panel,
     * and the one question a customer asks before handing money over is what they are
     * being charged for. So every line and its quantity is listed here.
     *
     * Quantity only - no rate, no line amount. The sum is already on the dialog, large
     * and on its own; repeating the arithmetic per line turns a glance into a check. A
     * table's bill is itemised in full on the checkout screen, because a table's bill is
     * queried before it is paid. A counter ticket is read, not audited.
     */
    /**
     * Fills the settlement dialog's item list: every line of [order], with its quantity.
     *
     * The WHOLE order, not the pending part. The panel behind this shows what has yet to
     * go to the kitchen, which is the right question while an order is being built and
     * the wrong one here - money is being taken for all of it, so all of it is listed.
     *
     * In the order it was rung up, unlike the panel, which puts the newest line first so
     * the last thing added is under the operator's eye. Here the customer is reading
     * along with what they asked for, and that is the order they asked for it in.
     */
    private fun fillQuickPayItems(root: View, order: OrderCard) {
        val container = root.findViewById<LinearLayout>(R.id.llQpItems) ?: return
        container.removeAllViews()
        val inflater = LayoutInflater.from(container.context)
        order.items.forEach { item ->
            val row = inflater.inflate(R.layout.item_quick_pay_line, container, false)
            row.findViewById<TextView>(R.id.tvQpLineName).text = item.name
            row.findViewById<TextView>(R.id.tvQpLineQty).text = "×${qtyText(item.qty)}"
            container.addView(row)
        }

        // A LONG TICKET SCROLLS RATHER THAN GROWING THE CARD.
        //
        // Everything that takes the money - the pay tiles, the tendered box, Confirm -
        // is below this list, and none of it can shrink. Left to wrap, a thirty-line
        // QSR ticket made the dialog half again as tall as the screen and pushed the
        // buttons off the bottom, so there was no way to settle it or to get out.
        //
        // A fixed number of rows rather than a fraction of the screen: what matters is
        // how much of the ORDER can be read at once, and that is the same question on
        // every device. The font scale is pinned by FixedFontScale, so a row is a known
        // height and this cap does not drift.
        val scroll = root.findViewById<View>(R.id.svQpItems) ?: return
        scroll.layoutParams = scroll.layoutParams.apply {
            height = quickPayListHeight(
                order.items.size, scroll.resources.displayMetrics.density
            )
        }
    }

    private fun showQuickPayment(order: OrderCard) {
        // NO POPUP WHERE THERE IS NOTHING TO ASK.
        //
        // With Payment Mode off and Cash Reception off there is one mode, already
        // chosen, and no change to work out - so this dialog was a single Cash tile
        // and a total the operator had just read off the panel behind it, waiting for
        // a tap that could only mean one thing. Both counter modes settle straight
        // through instead, as cash, by the same path the Confirm button uses.
        //
        // Take-away and QSR only. A table is not settled from here.
        if (!com.example.synergic_pos_offline.utils.PaymentModeSetting.settlementHasAQuestion(requireContext())) {
            val due = payableTotal(computeBill(order).total)
            // Tendered = the exact amount. Nobody was asked what they handed over, so
            // there is no change to record and none is claimed - see settlePaidOrder,
            // which books the difference as the money given back.
            printThenSettle(
                order,
                com.example.synergic_pos_offline.utils.PaymentModeSetting.CASH_LABEL,
                due
            )
            // The same return the Confirm button makes - see the note on it below.
            view?.post { if (isAdded) showChooseTableDialog() }
            return
        }

        val ctx = com.example.synergic_pos_offline.utils.FixedFontScale.wrap(requireContext())
        val accent = ThemeManager.getThemeColor(ctx)
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_quick_payment, null)
        val dialog = AlertDialog.Builder(ctx).setView(v).create()
            .also { it.setCanceledOnTouchOutside(false) }
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // The window shrinks above the keyboard rather than sitting under it, so the
        // popup's own scroll view can bring the cash, UPI or credit box being typed in
        // into view - see svQuickPay in the layout.
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )

        // Rounded here rather than at settlement, so what the operator reads, what
        // gets validated against the cash handed over, and what persistBill() later
        // charges are all the one figure - not the exact total with the rounding
        // sprung on the counter only once the bill is saved.
        val total = payableTotal(computeBill(order).total)
        // THE ORDER'S OWN TYPE, not "Take Away".
        //
        // This dialog settles both counter modes, and its title was written when
        // take-away was the only one - so a QSR ticket was settled under a heading
        // naming the other mode. See OrderCard.counter's own note: that is the whole
        // family of bugs QSR introduced by splitting "has no table" from "is a
        // take-away".
        v.findViewById<TextView>(R.id.tvQpTitle).text = "${order.type} — Settlement"
        v.findViewById<TextView>(R.id.tvQpTotal).text = "₹ ${money(total)}"
        v.findViewById<TextView>(R.id.tvQpSubtitle).text = buildString {
            append(order.id.replace("TA-", "Token #"))
            val who = customerNameFor(order.phone)?.takeIf { it.isNotBlank() } ?: order.phone
            if (who.isNotBlank()) append("  ·  ").append(who)
        }
        fillQuickPayItems(v, order)

        val etTendered = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etQpTendered)
        val tvChange = v.findViewById<TextView>(R.id.tvQpChange)
        val llCash = v.findViewById<LinearLayout>(R.id.llQpCash)

        var payMethod = "Cash"
        val methods = mapOf(
            R.id.btnQpCash to "Cash", R.id.btnQpCard to "Card", R.id.btnQpOnline to "Online",
            R.id.btnQpCredit to CREDIT_LABEL
        )
        // Credit's own panel - the amount handed over now and the balance left on the
        // account - and the customer's details behind the info button, both the
        // grocery checkout's. See CreditSale.
        val creditPaidNow = com.example.synergic_pos_offline.utils.CreditSale.bindPanel(v, { total }, { "\u20b9 ${money(it)}" })
        val btnCustInfo = v.findViewById<android.widget.ImageButton>(R.id.btnQpCustInfo)
        btnCustInfo.setOnClickListener { com.example.synergic_pos_offline.utils.CreditSale.showCustomer(requireContext(), order.phone) }

        // PART PAYMENT, under the Cash tile - the grocery checkout's own panel and
        // rules: the operator types the cash/UPI/card parts they know and one row takes the balance, the
        // UPI code quotes the UPI part only, and Confirm waits until the parts cover
        // the bill. While it is on, its CASH row is the cash being taken, so the
        // tendered box and its change line come down. See SplitPayment.
        val tilQpTendered = v.findViewById<View>(R.id.tilQpTendered)
        val rowQpChange = tvChange.parent as View
        val splitOffered = com.example.synergic_pos_offline.utils.PaymentModeSetting.asked(requireContext())
        var applyQpSplit: () -> Unit = {}
        val split = com.example.synergic_pos_offline.utils.SplitPayment(v, totalOf = { total }, onChanged = { applyQpSplit() })
            .also { it.bind() }
        fun paintMethods() {
            methods.forEach { (id, name) ->
                v.findViewById<com.google.android.material.button.MaterialButton>(id).apply {
                    val on = name == payMethod
                    backgroundTintList = ColorStateList.valueOf(if (on) accent else Color.TRANSPARENT)
                    setTextColor(if (on) Color.WHITE else accent)
                    strokeColor = ColorStateList.valueOf(accent)
                    strokeWidth = if (on) 0 else (resources.displayMetrics.density * 1.2f).toInt()
                }
            }
            // Tendered and change belong to cash alone - a card or a UPI transfer is
            // paid to the penny by the machine, so the box would be asking a question
            // with only one answer. The QR appears on the same rule, in reverse: it is
            // for the one mode that is paid by scanning.
            llCash.visibility = if (payMethod == "Cash") View.VISIBLE else View.GONE
            // Only where the till asks how a sale was paid: with Payment Mode off every
            // sale is cash, and a Cash + UPI split would be a mode it does not take -
            // the grocery checkout does not offer one then either.
            v.findViewById<View>(R.id.llSplitPayment)?.visibility =
                if (payMethod == "Cash" && splitOffered) View.VISIBLE else View.GONE
            com.example.synergic_pos_offline.utils.CreditSale.showPanel(v, payMethod == CREDIT_LABEL)
            // Shown whenever there is a customer to look at - always, on credit, which
            // is billed to one - as the grocery checkout's customer strip is.
            btnCustInfo.visibility =
                if (order.phone.isNotBlank() || payMethod == CREDIT_LABEL) View.VISIBLE else View.GONE
            applyQpSplit()
        }
        methods.forEach { (id, name) ->
            v.findViewById<com.google.android.material.button.MaterialButton>(id).setOnClickListener {
                payMethod = name; paintMethods()
            }
        }

        // App Settings' Payment Mode. Off, this till does not ask how a sale was paid,
        // so the take-away counter is not asked either: Card and Online come down and
        // the order settles as cash - which is also what the slip will say. Read here
        // rather than when the screen was built, since the dialog is raised fresh each
        // time and the setting may have been changed since.
        if (!com.example.synergic_pos_offline.utils.PaymentModeSetting.asked(requireContext())) {
            payMethod = com.example.synergic_pos_offline.utils.PaymentModeSetting.CASH_LABEL
            com.example.synergic_pos_offline.utils.PaymentModeSetting.cashOnly(
                v.findViewById(R.id.btnQpCard), v.findViewById(R.id.btnQpOnline),
                v.findViewById(R.id.btnQpCredit)
            )
        }

        // Pre-filled with the exact amount, the way the checkout screen fills it: the
        // common case is the customer handing over the total, and a counter that has
        // to retype the figure it was just shown is being asked to do the till's work.
        // UNGROUPED. money() puts a thousands comma in - "1,491.00" - which is right
        // for a figure being read and wrong for one that has to be read BACK: the
        // parse stopped at the comma, came back null, fell through to 0, and told a
        // counter that the exact total it had just been shown was less than the amount
        // due. Anything over ₹999 was unsettleable. See Amounts.
        val tilTendered = v.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilQpTendered)
        fun showChange() {
            val tendered = com.example.synergic_pos_offline.utils.Amounts.parse(etTendered.text?.toString())
            tvChange.text =
                if (tendered != null && tendered >= total) "₹ ${money(tendered - total)}" else "—"
        }
        etTendered.setText(com.example.synergic_pos_offline.utils.Amounts.editable(total))
        etTendered.addTextChangedListener {
            tilTendered.error = null   // clear the complaint as soon as it is being answered
            showChange()
        }
        // Driven by the same function as every later edit, rather than a fixed string:
        // the pre-filled amount is a real entry and its change is worked out like any
        // other. It was hard-coded to zero, which was right only by coincidence.
        showChange()

        val btnConfirm = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormPositive)
        val btnCancel = v.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFormNegative)
        ThemeManager.applyTheme(v)
        ThemeManager.styleDialogButtons(btnConfirm, btnCancel)
        applyQpSplit = {
            val on = split.isActive()
            tilQpTendered.visibility = if (on) View.GONE else View.VISIBLE
            rowQpChange.visibility = if (on) View.GONE else View.VISIBLE
            val ok = !on || split.balances()
            btnConfirm.isEnabled = ok
            btnConfirm.alpha = if (ok) 1f else 0.45f
            // The part, not the bill: a customer paying 100 in notes scans for the
            // 50 they still owe - a code for the whole bill would take the cash twice.
            val upiPart = split.parts().firstOrNull { it.first == com.example.synergic_pos_offline.utils.SplitPayment.Part.ONLINE }?.second
            if (on && upiPart != null) com.example.synergic_pos_offline.utils.CheckoutUpiQr.bind(v, upiPart, online = true)
            else com.example.synergic_pos_offline.utils.CheckoutUpiQr.bind(v, total, online = payMethod == "Online")
        }
        paintMethods()

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            // Cash short of the total is a mis-key, not a part payment: the counter
            // does not hand food over for less than the bill, and settling it here
            // would write a paid bill for money nobody received.
            if (payMethod == "Cash" && split.isActive()) {
                if (!split.balances()) {
                    toast(
                        if (split.overpaid() > 0.001) "UPI and card are more than the bill"
                        else "The parts do not cover the bill yet"
                    )
                    return@setOnClickListener
                }
                // A row per mode it was taken in, as the grocery till writes it - the
                // bill becomes a CASH SPLIT with a td_payments row per part. The cash
                // part goes as the tendered figure, which is the only part change can
                // come out of.
                val parts = split.parts().map { it.first.mode to it.second }
                val cash = split.parts().firstOrNull { it.first == com.example.synergic_pos_offline.utils.SplitPayment.Part.CASH }?.second ?: 0.0
                dialog.dismiss()
                printThenSettle(order, "Cash", cash, parts)
                view?.post { if (isAdded) showChooseTableDialog() }
                return@setOnClickListener
            }
            val tendered = if (payMethod == "Cash")
                com.example.synergic_pos_offline.utils.Amounts.parse(etTendered.text?.toString()) ?: 0.0
            else 0.0
            if (payMethod == "Cash" && tendered < total) {
                tilTendered.error = "Less than the amount due"
                return@setOnClickListener
            }
            // ON THE ACCOUNT, once there is an account that can take it. The order's
            // customer is used when they have credit terms; otherwise the account form
            // comes up to name one or put them on credit, and the sale settles from its
            // Save. Backing out of that leaves this popup open to choose another mode.
            if (payMethod == CREDIT_LABEL) {
                com.example.synergic_pos_offline.utils.CreditSale.ensure(
                    requireContext(), order.phone, total, { "₹ ${money(it)}" }
                ) { customer ->
                    if (!isAdded) return@ensure
                    attachCustomer(order, customer.phone)
                    dialog.dismiss()
                    // What the customer handed over now goes through as the tendered
                    // figure: the slip states it as CASH RECEIVED, and the bill books it
                    // against the account, leaving the rest owing.
                    printThenSettle(order, CREDIT_LABEL, creditPaidNow())
                    view?.post { if (isAdded) showChooseTableDialog() }
                }
                return@setOnClickListener
            }
            dialog.dismiss()
            // Print, then settle - the two halves of "Print & Settlement", in that
            // order. The slip is cut first so it carries the mode that was just
            // chosen; settling second because it is what closes the token and takes
            // the stock off.
            printThenSettle(order, payMethod, tendered)

            // BACK TO THE FLOOR PLAN, not into another take-away.
            //
            // A settled order leaves the operator needing to be somewhere, and the
            // table picker is the one screen every next order starts from - the same
            // place Print KOT returns to, and the same place the screen opens on. It
            // does not assume what comes next: the next customer may be a table, and
            // cutting a fresh token for them would have been an order nobody asked for
            // and a number spent before anyone stood at the counter.
            //
            // Take Away is still one tap from here - closing the picker without
            // choosing a table opens a counter order, which is exactly the case this
            // used to force.
            //
            // Posted, so the settle's own repaint and its toast land before the picker
            // comes up over them.
            view?.post { if (isAdded) showChooseTableDialog() }
        }
        dialog.show()
    }

    /**
     * The take-away "Print & Settlement": cuts the bill, then settles the order.
     *
     * NEITHER HALF IS THE TABLE FLOW'S. [doPrintBill] exists for a table, where the
     * bill goes out before the money comes in - so it carries no payment mode, takes
     * the stock off on the spot and locks the order to wait for payment. None of that
     * fits a counter: the mode is known (it was just chosen), and settling immediately
     * afterwards is what takes the stock off and closes the token. Reusing it here
     * would deduct the stock twice over and lock an order a line later.
     *
     * Settling happens whether or not the slip could be printed. The customer has paid
     * and walked off with the food; a till that refused to record that because no
     * printer was configured would be holding an order open for a sale that is over.
     */
    private fun printThenSettle(
        order: OrderCard, payMethod: String, tendered: Double,
        /** A part payment's modes and amounts; empty on an ordinary one-mode settlement. */
        splitParts: List<Pair<String, Double>> = emptyList()
    ) {
        val printers = com.example.synergic_pos_offline.database.OperatingPrinterDao(requireContext())
            .getAll().filter { it.printFlag.equals("B", ignoreCase = true) }
        val settle = {
            settlePaidOrder(order, payMethod, tendered, splitParts)
            refreshStockOnly()   // stock has moved - only the counts, not the whole menu
        }
        val default = printers.firstOrNull { it.isDefault }
        when {
            printers.isEmpty() -> {
                toast("No bill printer set up — payment saved without a printed bill")
                settle()
            }
            default != null -> { printSettledBill(order, default, payMethod, tendered, splitParts); settle() }
            // Settling waits for the choice, so the printed slip and the saved bill
            // are the same sale rather than two things racing each other.
            else -> showPrinterChooser(printers, "Select bill printer") { p ->
                printSettledBill(order, p, payMethod, tendered, splitParts); settle()
            }
        }
    }

    /**
     * The counter's receipt: this order, on [printer], carrying the mode it was paid
     * by and the cash handed over. Numbered with the bill number the settlement is
     * about to write, so the slip in the customer's hand and the row in Bill history
     * agree.
     */
    private fun printSettledBill(
        order: OrderCard,
        printer: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter,
        payMethod: String,
        tendered: Double,
        splitParts: List<Pair<String, Double>> = emptyList()
    ) {
        // Reserved the same way the table bill reserves it. The settlement follows a
        // line later, so the window is small - but it is not zero, and a second till
        // ringing up at the same moment is exactly the case a counter has.
        val next = com.example.synergic_pos_offline.database.BillDao(requireContext()).nextNumber()
        roDao.setBillSeq(order.dbId, next.seq)
        printGroceryStyleBill(
            order, printer, billNumber = next.number, payment = payMethod, tendered = tendered,
            splitParts = splitParts
        )
    }

    private fun resolveBillPrinterThenPrint(order: OrderCard) {
        val billPrinters = com.example.synergic_pos_offline.database.OperatingPrinterDao(requireContext())
            .getAll().filter { it.printFlag.equals("B", ignoreCase = true) }
        val default = billPrinters.firstOrNull { it.isDefault }
        when {
            billPrinters.isEmpty() ->
                toast("No bill printer set up — add one in Settings ▸ Operating Printer")
            default != null -> doPrintBill(order, default)
            else -> showPrinterChooser(billPrinters, "Select bill printer") { doPrintBill(order, it) }
        }
    }

    /**
     * Builds the grocery-format receipt for an order and prints it on [printer].
     * Uses [BillReceiptRenderer] so the font size and layout are identical to the
     * grocery bill; the section service charge is folded in as a line so it's part
     * of the printed total. [billNumber] labels the slip; [payment] shows the mode.
     */
    private fun printGroceryStyleBill(
        order: OrderCard,
        printer: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter,
        billNumber: String, payment: String, tendered: Double = 0.0,
        splitParts: List<Pair<String, Double>> = emptyList()
    ) {
        val config = com.example.synergic_pos_offline.utils.ThermalPrinter.configFor(printer)
            ?: run { toast("Bill printer '${printer.printerName}' is not fully configured"); return }
        val draft = buildBillDraft(order, billNumber, payment, tendered, splitParts)
        val renderer = com.example.synergic_pos_offline.utils.BillReceiptRenderer(requireContext())
        // One continuous bitmap even when the order mixes GST and VAT lines - see
        // BillReceiptRenderer.populate()'s own demarcation between them ("BILL NO:
        // NA"), each with its own summary, one grand total at the foot of the whole
        // thing. Not cut apart into two slips - see BillPrinter.copiesFor's comment
        // on why that is NOT what this does.
        val first = renderer.renderDraftToBitmap(draft, config.paperDots)
            ?: run { toast("Could not render the bill"); return }

        // Bill Settings' "Two Copy" toggle, which this path did not honour at all -
        // Print Bill in a restaurant put out one slip however the setting was set,
        // while the grocery checkout put out two. Restaurant bills print from a DRAFT
        // (the sale is not written until payment is confirmed), so BillPrinter's
        // receipt-number version cannot be used here; the pair is built the same way
        // it builds one, and for the same reason: the customer's copy carries the
        // bill's own caption, the shop's is stamped DUPLICATE, and two identical
        // originals would be two documents each claiming to be the bill.
        val twoCopy = com.example.synergic_pos_offline.database.BillSettingsDao(requireContext())
            .load().twoCopyBill
        val second = if (twoCopy) {
            renderer.renderDraftToBitmap(draft, config.paperDots, duplicate = true) ?: first
        } else null
        // The counter coupons, after every copy of the bill - the same slips the
        // grocery path gets from BillPrinter.copiesFor. They are built from the order
        // in hand rather than from the sale, because there is no sale yet: a
        // restaurant bill prints from a draft and the transaction tables are written
        // only when payment is confirmed. The category comes off the catalogue the
        // grid was built from, which already carries it.
        val coupons = com.example.synergic_pos_offline.utils.CouponPrinter.couponsFrom(
            requireContext(),
            order.items.map { line ->
                com.example.synergic_pos_offline.utils.CouponPrinter.CategorisedLine(
                    category = allProducts
                        .firstOrNull { it.product.id == line.productId.toString() }
                        ?.product?.category.orEmpty(),
                    name = line.name,
                    quantity = line.qty
                )
            },
            billNumber = billNumber,
            dateTime = draft.dateTime,
            paperDots = config.paperDots
        )
        val copies = listOfNotNull(first, second) + coupons

        com.example.synergic_pos_offline.utils.ThermalPrinter
            .printSequence(requireContext(), copies, config) { result ->
                if (isAdded) toast(when (result) {
                    is com.example.synergic_pos_offline.utils.ThermalPrinter.Result.Success -> "Bill printed at ${printer.printerName}"
                    is com.example.synergic_pos_offline.utils.ThermalPrinter.Result.Sent -> "Bill sent to ${printer.printerName}"
                    is com.example.synergic_pos_offline.utils.ThermalPrinter.Result.Failure -> "Bill print failed: ${result.message}"
                })
                // distinct(), because the fallback above can put the same bitmap in
                // twice - recycling it a second time would throw.
                copies.distinct().forEach { it.recycle() }
            }
    }

    /**
     * The customer's total outstanding balance (md_customers.balance_amount) matched by
     * [phone], or null when there is no matching customer / nothing owed - for the
     * OUTSTANDING line printed with the totals on the restaurant bill.
     */
    /**
     * The name on file for [phone], or null when there is none to print.
     *
     * Null rather than a placeholder: a blank name leaves the bill's name line out
     * entirely, where "Guest" or "Walk-in" would print a word the customer never gave
     * and make an anonymous sale look like a named one.
     */
    private fun customerNameFor(phone: String): String? =
        customerFor(phone)?.name?.takeIf { it.isNotBlank() }

    /**
     * The customer filed under [phone], or null for a walk-in.
     *
     * An order carries only a phone number - that is what identifies a customer - so
     * everything else the slip prints about them is read back off the customer list
     * they were filed in when the order was taken.
     */
    private fun customerFor(phone: String): com.example.synergic_pos_offline.database.CustomerDao.Customer? {
        if (phone.isBlank()) return null
        return runCatching {
            com.example.synergic_pos_offline.database.CustomerDao(dataContext).findByPhone(phone)
        }.getOrNull()
    }

    /**
     * Puts the customer behind [phone] on [order], in memory and on the running order,
     * so the bill written from it carries them - the same two writes Add Customer makes.
     */
    private fun attachCustomer(order: OrderCard, phone: String) {
        if (phone.isBlank() || phone == order.phone) return
        order.phone = phone
        roDao.setPhone(order.dbId, phone)
        if (headlessContext == null && currentOrder() === order) showOrderDetail(order)
    }

    private fun customerOutstanding(phone: String): Double? {
        if (phone.isBlank()) return null
        val db = com.example.synergic_pos_offline.database.DatabaseHelper
            .getInstance(dataContext).readableDatabase
        return db.query(
            "md_customers", arrayOf("balance_amount"), "phone_number = ?",
            arrayOf(phone), null, null, null, "1"
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getDouble(0).takeIf { it > 0.005 } else null }
    }

    /** Maps an order to a grocery-renderer Draft (per-item GST + a service-charge line). */
    private fun buildBillDraft(
        order: OrderCard, billNumber: String, payment: String, tendered: Double = 0.0,
        splitParts: List<Pair<String, Double>> = emptyList()
    ): com.example.synergic_pos_offline.utils.BillReceiptRenderer.Draft {
        val b = computeBill(order)
        val chargeOrderType = chargeModeOf(order.type)
        val items = order.items.map { line ->
            // HSN comes off the catalogue, because a cart line does not carry one: the
            // order stores what was sold and at what price, and the tax code belongs to
            // the product rather than to the sale of it.
            //
            // This was missing, and it is why Bill Settings' HSN Code did nothing in
            // Restaurant mode however it was switched. A restaurant bill prints from
            // this draft - the sale has not been written when the slip comes out - and
            // a draft with no HSN on its lines has nothing for the renderer to print,
            // whatever the setting says. A REPRINT from Bill History looked right,
            // because that path reads the saved lines and joins md_products for the
            // code, which is what made the fault look intermittent.
            val product = allProducts.firstOrNull { it.product.id == line.productId.toString() }?.product
            com.example.synergic_pos_offline.utils.BillReceiptRenderer.Draft.Item(
                name = line.name, quantity = line.qty, rate = line.rate,
                cgstRate = line.cgstRate, sgstRate = line.sgstRate,
                vatRate = line.vatRate, igstRate = line.igstRate,
                hsn = product?.hsn,
                // This line's share of the discount, in the shape BillPricing takes -
                // against the line's raw pre-tax base. Without it the slip priced every
                // line at full and then showed a discounted total, so the printed lines
                // did not add up to the figure at the foot of the bill.
                discountAmount = com.example.synergic_pos_offline.utils.CartMath.lineDiscount(
                    line.toMathLine(), cartConfig(),
                    com.example.synergic_pos_offline.utils.CartMath
                        .subtotal(order.items.map { it.toMathLine() }),
                    b.discount
                ),
                // The unit, already resolved to its short name or the first three
                // characters of its name - see UnitDao.shortNameOf, applied where the
                // menu is loaded. The draft never carried one, so the table bill
                // printed a bare quantity while the same sale reprinted from Bill
                // History (which reads the unit off the database) showed it.
                // The unit of the rate THIS line went on at - see [unitForLine].
                unit = unitForLine(line).ifBlank { null }
            )
        }
        // The table as the bill's own field - see Draft.table. Carries its section,
        // since a table number repeats in every section.
        val who = customerFor(order.phone)
        // A counter order is named by ITS OWN MODE and its token - "QSR Token #7", not
        // "Take Away Token #7". This was hard-coded to Take Away, so every QSR bill
        // went out over the counter naming the wrong mode; the customer's own copy
        // said one thing and the till's reports said another.
        val billTable = if (order.counter)
            "${order.type} ${order.id.replace("TA-", "Token #")}"
        else if (order.section.isBlank()) order.id
        else "${order.id} (${order.section})"
        val now = java.text.SimpleDateFormat("dd-MM-yyyy hh:mm a", java.util.Locale.getDefault()).format(java.util.Date())
        return com.example.synergic_pos_offline.utils.BillReceiptRenderer.Draft(
            billNumber = billNumber,
            dateTime = now,
            cashier = order.cashier,
            // The customer, by NAME as well as number. The order only carries a phone -
            // that is what identifies them - so the name is read off the customer list
            // it was filed in when the order was started. Without this the slip could
            // only ever show a number, whatever Bill Settings asked for, because the
            // draft had no name in it to print.
            customer = com.example.synergic_pos_offline.utils.BillReceiptRenderer.Draft.Customer(
                name = who?.name?.takeIf { it.isNotBlank() },
                phone = order.phone.takeIf { it.isNotBlank() },
                // Read once, alongside the name. Without it the slip had no address in
                // it to print at all, so a take-away - where the address is part of the
                // order, not a detail about the customer - went out without one.
                address = who?.address?.takeIf { it.isNotBlank() },
                // On a credit sale, what they will owe once THIS bill is booked: the
                // slip is cut a moment before the settlement writes it, and quoting the
                // balance from before would hand the customer a figure already out of
                // date - the same sum grocery's preview prints.
                outstanding = if (payment.equals(CREDIT_LABEL, ignoreCase = true)) {
                    com.example.synergic_pos_offline.utils.CreditSale.outstandingAfter(
                        dataContext, order.phone, payableTotal(b.total), tendered
                    )
                } else customerOutstanding(order.phone)
            ),
            table = billTable,
            items = items,
            // The slip shows what came off, whichever way it was arrived at - the
            // customer-facing figure, not the raw one the lines above are priced
            // against (see BillBreakdown.discount vs .discountDisplay).
            discount = b.discountDisplay, discountPercent = b.discountRateGiven,
            roundOff = roundOffAmount(b.total), netAmount = payableTotal(b.total),
            // A line per part on a split, with what each took - the grocery slip's own
            // CASH / UPI lines - so the customer's copy says how the bill was paid.
            paymentModes = when {
                splitParts.isNotEmpty() -> splitParts.map { it.first }
                payment.isNotBlank() -> listOf(payment.uppercase(java.util.Locale.US))
                else -> emptyList()
            },
            paymentAmounts = splitParts.map { it.second },
            serviceCharge = b.service,   // shown as its own totals line, not an item
            // The figures already quoted on the order panel, handed to the slip rather
            // than worked out again - so what prints is what the customer was told.
            charges = b.charges.map { it.name to it.amount },
            chargeTypes = b.charges.map { it.type.name },
            // The rate each percentage charge was set at, so the slip can print it.
            chargeValues = b.charges.map { it.value },
            chargeApplicabilities = b.charges.map { it.applicability.store() },
            orderType = chargeOrderType,
            // Cash to hand back - none on a credit sale, where anything over the bill
            // goes against the account rather than back across the counter.
            returnAmount = when {
                payment.equals(CREDIT_LABEL, ignoreCase = true) -> 0.0
                // Everything collected against the bill, not the cash alone - the
                // same reading the settlement books the change by.
                splitParts.isNotEmpty() ->
                    (splitParts.sumOf { it.second } - payableTotal(b.total)).coerceAtLeast(0.0)
                else -> (tendered - payableTotal(b.total)).coerceAtLeast(0.0)
            },
            // What was taken at the counter on a credit sale, printed as CASH RECEIVED
            // - the grocery slip's own line. Other modes leave the renderer's default.
            amountPaid = if (payment.equals(CREDIT_LABEL, ignoreCase = true)) tendered else 0.0
        )
    }

    /** Prints the (provisional) bill in grocery format, then completes the table. */
    private fun doPrintBill(
        order: OrderCard,
        printer: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter
    ) {
        // THE NUMBER IS RESERVED HERE, not asked for again at settlement.
        //
        // A table bill is printed minutes before it is paid, and the bill row is only
        // written when it is. Nothing used to hold the number across that gap: it was
        // worked out at print, worked out again at save, and both readings came off a
        // table that only changes when a bill is SAVED. So every table printed the
        // same number until one of them settled, and a table settled after another had
        // gone through was booked under a different number from the slip its customer
        // was holding.
        //
        // Written to the running order, which does two things at once: the settlement
        // reads it back so the books match the slip, and BillDao counts it as taken so
        // the next table to print gets the number after it.
        val next = com.example.synergic_pos_offline.database.BillDao(requireContext()).nextNumber()
        roDao.setBillSeq(order.dbId, next.seq)
        // This is the provisional table bill, printed before payment - so it carries no
        // payment mode. The mode is only known and printed on the paid receipt, after
        // Settlement -> Confirm (see settlePaidOrder -> printGroceryStyleBill with payMethod).
        printGroceryStyleBill(order, printer, billNumber = next.number, payment = "")
        // What was served has left the shelf, and this is the moment it did: the
        // kitchen has cooked the order, the bill is on the table and completeTable
        // below locks it, so no item can be added, changed or removed afterwards.
        //
        // Waiting for payment would leave the count wrong for as long as the table
        // takes to settle - and wrong permanently for a table that walks out, where
        // the food is just as gone. The lock is what makes this safe to do early:
        // once billed, the order this deducted for is the order that gets paid.
        //
        // Deducted ONCE. The bill written at payment carries stockAlreadyMoved, so
        // BillDao does not take the same items off again.
        deductStockForOrder(order)
        completeTable(order)   // billed → locked (stays until paid); tells the phones too

        // BACK TO THE FLOOR PLAN. The bill is on the table and the order is locked, so
        // there is nothing further to do to it here - it is waiting on the guests, not
        // on the till. Leaving the screen sitting on a table that can no longer be
        // changed means the next order starts by clearing it off first.
        //
        // The same move Print KOT makes, for the same reason: the waiter has finished
        // with this table for now. It stays in Active Orders as Completed - Billed, so
        // Settlement is one tap away when the guests are ready.
        //
        // A COUNTER ORDER STAYS PUT. There is no floor to go back to, and the customer
        // is standing there waiting to pay - Settlement is the very next thing that
        // happens, not something to come back for.
        //
        // This is what stopped QSR settling. The picker opened over the bill that had
        // just printed, and closing it without choosing a table means "this order has
        // no table", which turns the screen into a NEW take-away - so the QSR order was
        // swapped out from under the operator and its Settlement button went with it.
        if (!order.counter) view?.post { if (isAdded) showChooseTableDialog() }
    }

    /**
     * Draws this order's items off the shelf, against the table it was served at.
     *
     * Guarded by the stock flag: with stock tracking off the till never touches the
     * stock tables at all, which is how it behaved before they were kept.
     */
    private fun deductStockForOrder(order: OrderCard) {
        if (!stockTrackingOn) return
        stockDao.recordSale(
            reference = tableLabel(order),
            lines = order.items.map {
                com.example.synergic_pos_offline.database.StockDao.SaleLine(
                    it.productId.toInt(), it.qty.toDouble()
                )
            }
        )
    }

    /**
     * Persists a paid restaurant order as a completed sale across td_bills /
     * td_bill_items / td_payments — the same store the grocery bill writes to, plus
     * the restaurant columns (table_number, order_type, service_charge_amount). Each
     * line carries its OWN CGST/SGST rate so tax is charged per product; the section's
     * service charge is booked as an "other charge" so the net reconciles.
     */
    private fun persistBill(
        order: OrderCard, payMethod: String, tendered: Double = 0.0,
        splitParts: List<Pair<String, Double>> = emptyList()
    ): com.example.synergic_pos_offline.database.BillDao.Result? {
        val billDao = com.example.synergic_pos_offline.database.BillDao(dataContext)
        val b = computeBill(order)

        // The parts this table was settled in, empty on an ordinary one-mode payment.
        // Read before the bill type below, which is decided by how many there are.
        //
        // A credit sale is never split: all of it goes on the customer's account.
        val credit = payMethod.equals(CREDIT_LABEL, ignoreCase = true)
        val split = if (credit) emptyList() else splitParts.filter { it.second > 0.001 }

        // A table settled ₹100 in cash and ₹50 over UPI is a CASH SPLIT, not the plain
        // CASH its first part would name it - see the note in
        // PosCheckoutFragment.generateBill. One part is not a split whatever the
        // checkout screen's switch was set to, and is booked as that part's own mode.
        val billType = when {
            // CREDIT is what tells BillDao.createBill to post the sale to the
            // customer's ledger, balance and limit - the same booking a grocery credit
            // sale gets, so the accounting has one implementation.
            credit -> "CREDIT"
            split.size > 1 -> "CASH SPLIT"
            split.size == 1 -> split.first().first
            else -> when (payMethod.lowercase(java.util.Locale.US)) {
                "card" -> "CARD"; "online" -> "ONLINE"; else -> "CASH"
            }
        }
        // What the customer actually owes, Round Off applied the same way it is
        // everywhere else on this bill - the DB record has to agree with the slip
        // that was printed from the same order.
        val payable = payableTotal(b.total)
        // Cash handed over more than the bill → book the change and record what was
        // actually tendered; otherwise the payment settles exactly the total.
        //
        // A SPLIT STATES ITS OWN PARTS, so the first of them is what this payment took
        // rather than the whole bill - the others follow it into extraPayments below,
        // a row each in td_payments. The change still hangs off the cash, which is the
        // first part whenever there is any cash in the split at all.
        val change = when {
            credit -> 0.0
            // Against everything collected, not the cash alone: a guest who hands over
            // ₹120 in notes on top of a ₹50 transfer against a ₹150 bill is ₹20 up, and
            // measuring only the cash against the whole bill would miss it.
            split.isNotEmpty() -> (split.sumOf { it.second } - payable).coerceAtLeast(0.0)
            else -> (tendered - payable).coerceAtLeast(0.0)
        }
        val amountPaid = when {
            // What was handed over at the counter against it, if anything - BillDao
            // books it as a payment on the account and leaves the rest owing, and
            // takes more than the bill as bringing an older balance down, as grocery.
            credit -> tendered.coerceAtLeast(0.0)
            split.isNotEmpty() -> split.first().second
            tendered > payable -> tendered
            else -> payable
        }
        val custId = billDao.findCustomerIdByPhone(order.phone.takeIf { it.isNotBlank() })
        val waiterId = roDao.findByTable(order.id, order.section)?.waiterId

        val result = runCatching {
            billDao.createBill(
                com.example.synergic_pos_offline.database.BillDao.NewBill(
                    billType = billType,
                    customerId = custId,
                    items = order.items.map {
                        com.example.synergic_pos_offline.database.BillDao.Item(
                            productId = it.productId.takeIf { id -> id > 0 },
                            name = it.name,
                            quantity = it.qty,
                            rate = it.rate,
                            cgstRate = it.cgstRate,
                            sgstRate = it.sgstRate,
                            // Saved with the line, so a reprint from Bill History
                            // charges the same VAT the original slip did.
                            vatRate = it.vatRate,
                            igstRate = it.igstRate,
                            // The share of the discount this line carries, in the same
                            // shape td_bill_items stores it - against the line's raw
                            // pre-tax base. BillDao prices the line from this, so the
                            // stored bill reproduces exactly what the panel quoted.
                            discountAmount = com.example.synergic_pos_offline.utils.CartMath.lineDiscount(
                                it.toMathLine(), cartConfig(),
                                com.example.synergic_pos_offline.utils.CartMath
                                    .subtotal(order.items.map { l -> l.toMathLine() }),
                                b.discount
                            )
                        )
                    },
                    payment = com.example.synergic_pos_offline.database.BillDao.Payment(
                        // The split's own first mode where there is one - a table
                        // settled part cash, part UPI is not a "CASH" payment for the
                        // full amount, and writing it as one is what would leave the
                        // UPI off the books entirely.
                        mode = split.firstOrNull()?.first ?: billType,
                        amountPaid = amountPaid, changeAmount = change,
                        custPhone = order.phone.takeIf { it.isNotBlank() }, custId = custId
                    ),
                    // The rest of the split - a row each in td_payments, carrying the
                    // same customer as the payment above, since it is one bill to one
                    // table however many ways the money came in.
                    extraPayments = split.drop(1).map { (mode, amount) ->
                        com.example.synergic_pos_offline.database.BillDao.Payment(
                            mode = mode, amountPaid = amount,
                            custPhone = order.phone.takeIf { it.isNotBlank() }, custId = custId
                        )
                    },
                    totalPrice = b.subtotal,
                    // The bill's headline discount - the customer-facing figure (see
                    // BillBreakdown.discountDisplay), so tot_discount_amount reads the
                    // same number the panel showed and the slip printed. NOT b.discount:
                    // that is the raw figure the lines above are priced/spread against.
                    discountAmount = b.discountDisplay,
                    discountPercentage = b.discountPercent,
                    discountIsPercent = b.discountIsPercent,
                    cgstAmount = b.cgst,
                    sgstAmount = b.sgst,
                    igstAmount = b.igst,
                    // VAT TOO. It was left off, so `tot_vat_amount` saved as 0 on
                    // every restaurant bill however much VAT the sale actually
                    // charged - the lines carried it, the bill did not.
                    //
                    // The original slip never showed the fault because it prints from
                    // the live figures. A DUPLICATE reads the saved bill and
                    // reconciles its tax to these columns, so the VAT vanished from
                    // the reprint of a sale that had charged it - see
                    // BillReceiptRenderer.reconcileWithStoredTax.
                    //
                    // A shop on GST never noticed: cgst and sgst were passed and VAT
                    // was zero anyway. It only shows on a bill whose tax is ALL VAT.
                    vatAmount = b.vat,
                    netAmount = payable,
                    roundOffAmount = roundOffAmount(b.total),
                    // The shop's own extra charges (Parcel Charge among them) - not the
                    // service charge, which has its own column just below.
                    otherChargesAmount = b.chargesTotal,
                    parcelChargeAmount = b.parcelChargeTotal,
                    waiterId = waiterId,
                    tableNumber = order.id,
                    tableSection = order.section,
                    orderType = order.type,
                    serviceChargeAmount = b.service,
                    // True only when the bill was actually PRINTED, because that is
                    // the moment doPrintBill takes the stock off - and `completed` is
                    // exactly "this order has been billed".
                    //
                    // Not a constant, because a table can be paid without the bill
                    // ever being printed: Settlement is reachable straight from the
                    // order. Hard-coding true would mean that sale moved no stock at
                    // all, which is the same bug as deducting twice pointing the other
                    // way. Printed -> deducted there; not printed -> deducted here.
                    stockAlreadyMoved = order.completed,
                    // The number the slip was printed under, where one was printed.
                    // Null when the order is being settled without a bill ever having
                    // been cut, and then the sale takes the next number as normal.
                    reservedBillSeq = roDao.billSeqOf(order.dbId)
                )
            )
        }.getOrNull()

        if (result == null) toast("Warning: bill could not be saved to history")
        return result
    }

    /**
     * Clears (cancels) an active order without payment: deletes the running order and
     * its items, closes its KOT, and frees its table(s). No bill is recorded.
     */
    private fun clearActiveOrder(order: OrderCard) {
        val root = view ?: return
        // Split sub-table. Cancel means two different things here, and which one it
        // means depends on whether the part has been ordered on:
        //
        //  - it HAS items → clear them, keep the part. The guests are still there and
        //    the seat is still theirs; they are just starting again.
        //  - it is EMPTY → drop the part altogether. An empty part is one nobody is
        //    using, and this is the operator saying so - which is the only way a split
        //    ends now that the till no longer decides that for itself. Dropping the
        //    last part hands the table back whole.
        if (order.id.contains(" ")) {
            val accent = ThemeManager.getThemeColor(requireContext())
            if (order.items.isNotEmpty()) {
                roDao.clearItems(order.dbId)
                order.items.clear()
                updateTableStatus(order.id, order.section, "Available")
                populateOrders(root, accent)
                renderCart()
                toast("Sub-table ${order.id} cleared — available to re-order")
                return
            }
            roDao.close(order.dbId)
            orders.removeAll { it.dbId == order.dbId }
            subTableDao.remove(order.id, order.section)
            // Frees the parent if that was the last part standing.
            freeParentIfSplitDone(order.id, order.section)
            populateOrders(root, accent)
            clearDetail(root)
            toast(
                if (orders.any { it.id.startsWith("${order.id.substringBeforeLast(" ")} ") })
                    "Sub-table ${order.id} removed"
                else "Table ${order.id.substringBeforeLast(" ")} is whole again"
            )
            return
        }
        val mergedTables = roDao.mergedTablesOf(order.dbId)
        roDao.close(order.dbId)                          // delete order + items, close KOT
        publishTableEvent(com.example.synergic_pos_offline.lanreport.TableEvents.CLEARED, order)
        if (!order.counter)
            updateTableStatus(order.id, order.section, "Available")   // free the dine-in table
        // Merged tables are same-section by construction, so they free with it.
        mergedTables.forEach { updateMergedTableStatus(it, order.section, "Available") }
        orders.removeAll { it.dbId == order.dbId }
        // A merged SPLIT PART goes back to its parent here too - see settlePaidOrder.
        mergedTables.forEach { freeParentIfSplitDone(it, order.section) }
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        clearDetail(root)
        toast("Order cleared")
    }

    /**
     * Payment confirmed (Bill & Pay ▸ Confirm): settle the order — save the bill,
     * close & remove it, free the table. NOTHING IS PRINTED here at all: not the bill
     * (see the note at the foot of this function) and not a KOT.
     *
     * NO KOT IS CUT ON PAYMENT, for any order type. Payment is the end of a sale, and
     * a kitchen ticket at that moment is a ticket for food that has already been made
     * and handed over - it reaches the pass after the customer has left with the
     * order. A KOT belongs to the moment the order is TAKEN, which is what Print KOT
     * is for.
     */
    private fun settlePaidOrder(
        order: OrderCard, payMethod: String, tendered: Double = 0.0,
        splitParts: List<Pair<String, Double>> = emptyList()
    ) = synchronized(SETTLE_LOCK) {
        // ALREADY SETTLED FROM THE MOBILE APP? Its Table Settlement page settles a
        // billed table through [headlessSettle], which this screen only learns of when
        // it next reloads - so the table can still be on screen here, Settlement and
        // all. Settling it again would book the sale twice. The running order is the
        // truth: gone means paid.
        if (roDao.allRunning().none { it.id == order.dbId }) {
            toast("This table was already settled from the mobile app")
            loadRunningOrders()
            view?.let { root ->
                populateOrders(root, ThemeManager.getThemeColor(requireContext()))
                clearDetail(root)
            }
            return@synchronized
        }
        // save to td_bills / td_bill_items / td_payments - a payment row per split part
        val saved = persistBill(order, payMethod, tendered, splitParts)
        releaseSettledOrder(order)
        // Phones on Mobile Reports drop the table from their Table Settlement page.
        publishTableEvent(
            com.example.synergic_pos_offline.lanreport.TableEvents.SETTLED, order, saved?.billNumber.orEmpty(),
            mode = when {
                splitParts.count { it.second > 0.001 } > 1 -> "Split"
                else -> payMethod.ifBlank { "Cash" }
            }
        )
        val billNo = saved?.billNumber
            ?: com.example.synergic_pos_offline.database.BillDao(dataContext).lastBillNumber().orEmpty()
        // Confirm Payment settles and saves; it does not print.
        //
        // In a restaurant the bill is printed BEFORE it is paid - it goes to the table,
        // the guest reads it and then hands over cash or a card - so by the time this
        // runs the customer has had their copy from Print Bill. Printing again on
        // confirm produced a second slip nobody had asked for, and it came out after
        // the guest had already been given one, which is the worst moment for a till
        // to hand over a duplicate of a bill.
        //
        // So payment records payment: persistBill above has written td_bills, its
        // items and td_payments, the table is freed, and that is the whole act. The
        // paper is Print Bill's job, and it is still one button away for a reprint.
        //
        // There is no exception for Take Away any more: it used to have its KOT cut
        // here, on the grounds that it never sends one while the order is taken. That
        // ticket arrived after the food had been paid for, which is too late to cook
        // from - see the note at the head of this function.
        //
        // No completion popup either: the order is already settled and the Orders
        // (sale) screen was refreshed above, so just confirm with a toast.
        toast(if (billNo.isNotBlank()) "Bill No: $billNo — payment complete" else "Payment complete")
    }

    /**
     * The second half of a settlement, once the bill is saved: closes the running
     * order, frees its table (and any merged into it, and a split parent whose parts
     * are all done) and repaints the screen if there is one.
     *
     * Shared by the till's own Confirm Payment ([settlePaidOrder]) and the mobile
     * app's Table Settlement ([headlessSettle]), so a table is freed one way only.
     */
    private fun releaseSettledOrder(order: OrderCard) {
        val mergedTables = roDao.mergedTablesOf(order.dbId)
        roDao.close(order.dbId)                          // payment done → remove from temp table
        updateTableStatus(order.id, order.section, "Available")  // table freed for the next guest
        // merged tables freed too (same section as the kept one)
        mergedTables.forEach { updateMergedTableStatus(it, order.section, "Available") }
        orders.removeAll { it.dbId == order.dbId }
        // free the parent once all parts are done
        freeParentIfSplitDone(order.id, order.section)
        // AND THE PARENT OF ANY SPLIT PART THAT WAS MERGED INTO THIS ORDER.
        //
        // Merge 5 A into table 10 and the split lives on inside 10's bill: 5 A has no
        // order of its own any more, so settling 10 is the moment it is finished with.
        // Only its status was being restored, which left table 5 split for good - a
        // parent holding parts that nothing owned, unable to be seated as one table
        // again. Run after the removal above, so the list this reads no longer counts
        // the order just settled.
        mergedTables.forEach { freeParentIfSplitDone(it, order.section) }
        view?.let { root ->
            populateOrders(root, ThemeManager.getThemeColor(requireContext()))
            clearDetail(root)
        }
    }

    // ---- Live table events (Mobile Reports) -----------------------------------

    /** Tells the phones on Mobile Reports that [order] changed on this till. */
    private fun publishTableEvent(type: String, order: OrderCard, billNumber: String = "", mode: String = "") {
        runCatching {
            com.example.synergic_pos_offline.lanreport.TableEvents.publish(
                dataContext,
                com.example.synergic_pos_offline.lanreport.TableEvents.Event(
                    type = type, orderId = order.dbId, table = tableDisplayName(order), section = order.section,
                    source = com.example.synergic_pos_offline.lanreport.TableEvents.FROM_POS,
                    billNumber = billNumber, amount = runCatching { payableTotal(computeBill(order).total) }.getOrDefault(0.0),
                    mode = mode
                )
            )
        }
    }

    /**
     * Redraws the open floor plan, if one is up - set while [showChooseTableDialog]'s
     * picker is showing, so a table paid from a phone turns Available on it at once.
     */
    private var livePickerRefresh: (() -> Unit)? = null

    /**
     * A table settled from the mobile app, heard while this screen is up. Registered in
     * onViewCreated and removed in onDestroyView; called on the server's thread, so it
     * hops to this screen's own.
     */
    private val remoteTableListener: (com.example.synergic_pos_offline.lanreport.TableEvents.Event) -> Unit = { e ->
        if (e.source == com.example.synergic_pos_offline.lanreport.TableEvents.FROM_MOBILE) {
            view?.post { if (isAdded && view != null) onRemoteSettle(e) }
        }
    }

    /**
     * The order is gone from the database already - the phone's settlement closed it
     * and freed its tables through [releaseSettledOrder] - so this screen only has to
     * stop showing it: off the active orders, out of the detail panel if it was open,
     * and the floor plan redrawn with the table Available again.
     */
    private fun onRemoteSettle(e: com.example.synergic_pos_offline.lanreport.TableEvents.Event) {
        val root = view ?: return
        val wasOpen = currentOrder()?.dbId == e.orderId
        orders.removeAll { it.dbId == e.orderId }
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        if (wasOpen) clearDetail(root)
        livePickerRefresh?.invoke()
        toast(
            "${e.tableLabel} paid from mobile" +
                (if (e.billNumber.isNotBlank()) " — Bill ${e.billNumber}" else "") +
                (if (e.mode.isNotBlank()) ", ${e.mode}" else "") + ". Table is free.",
            long = true
        )
    }

    // ---- The mobile app's Table Settlement (off-screen) ----------------------

    /** A dine-in table whose bill has been printed and is waiting to be paid. */
    data class BilledTable(
        val orderId: Long,
        /** "5", or "1 + 3 A" for a bill tables were merged into. */
        val table: String,
        val section: String,
        /** What the guest owes - the payable figure the printed bill carries. */
        val amount: Double,
        val time: String,
        val itemCount: Int,
        val billNumber: String
    )

    /**
     * Every dine-in table billed and awaiting payment, for the mobile app.
     *
     * Read on a fresh, unattached instance of this screen (see
     * MobileReports.instantiate) so the amounts come from the very same
     * [computeBill]/[payableTotal] the till priced the printed bill with. Counter
     * orders (Take Away, QSR) are left out - they settle at the counter.
     */
    fun headlessBilledTables(context: Context): List<BilledTable> {
        headlessContext = context.applicationContext
        loadRunningOrders()
        val billDao = com.example.synergic_pos_offline.database.BillDao(dataContext)
        return orders.filter { it.completed && !it.counter }.map { o ->
            BilledTable(
                orderId = o.dbId,
                table = tableDisplayName(o),
                section = o.section,
                amount = payableTotal(computeBill(o).total),
                time = o.time,
                itemCount = o.items.size,
                billNumber = roDao.billSeqOf(o.dbId)?.let { runCatching { billDao.formatNumber(it) }.getOrNull() }.orEmpty()
            )
        }
    }

    /**
     * Confirms payment for a billed dine-in table from the mobile app and frees it.
     *
     * Exactly the till's own Confirm Payment: [persistBill] writes the bill, its items
     * and its payment under the number the slip was printed with, then
     * [releaseSettledOrder] closes the order and frees the table. Refuses - and changes
     * nothing - when the table is no longer billed and waiting (settled meanwhile, on
     * the till or another phone), when [expectedAmount] no longer matches what is
     * owed, or when the bill cannot be saved.
     *
     * Returns the bill number it was saved under.
     */
    fun headlessSettle(
        context: Context, orderId: Long, payment: HeadlessPayment, expectedAmount: Double,
        /** The phone settling it, as it identifies itself - carried on the table event. */
        clientId: String = ""
    ): String {
        headlessContext = context.applicationContext
        synchronized(SETTLE_LOCK) {
            val order = billedOrder(orderId)
            val payable = payableTotal(computeBill(order).total)
            if (kotlin.math.abs(payable - expectedAmount) > 0.005) {
                throw IllegalStateException("The amount due has changed - refresh and try again")
            }
            checkPayment(order, payable, payment)
            // Credit goes on the account it was checked against - put on the order
            // first, as the till's checkout does, so the bill is written to it.
            if (payment.credit) attachCustomer(order, payment.creditPhone ?: order.phone)
            val saved = persistBill(order, payment.mode, payment.tenderedForBill(), payment.splitParts())
                ?: throw IllegalStateException("The bill could not be saved - nothing was changed")
            releaseSettledOrder(order)
            // The till's screens refresh, the cashier is notified, other phones update.
            val parts = payment.splitParts()
            com.example.synergic_pos_offline.lanreport.TableEvents.publish(
                dataContext,
                com.example.synergic_pos_offline.lanreport.TableEvents.Event(
                    type = com.example.synergic_pos_offline.lanreport.TableEvents.SETTLED,
                    orderId = order.dbId, table = tableDisplayName(order), section = order.section,
                    source = com.example.synergic_pos_offline.lanreport.TableEvents.FROM_MOBILE,
                    billNumber = saved.billNumber,
                    mode = when {
                        parts.size > 1 -> "Split"
                        parts.size == 1 -> parts.first().first.lowercase().replaceFirstChar { it.uppercase() }
                        else -> payment.mode
                    },
                    amount = payable,
                    clientId = clientId
                )
            )
            return saved.billNumber
        }
    }

    /**
     * How the mobile app says a table was paid - the same choices the till's dine-in
     * checkout (RestaurantCheckoutFragment) offers.
     *
     * [mode] is a tile: Cash, Card, Online or Credit. [tendered] is the cash handed
     * over (Cash) or the amount paid now against the account (Credit). [split] is a
     * part payment, by SplitPayment.Part mode - CASH, ONLINE, CARD - empty for none.
     * [creditPhone] is the account a Credit settlement goes on, null for the table's
     * own customer.
     */
    data class HeadlessPayment(
        val mode: String,
        val tendered: Double = 0.0,
        val split: Map<String, Double> = emptyMap(),
        val creditPhone: String? = null
    ) {
        val credit: Boolean get() = mode.equals(CREDIT_LABEL, ignoreCase = true)

        /** The parts that took something, in the panel's order - never on credit. */
        fun splitParts(): List<Pair<String, Double>> =
            if (credit) emptyList()
            else listOf("CASH", "ONLINE", "CARD").mapNotNull { m -> split[m]?.takeIf { it > 0.001 }?.let { m to it } }

        /**
         * The single "tendered" figure the settlement reads - the checkout's own rule:
         * on a split, the cash part alone; otherwise what was typed.
         */
        fun tenderedForBill(): Double =
            if (!credit && splitParts().isNotEmpty()) split["CASH"] ?: 0.0 else tendered
    }

    /** The payment tiles this till's dine-in checkout shows - see RestaurantCheckoutFragment. */
    fun headlessModes(context: Context): List<String> =
        if (com.example.synergic_pos_offline.utils.PaymentModeSetting.asked(context))
            listOf("Cash", "Card", "Online", CREDIT_LABEL)
        else listOf(com.example.synergic_pos_offline.utils.PaymentModeSetting.CASH_LABEL)

    /** The billed dine-in order [orderId], freshly read - or why it cannot be paid. */
    private fun billedOrder(orderId: Long): OrderCard {
        loadRunningOrders()
        val order = orders.firstOrNull { it.dbId == orderId }
            ?: throw IllegalStateException("This table has already been settled")
        if (order.counter || !order.completed) {
            throw IllegalStateException("This table's bill has not been printed yet")
        }
        return order
    }

    /**
     * The checkout's own rules, applied to a payment from the phone - refused with the
     * till's own words where the till would refuse it.
     */
    private fun checkPayment(order: OrderCard, payable: Double, p: HeadlessPayment) {
        if (headlessModes(dataContext).none { it.equals(p.mode, ignoreCase = true) }) {
            throw IllegalStateException("This POS does not take ${p.mode} payments")
        }
        if (p.credit) {
            val phone = p.creditPhone ?: order.phone
            when (val v = com.example.synergic_pos_offline.utils.CreditSale.verdict(dataContext, phone, payable)) {
                is com.example.synergic_pos_offline.utils.CreditSale.Verdict.Ok -> Unit
                is com.example.synergic_pos_offline.utils.CreditSale.Verdict.NeedsDetails -> throw IllegalStateException(
                    "Pick a customer with a name and phone on file to bill this sale to their account."
                )
                is com.example.synergic_pos_offline.utils.CreditSale.Verdict.CreditOff -> throw IllegalStateException(
                    "Credit is switched off for ${v.customer.name.ifBlank { v.customer.phone }}. Turn Credit on " +
                        "in the customer's details before billing this sale to their account."
                )
                is com.example.synergic_pos_offline.utils.CreditSale.Verdict.LimitTooLow -> throw IllegalStateException(
                    "This sale comes to ₹ ${money(payable)}, but only ₹ ${money(v.customer.creditLimit)} of credit " +
                        "is left on the account. Raise the credit limit to at least ₹ ${money(payable)} " +
                        "to bill it to their account."
                )
            }
            return
        }
        val parts = p.splitParts()
        if (parts.isNotEmpty()) {
            // SplitPayment's own arithmetic: the parts must cover the bill, and only
            // cash can be over it - UPI and card are taken to the penny.
            val entered = BillRounding.toPaise(parts.sumOf { it.second })
            val remaining = BillRounding.toPaise((payable - entered).coerceAtLeast(0.0))
            val excess = BillRounding.toPaise((entered - payable).coerceAtLeast(0.0))
            val overpaid = BillRounding.toPaise((excess - (p.split["CASH"] ?: 0.0)).coerceAtLeast(0.0))
            if (remaining > 0.001) throw IllegalStateException("₹ ${money(remaining)} still to collect.")
            if (overpaid > 0.001) throw IllegalStateException(
                "UPI and card are ₹ ${money(overpaid)} over the bill - only cash can be handed back."
            )
        }
    }

    /**
     * Everything the phone's checkout shows for a billed table, as the till's own
     * checkout screen shows it: the lines, the breakdown (the same [computeBill]
     * figures the slip was printed from), the payment tiles this till offers, the
     * table's customer, the UPI ID for the scan-to-pay code, and the customers a
     * credit sale can be put on.
     */
    fun headlessCheckout(context: Context, orderId: Long): org.json.JSONObject {
        headlessContext = context.applicationContext
        val order = billedOrder(orderId)
        val b = computeBill(order)
        val payable = payableTotal(b.total)
        val who = customerFor(order.phone)
        fun customerJson(c: com.example.synergic_pos_offline.database.CustomerDao.Customer) = org.json.JSONObject()
            .put("name", c.name).put("phone", c.phone).put("creditEnabled", c.creditEnabled)
            .put("creditLimit", c.creditLimit).put("balance", c.balance)
        val upi = runCatching { com.example.synergic_pos_offline.database.BillSettingsDao(dataContext).load() }.getOrNull()
        return org.json.JSONObject()
            .put("orderId", order.dbId)
            .put("table", tableDisplayName(order)).put("section", order.section)
            .put("billNumber", roDao.billSeqOf(order.dbId)?.let {
                runCatching { com.example.synergic_pos_offline.database.BillDao(dataContext).formatNumber(it) }.getOrNull()
            }.orEmpty())
            .put("customerPhone", order.phone)
            .put("customer", who?.let { customerJson(it) })
            .put("items", org.json.JSONArray().also { a ->
                order.items.forEach { a.put(org.json.JSONObject().put("name", it.name).put("qty", it.qty).put("rate", it.rate).put("amount", it.qty * it.rate)) }
            })
            .put("subtotal", b.subtotal).put("discount", b.discountDisplay).put("service", b.service)
            .put("cgst", b.cgst).put("sgst", b.sgst).put("igst", b.igst).put("vat", b.vat)
            .put("charges", org.json.JSONArray().also { a ->
                b.charges.forEach { c ->
                    val label = if (c.type.name.equals("PERCENTAGE", ignoreCase = true) && c.value > 0.0)
                        "${c.name} (${qtyText(c.value)}%)" else c.name
                    a.put(org.json.JSONObject().put("label", label).put("amount", c.amount))
                }
            })
            .put("roundOff", roundOffAmount(b.total))
            .put("total", payable)
            .put("modes", org.json.JSONArray(headlessModes(dataContext)))
            .put("upiId", upi?.upiId?.takeIf { com.example.synergic_pos_offline.utils.UpiQr.isValidVpa(it) })
            .put("upiPayee", upi?.upiPayeeName.orEmpty())
            .put("customers", org.json.JSONArray().also { a ->
                runCatching { com.example.synergic_pos_offline.database.CustomerDao(dataContext).getAll() }
                    .getOrDefault(emptyList())
                    .filter { it.phone.isNotBlank() }
                    .forEach { a.put(customerJson(it)) }
            })
    }

    /**
     * The checkout's Receipt Preview for a billed table, paid as [payment] - the slip
     * [buildBillDraft] makes, the same one Print Bill and the checkout preview draw.
     * Nothing is written. Returns the rendered slip, or null if it could not be drawn.
     */
    fun headlessPreview(context: Context, orderId: Long, payment: HeadlessPayment): android.graphics.Bitmap? {
        headlessContext = context.applicationContext
        val order = billedOrder(orderId)
        // The account a credit preview is for - in memory only, nothing is saved.
        if (payment.credit) payment.creditPhone?.takeIf { it.isNotBlank() }?.let { order.phone = it }
        val billNumber = roDao.billSeqOf(order.dbId)
            ?.let { com.example.synergic_pos_offline.database.BillDao(dataContext).formatNumber(it) }
            ?: com.example.synergic_pos_offline.database.BillDao(dataContext).nextBillNumber()
        val draft = buildBillDraft(order, billNumber, payment.mode, payment.tenderedForBill(), payment.splitParts())
        val paperDots = com.example.synergic_pos_offline.database.OperatingPrinterDao(dataContext).getAll()
            .firstOrNull { it.printFlag.equals("B", ignoreCase = true) }
            ?.let { com.example.synergic_pos_offline.utils.ThermalPrinter.configFor(it)?.paperDots } ?: 576
        return com.example.synergic_pos_offline.utils.BillReceiptRenderer(dataContext).renderDraftToBitmap(draft, paperDots)
    }

    /**
     * Bill & Print result: mark the table COMPLETED (billed). It stays in the
     * temporary running table (so it can still be paid), but is locked — no more
     * items / qty / KOT changes. It's only removed after payment (Bill & Pay).
     */
    private fun completeTable(order: OrderCard) {
        roDao.markCompleted(order.dbId)
        // A dine-in bill just completed: every phone on Mobile Reports shows the table on
        // its Table Settlement page straight away, over the event socket - here, where a
        // table becomes billed, so no way of completing a bill can leave the phones out.
        if (!order.counter) {
            val billNo = roDao.billSeqOf(order.dbId)?.let {
                runCatching { com.example.synergic_pos_offline.database.BillDao(dataContext).formatNumber(it) }.getOrNull()
            }.orEmpty()
            publishTableEvent(com.example.synergic_pos_offline.lanreport.TableEvents.BILLED, order, billNo)
        }
        // Only an order that HAS a table colours one. A counter order's id is a token,
        // not a table code, so this went looking for a table called "TA-3" and quietly
        // matched nothing - harmless, but it is a floor update for an order that is not
        // on the floor.
        if (!order.counter) updateTableStatus(order.id, order.section, "Billing")
        // MERGED TABLES ARE NOT PUT INTO BILLING ANY MORE, because they are not held by
        // this bill any more: [performMerge] gives them back to the floor as the merge
        // happens. Marking a table Billing at this point would either colour an empty
        // table for a bill that is not its own, or take a table away from the party who
        // have since been seated at it.
        //
        // Merges made before that change still hold their tables Occupied, and those
        // are given back when this order settles - see [updateMergedTableStatus].
        // Occupied rather than Billing for the few minutes in between is a difference
        // of shade on a table nobody can take either way.
        order.status = "COMPLETED"
        val root = view ?: return
        populateOrders(root, ThemeManager.getThemeColor(requireContext()))
        renderCart()   // re-render locked (steppers hidden)
        // Grey KOT and Print Bill here rather than waiting for the order to be
        // re-selected: this IS the moment it was billed, and the operator is looking
        // at the panel when it happens.
        setBilledLock(root, billed = true)
        toast(
            if (order.counter) "${tableLabel(order)} billed — locked. Use Settlement to take payment."
            else "Table ${order.id} billed — locked. Use Bill & Pay to settle."
        )
    }

    /** App Settings' Department Wise Printer - cache first, the table when the cache is empty. */
    private fun departmentWisePrinterOn(): Boolean {
        val ctx = requireContext()
        val cached = com.example.synergic_pos_offline.utils.SettingsCache.value(
            ctx, "A", com.example.synergic_pos_offline.database.AppSettingsDao.KEY_DEPARTMENT_WISE_PRINTER
        )
        return if (cached.isNullOrBlank())
            com.example.synergic_pos_offline.database.AppSettingsDao(ctx).load().departmentWisePrinter
        else cached == "Y" || cached == "1" || cached.equals("true", ignoreCase = true)
    }

    /**
     * DEPARTMENT WISE PRINTER: one KOT, split across the kitchen counters.
     *
     * The ticket was cut once - one KOT number, every item marked sent - and is only
     * PRINTED in pieces: each dish goes to the printer its category is set to in the
     * Category / Department master, so the bar gets the drinks and the tandoor gets
     * the breads, each on its own slip carrying the same KOT number, table and note.
     *
     * A dish whose category has no printer, or whose printer has since been deleted,
     * goes to [fallback] when there is one. With Department Wise Printer on there is
     * no default KOT printer (Printer Settings switches it off), so [fallback] is null
     * and such dishes go to the only KOT printer, or - with several - to one the
     * operator picks. That pick cannot be cancelled: the ticket has already been cut
     * and the dishes marked sent, so walking away would leave food nobody in the
     * kitchen was told about. Dishes that do have a counter print straight away,
     * without waiting on the question.
     *
     * Cancellations follow the same rule, so the counter that made the dish is the one
     * told it has been cancelled.
     */
    private fun printKotByDepartment(
        batch: com.example.synergic_pos_offline.database.RunningOrderDao.KotBatch,
        fallback: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter?,
        /** Run once every part has gone to a printer - after the pick, when one is asked. */
        onDone: () -> Unit = {}
    ) {
        val ctx = requireContext()
        val kotPrinters = com.example.synergic_pos_offline.database.OperatingPrinterDao(ctx)
            .getAll().filter { it.printFlag.equals("K", ignoreCase = true) }
            .associateBy { it.slNo }
        val byProduct = com.example.synergic_pos_offline.database.CategoryDao(ctx)
            .kotPrintersForProducts(batch.lineProductIds + batch.cancelProductIds)
        // Null = this dish has no counter of its own.
        fun counterFor(productId: Long?) =
            productId?.let { byProduct[it] }?.let { kotPrinters[it] }

        // Grouped by printer, keeping the order the dishes were rung up in. Dishes
        // without a counter are held under UNMAPPED until a printer is settled for them.
        val unmapped = -1L
        val adds = linkedMapOf<Long, MutableList<Pair<String, Double>>>()
        val cancels = linkedMapOf<Long, MutableList<Pair<String, Double>>>()
        val printers = linkedMapOf<Long, com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter>()
        fun keyFor(productId: Long?): Long {
            val p = counterFor(productId) ?: fallback ?: return unmapped
            printers[p.slNo] = p
            return p.slNo
        }
        batch.lines.forEachIndexed { i, line ->
            adds.getOrPut(keyFor(batch.lineProductIds.getOrNull(i))) { mutableListOf() } += line
        }
        batch.cancelLines.forEachIndexed { i, line ->
            cancels.getOrPut(keyFor(batch.cancelProductIds.getOrNull(i))) { mutableListOf() } += line
        }

        fun send(key: Long, p: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter) {
            val part = batch.copy(
                lines = adds[key].orEmpty(),
                cancelLines = cancels[key].orEmpty(),
                lineProductIds = emptyList(),
                cancelProductIds = emptyList()
            )
            com.example.synergic_pos_offline.utils.KotPrinter.print(ctx, part, p) { msg -> if (isAdded) toast(msg) }
        }

        printers.values.forEach { p -> send(p.slNo, p) }

        if (adds.containsKey(unmapped) || cancels.containsKey(unmapped)) {
            val choices = kotPrinters.values.toList()
            if (choices.size == 1) { send(unmapped, choices[0]); onDone(); return }
            val labels = choices.map { p ->
                if (p.printerLabel.isBlank()) p.printerName else "${p.printerName}  (${p.printerLabel})"
            }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle("Print dishes with no kitchen counter on")
                .setItems(labels) { _, which -> send(unmapped, choices[which]); onDone() }
                .setCancelable(false)
                .show()
            return
        }
        onDone()
    }

    /** A picker of printers when no default is set for the flag (KOT counters / bill printers). */
    private fun showPrinterChooser(
        printers: List<com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter>,
        title: String,
        onPick: (com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter) -> Unit
    ) {
        val labels = printers.map { p ->
            val extra = p.printerLabel.ifBlank { "" }
            if (extra.isBlank()) p.printerName else "${p.printerName}  ($extra)"
        }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setItems(labels) { _, which -> onPick(printers[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Cuts the KOT batch, refreshes the cart, and shows the ticket for [printer]. */
    private fun doPrintKot(
        order: OrderCard,
        /** Null only under Department Wise Printer - see resolveKotPrinterThenPrint. */
        printer: com.example.synergic_pos_offline.database.OperatingPrinterDao.OperatingPrinter?
    ) {
        val note = view?.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderNote)
            ?.text?.toString()?.trim().orEmpty()
        // Cut the KOT (marks items sent) and send it straight to the printer.
        val batch = roDao.printKot(order.dbId, order.id, null, order.section, note) ?: run {
            toast("No new items to send to kitchen"); return
        }

        // THIS IS THE MOMENT A TABLE BECOMES OCCUPIED, and the only one.
        //
        // Not opening it, and not adding items to it: until the ticket is cut the
        // order is still being built at the till and can be emptied, cancelled or
        // walked away from without anybody having been served. Once the kitchen has
        // it, food is being cooked for that table - which is what "occupied" means to
        // a floor - and it stays that way until the bill is paid.
        //
        // The status written is "Occupied", not "KOT Printed". That was tried and is
        // not one of the values the table master allows ('Available','Occupied',
        // 'Reserved','Cleaning','Billing','Blocked'), so it either failed to save or
        // read back as unknown - and an unknown status showed the table as FREE while
        // guests were sitting at it.
        if (!order.counter) {
            updateTableStatus(order.id, order.section, "Occupied")
            roDao.mergedTablesOf(order.dbId)
                .forEach { updateTableStatus(it, order.section, "Occupied") }
        }

        reloadItems(order)
        renderCart()
        if (departmentWisePrinterOn()) {
            // The table picker waits for any "no kitchen counter" question, so it never
            // opens on top of it - see printKotByDepartment.
            printKotByDepartment(batch, printer) { view?.post { if (isAdded) showChooseTableDialog() } }
            return
        }
        if (printer != null) com.example.synergic_pos_offline.utils.KotPrinter.print(requireContext(), batch, printer) { msg -> if (isAdded) toast(msg) }

        // The order is with the kitchen, so this table is finished with for now - back
        // to the floor plan, ready for the next one.
        //
        // Sending a KOT is the end of taking an order, the way payment is the end of a
        // sale: the waiter turns from this table to the next, and leaving the screen on
        // a table whose items have all gone means the next order starts with a table to
        // clear off it first. Posted, so the toast and the cart redraw above land before
        // the picker comes up over them.
        //
        // EVERY ORDER TYPE, take-away included. It used to be dine-in only, on the
        // reasoning that a counter order has nowhere to go next because Settlement is
        // what happens to it. That reads the wrong way round: sending the ticket is
        // the end of TAKING the order, and what a counter does next is take the next
        // one - it does not stand at the till watching food cook. The token stays open
        // in Active Orders and is one tap away when it is time to settle it.
        view?.post { if (isAdded) showChooseTableDialog() }
    }

    /**
     * The whole-bill discount box, wired the way the grocery cart wires it.
     *
     * Hidden outright unless Tax Settings has Discount on and set to Bill wise. Under
     * item-wise each product carries its own and the total already reflects it, so a
     * box here could only mislead; with discount off there is nothing to enter.
     */
    private fun setUpDiscountBox(root: View) {
        val section = root.findViewById<View>(R.id.sectionOrderDiscount)
        section.visibility = if (billwiseDiscountActive) View.VISIBLE else View.GONE
        if (!billwiseDiscountActive) return

        val et = root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderDiscount)
        val rg = root.findViewById<android.widget.RadioGroup>(R.id.rgOrderDiscountMode)
        applyDiscountHint(root)

        et.addTextChangedListener { text ->
            if (suppressDiscountWatcher) return@addTextChangedListener
            val order = currentOrder() ?: return@addTextChangedListener
            val typed = text?.toString().orEmpty()
            order.discountValue = when (order.discountMode) {
                // A percentage is capped at 100 as it is typed: past that the figure
                // stops meaning anything, and the cap is easier to understand on the
                // box than as a total that refuses to go below zero.
                com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT ->
                    (com.example.synergic_pos_offline.utils.Amounts.parse(typed) ?: 0.0).coerceIn(0.0, 100.0)
                com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT ->
                    (com.example.synergic_pos_offline.utils.Amounts.parse(typed) ?: 0.0).coerceAtLeast(0.0)
            }
            persistDiscount(order)
            updateTotals()
        }
        rg.setOnCheckedChangeListener { _, checked ->
            if (suppressDiscountWatcher) return@setOnCheckedChangeListener
            val order = currentOrder() ?: return@setOnCheckedChangeListener
            order.discountMode = if (checked == R.id.rbOrderDiscountAmount)
                com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT
            else com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.PERCENT
            // Cleared on a switch: "10" means two different things either side of it,
            // and carrying the number across would quietly change the bill.
            applyDiscountHint(root)
            et.setText("")
            order.discountValue = 0.0
            persistDiscount(order)
            updateTotals()
        }
    }

    /** Writes the order's discount through, so the bill and the settlement agree. */
    private fun persistDiscount(order: OrderCard) {
        runCatching { roDao.setDiscount(order.dbId, order.discountValue, order.discountType) }
    }

    /** The box says which of the two it is taking, so the number in it is unambiguous. */
    private fun applyDiscountHint(root: View) {
        val amount = currentOrder()?.discountMode ==
            com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT
        root.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilOrderDiscount)
            ?.hint = if (amount) "Discount (₹)" else "Discount (%)"
    }

    /**
     * Puts [order]'s own discount into the box.
     *
     * Replaces the clear that used to happen here. Emptying the box on every order
     * shown was right while the figure lived on the screen and belonged to nobody -
     * but the figure is the order's now, and blanking it on the way back to a table
     * that has been billed is exactly the fault this fixes: the slip in the guest's
     * hand says 5% off, the box says nothing, and the settlement charges full price.
     *
     * Written behind [suppressDiscountWatcher], because the two listeners on these
     * views write to the order - and the radio pair clears the box outright when the
     * mode changes, which would throw away the very figure being restored.
     */
    private fun showDiscountFor(order: OrderCard?) {
        if (!billwiseDiscountActive) return
        val root = view ?: return
        val et = root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etOrderDiscount)
            ?: return
        val rg = root.findViewById<android.widget.RadioGroup>(R.id.rgOrderDiscountMode)

        suppressDiscountWatcher = true
        try {
            rg?.check(
                if (order?.discountMode == com.example.synergic_pos_offline.utils.GstCalculator.DiscountMode.AMOUNT)
                    R.id.rbOrderDiscountAmount else R.id.rbOrderDiscountPercent
            )
            val value = order?.discountValue ?: 0.0
            et.setText(if (value > 0.0) qtyText(value) else "")
        } finally {
            suppressDiscountWatcher = false
        }
        applyDiscountHint(root)
    }

    private fun updateTotals() {
        val root = view ?: return
        val order = currentOrder()
        val b = computeBill(order)
        val payable = payableTotal(b.total)
        root.findViewById<TextView>(R.id.tvSubtotal).text = "₹ ${money(b.subtotal)}"
        root.findViewById<TextView>(R.id.tvService).text = "₹ ${money(b.service)}"
        root.findViewById<TextView>(R.id.tvCgst).text = "₹ ${money(b.cgst)}"
        root.findViewById<TextView>(R.id.tvSgst).text = "₹ ${money(b.sgst)}"

        // The discount line, shown only when there is one - under bill-wise the figure
        // typed here, under item-wise what the products' own discounts came to. Signed
        // so it reads as a deduction among lines that all add.
        root.findViewById<View>(R.id.rowOrderDiscount).visibility =
            if (b.discountDisplay > 0.0) View.VISIBLE else View.GONE
        root.findViewById<TextView>(R.id.tvOrderDiscountLabel).text =
            if (itemwiseDiscountActive) "Discount (item-wise)" else "Discount"
        root.findViewById<TextView>(R.id.tvOrderDiscountAmt).text = "- ₹ ${money(b.discountDisplay)}"
        // IGST only where a line actually carries it - the inter-state shape of GST,
        // charged instead of the CGST/SGST rows above rather than alongside them.
        root.findViewById<View>(R.id.rowOrderIgst).visibility =
            if (b.igst > 0.0) View.VISIBLE else View.GONE
        root.findViewById<TextView>(R.id.tvOrderIgst).text = "₹ ${money(b.igst)}"
        // VAT only where a line actually carries it.
        root.findViewById<View>(R.id.rowOrderVat).visibility =
            if (b.vat > 0.0) View.VISIBLE else View.GONE
        root.findViewById<TextView>(R.id.tvOrderVat).text = "₹ ${money(b.vat)}"

        // A row per charge that actually applies to THIS order - the Extra Charges and
        // the Parcel Charge, each under its own name. Built here rather than declared
        // in the layout because how many there are, and which of them apply, is not
        // known until the order type is: a TAKEAWAY-only Parcel Charge is on a counter
        // order's bill and not on a table's. See ChargeDao.amountsOn.
        val llCharges = root.findViewById<LinearLayout>(R.id.llOrderCharges)
        llCharges.removeAllViews()
        b.charges.forEach { applied ->
            val row = LayoutInflater.from(requireContext())
                .inflate(R.layout.item_order_summary_line, llCharges, false)
            // The rate is put beside the name, because a percentage charge that only
            // shows its rupee amount cannot be checked against the master by anyone
            // reading the screen.
            row.findViewById<TextView>(R.id.tvSummaryLabel).text =
                if (applied.type == com.example.synergic_pos_offline.database.ChargeDao.Type.PERCENTAGE)
                    "${applied.name} (${qtyText(applied.value)}%)"
                else applied.name
            row.findViewById<TextView>(R.id.tvSummaryValue).text = "₹ ${money(applied.amount)}"
            llCharges.addView(row)
        }

        root.findViewById<TextView>(R.id.tvOrderTotal).text = "₹ ${money(payable)}"
        // The same figure on the fold's handle, for while the fold is shut.
        root.findViewById<TextView>(R.id.tvTotalBar).text = "₹ ${money(payable)}"
        // One assignment, not two. This read `text = "Settlement ( … )"` with a bare
        // settlementLabel(...) call stranded on the line under it - so the take-away
        // button had quietly gone back to saying "Settlement" instead of "Print &
        // Settlement", and the label function was being evaluated and thrown away.
        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBillPay).text =
            settlementLabel(order, payable)
        // Both re-checked on every cart redraw, which is what happens when the first
        // item goes on and when the KOT is cut - the two moments either answer changes.
        setBillPrintEnabled(root, order)
        setSettlementEnabled(root, order)
        // Reflect the running total on the active order card. Only that one figure
        // moves as items go on, so the card is patched where it stands - rebuilding
        // the whole list meant inflating a card per open table on every tap.
        order?.let {
            it.amount = "₹ ${money(payable)}"
            if (!updateOrderCardAmount(root, it)) {
                populateOrders(root, ThemeManager.getThemeColor(requireContext()))
            }
        }
    }

    /**
     * Sets a table's live status. Sub-tables ("1 A") live in their own master, and a
     * plain table in the table master; both are addressed by code AND section, since
     * the code alone repeats in every section.
     */
    /**
     * Writes [order]'s running total onto its card in the active-orders list, in place.
     * False when the card is not there to patch (the list has not been built, or this
     * order is not on it yet), which is the caller's cue to rebuild the list properly.
     */
    private fun updateOrderCardAmount(root: View, order: OrderCard): Boolean {
        val list = root.findViewById<LinearLayout>(R.id.llOrderList) ?: return false
        for (i in 0 until list.childCount) {
            val card = list.getChildAt(i)
            if (card.tag == order.dbId) {
                card.findViewById<TextView>(R.id.tvOrderAmount).text = order.amount
                return true
            }
        }
        return false
    }

    private fun updateTableStatus(code: String, section: String, status: String) {
        if (code.contains(" ")) subTableDao.setStatus(code, section, status)
        else tableDao.setStatusByCode(code, section, status)
    }

    /**
     * Sets a MERGED-AWAY table's status, unless somebody else has taken it since.
     *
     * [performMerge] hands these tables back to the floor as the merge happens, so by
     * the time the kept bill is billed or settled one of them may have new guests and
     * an order of its own. Writing this bill's status onto it then would take a live
     * table away from the party sitting at it - marking it Available while they eat,
     * or Billing while they are still ordering.
     *
     * They are still written to at all because of merges made BEFORE tables were freed
     * at merge time: those are still held Occupied by a bill that has not settled, and
     * settling it is the only thing that will ever give them back. An order of its own
     * is what tells the two apart - a table held by an old merge has none.
     */
    private fun updateMergedTableStatus(code: String, section: String, status: String) {
        if (orderFor(code, section) != null) return
        updateTableStatus(code, section, status)
    }

    /**
     * How a table is named outside this screen - on a stock movement, a bill, a
     * receipt. Carries the section, because "Table 1" alone does not say which one
     * of them it was once a second section has a table 1 too.
     */
    private fun tableLabel(order: OrderCard): String = when {
        // Named by its OWN mode - a QSR ticket is not a take-away one.
        order.counter ->
            "${order.type} ${order.id.replace("TA-", "Token #")}"
        order.section.isBlank() -> "Table ${order.id}"
        else -> "Table ${order.id} (${order.section})"
    }

    private companion object {
        /** How long the search box waits after a key before refiltering the grid. */
        // Longer than a pause between letters: the suggestion list answers first
        // (SearchSuggestions.SHOW_DELAY_MS) and the grid redraws once typing stops.
        // At 150ms it redrew between every pair of letters and held the next one back.
        const val SEARCH_REFILTER_DELAY_MS = 350L

        /** The payment mode that puts the sale on the customer's account - see [CreditSale]. */
        const val CREDIT_LABEL = "Credit"

        /**
         * Held while a table is settled, by the till's screen and the mobile app alike,
         * so the two can never both settle one table: whichever comes second finds the
         * running order gone and stops.
         */
        val SETTLE_LOCK = Any()

        /** Chili icons a tile can show - "hot". See [bindSpice]. */
        const val MAX_CHILIES = 3

        /**
         * The three order types, as they are written into `td_running_order.order_type`
         * and read back everywhere.
         *
         * Named here because they are stored strings: an order restored from the
         * database is whatever text was saved on it, so a typo in one comparison out of
         * twenty is a mode that silently stops being itself. "Dine In" needs no constant
         * - nothing tests for it, it is what an order is when it is neither of these.
         */
        const val TYPE_TAKE_AWAY = "Take Away"
        const val TYPE_QSR = "QSR"

        /**
         * How much of a counter order the settlement dialog shows before it scrolls -
         * see [fillQuickPayItems].
         *
         * Seven rows is about what a counter ticket runs to, so the common case is the
         * whole order visible at once and no scrolling at all. The row height is
         * `item_quick_pay_line.xml`'s: 14sp of text plus 5dp of padding either side.
         */

        /**
         * `td_running_order.status` for an order the counter has parked - see
         * [OrderCard.held] and [onQsrHold].
         *
         * A stored string, named here for the same reason the types are: it is written
         * on one screen and read back on another, and a status that is only "HOLD" in
         * one of two comparisons is an order that never comes back.
         */
        const val STATUS_HOLD = "HOLD"

        /**
         * The one order state the Choose Table panel does NOT print - see
         * [orderStatusLabel] and [fillActiveSummary].
         *
         * "Available" says an order has nothing on it. A row in a panel of active
         * orders is already an order with something on it, so the word would only ever
         * appear where it cannot be true, and a status that is always the same word is
         * a column of noise.
         */
        const val STATUS_AVAILABLE = "Available"

        const val MENU_TRANSFER = 1
        const val MENU_MERGE = 2
        const val MENU_SPLIT = 3
        const val MENU_CANCEL = 4

        /**
         * How many parts a table may be split into.
         *
         * Two is the floor because splitting into one is not splitting. Six is the
         * ceiling: the parts are lettered from 'A', so six is 101 A to 101 F and still
         * reads as one table's worth of bills. Named here rather than typed into the
         * dropdown and the clamp separately - they were 2..4 in two places, and a
         * dropdown offering a number the clamp then quietly reduced would be the kind
         * of bug nobody reports because it looks like it worked.
         */
        const val MIN_SPLIT_PARTS = 2
        const val MAX_SPLIT_PARTS = 6
    }

    /**
     * One toast at a time. Tapping five dishes in a row should say what the fifth one
     * did, now - not queue five two-second messages to be read out one after another
     * long after the taps are over.
     */
    private var liveToast: android.widget.Toast? = null
    /**
     * [long] for a message that says more than what happened - a refusal that also
     * names what to do about it. The default stays SHORT, which is right for the
     * confirmations that make up nearly every call here: a short one read twice is
     * better than a long one still on screen over the next tap.
     */
    private fun toast(msg: String, long: Boolean = false) {
        // Off-screen for the mobile app there is no one at this screen to tell - the
        // outcome goes back to the phone instead.
        if (headlessContext != null) return
        liveToast?.cancel()
        liveToast = android.widget.Toast
            .makeText(
                requireContext(), msg,
                if (long) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT
            )
            .also { it.show() }
    }

    private fun money(v: Double): String =
        String.format(java.util.Locale.US, "%,.2f", v)

    /** Whole quantities show without decimals; fractional ones keep up to 3 places. */
    private fun qtyText(v: Double): String = Quantity.text(v)

    /** Refresh product names when app language changes, without affecting other UI. */
    fun refreshProductDisplay() {
        view?.let { root ->
            root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvProductGrid)?.adapter?.notifyDataSetChanged()
            root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvTables)?.adapter?.notifyDataSetChanged()
        }
    }
}
