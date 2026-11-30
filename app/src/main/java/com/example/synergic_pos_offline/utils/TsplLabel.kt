package com.example.synergic_pos_offline.utils

import android.content.Context
import com.example.synergic_pos_offline.database.DatabaseHelper
import java.util.Locale

/**
 * A barcode label written in TSPL, the language TSC label printers speak.
 *
 * ## Not the receipt path
 *
 * The bill printer is an ESC/POS receipt printer, and the only way to get anything onto
 * it is to draw a picture and send the raster - which is what [ThermalPrinter.print]
 * does all day. A TSC printer is a different machine with a different job. It is fed a
 * PROGRAM: "the label is 100 by 25 millimetres, put this text at these coordinates, put
 * a barcode there, print three of them." The printer renders the bars itself, at its own
 * head resolution, and knows where one label ends and the next begins.
 *
 * ## The stock is TWO STICKERS WIDE
 *
 * This is the thing that makes the arithmetic here worth reading. What the printer feeds
 * is a 100mm label; what the shop sticks on a product is one of the two 50mm stickers
 * printed across it. So one FEED is two labels, and an operator asking for ten labels
 * wants ten stickers - five feeds - not ten feeds of two.
 *
 * [build] therefore divides: full rows of [across] stickers, then a last row carrying
 * the remainder. Seven stickers on two-up stock is `PRINT 3,1` of a two-sticker label
 * followed by `PRINT 1,1` of a label with only its left half filled. Both blocks go in
 * one job, which TSPL allows - each is its own CLS...PRINT.
 *
 * ## Everything is laid out inside a SAFE BOX, not on the sticker's edges
 *
 * The sticker's pitch and its printable area are not the same rectangle, and the
 * difference is what used to come off the printer wrong. Die-cut stock has rounded
 * corners, the channel cut between the two columns eats a couple of millimetres off
 * each inside edge, and the gap sensor registers the roll to about a millimetre either
 * way. The original layout ran from dot 20 to dot 190 of a 200-dot sticker, so it was
 * relying on all three of those being perfect: the price line, which ended 10 dots -
 * 1.25mm - from the bottom edge, came out sliced in half along the die cut, and the
 * product name at the top fared no better.
 *
 * So nothing is positioned against the sticker's edge any more. [REF_MARGIN_X] and
 * [REF_MARGIN_Y] fence off a safe box inside it, the four rows are stacked from the top
 * of that box down to the bottom of it, and the bars take whatever height is left over
 * ([barsHeight] in [sticker]) instead of a fixed 65 dots - which on this stock makes
 * them taller than they were, not shorter. Change a margin and the whole stack moves
 * with it; there are no hand-placed coordinates left to fall out of step.
 *
 * The second sticker is the same block shifted a whole sticker to the right - +400 dots
 * on the reference stock.
 *
 * ## The dialect kept deliberately old
 *
 * TSPL2 allows an alignment argument on `TEXT` and `BARCODE`. It is not used here.
 * Older TSC firmware - and there is a lot of it still on counters - rejects the whole
 * command when it arrives with an argument it does not know, so a label built with
 * alignment prints perfectly on a new TE200 and comes out blank on a TTP-244.
 */
object TsplLabel {

    /**
     * Dots per millimetre on the print head.
     *
     * 8 is 203 dpi, which is what all but the high-end TSC units are. A 300 dpi printer
     * (12 dots/mm) would lay this label out at two thirds the size - everything scales
     * from here, so that is the one number to change if a label comes out small.
     */
    const val DOTS_PER_MM = 8

    /**
     * THE STOCK THE SHOP ACTUALLY RUNS - a 100mm roll, 25mm tall, carrying two 50mm
     * stickers side by side, with a 2mm gap between one 100mm label and the next.
     *
     * Defaults, not constants. [build] takes each of them as a parameter so a different
     * roll can be printed without a code change, and the print popup opens with these
     * already filled in - so the common case is still "how many?" and nothing else,
     * while a shop that changes stock can say so.
     *
     * Change these if the roll the shop normally runs changes, so the popup opens on
     * the right answer rather than on one the operator has to correct every time.
     */
    const val LABEL_WIDTH_MM = 100
    const val LABEL_HEIGHT_MM = 25
    const val LABEL_GAP_MM = 2
    const val STICKERS_ACROSS = 2

    /** One STICKER of that stock, in dots - 50 x 25mm at 203 dpi. */
    private const val REF_STICKER_WIDTH = 400
    private const val REF_HEIGHT = 200

    /**
     * The border kept clear inside every sticker - 3mm across, 3.5mm down at 203 dpi.
     *
     * Sideways, the stock loses room to the die-cut channel between the two columns: a
     * good 4-5mm of the 50mm pitch, so a name or a price run out to dot 395 is printed
     * onto the cut, not onto the sticker.
     *
     * Down the label, 3.5mm is more than the 2mm gap because the gap alone was not what
     * went wrong. On the label that prompted this, the bottom row was sliced along its
     * middle with the layout ending at dot 190 - so the last few dots of a 200-dot
     * sticker are not reliably on the sticker at all, once the die cut's rounding and
     * about a millimetre of registration drift have both had their share.
     * [REF_MARGIN_Y] is set past that, not up against it.
     *
     * These are the numbers to change if a label comes out with its edges clipped -
     * everything in [sticker] is measured from them.
     */
    private const val REF_MARGIN_X = 24
    private const val REF_MARGIN_Y = 28

    /** Clear space between one row of the label and the next. */
    private const val REF_ROW_GAP = 6

    /**
     * Builds the whole job for [copies] STICKERS of one product.
     *
     * The stock defaults to the roll the shop runs - see [LABEL_WIDTH_MM] and its
     * neighbours - so a caller that does not care passes only the product and a count.
     *
     * @param copies   how many STICKERS are wanted, not how many feeds
     * @param widthMm  the width of the label the printer FEEDS - the whole web, both
     *                 stickers, 100mm on the usual stock. NOT one sticker: `SIZE` has
     *                 to be told the whole thing, and the sticker is this divided by
     *                 [across]
     * @param heightMm the label's height in mm
     * @param gapMm    the VERTICAL gap: between one label and the next down the roll,
     *                 0 on continuous stock. Goes to the printer as `GAP`
     * @param hGapMm   the HORIZONTAL gap: the clear space between neighbouring stickers
     *                 across the roll. Taken out of [widthMm], so each sticker is
     *                 `(widthMm - hGapMm * (across - 1)) / across` wide and the columns
     *                 sit that far apart. Irrelevant with one sticker across
     * @param across   how many stickers are printed side by side across [widthMm]
     * @param price    what the customer pays; printed as OUR PRICE when [mrp] is also
     *                 given, and as the only price line when it is not
     * @param mrp      the listed price, printed struck through beside [price]. Left off
     *                 entirely when it is absent or equal to [price] - striking through
     *                 a number to show the same number beside it says nothing
     * @param shopName the shop's name, printed as the sticker's top row - see
     *                 [shopNameOf]. Blank leaves the row off and the layout as it was
     */
    fun build(
        productName: String,
        code: String,
        price: Double? = null,
        mrp: Double? = null,
        copies: Int = 1,
        widthMm: Int = LABEL_WIDTH_MM,
        heightMm: Int = LABEL_HEIGHT_MM,
        gapMm: Int = LABEL_GAP_MM,
        across: Int = STICKERS_ACROSS,
        shopName: String = "",
        hGapMm: Int = 0
    ): ByteArray {
        // Guarded here rather than trusted from the caller: a zero width would divide
        // by zero working out the sticker, and a zero count would tell the printer to
        // print nothing at all. A popup can always hand over a blank box.
        val rollWidth = widthMm.coerceAtLeast(1)
        val rollHeight = heightMm.coerceAtLeast(1)
        val gap = gapMm.coerceAtLeast(0)
        val hGap = hGapMm.coerceAtLeast(0)
        val perRow = across.coerceAtLeast(1)
        val wanted = copies.coerceAtLeast(1)
        val fullRows = wanted / perRow
        val remainder = wanted % perRow

        val out = StringBuilder()
        if (fullRows > 0) {
            out.append(
                block(rollWidth, rollHeight, gap, hGap, perRow, perRow, fullRows, productName, code, price, mrp, shopName)
            )
        }
        // The odd one out. Same physical label - the stock does not change - with only
        // its first cell filled, so the operator gets the count they asked for instead
        // of one spare sticker per print that has to be peeled off and binned.
        if (remainder > 0) {
            out.append(
                block(rollWidth, rollHeight, gap, hGap, perRow, remainder, 1, productName, code, price, mrp, shopName)
            )
        }
        // TSPL is a text protocol and the printer's parser is byte-oriented; anything
        // outside Latin-1 would be sent as multi-byte UTF-8 and printed as mojibake, so
        // the string is narrowed to what the printer's own character set can render.
        return out.toString().toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * One sample sticker, for the Test Print button on a label printer.
     *
     * A real label rather than a page of text: the point of testing a label printer is
     * to see whether a sticker comes out the right way up, inside its own edges, with
     * bars a scanner can read - and none of that can be told from a slip of words.
     *
     * A price of zero is passed deliberately, so the test exercises the price line too;
     * nothing is being priced, since nothing is being labelled.
     */
    fun sample(shopName: String = ""): ByteArray = build(
        productName = "TEST PRINT",
        code = "1234567890",
        price = 0.0,
        copies = 1,
        // The shop's name too, so a test sticker shows the layout a real one will have.
        shopName = shopName
    )

    /**
     * The shop's name as a sticker prints it - the store registration's `store_name`,
     * the same name the printed bills and ledger head themselves with - upper-cased,
     * or "" when none is on file (the sticker then prints without the row).
     */
    fun shopNameOf(context: Context): String = runCatching {
        DatabaseHelper.getInstance(context).readableDatabase.query(
            DatabaseHelper.Tables.MD_REGISTRATION, arrayOf("store_name"),
            null, null, null, null, "store_id ASC", "1"
        ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty().trim().uppercase() else "" }
    }.getOrDefault("")

    /**
     * One sticker's width and the horizontal gap actually used, both in dots.
     *
     * The gap comes out of the roll's width, so the stickers and the gaps between them
     * add back up to exactly the web the printer was told about. It is kept from
     * squeezing a sticker below half its share on a gap typed too large. Shared with
     * [TsplPreview] so the preview draws the stickers where they print.
     */
    internal fun stickerLayout(widthMm: Int, across: Int, hGapMm: Int): Pair<Int, Int> {
        val perRow = across.coerceAtLeast(1)
        val rollDots = widthMm.coerceAtLeast(1) * DOTS_PER_MM
        val hGapDots = if (perRow > 1) {
            (hGapMm.coerceAtLeast(0) * DOTS_PER_MM).coerceAtMost(rollDots / (perRow * 2))
        } else 0
        return (rollDots - hGapDots * (perRow - 1)) / perRow to hGapDots
    }

    /**
     * One label definition and the instruction to print [rows] of it.
     *
     * [across] is how many sticker cells the stock has; [fill] is how many of them this
     * label actually prints into. They differ only on the last, part-filled row.
     *
     * COPIES ARE THE PRINTER'S JOB. `PRINT <rows>,1` hands the count over and the
     * printer repeats the label, feeding the gap between each one. Sending the job N
     * times instead would make it re-read the definition N times for nothing, and on
     * gapped stock it is the printer's own feed - not a guess at how far to advance -
     * that keeps the bars on the labels rather than across the joins.
     */
    private fun block(
        widthMm: Int,
        heightMm: Int,
        gapMm: Int,
        hGapMm: Int,
        across: Int,
        fill: Int,
        rows: Int,
        productName: String,
        code: String,
        price: Double?,
        mrp: Double?,
        shopName: String
    ): String {
        // The horizontal gap comes out of the roll's width, so the stickers and the gaps
        // between them add back up to exactly the web the printer was told about. Kept
        // from squeezing a sticker to nothing on a gap typed too large.
        val (stickerDots, hGapDots) = stickerLayout(widthMm, across, hGapMm)
        val heightDots = heightMm * DOTS_PER_MM
        // Both are 1.0 on the usual stock - the sticker is exactly the 400 x 200 dots
        // the reference template was drawn for - so its proven coordinates go out
        // untouched. On any other stock they carry the same layout onto it, rather than
        // leaving it sitting in one corner of a bigger label or running off a smaller.
        val sx = stickerDots.toFloat() / REF_STICKER_WIDTH
        val sy = heightDots.toFloat() / REF_HEIGHT

        val out = StringBuilder()
        out.line("SIZE $widthMm mm, $heightMm mm")
        out.line("GAP $gapMm mm, 0 mm")
        out.line("DENSITY 10")
        out.line("SPEED 4")
        out.line("DIRECTION 1")
        out.line("REFERENCE 0,0")
        // Clears the image buffer. Without it the previous label is still in there and
        // prints again underneath this one.
        out.line("CLS")

        // A STICKER SMALLER THAN THE REFERENCE gets the compact layout. Scaling the
        // reference down moves the rows closer together but cannot shrink the printer's
        // bitmap fonts or its bars, so on a 40 x 15mm label the shop name, the product
        // name and the barcode were drawn on top of one another. The usual 50 x 25mm
        // stock - and anything bigger - keeps the proven layout exactly as it was.
        val compact = sx < 1f || sy < 1f
        repeat(fill) { column ->
            val originX = column * (stickerDots + hGapDots)
            out.append(
                if (compact) compactSticker(originX, stickerDots, heightDots, productName, code, price, mrp, shopName)
                else sticker(originX, sx, sy, productName, code, price, mrp, shopName)
            )
        }

        out.line("PRINT ${rows.coerceAtLeast(1)},1")
        return out.toString()
    }

    /**
     * One sticker's worth of commands, its left edge at [originX] dots.
     *
     * The four rows are stacked inside the safe box rather than dropped at fixed
     * coordinates - see the class doc. Name from the top down, prices from the bottom
     * up, digits above the prices, and the bars filling whatever is left in between, so
     * the block always ends exactly on the bottom margin however the stock is sized.
     */
    private fun sticker(
        originX: Int,
        sx: Float,
        sy: Float,
        productName: String,
        code: String,
        price: Double?,
        mrp: Double?,
        shopName: String
    ): String {
        fun x(v: Int) = originX + (v * sx).toInt()
        fun y(v: Int) = (v * sy).toInt()

        val left = REF_MARGIN_X
        val right = REF_STICKER_WIDTH - REF_MARGIN_X
        val safeWidth = right - left
        /** Where something [widthDots] wide starts if it is to sit in the middle. */
        fun centred(widthDots: Int) = left + ((safeWidth - widthDots) / 2).coerceAtLeast(0)

        // THE SHOP'S NAME, ADDED WITHOUT MOVING ANYTHING. The sticker's own layout - the
        // product name, bars, digits and prices - stays exactly where it always was; the
        // name goes in the small font into the clear band ABOVE the product name, so not
        // one coordinate below it changes. With no name on file nothing is printed there.
        val shop = clip(shopName.uppercase(), safeWidth, FONT_SMALL_W)
        val hasShop = shopName.isNotBlank()
        // INSIDE THE SAFE BOX, not in the margin above it. It was first put up in the
        // top margin so nothing else would move - and on the roll it came out under
        // 2mm from the edge, which the stock's own drift down the roll cuts straight
        // through: the second row of stickers printed it half off the top. It now takes
        // the top row of the safe box and the product name moves down under it; the
        // bars give up the height, which they have to spare.
        val shopY = REF_MARGIN_Y
        val nameY = if (hasShop) shopY + FONT_SMALL_H + SHOP_ROW_GAP else REF_MARGIN_Y
        val priceY = REF_HEIGHT - REF_MARGIN_Y - FONT_MEDIUM_H
        val digitsY = priceY - REF_ROW_GAP - FONT_LARGE_H
        val barsY = nameY + FONT_MEDIUM_H + REF_ROW_GAP
        // What the rows above and below did not use. Floored at a height a hand scanner
        // can still resolve: if a stock ever turns out too short for the full stack, a
        // barcode running a little into the name is worth more than one too thin to read.
        val barsHeight = (digitsY - REF_ROW_GAP - barsY).coerceAtLeast(MIN_BAR_HEIGHT)

        val out = StringBuilder()
        // Centred like every row - see the product name's note below.
        if (hasShop) out.text(x(centred(shop.length * FONT_SMALL_W)), y(shopY), FONT_SMALL, shop)
        // Product name, clipped to the SAFE BOX rather than the sticker - the die-cut
        // channel beside it is not spare room, and TSPL would happily run text across it.
        //
        // LEFT-ALIGNED, the one row that is: the shop wants the product name flush with
        // the left edge of the safe box. Every other row is centred (arithmetic, since
        // TSPL has no alignment argument in the form this uses - see the class note on
        // old firmware).
        //
        // CLIPPED SHORTER THAN THE OTHER ROWS. Being flush left, a long name is the one
        // row that reaches the right-hand edge, and on the real roll that edge is not
        // where the arithmetic puts it: the sticker is narrower than its 50mm pitch and
        // the printer lays the image down a millimetre or two to the right. A 29-letter
        // name ended exactly on the cut and ran on into the next sticker's name. The
        // centred rows are short and keep the full width.
        val name = clip(productName, safeWidth - NAME_RIGHT_ALLOWANCE, FONT_MEDIUM_W)
        out.text(x(left), y(nameY), FONT_MEDIUM, name)

        // The bars, with the printer's own human-readable line switched OFF (the 0
        // after the height). The digits go on as their own TEXT below instead, which is
        // what lets them sit on their own row rather than jammed under the bars wherever
        // the firmware decides.
        val digits = clip(code.trim(), safeWidth, FONT_LARGE_W)
        out.barcode(
            x(centred(barcodeWidthDots(code.trim()))), y(barsY),
            symbologyFor(code), (barsHeight * sy).toInt(), code.trim()
        )
        out.text(x(centred(digits.length * FONT_LARGE_W)), y(digitsY), FONT_LARGE, digits)

        // Prices. MRP struck through on the left, what the customer actually pays on the
        // right - the shelf-edge convention. With no MRP on file there is nothing to
        // strike through, so the price goes on its own at the left instead of sitting
        // out on the right with a gap where the MRP would have been.
        val showBoth = price != null && mrp != null && kotlin.math.abs(mrp - price) > 0.001
        if (showBoth) {
            // NO "OUR PRICE" - the shop does not want its selling price on the sticker.
            // The MRP alone is printed, plain (not struck through: a crossed-out figure
            // with nothing beside it reads as a mistake) and centred on the price line,
            // the same way a single price is.
            val mrpText = clip("MRP:${money(mrp!!)}", safeWidth, FONT_MEDIUM_W)
            out.text(
                x(centred(mrpText.length * FONT_MEDIUM_W)), y(priceY), FONT_MEDIUM, mrpText
            )
        } else if (price != null) {
            // Centred, on the same middle line as the name, the bars and the digits.
            // Only the MRP pair above is spread left-and-right, and that is a two-column
            // row on purpose - the struck-through list price beside what is actually
            // charged - rather than a row that failed to be centred.
            val priceText = clip("PRICE:${money(price)}", safeWidth, FONT_MEDIUM_W)
            out.text(
                x(centred(priceText.length * FONT_MEDIUM_W)), y(priceY), FONT_MEDIUM, priceText
            )
        }
        return out.toString()
    }

    /**
     * One sticker on stock SMALLER than the 50 x 25mm reference - a 40 x 15mm roll, say -
     * laid out in real dots rather than scaled from the reference.
     *
     * Every row is stacked by the height its font ACTUALLY prints at, so no two rows can
     * overlap however small the label: shop name, product name, bars, digits, price, top
     * to bottom. When the height will not take them all at full size, fonts step down -
     * the digits first, then the name - and as a last resort the shop's name is left off,
     * rather than squeezing the bars below what a hand scanner reads ([MIN_BAR_HEIGHT]).
     *
     * A long product name is fitted, not just cut: the medium font, then the small one,
     * then two lines of the small one where the height allows, and only then cut short
     * with a full stop at the safe edge.
     */
    private fun compactSticker(
        originX: Int,
        widthDots: Int,
        heightDots: Int,
        productName: String,
        code: String,
        price: Double?,
        mrp: Double?,
        shopName: String
    ): String {
        // Margins in proportion to the reference's 3mm / 3.5mm, never below 1mm - the
        // die-cut's rounded corners and the roll's drift still need their room.
        val marginX = maxOf(8, widthDots * REF_MARGIN_X / REF_STICKER_WIDTH)
        val marginY = maxOf(8, heightDots * REF_MARGIN_Y / REF_HEIGHT * 3 / 4)
        val left = marginX
        val safeWidth = (widthDots - 2 * marginX).coerceAtLeast(FONT_SMALL_W)
        val usableHeight = heightDots - 2 * marginY
        fun centred(w: Int) = originX + left + ((safeWidth - w) / 2).coerceAtLeast(0)
        // The name is flush left, so it alone reaches the right edge - kept back from it
        // in proportion, for the same registration drift as on the reference stock.
        val nameWidth = safeWidth - minOf(NAME_RIGHT_ALLOWANCE, widthDots / 12)

        val trimmedCode = code.trim()
        val cleanName = productName.replace('"', '\'').trim()
        val hasShop = shopName.isNotBlank()
        val showBoth = price != null && mrp != null && kotlin.math.abs(mrp - price) > 0.001
        val priceText = when {
            showBoth -> "MRP:${money(mrp!!)}"
            price != null -> "PRICE:${money(price)}"
            else -> null
        }

        data class Font(val id: String, val w: Int, val h: Int)
        val small = Font(FONT_SMALL, FONT_SMALL_W, FONT_SMALL_H)
        val medium = Font(FONT_MEDIUM, FONT_MEDIUM_W, FONT_MEDIUM_H)
        val large = Font(FONT_LARGE, FONT_LARGE_W, FONT_LARGE_H)

        /** The name as it will print: its font and one or two lines. */
        fun nameLines(font: Font, allowTwo: Boolean): List<String>? {
            val perLine = nameWidth / font.w
            if (perLine <= 0) return null
            if (cleanName.length <= perLine) return listOf(cleanName)
            if (!allowTwo) return null
            // Two lines, broken at the last space that fits; the second line cut if needed.
            val cut = cleanName.lastIndexOf(' ', perLine).takeIf { it > 0 } ?: perLine
            val first = cleanName.substring(0, cut).trimEnd()
            val rest = cleanName.substring(cut).trim()
            return listOf(first, clip(rest, nameWidth, font.w))
        }

        // The candidate layouts, roomiest first. Each is (shop?, name font, two lines?,
        // digits font); the first that leaves the bars their minimum height is used.
        data class Plan(val shop: Boolean, val name: Font, val lines: List<String>, val digits: Font)
        val candidates = mutableListOf<Plan>()
        for (withShop in listOf(hasShop, false).distinct()) {
            for (digitsFont in listOf(large, medium, small)) {
                nameLines(medium, false)?.let { candidates += Plan(withShop, medium, it, digitsFont) }
                nameLines(small, false)?.let { candidates += Plan(withShop, small, it, digitsFont) }
                nameLines(small, true)?.let { candidates += Plan(withShop, small, it, digitsFont) }
            }
        }
        fun barsRoom(p: Plan): Int {
            var used = 0
            if (p.shop) used += small.h + COMPACT_ROW_GAP
            used += p.lines.size * p.name.h + (p.lines.size - 1) * 2 + COMPACT_ROW_GAP
            used += COMPACT_ROW_GAP + p.digits.h
            if (priceText != null) used += COMPACT_ROW_GAP + medium.h
            return usableHeight - used
        }
        val plan = candidates.firstOrNull { barsRoom(it) >= MIN_BAR_HEIGHT }
            // Nothing fits even at its smallest: smallest everything, a one-line name cut
            // to the edge, and the bars floored at the scanner minimum.
            ?: Plan(false, small, listOf(clip(cleanName, nameWidth, small.w)), small)
        val barsHeight = barsRoom(plan).coerceAtLeast(MIN_BAR_HEIGHT)

        val out = StringBuilder()
        var y = marginY
        if (plan.shop) {
            val shop = clip(shopName.uppercase(), safeWidth, small.w)
            out.text(centred(shop.length * small.w), y, small.id, shop)
            y += small.h + COMPACT_ROW_GAP
        }
        plan.lines.forEachIndexed { i, line ->
            out.text(originX + left, y, plan.name.id, line)
            y += plan.name.h + if (i < plan.lines.lastIndex) 2 else COMPACT_ROW_GAP
        }

        // Bars at the reference width when they fit across the label, thinner when not.
        val narrow = if (barcodeWidthDots(trimmedCode) <= safeWidth) BAR_NARROW else 1
        val barsWidth = barcodeWidthDots(trimmedCode) / BAR_NARROW * narrow
        out.barcode(centred(barsWidth), y, symbologyFor(code), barsHeight, trimmedCode, narrow)
        y += barsHeight + COMPACT_ROW_GAP

        val digits = clip(trimmedCode, safeWidth, plan.digits.w)
        out.text(centred(digits.length * plan.digits.w), y, plan.digits.id, digits)
        y += plan.digits.h + COMPACT_ROW_GAP

        if (priceText != null) {
            val p = clip(priceText, safeWidth, medium.w)
            out.text(centred(p.length * medium.w), y, medium.id, p)
        }
        return out.toString()
    }

    /** Clear space between rows on the compact layout - under half a millimetre. */
    private const val COMPACT_ROW_GAP = 3

    /**
     * Roughly how wide the Code 128 symbol for [code] prints, in dots - enough to centre
     * the bars on the sticker, which is all it is used for.
     *
     * The printer renders the symbol itself, so nothing here can ask it how wide the
     * answer came out. The count is the standard one: every symbol character is 11
     * modules, the run carries a start character and a checksum, and the stop pattern is
     * 13 modules. Subset C packs two digits into each character, which is why a 13-digit
     * retail code is barely wider than a 10-digit one - with the odd digit costing a
     * switch back to subset B plus a character of its own.
     *
     * An over- or under-estimate only shifts the bars a few dots off centre; the clamp in
     * [sticker]'s `centred` keeps them inside the margin either way.
     */
    private fun barcodeWidthDots(code: String): Int {
        val characters =
            if (code.isNotEmpty() && code.all { it.isDigit() }) code.length / 2 + (code.length % 2) * 2
            else code.length
        return (11 * (characters + 2) + 13) * BAR_NARROW
    }

    /**
     * CODE 128, ALWAYS - as the proven template does.
     *
     * There was an EAN13 branch here for codes that validate as one, on the reasoning
     * that a 13-digit retail code deserves a real EAN-13 symbol. It printed a mangled
     * barcode on the actual machine, and the reason is a trap in TSPL rather than
     * anything about the code: `BARCODE ... "EAN13"` expects the TWELVE data digits and
     * computes the thirteenth check digit itself. Handed all thirteen - which is what
     * the catalogue stores, and rightly so - it encodes the wrong thing.
     *
     * Passing `code.take(12)` would satisfy it, but then the app is silently deciding
     * that the last digit of a stored barcode is disposable, which is only true while
     * every code in the catalogue really is a well-formed EAN-13. Code 128 takes the
     * string exactly as stored, scans back as exactly what is in the database, and
     * accepts the codes that came in off a packet or a spreadsheet too. That is the
     * symbology the reference template used and it is the one that came out right.
     */
    private fun symbologyFor(code: String): String = "128"

    /**
     * Cuts [text] to what will fit across [widthDots] in a font [charWidth] dots wide.
     *
     * TSPL does not wrap, clip or ellipsise - a line too long simply runs off the edge
     * of the sticker and onto its neighbour, taking that sticker's own name with it. So
     * the cut is made here, with a full stop, which at least says the name was longer
     * than the label.
     */
    private fun clip(text: String, widthDots: Int, charWidth: Int): String {
        val max = (widthDots / charWidth).coerceAtLeast(1)
        val clean = text.replace('"', '\'').trim()
        // trimEnd so a cut that lands on a space reads "TANDOORI." rather than "TANDOORI .".
        return if (clean.length <= max) clean else clean.take((max - 1).coerceAtLeast(1)).trimEnd() + "."
    }

    /** No currency symbol: "₹" is not in the printer's Latin-1 character set. */
    private fun money(v: Double) = String.format(Locale.US, "%.2f", v)

    private fun StringBuilder.line(command: String) {
        append(command).append("\r\n")
    }

    /** `TEXT x,y,"font",rotation,x-mult,y-mult,"content"` - the seven-argument form. */
    private fun StringBuilder.text(x: Int, y: Int, font: String, content: String) =
        line("TEXT $x,$y,\"$font\",0,1,1,\"$content\"")

    /**
     * `BARCODE x,y,"type",height,readable,rotation,narrow,wide,"content"`.
     *
     * `readable` is 0 - the digits are printed separately, see [sticker]. Narrow 2 /
     * wide 2 is the reference ratio, and it keeps a 13-digit code inside a 50mm sticker
     * at 203 dpi; narrower bars fit more but start to fall below what a hand scanner
     * reliably resolves.
     */
    private fun StringBuilder.barcode(
        x: Int, y: Int, type: String, height: Int, content: String, narrow: Int = BAR_NARROW
    ) = line("BARCODE $x,$y,\"$type\",$height,0,0,$narrow,$narrow,\"$content\"")

    /** The narrow bar, in dots - and with it the whole symbol's width. */
    private const val BAR_NARROW = 2

    /**
     * How short the bars are allowed to get before height is taken from the rows around
     * them instead. About 3mm at 203 dpi, below which hand scanners start to miss the
     * symbol on a sticker that is not held square.
     */
    private const val MIN_BAR_HEIGHT = 24

    // TSC's built-in bitmap fonts, with the cell size each one occupies in dots.
    private const val FONT_SMALL = "1"
    private const val FONT_SMALL_W = 8
    private const val FONT_SMALL_H = 12

    /** Space between the shop's name and the product name under it. */
    private const val SHOP_ROW_GAP = 2

    /**
     * Extra room kept clear at the right of the product name, in dots - 4mm, two
     * characters of the name's font. See the note where the name is clipped.
     */
    private const val NAME_RIGHT_ALLOWANCE = 32

    private const val FONT_MEDIUM = "2"
    private const val FONT_MEDIUM_W = 12
    private const val FONT_MEDIUM_H = 20
    private const val FONT_LARGE = "3"
    private const val FONT_LARGE_W = 16
    private const val FONT_LARGE_H = 24
}
