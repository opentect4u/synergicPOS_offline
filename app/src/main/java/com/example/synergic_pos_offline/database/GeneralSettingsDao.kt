package com.example.synergic_pos_offline.database

import android.content.ContentValues
import android.content.Context
import com.example.synergic_pos_offline.utils.SessionManager
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persists the General Settings as key/value rows in
 * [DatabaseHelper.Tables.MD_APP_SETTINGS], scoped to the current store.
 *
 * Every row uses setting_type 'G' (general settings). Booleans are stored as "1"/"0".
 */
class GeneralSettingsDao(context: Context) {

    private val appContext = context.applicationContext
    private val helper = DatabaseHelper.getInstance(context)
    private val table = DatabaseHelper.Tables.MD_APP_SETTINGS

    /** Business mode of the app. Persisted as a single-letter [code] (G / R). */
    /**
     * What kind of till this is.
     *
     * [CALCULATOR] is not a smaller Grocery: it has no products, no tax and no
     * masters, only a rate and a quantity typed straight in. A shop running one has
     * no use for the rest of the app, so in that mode there is one screen and no menu
     * at all - see `CalculatorFragment`.
     */
    enum class Mode(val code: String, val label: String) {
        GROCERY("G", "Grocery"), RESTAURANT("R", "Restaurant"), CALCULATOR("C", "Calculator");
        companion object {
            /** Accepts the stored code (G/R/C) or the display label. */
            fun fromStored(value: String?): Mode? = value?.let { v ->
                values().firstOrNull { it.code.equals(v, true) || it.label.equals(v, true) }
            }
        }
    }

    /**
     * How a sale return is taken. Persisted as a single-letter [code] (B / I).
     *
     * BILL_WISE starts from the original bill and returns lines off it, so it can be
     * held to a time limit - the bill has a date to measure from. ITEM_WISE starts
     * from the item instead, with no bill behind it and so nothing to measure a
     * limit against, which is why Sale Return Days only applies to the former.
     */
    enum class ReturnMode(val code: String, val label: String) {
        BILL_WISE("B", "Bill-wise"), ITEM_WISE("I", "Item-wise");
        companion object {
            /** Accepts the stored code (B/I) or the display label. */
            fun fromStored(value: String?): ReturnMode? = value?.let { v ->
                values().firstOrNull { it.code.equals(v, true) || it.label.equals(v, true) }
            }
        }
    }

    /** How many rates an item can carry. Persisted as a single-letter [code] (S / M). */
    enum class ItemRate(val code: String, val label: String) {
        SINGLE("S", "Single"), MULTIPLE("M", "Multiple");
        companion object {
            /** Accepts the stored code (S/M) or the display label. */
            fun fromStored(value: String?): ItemRate? = value?.let { v ->
                values().firstOrNull { it.code.equals(v, true) || it.label.equals(v, true) }
            }
        }
    }

    /**
     * How the sale-page product grid orders its tiles. Persisted as a short
     * [code]. Serial No. means the product's own id - the order it was added to
     * the catalogue in, since there is no separate ordering column on a product.
     */
    enum class ProductSort(val code: String, val label: String, val orderBy: String) {
        SERIAL_ASC("SA", "Serial No. (Ascending)", "id ASC"),
        SERIAL_DESC("SD", "Serial No. (Descending)", "id DESC"),
        NAME_ASC("NA", "Name (A-Z)", "product_name ASC"),
        NAME_DESC("ND", "Name (Z-A)", "product_name DESC");
        companion object {
            /** Accepts the stored code or the display label. */
            fun fromStored(value: String?): ProductSort? = value?.let { v ->
                values().firstOrNull { it.code.equals(v, true) || it.label.equals(v, true) }
            }
        }
    }

    /**
     * Where the app lands once a user logs in. Persisted as a single-letter [code]
     * (S / H).
     *
     * [SALE] is the default: a cashier signs in to sell, and the till opening on the
     * Sale screen saves them a tap every shift. [HOME] is for a till that is also
     * someone's back office - the Dashboard first, with Sale a menu away - and is how
     * the app behaved before this setting existed.
     */
    enum class LandingScreen(val code: String, val label: String) {
        SALE("S", "Sale"), HOME("H", "Home");
        companion object {
            /** Accepts the stored code (S/H) or the display label. */
            fun fromStored(value: String?): LandingScreen? = value?.let { v ->
                values().firstOrNull { it.code.equals(v, true) || it.label.equals(v, true) }
            }
        }
    }

    /** The general-settings configuration with defaults. */
    data class GeneralSettings(
        val mode: Mode = DEFAULT_MODE,
        val saleReturn: Boolean = false,
        val returnMode: ReturnMode = ReturnMode.BILL_WISE,
        /** Only meaningful under [ReturnMode.BILL_WISE] - see [ReturnMode]. */
        val saleReturnDays: Int = 0,
        val lastBillStatus: Boolean = true,
        val quantityStatus: Boolean = false,
        val itemRate: ItemRate = ItemRate.SINGLE,
        /** How the sale-page product grid is ordered - see [ProductSort]. */
        val productSort: ProductSort = ProductSort.SERIAL_ASC,
        /**
         * Whether a sale captures the customer at all.
         *
         * Off, the till never asks: the sale carries no customer, `customer_id` is
         * left null and the receipt prints no customer block. A credit sale is the
         * exception - it is collected later, so it has to be attributable, and it
         * asks for the customer and prints them whatever this says.
         *
         * Defaults off, with the rest of the optional flags: most sales over a
         * counter are to nobody in particular, and a till that stops to ask who is
         * buying a packet of biscuits is slower at the one thing it is for. A shop
         * that does need the customer on its bills turns it on once.
         */
        val customerInfo: Boolean = false,
        /** Which screen a login lands on - see [LandingScreen]. */
        val landingScreen: LandingScreen = LandingScreen.SALE,
        /**
         * Whether the till tracks stock at all. Off, nothing below it applies -
         * there is no quantity on hand to alert against.
         */
        val stockFlag: Boolean = false,
        /** Warn when an item runs low. Only meaningful while [stockFlag] is on. */
        val stockAlert: Boolean = false,
        /** The on-hand quantity at or below which an item is low. Only meaningful
         *  while [stockAlert] is on. */
        val stockAlertQty: Int = 0,
        /**
         * Whether a sale may take an item below zero.
         *
         * ON, the till sells what the customer is standing there holding and lets the
         * count go negative - which is the honest record of a shop whose paperwork is
         * behind its shelves: the goods left, so the sale happened, and the count says
         * how far out the book is until somebody reconciles it.
         *
         * OFF, the sale is refused at the quantity that would cross zero. That is the
         * stricter shop - a warehouse or a franchise counting to the unit - where a
         * negative on hand means somebody has mis-keyed rather than under-recorded.
         *
         * Only meaningful while [stockFlag] is on: with no count kept there is nothing
         * to go negative.
         *
         * DEFAULT OFF, which is how the till behaved before this was a setting: the
         * sale screens already refused to take an item past its on-hand quantity, so
         * off is not a new restriction, it is the existing one given a switch. A shop
         * that wants the looser rule now has somewhere to say so.
         */
        val negativeStock: Boolean = false,
        /**
         * Section access, set by an admin. When off, that top-level section (Master /
         * Settings / Reports) is hidden from a NON-admin user's menu and drawer; an
         * admin always sees all three, so turning one off can never lock the admin out
         * of the screen these are set on. All OFF by default - a general user sees none
         * of the three until an admin grants access.
         */
        val accessMaster: Boolean = false,
        val accessSettings: Boolean = false,
        val accessReports: Boolean = false,
        /**
         * About App specifically - it sits inside Settings but carries the irreversible
         * actions (erase bills, restore, restore defaults), so it is granted separately
         * from the rest of Settings rather than coming along with it.
         */
        val accessAboutApp: Boolean = false,
        /**
         * Whether a USB weighing scale is wired in at all. Off, the product popup
         * never touches USB and the three settings below mean nothing - see
         * `UsbScaleManager`.
         */
        val weighingScaleEnabled: Boolean = false,
        /** Serial speed the scale communicates at - must match the scale's own setting. */
        val weighingScaleBaudRate: Int = 9600,
        /**
         * WHICH PORT THE SCALE IS ON.
         *
         * [WEIGHING_SCALE_PORT_USB] - the default - is the behaviour that has always
         * been here: probe the USB bus, take the first USB-serial adapter found, open
         * it through the usb-serial driver. A till with a scale on a USB dongle needs
         * nothing else and is unaffected by any of this.
         *
         * Anything else is a device node - "/dev/ttyS7" and the like - a hardware UART
         * brought out on the board itself. USB probing cannot see one of those at all,
         * so a scale wired to the built-in serial header was simply invisible however
         * the rest of the settings were filled in. Naming the node is what makes it
         * reachable.
         */
        val weighingScalePort: String = WEIGHING_SCALE_PORT_USB,
        /**
         * How many digits the scale's raw serial output carries for the weight value,
         * e.g. a scale sending "001250" for 1.250 has 6.
         */
        val weighingScaleCharCount: Int = 6,
        /**
         * How many of those digits, counted from the right, fall after the decimal
         * point - e.g. 3 turns "001250" into 1.250. Most scales send a fixed-width
         * digit run with no decimal point of their own, so this is what places it.
         */
        val weighingScaleDecimalPosition: Int = 3,
        /**
         * WHERE IN THE SCALE'S LINE THE WEIGHT ACTUALLY IS - first and last character,
         * counted from 1, inclusive of both.
         *
         * An indicator rarely sends the weight on its own. A common frame is
         * `ST,GS,+  1.250kg` - a status, a sign, the figure, a unit - and the reading
         * wanted is characters 8 to 13 of it. [weighingScaleCharCount] alone cannot
         * express that: it takes the LAST n digits of whatever arrived, so a frame
         * carrying any digits after the weight (a piece count, a unit like "2kg", a
         * checksum) reads the wrong number - quietly, and as a plausible weight.
         *
         * Both zero means "not set", and parsing falls back to the character-count
         * behaviour that shipped before - so a till already weighing correctly goes on
         * doing exactly what it did. See `UsbScaleManager.parseWeight`.
         */
        val weighingScaleStartPoint: Int = 0,
        val weighingScaleEndPoint: Int = 0
    )

    /** Reads every general setting for the current store, applying defaults. */
    fun load(): GeneralSettings {
        val m = readAll()
        val d = GeneralSettings()
        return GeneralSettings(
            mode = Mode.fromStored(m[KEY_MODE]) ?: d.mode,
            saleReturn = m[KEY_SALE_RETURN]?.toBool() ?: d.saleReturn,
            returnMode = ReturnMode.fromStored(m[KEY_RETURN_MODE]) ?: d.returnMode,
            saleReturnDays = m[KEY_SALE_RETURN_DAYS]?.toIntOrNull() ?: d.saleReturnDays,
            lastBillStatus = m[KEY_LAST_BILL_STATUS]?.toBool() ?: d.lastBillStatus,
            quantityStatus = m[KEY_QUANTITY_STATUS]?.toBool() ?: d.quantityStatus,
            itemRate = ItemRate.fromStored(m[KEY_ITEM_RATE]) ?: d.itemRate,
            productSort = ProductSort.fromStored(m[KEY_PRODUCT_SORT]) ?: d.productSort,
            customerInfo = m[KEY_CUSTOMER_INFO]?.toBool() ?: d.customerInfo,
            landingScreen = LandingScreen.fromStored(m[KEY_LANDING_SCREEN]) ?: d.landingScreen,
            stockFlag = m[KEY_STOCK_FLAG]?.toBool() ?: d.stockFlag,
            stockAlert = m[KEY_STOCK_ALERT]?.toBool() ?: d.stockAlert,
            stockAlertQty = m[KEY_STOCK_ALERT_QTY]?.toIntOrNull() ?: d.stockAlertQty,
            negativeStock = m[KEY_NEGATIVE_STOCK]?.toBool() ?: d.negativeStock,
            accessMaster = m[KEY_ACCESS_MASTER]?.toBool() ?: d.accessMaster,
            accessSettings = m[KEY_ACCESS_SETTINGS]?.toBool() ?: d.accessSettings,
            accessReports = m[KEY_ACCESS_REPORTS]?.toBool() ?: d.accessReports,
            accessAboutApp = m[KEY_ACCESS_ABOUT_APP]?.toBool() ?: d.accessAboutApp,
            weighingScaleEnabled = m[KEY_WEIGHING_SCALE_ENABLED]?.toBool() ?: d.weighingScaleEnabled,
            weighingScaleBaudRate = m[KEY_WEIGHING_SCALE_BAUD_RATE]?.toIntOrNull() ?: d.weighingScaleBaudRate,
            weighingScalePort = m[KEY_WEIGHING_SCALE_PORT]?.takeIf { it.isNotBlank() } ?: d.weighingScalePort,
            weighingScaleCharCount = m[KEY_WEIGHING_SCALE_CHAR_COUNT]?.toIntOrNull() ?: d.weighingScaleCharCount,
            weighingScaleStartPoint = m[KEY_WEIGHING_SCALE_START_POINT]?.toIntOrNull()
                ?: d.weighingScaleStartPoint,
            weighingScaleEndPoint = m[KEY_WEIGHING_SCALE_END_POINT]?.toIntOrNull()
                ?: d.weighingScaleEndPoint,
            weighingScaleDecimalPosition = m[KEY_WEIGHING_SCALE_DECIMAL_POSITION]?.toIntOrNull()
                ?: d.weighingScaleDecimalPosition
        )
    }

    /** Writes every general setting for the current store (upsert per key). When
     *  Sale Return is off, the days value is stored as 0. */
    fun save(s: GeneralSettings) {
        put(KEY_MODE, s.mode.code)
        put(KEY_SALE_RETURN, s.saleReturn.b())
        put(KEY_RETURN_MODE, s.returnMode.code)
        // Days only bound a bill-wise return; item-wise has no bill to date from.
        val daysApply = s.saleReturn && s.returnMode == ReturnMode.BILL_WISE
        put(KEY_SALE_RETURN_DAYS, if (daysApply) s.saleReturnDays.toString() else "0")
        put(KEY_LAST_BILL_STATUS, s.lastBillStatus.b())
        put(KEY_QUANTITY_STATUS, s.quantityStatus.b())
        put(KEY_ITEM_RATE, s.itemRate.code)
        put(KEY_PRODUCT_SORT, s.productSort.code)
        put(KEY_CUSTOMER_INFO, s.customerInfo.b())
        put(KEY_LANDING_SCREEN, s.landingScreen.code)
        // Stock cascades: no stock tracking means no alert, and no alert means no
        // quantity to alert at - store the dependants off rather than leave a stale
        // value that would come back the moment the parent is switched on again.
        val alertApply = s.stockFlag && s.stockAlert
        put(KEY_STOCK_FLAG, s.stockFlag.b())
        put(KEY_STOCK_ALERT, alertApply.b())
        put(KEY_STOCK_ALERT_QTY, if (alertApply) s.stockAlertQty.toString() else "0")
        put(KEY_NEGATIVE_STOCK, s.negativeStock.b())
        put(KEY_ACCESS_MASTER, s.accessMaster.b())
        put(KEY_ACCESS_SETTINGS, s.accessSettings.b())
        put(KEY_ACCESS_REPORTS, s.accessReports.b())
        put(KEY_ACCESS_ABOUT_APP, s.accessAboutApp.b())
        put(KEY_WEIGHING_SCALE_ENABLED, s.weighingScaleEnabled.b())
        put(KEY_WEIGHING_SCALE_BAUD_RATE, s.weighingScaleBaudRate.toString())
        put(KEY_WEIGHING_SCALE_PORT, s.weighingScalePort)
        put(KEY_WEIGHING_SCALE_CHAR_COUNT, s.weighingScaleCharCount.toString())
        put(KEY_WEIGHING_SCALE_DECIMAL_POSITION, s.weighingScaleDecimalPosition.toString())
        put(KEY_WEIGHING_SCALE_START_POINT, s.weighingScaleStartPoint.toString())
        put(KEY_WEIGHING_SCALE_END_POINT, s.weighingScaleEndPoint.toString())
        helper.regroupAppSettingsByType()
        com.example.synergic_pos_offline.utils.SettingsCache.storeFromDb(appContext, "General settings save (type G)")
    }

    /**
     * The language printed slips are labelled in.
     *
     * Kept out of [GeneralSettings] deliberately. That data class is loaded and saved
     * as a block by the General Settings screen, and this setting has a screen of its
     * own - folding it in would mean every save of one screen rewrote a value the
     * other screen owns, and a stale copy in memory would quietly put the language
     * back.
     */
    fun loadPrintLanguage(): String? = readAll()[KEY_PRINT_LANGUAGE]?.takeIf { it.isNotBlank() }

    /** Stores [code] (an EN/HI/… language code) and republishes the settings cache. */
    fun savePrintLanguage(code: String) {
        put(KEY_PRINT_LANGUAGE, code)
        helper.regroupAppSettingsByType()
        com.example.synergic_pos_offline.utils.SettingsCache.storeFromDb(
            appContext, "Print language save (type G)"
        )
    }

    /**
     * The order the shop last dragged the sale screen's category tabs into - see
     * `CategoryOrder`, which is where this is actually read and written from.
     *
     * Kept out of [GeneralSettings] for the same reason [loadPrintLanguage] is:
     * this has no toggle of its own on the General Settings screen, and folding it
     * into that block would mean a save of an unrelated field on that screen
     * quietly rewriting - or wiping - whatever order was last dragged, along with
     * making every other reader of [GeneralSettings] carry a field that means
     * nothing to them.
     *
     * Stored as a JSON array of names rather than a delimited string: a category
     * name is shop-entered text and can hold any character a delimiter might have
     * picked, "All" included, which is not a real row anywhere else this could be
     * matched against by id.
     */
    fun loadCategoryOrder(): List<String> {
        val raw = readAll()[KEY_CATEGORY_ORDER]?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { array.getString(it) }
        }.getOrDefault(emptyList())
    }

    /** Stores the dragged order and republishes the settings cache. */
    fun saveCategoryOrder(names: List<String>) {
        put(KEY_CATEGORY_ORDER, JSONArray(names).toString())
        helper.regroupAppSettingsByType()
        com.example.synergic_pos_offline.utils.SettingsCache.storeFromDb(
            appContext, "Category order save (type G)"
        )
    }

    // ---- Low-level key/value access ----------------------------------------

    private fun readAll(): Map<String, String> {
        val map = linkedMapOf<String, String>()
        val store = currentStoreId()
        val (where, args) = if (store != null) "store_id=?" to arrayOf(store.toString()) else null to null
        helper.readableDatabase.query(
            table, arrayOf("setting_name", "setting_value"),
            where, args, null, null, "setting_type ASC, setting_name ASC"
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                map[name] = c.getString(1).orEmpty()
            }
        }
        return map
    }

    /** Inserts or updates a single setting row for the current store (type 'G'). */
    private fun put(name: String, value: String) {
        val db = helper.writableDatabase
        val store = currentStoreId()
        val values = ContentValues().apply {
            put("setting_name", name)
            put("setting_value", value)
            put("setting_type", "G")
            put("device_id", currentDeviceId())
            put("modified_at", now())
            put("modified_by", currentUser())
        }
        val where = if (store != null) "setting_name=? AND store_id=?" else "setting_name=?"
        val args = if (store != null) arrayOf(name, store.toString()) else arrayOf(name)
        val updated = db.update(table, values, where, args)
        if (updated == 0) {
            values.put("store_id", store)
            values.put("created_by", currentUser())
            db.insert(table, null, values)
        }
    }

    private fun Boolean.b(): String = if (this) "1" else "0"
    private fun String.toBool(): Boolean = this == "1" || equals("true", true) || equals("yes", true)

    private fun currentStoreId(): Long? {
        helper.readableDatabase.query(
            DatabaseHelper.Tables.MD_REGISTRATION, arrayOf("store_id"),
            null, null, null, null, "store_id ASC", "1"
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return null
    }

    /** Device id captured at registration, mirrored onto each settings row. */
    private fun currentDeviceId(): String? {
        helper.readableDatabase.query(
            DatabaseHelper.Tables.MD_REGISTRATION, arrayOf("device_id"),
            null, null, null, null, "store_id ASC", "1"
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    private fun currentUser(): String? = SessionManager.auditUser

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    companion object {
        /**
         * The mode a till is in before anyone has chosen one - a new installation, or a
         * first login with nothing saved. Restaurant. Read by [GeneralSettings] and by
         * [com.example.synergic_pos_offline.utils.SettingsCache], which sees raw rows
         * and so has to know the same answer when there are none.
         */
        val DEFAULT_MODE: Mode = Mode.RESTAURANT

        private const val KEY_MODE = "Mode"
        private const val KEY_SALE_RETURN = "Sale Return"
        private const val KEY_SALE_RETURN_DAYS = "Sale Return Days"
        private const val KEY_RETURN_MODE = "Sale Return Mode"
        private const val KEY_LAST_BILL_STATUS = "Last Bill Status"
        private const val KEY_QUANTITY_STATUS = "Quantity Status"
        private const val KEY_ITEM_RATE = "Item Rate"
        private const val KEY_PRODUCT_SORT = "Product Sorting"
        private const val KEY_CUSTOMER_INFO = "Customer Info"
        private const val KEY_LANDING_SCREEN = "Landing Screen"
        private const val KEY_STOCK_FLAG = "Stock Flag"
        private const val KEY_STOCK_ALERT = "Stock Alert"
        private const val KEY_STOCK_ALERT_QTY = "Stock Alert Quantity"
        private const val KEY_NEGATIVE_STOCK = "Negative Stock"
        /** Shared with `PrintLanguage`, which reads it out of the login cache. */
        const val KEY_PRINT_LANGUAGE =
            com.example.synergic_pos_offline.utils.PrintLanguage.SETTING_KEY
        /** Shared with `CategoryOrder`, which reads/writes it via [loadCategoryOrder]
         *  and [saveCategoryOrder]. */
        private const val KEY_CATEGORY_ORDER = "Category Order"
        const val KEY_ACCESS_MASTER = "Access Master"
        const val KEY_ACCESS_SETTINGS = "Access Settings"
        const val KEY_ACCESS_REPORTS = "Access Reports"
        const val KEY_ACCESS_ABOUT_APP = "Access About App"
        private const val KEY_WEIGHING_SCALE_ENABLED = "Weighing Scale Enabled"
        private const val KEY_WEIGHING_SCALE_BAUD_RATE = "Weighing Scale Baud Rate"
        private const val KEY_WEIGHING_SCALE_PORT = "Weighing Scale Port"

        /**
         * The default port setting: probe USB and take the first serial adapter.
         *
         * A word rather than a path, because it does not name one device - it names
         * the whole USB-probing behaviour, which picks whatever adapter is plugged in
         * at the time. Every other value IS a path.
         */
        const val WEIGHING_SCALE_PORT_USB = "USB"
        private const val KEY_WEIGHING_SCALE_CHAR_COUNT = "Weighing Scale Character Count"
        private const val KEY_WEIGHING_SCALE_DECIMAL_POSITION = "Weighing Scale Decimal Position"
        private const val KEY_WEIGHING_SCALE_START_POINT = "Weighing Scale Start Point"
        private const val KEY_WEIGHING_SCALE_END_POINT = "Weighing Scale End Point"

        /**
         * Whether the signed-in user may open [key] (one of the KEY_ACCESS_* keys).
         *
         * An admin always may - the toggles restrict general users only, so an admin
         * can never hide the section they are set on from themselves. For everyone else
         * it reads the cached flag, defaulting OFF when it has never been set - a
         * general user sees the section only once an admin has switched it on.
         */
        fun canAccessSection(context: Context, key: String): Boolean {
            if (com.example.synergic_pos_offline.utils.SessionManager.isAdmin()) return true
            // Read off the signed-in user's own row. It used to be one flag per till
            // out of the settings cache, which answered the same for everyone who
            // signed in on that machine - a manager and a counter hand sharing a till
            // could not be given different sections.
            val id = com.example.synergic_pos_offline.utils.SessionManager.currentUser?.serialNo
                ?.takeIf { it > 0 } ?: return false
            val access = runCatching { UserDao(context).accessFor(id) }
                .getOrDefault(UserDao.Access())
            return when (key) {
                KEY_ACCESS_MASTER -> access.master
                KEY_ACCESS_SETTINGS -> access.settings
                KEY_ACCESS_REPORTS -> access.reports
                KEY_ACCESS_ABOUT_APP -> access.aboutApp
                else -> false
            }
        }

        /**
         * Whether stock tracking is on - the one answer every Stock & Inventory
         * entry point asks before it shows itself.
         *
         * Prefers the login cache (no database hit on a menu build) and falls back
         * to the database when the cache has no answer for the key, which is the
         * case on a till that has not saved general settings since the flag existed.
         */
        fun isStockEnabled(context: Context): Boolean {
            val cached = com.example.synergic_pos_offline.utils.SettingsCache
                .value(context, "G", KEY_STOCK_FLAG)
            if (!cached.isNullOrBlank()) return cached == "1" || cached.equals("true", true)
            return GeneralSettingsDao(context).load().stockFlag
        }

        /**
         * Whether a sale may take an item below zero - see [GeneralSettings.negativeStock].
         *
         * Read the same way [isStockEnabled] is: from the settings cache where it has
         * an answer, and from the database where it does not, which is a till that has
         * not saved general settings since this existed.
         *
         * Answers TRUE when stock is not tracked at all. There is no count to protect,
         * so a screen asking "may this go negative" about a till that keeps no
         * quantities is asking about nothing - and answering false would refuse sales
         * on a shop that never opted into stock in the first place.
         */
        fun allowsNegativeStock(context: Context): Boolean {
            if (!isStockEnabled(context)) return true
            val cached = com.example.synergic_pos_offline.utils.SettingsCache
                .value(context, "G", KEY_NEGATIVE_STOCK)
            if (!cached.isNullOrBlank()) return cached == "1" || cached.equals("true", true)
            return GeneralSettingsDao(context).load().negativeStock
        }

        /**
         * Whether the till collects customer details at all - General Settings ▸
         * Customer Info.
         *
         * A shop that does not keep a customer list has no use for being asked who
         * every order is for, and a counter that has to dismiss a form on each sale
         * learns to dismiss it without reading it. Off, the prompt does not appear
         * and the order runs without a customer attached.
         *
         * Read the same way as the stock flag: the login cache first, the database
         * only when the cache has no answer.
         */
        fun isCustomerInfoEnabled(context: Context): Boolean {
            val cached = com.example.synergic_pos_offline.utils.SettingsCache
                .value(context, "G", KEY_CUSTOMER_INFO)
            if (!cached.isNullOrBlank()) return cached == "1" || cached.equals("true", true)
            return GeneralSettingsDao(context).load().customerInfo
        }

        /**
         * How the sale-page product grid should be ordered - General Settings ▸
         * Product Sorting.
         *
         * Read the same way as the stock flag: the login cache first, the database
         * only when the cache has no answer.
         */
        fun productSort(context: Context): ProductSort {
            val cached = com.example.synergic_pos_offline.utils.SettingsCache
                .value(context, "G", KEY_PRODUCT_SORT)
            ProductSort.fromStored(cached)?.let { return it }
            return GeneralSettingsDao(context).load().productSort
        }

        /**
         * Whether a USB weighing scale is wired in - General Settings ▸ Weighing Scale.
         *
         * Checked every time the product popup opens for a fraction-enabled unit, so
         * it follows the same cache-first, database-fallback pattern as [isStockEnabled].
         */
        fun isWeighingScaleEnabled(context: Context): Boolean {
            val cached = com.example.synergic_pos_offline.utils.SettingsCache
                .value(context, "G", KEY_WEIGHING_SCALE_ENABLED)
            if (!cached.isNullOrBlank()) return cached == "1" || cached.equals("true", true)
            return GeneralSettingsDao(context).load().weighingScaleEnabled
        }
    }
}
