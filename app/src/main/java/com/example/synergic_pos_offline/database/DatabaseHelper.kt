package com.example.synergic_pos_offline.database

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Central offline SQLite schema for the POS app.
 * Master tables (md_ prefix) are created before transaction tables (td_ prefix)
 * so that foreign key references resolve in dependency order.
 */
class DatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    /**
     * Kept for the one migration that needs to ask the app a question rather than the
     * database - see [migrateRegionalNamesToTable], which has to know which language
     * the Products master is set to. The application context, so holding it cannot
     * leak an Activity.
     */
    private val appContext: Context = context.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // A pending migration has to rebuild a parent table, which SQLite only
        // permits with foreign keys off - and they cannot be toggled from inside
        // onUpgrade, which already runs in a transaction. [onOpen] switches them
        // back on once any migration has finished.
        db.setForeignKeyConstraintsEnabled(db.version == DATABASE_VERSION)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        db.setForeignKeyConstraintsEnabled(true)
        // Non-destructive migrations for existing databases (no version bump / data loss).
        addColumnIfMissing(db, Tables.MD_APP_SETTINGS, "device_id", "TEXT")
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "sku", "TEXT")
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "brand", "TEXT")
        // The KOT printer a category's items go to when App Settings' Department Wise
        // Printer is on - an md_operating_printer sl_no, or NULL for "the usual KOT
        // printer". Added only; a NULL everywhere is exactly how every till printed
        // before this column existed.
        addColumnIfMissing(db, Tables.MD_CATEGORY, "kot_printer_sl_no", "INTEGER")
        ensureMasterPassword(db)
        // The product's name in the shop's own language, as the Products master's
        // language selector was set when it was typed.
        //
        // A name the shop WROTE, not one the app guessed. Product names have always
        // been machine-translated at print time (see ProductName.inPrintLanguage),
        // which is right for a catalogue nobody has been through and wrong for the
        // names a shop actually uses: a lexicon does not know the local word for a
        // regional sweet, and a brand transliterated letter by letter is not what is
        // on the packet. This column is where the shop's answer lives once it has
        // given one.
        //
        // Nullable, and blank on every product until somebody fills it in - the
        // renderers fall back to the machine translation, so a catalogue that has
        // never been edited prints exactly as it did before.
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "regional_name", "TEXT")
        runCatching { db.execSQL(SQL_CREATE_MD_PRODUCT_NAMES) }
        migrateRegionalNamesToTable(db)
        // Bills saved before the restaurant path recorded VAT - see the function. Once,
        // not on every open: it asks every bill without VAT whether its lines carry
        // any, which on a book of a lakh bills is a noticeable wait at every start-up
        // to find nothing. A restore brings old bills back, so it runs again there -
        // see [afterRestore].
        if (!maintenance.getBoolean(KEY_BILL_VAT_REPAIRED, false) && repairMissingBillVat(db)) {
            maintenance.edit().putBoolean(KEY_BILL_VAT_REPAIRED, true).apply()
        }
        // WHAT THE LINE WAS SOLD AS. A bill line recorded a product_id and nothing
        // else, and the name was fetched back by joining md_products at print time -
        // so the name on a reprint was never the bill's own, it was whatever the
        // master says today. A product deleted since, or a line that never had a
        // product to point at (a Calculator bill, an item rung up free-hand), joins
        // to nothing and reprints from Bill History as the word "Item".
        //
        // Written at the sale and read first on every reprint. The bill then carries
        // its own names, which is what a bill is for: a record of what was sold, not
        // a query against a catalogue that has moved on since.
        addColumnIfMissing(db, Tables.TD_BILL_ITEMS, "product_name", "TEXT")
        // The archive too, or a cancelled bill loses on the way in exactly what the
        // live table just gained - BillDeleteDao copies the columns the two share.
        addColumnIfMissing(db, Tables.TD_BILL_ITEMS_DELETE, "product_name", "TEXT")
        // Rate-name master + the rate's link to it (non-destructive).
        runCatching { db.execSQL(SQL_CREATE_MD_RATE_NAME) }
        // The shift master, and the user's place on it. Added here rather than
        // through a version bump for the same reason the rate-name master was: it
        // takes nothing away, so an existing till gains it on the next open without
        // a migration that could fail half-done.
        runCatching { db.execSQL(SQL_CREATE_MD_SHIFTS) }
        // The extra-charges master. Created here rather than behind a version bump,
        // for the same reason the two above are: it takes nothing away, so a till
        // that already exists gains it on its next open.
        runCatching { db.execSQL(SQL_CREATE_MD_CHARGES) }
        // AND ITS THREE LATER COLUMNS, HERE RATHER THAN ONLY IN onUpgrade.
        //
        // This is what crashed Extra Charges. The table is created by the line above -
        // it is not in onCreate at all - and the statement it was created from did not
        // carry charge_type, applicability or charge_kind; those were added only by
        // onUpgrade, under oldVersion < 18, 19 and 20.
        //
        // A till installed fresh is already AT the current version, so onUpgrade never
        // runs on it. The table was made without the three columns and nothing ever
        // added them, so ChargeDao's query for charge_type hit a table that had no such
        // column and the screen died on open. Only a till old enough to have been
        // upgraded through 18-20 had them, which is why it worked on some and not
        // others.
        //
        // Stated here because here is where the table is made. addColumnIfMissing is
        // idempotent, so the onUpgrade entries can stay and a till that already has
        // them is untouched.
        addColumnIfMissing(db, Tables.MD_CHARGES, "charge_type", "TEXT DEFAULT 'PERCENTAGE'")
        addColumnIfMissing(db, Tables.MD_CHARGES, "applicability", "TEXT DEFAULT 'BOTH'")
        addColumnIfMissing(db, Tables.MD_CHARGES, "charge_kind", "TEXT DEFAULT 'EXTRA'")
        addColumnIfMissing(db, Tables.MD_USERS, "shift_id", "INTEGER")
        // Which sections this user may open. Access used to be one set of flags for
        // the whole till, which meant every general user saw the same thing; it is
        // granted per user now, from the Add/Edit User form.
        //
        // Default 0: a user created before this had no access of their own, and an
        // account that silently gained the Master section on upgrade would be worse
        // than one an admin has to grant it to.
        addColumnIfMissing(db, Tables.MD_USERS, "access_master", "INTEGER DEFAULT 0")
        addColumnIfMissing(db, Tables.MD_USERS, "access_settings", "INTEGER DEFAULT 0")
        addColumnIfMissing(db, Tables.MD_USERS, "access_reports", "INTEGER DEFAULT 0")
        addColumnIfMissing(db, Tables.MD_USERS, "access_about_app", "INTEGER DEFAULT 0")
        // Older installs created md_rate_name before it was store-scoped and audited;
        // add the missing columns and attach any pre-existing rows to the registered
        // store, so the list, add/edit/delete and store filtering all work on them.
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "store_id", "INTEGER")
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "is_active", "INTEGER NOT NULL DEFAULT 1")
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "created_at", "TEXT")
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "modified_at", "TEXT")
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "created_by", "TEXT")
        addColumnIfMissing(db, Tables.MD_RATE_NAME, "modified_by", "TEXT")
        runCatching {
            db.execSQL(
                "UPDATE ${Tables.MD_RATE_NAME} SET store_id = " +
                    "(SELECT store_id FROM ${Tables.MD_REGISTRATION} ORDER BY store_id ASC LIMIT 1) " +
                    "WHERE store_id IS NULL"
            )
        }
        addColumnIfMissing(db, Tables.MD_PRODUCT_RATES, "rate_name_id", "INTEGER")
        // sell_price / sale_price are duplicate columns for the selling price. Reads
        // use COALESCE(sell_price, sale_price) and writes set both; backfill legacy
        // rows so whichever one was populated fills the other.
        runCatching {
            db.execSQL("UPDATE ${Tables.MD_PRODUCT_RATES} SET sell_price = sale_price WHERE sell_price IS NULL AND sale_price IS NOT NULL")
            db.execSQL("UPDATE ${Tables.MD_PRODUCT_RATES} SET sale_price = sell_price WHERE sale_price IS NULL AND sell_price IS NOT NULL")
        }
        // Restaurant-mode product attributes (Veg/Non-Veg/Egg, spice, prep time, availability).
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "food_type", "TEXT")
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "spice_level", "TEXT")
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "prep_time", "TEXT")
        addColumnIfMissing(db, Tables.MD_PRODUCTS, "availability", "TEXT")
        // A batch has always carried an expiry; the date it was made is captured
        // alongside it when a product is added with stock tracking on.
        addColumnIfMissing(db, Tables.MD_BATCH_STOCK, "mfg_date", "TEXT")
        // Which way the stock moved - 'IN' or 'OUT'. transaction_type says what kind
        // of movement it was (a RETURN is stock coming back out to a supplier here),
        // which is not the same question as whether the count went up or down.
        // Added without the CHECK the fresh schema carries: SQLite cannot attach a
        // constraint to an existing column, and the writers are the two screens below.
        addColumnIfMissing(db, Tables.TD_STOCK_TRANSACTIONS, "stock_flow", "TEXT")
        addColumnIfMissing(db, Tables.TD_BILLS, "bill_seq_no", "INTEGER")
        // settings_id, NOT settings_snapshot. The snapshot column was moved out to
        // td_bill_settings in v23 and dropped; re-adding it here would put it straight
        // back on every open - empty, unread, and undoing the migration that removed it.
        addColumnIfMissing(db, Tables.TD_BILLS, "settings_id", "INTEGER")
        addColumnIfMissing(db, Tables.TD_BILLS_DELETE, "settings_id", "INTEGER")
        // Restaurant-mode bill fields: which table/section it was, dine-in vs take-away,
        // and the service charge kept separate from generic other-charges.
        addColumnIfMissing(db, Tables.TD_BILLS, "table_number", "TEXT")
        // Which section that table was in. Null on every grocery bill, and on the
        // restaurant's take-away ones; a table number repeats in every section, so
        // without it the history cannot say which of them was served.
        addColumnIfMissing(db, Tables.TD_BILLS, "table_section", "TEXT")
        addColumnIfMissing(db, Tables.TD_BILLS, "order_type", "TEXT")
        addColumnIfMissing(db, Tables.TD_BILLS, "service_charge_amount", "REAL DEFAULT 0")
        // Parcel Charge's own share of tot_other_charges_amount, so a report can read
        // it apart from the shop's other extra charges - see ChargeDao.Kind.PARCEL.
        // Migrated onto both tables: BillDeleteDao.archive() copies a deleted bill by
        // intersecting each side's actual columns, so a column missing from either one
        // on an upgraded install is silently dropped when a bill is deleted.
        addColumnIfMissing(db, Tables.TD_BILLS, "parcel_charge_amount", "REAL DEFAULT 0")
        addColumnIfMissing(db, Tables.TD_BILLS_DELETE, "parcel_charge_amount", "REAL DEFAULT 0")
        // The delete archive mirrors the live bill, column for column.
        addColumnIfMissing(db, Tables.TD_BILLS_DELETE, "table_section", "TEXT")
        // Store-scope bill lines and payments directly (not only via their bill), then
        // backfill existing rows with the store of the bill they belong to.
        if (addColumnIfMissing(db, Tables.TD_BILL_ITEMS, "store_id", "INTEGER")) {
            runCatching {
                db.execSQL(
                    "UPDATE ${Tables.TD_BILL_ITEMS} SET store_id = " +
                        "(SELECT store_id FROM ${Tables.TD_BILLS} WHERE ${Tables.TD_BILLS}.receipt_no = ${Tables.TD_BILL_ITEMS}.bill_id) " +
                        "WHERE store_id IS NULL"
                )
            }
        }
        if (addColumnIfMissing(db, Tables.TD_PAYMENTS, "store_id", "INTEGER")) {
            runCatching {
                db.execSQL(
                    "UPDATE ${Tables.TD_PAYMENTS} SET store_id = " +
                        "(SELECT store_id FROM ${Tables.TD_BILLS} WHERE ${Tables.TD_BILLS}.receipt_no = ${Tables.TD_PAYMENTS}.bill_id) " +
                        "WHERE store_id IS NULL"
                )
            }
        }
        // Bills created before bill_seq_no existed carried a plain receipt_no-based
        // number (see BillDao's old formatBillNumber), so that is what continuing
        // the sequence from here has to match up with.
        runCatching {
            db.execSQL("UPDATE ${Tables.TD_BILLS} SET bill_seq_no = receipt_no WHERE bill_seq_no IS NULL")
        }
        // Birthday / anniversary use the existing dob / dom columns; ensure they
        // exist on databases created before those columns were added.
        db.execSQL(SQL_CREATE_MD_CAPTIONS)
        addColumnIfMissing(db, Tables.MD_CUSTOMERS, "dob", "TEXT")
        addColumnIfMissing(db, Tables.MD_CUSTOMERS, "dom", "TEXT")
        // New restaurant sections + tables (non-destructive; created if absent).
        runCatching { db.execSQL(SQL_CREATE_MD_SECTION) }
        runCatching { db.execSQL(SQL_CREATE_MD_TABLE) }
        runCatching { db.execSQL(SQL_CREATE_MD_TABLE_UNIT) }
        runCatching { db.execSQL(SQL_CREATE_MD_SUBTABLE) }
        runCatching { db.execSQL(SQL_CREATE_TD_ASSIGN_WAITER) }
        runCatching { db.execSQL(SQL_CREATE_TD_RUNNING_ORDER) }
        runCatching { db.execSQL(SQL_CREATE_TD_RUNNING_ORDER_ITEMS) }
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER, "order_note", "TEXT")
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER, "merged_tables", "TEXT")
        // The bill number RESERVED for this order when its bill was printed.
        //
        // A restaurant prints the bill before it is paid, and the bill row is only
        // written at settlement - so between the two there was nothing anywhere
        // holding the number. Every table printed the same one until somebody settled,
        // and a table settled after another had gone through saved a different number
        // from the slip in the customer's hand. Reserving it here makes the printed
        // number the number, and makes it taken as far as the next table is concerned.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER, "bill_seq_no", "INTEGER")
        // The WHOLE-BILL discount typed against this table, and how to read it
        // ("A" for a flat amount, otherwise a percentage - the same convention the
        // item rows use).
        //
        // On the order for the same reason bill_seq_no is: a restaurant prints the
        // bill and settles it later, with other tables served in between, so anything
        // the printed slip says has to survive the operator walking away from this
        // table and coming back. Held on the screen instead, it was wiped the moment
        // another table was opened - the slip in the guest's hand said 5% off and the
        // settlement charged full price, with nothing on either screen looking wrong.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER, "bill_discount", "REAL DEFAULT 0")
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER, "bill_discount_type", "TEXT")
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "kot_qty", "REAL DEFAULT 0")
        // Per-item GST captured at order time, so the bill taxes each product dynamically.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "cgst_rate", "REAL DEFAULT 0")
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "sgst_rate", "REAL DEFAULT 0")
        // A running order carried CGST and SGST but no VAT, so a VAT-rated dish
        // lost its rate the moment it went on a table - and the bill printed from
        // that order could not charge a tax it no longer knew about.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "vat_rate", "REAL DEFAULT 0")
        // IGST - the inter-state shape of GST, never set alongside cgst_rate/sgst_rate -
        // captured the same way and for the same reason as the other rates above.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "igst_rate", "REAL DEFAULT 0")
        // The product own discount, snapshotted when the line was added - Tax
        // Settings item-wise discount. Held on the line rather than looked up at
        // billing time so a table open across a price change is billed at what it was
        // sold at, the same reason the tax rates above are snapshotted here.
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "discount", "REAL DEFAULT 0")
        addColumnIfMissing(db, Tables.TD_RUNNING_ORDER_ITEMS, "discount_type", "TEXT")
        // KOT lifecycle: link a KOT to its running order, and allow the CLOSED /
        // COMPLETE statuses the restaurant flow sets (see [ensureKotStatusSchema]).
        ensureKotStatusSchema(db)
        ensureTableStatusSchema(db)
        ensureCaptionSchema(db)
        // Items already sent under the old flag must not be re-sent: mark their full
        // quantity as already gone to the kitchen.
        runCatching {
            db.execSQL(
                "UPDATE ${Tables.TD_RUNNING_ORDER_ITEMS} SET kot_qty = quantity " +
                    "WHERE kot_printed = 1 AND kot_qty = 0"
            )
        }
        addColumnIfMissing(db, Tables.MD_TABLE, "no_of_tables", "INTEGER")
        addColumnIfMissing(db, Tables.MD_TABLE, "from_table_no", "INTEGER")
        addColumnIfMissing(db, Tables.MD_TABLE, "to_table_no", "INTEGER")
        addColumnIfMissing(db, Tables.MD_TABLE, "waiter_id", "INTEGER")
        // A due collection is numbered and takes a tender mode, so its receipt can
        // be traced back to the row that produced it. The table itself is ensured
        // first: ALTER TABLE on one that was never created would fail the open.
        db.execSQL(SQL_CREATE_TD_ADVANCE_PAYMENTS)
        addColumnIfMissing(db, Tables.TD_ADVANCE_PAYMENTS, "receipt_number", "TEXT")
        addColumnIfMissing(db, Tables.TD_ADVANCE_PAYMENTS, "payment_mode", "TEXT")
        // Sale returns and credit recoveries share one continuous bill-number sequence
        // with normal sales — bill_seq_no is the shared counter (see BillDao).
        addColumnIfMissing(db, Tables.TD_ADVANCE_PAYMENTS, "bill_seq_no", "INTEGER")
        addColumnIfMissing(db, Tables.TD_SALE_RETURNS, "bill_seq_no", "INTEGER")
        // Audit trail for header / footer / caption masters.
        listOf(Tables.MD_HEADERS, Tables.MD_FOOTERS, Tables.MD_CAPTIONS).forEach { t ->
            addColumnIfMissing(db, t, "created_at", "TEXT")
            addColumnIfMissing(db, t, "modified_at", "TEXT")
            addColumnIfMissing(db, t, "created_by", "TEXT")
            addColumnIfMissing(db, t, "modified_by", "TEXT")
        }
        ensureProductsSchema(db)
        recreateProductRatesIfOldSchema(db)
        // "default" is a reserved word, so it must be quoted in the ALTER.
        if (!columnExists(db, Tables.MD_PRODUCT_RATES, "default")) {
            runCatching {
                db.execSQL("ALTER TABLE ${Tables.MD_PRODUCT_RATES} ADD COLUMN \"default\" INTEGER DEFAULT 0")
            }
        }
        // Every product rate's sku mirrors its own id.
        runCatching {
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_product_rates_sku_from_id
                AFTER INSERT ON ${Tables.MD_PRODUCT_RATES}
                FOR EACH ROW
                BEGIN
                    UPDATE ${Tables.MD_PRODUCT_RATES} SET sku = NEW.id WHERE id = NEW.id;
                END
                """.trimIndent()
            )
        }
        // And every product's sku mirrors its own id, the same way.
        //
        // Done in the database rather than at each insert because there are several
        // ways a product gets created - the Add Product popup, a bulk upload, the
        // seeder - and a rule that lives in one of them is a rule the other two get
        // wrong. It is the id that is copied, so a product's sku is unique without
        // anything having to allocate it.
        runCatching {
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_products_sku_from_id
                AFTER INSERT ON ${Tables.MD_PRODUCTS}
                FOR EACH ROW
                BEGIN
                    UPDATE ${Tables.MD_PRODUCTS} SET sku = NEW.id WHERE id = NEW.id;
                END
                """.trimIndent()
            )
        }
        // Products created before that trigger existed have no sku at all; give them
        // the same one they would have been given. Only the blanks are touched, so a
        // product whose sku was set by hand keeps it.
        runCatching {
            db.execSQL(
                "UPDATE ${Tables.MD_PRODUCTS} SET sku = id WHERE sku IS NULL OR trim(sku) = ''"
            )
        }
        // store_id on products and their rates is sourced from md_registration (the
        // verified store first) when the insert didn't supply one.
        runCatching { db.execSQL(storeIdTrigger("trg_products_store_id", Tables.MD_PRODUCTS)) }
        runCatching { db.execSQL(storeIdTrigger("trg_product_rates_store_id", Tables.MD_PRODUCT_RATES)) }
        // IGST setting was removed; drop any leftover row.
        runCatching {
            db.execSQL("DELETE FROM ${Tables.MD_APP_SETTINGS} WHERE setting_name = 'IGST'")
        }
        // Last, and after every table it touches is known to exist: fold a device
        // that is holding two stores back onto one, so the settings the DAOs read
        // are the settings that were saved.
        runCatching { repairDuplicateStores(db) }
        // After every column above exists - the return index reads bill_seq_no.
        createBillLookupIndexes(db)
    }

    /** Builds an AFTER INSERT trigger that fills a null store_id from md_registration. */
    private fun storeIdTrigger(name: String, table: String): String = """
        CREATE TRIGGER IF NOT EXISTS $name
        AFTER INSERT ON $table
        FOR EACH ROW WHEN NEW.store_id IS NULL
        BEGIN
            UPDATE $table SET store_id = COALESCE(
                (SELECT store_id FROM ${Tables.MD_REGISTRATION} WHERE verify_flag = 1 ORDER BY store_id LIMIT 1),
                (SELECT store_id FROM ${Tables.MD_REGISTRATION} ORDER BY store_id LIMIT 1)
            ) WHERE id = NEW.id;
        END
    """.trimIndent()

    /**
     * Drops and recreates md_product_rates with the new single-rate schema when an
     * old (rate_1/rate_2/rate_3) table is found. Detected by the new `rate_name`
     * column being absent. This is destructive for md_product_rates - product rates
     * must be re-entered - which is intended for the schema change.
     */
    private fun recreateProductRatesIfOldSchema(db: SQLiteDatabase) {
        if (columnExists(db, Tables.MD_PRODUCT_RATES, "rate_name")) return
        runCatching {
            db.setForeignKeyConstraintsEnabled(false)
            db.beginTransaction()
            try {
                db.execSQL("DROP TABLE IF EXISTS ${Tables.MD_PRODUCT_RATES}")
                db.execSQL(SQL_CREATE_MD_PRODUCT_RATES)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            createIndexes(db)
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { android.util.Log.e("DBMigrate", "Failed to recreate md_product_rates", it) }
    }

    /**
     * Brings td_kot / td_kot_items up to the restaurant KOT lifecycle: a
     * `running_order_id` link and the `CLOSED` (kot) / `COMPLETE` (item) statuses.
     * Both carry a CHECK on `status`, which SQLite can only widen by rebuilding the
     * table, so this re-creates them (data preserved) when the stored schema is old.
     * Foreign keys are toggled off around the rebuild, as SQLite requires.
     */
    private fun ensureKotStatusSchema(db: SQLiteDatabase) {
        runCatching { db.execSQL(SQL_CREATE_TD_KOT) }
        runCatching { db.execSQL(SQL_CREATE_TD_KOT_ITEMS) }
        val kotSql = tableSql(db, Tables.TD_KOT)
        val itemSql = tableSql(db, Tables.TD_KOT_ITEMS)
        val kotOld = kotSql != null && !(kotSql.contains("CLOSED") && kotSql.contains("running_order_id"))
        val itemOld = itemSql != null && !(itemSql.contains("COMPLETE") && itemSql.contains("CANCELLED"))
        if (!kotOld && !itemOld) return
        runCatching {
            db.setForeignKeyConstraintsEnabled(false)
            db.beginTransaction()
            try {
                if (kotOld) {
                    db.execSQL("ALTER TABLE ${Tables.TD_KOT} RENAME TO td_kot_old")
                    db.execSQL(SQL_CREATE_TD_KOT)
                    db.execSQL(
                        """
                        INSERT INTO ${Tables.TD_KOT}
                            (id, bill_id, kot_number, table_number, waiter_id, kot_date, kot_time,
                             status, created_at, modified_at, created_by, modified_by)
                        SELECT id, bill_id, kot_number, table_number, waiter_id, kot_date, kot_time,
                               status, created_at, modified_at, created_by, modified_by
                        FROM td_kot_old
                        """.trimIndent()
                    )
                    db.execSQL("DROP TABLE td_kot_old")
                }
                if (itemOld) {
                    db.execSQL("ALTER TABLE ${Tables.TD_KOT_ITEMS} RENAME TO td_kot_items_old")
                    db.execSQL(SQL_CREATE_TD_KOT_ITEMS)
                    db.execSQL(
                        """
                        INSERT INTO ${Tables.TD_KOT_ITEMS}
                            (id, kot_id, product_id, quantity, special_instructions, status,
                             created_at, modified_at, created_by, modified_by)
                        SELECT id, kot_id, product_id, quantity, special_instructions, status,
                               created_at, modified_at, created_by, modified_by
                        FROM td_kot_items_old
                        """.trimIndent()
                    )
                    db.execSQL("DROP TABLE td_kot_items_old")
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { android.util.Log.e("DBMigrate", "Failed to rebuild KOT tables", it) }
    }

    /**
     * Brings md_table, md_table_unit and md_subtable up to the restaurant status
     * lifecycle by adding 'KOT Printed' to their table_status CHECK. Since SQLite
     * cannot widen a CHECK without rebuilding, this re-creates the tables (preserving
     * data) if they are found to be missing the new status.
     */
    private fun ensureTableStatusSchema(db: SQLiteDatabase) {
        val tableSql = tableSql(db, Tables.MD_TABLE)
        val unitSql = tableSql(db, Tables.MD_TABLE_UNIT)
        val subSql = tableSql(db, Tables.MD_SUBTABLE)

        val tableOld = tableSql != null && !tableSql.contains("KOT Printed")
        val unitOld = unitSql != null && !unitSql.contains("KOT Printed")
        val subOld = subSql != null && !subSql.contains("KOT Printed")

        if (!tableOld && !unitOld && !subOld) return

        runCatching {
            db.setForeignKeyConstraintsEnabled(false)
            db.beginTransaction()
            try {
                if (tableOld) {
                    db.execSQL("ALTER TABLE ${Tables.MD_TABLE} RENAME TO md_table_old")
                    db.execSQL(SQL_CREATE_MD_TABLE)
                    db.execSQL(
                        """
                        INSERT INTO ${Tables.MD_TABLE} (id, store_id, outlet_id, section_id, no_of_tables, from_table_no, to_table_no, table_code, floor_no, seating_capacity, table_status, waiter_id, remarks, created_at, modified_at, created_by, modified_by)
                        SELECT id, store_id, outlet_id, section_id, no_of_tables, from_table_no, to_table_no, table_code, floor_no, seating_capacity, table_status, waiter_id, remarks, created_at, modified_at, created_by, modified_by
                        FROM md_table_old
                        """.trimIndent()
                    )
                    db.execSQL("DROP TABLE md_table_old")
                }
                if (unitOld) {
                    db.execSQL("ALTER TABLE ${Tables.MD_TABLE_UNIT} RENAME TO md_table_unit_old")
                    db.execSQL(SQL_CREATE_MD_TABLE_UNIT)
                    db.execSQL(
                        """
                        INSERT INTO ${Tables.MD_TABLE_UNIT} (id, store_id, table_id, section_id, table_code, floor_no, seating_capacity, table_status, created_at, modified_at, created_by, modified_by)
                        SELECT id, store_id, table_id, section_id, table_code, floor_no, seating_capacity, table_status, created_at, modified_at, created_by, modified_by
                        FROM md_table_unit_old
                        """.trimIndent()
                    )
                    db.execSQL("DROP TABLE md_table_unit_old")
                }
                if (subOld) {
                    db.execSQL("ALTER TABLE ${Tables.MD_SUBTABLE} RENAME TO md_subtable_old")
                    db.execSQL(SQL_CREATE_MD_SUBTABLE)
                    db.execSQL(
                        """
                        INSERT INTO ${Tables.MD_SUBTABLE} (id, store_id, table_id, parent_code, sub_code, suffix, table_status, created_at, modified_at, created_by, modified_by)
                        SELECT id, store_id, table_id, parent_code, sub_code, suffix, table_status, created_at, modified_at, created_by, modified_by
                        FROM md_subtable_old
                        """.trimIndent()
                    )
                    db.execSQL("DROP TABLE md_subtable_old")
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { android.util.Log.e("DBMigrate", "Failed to rebuild table status tables", it) }
    }

    /**
     * Brings md_captions up to carry a CANCELLED caption type, alongside BILL,
     * DUPLICATE and CREDIT - the printed bill's own header for a cancelled sale.
     * Since SQLite cannot widen a CHECK without rebuilding, this re-creates the
     * table (preserving data) if it is found to be missing the new type.
     */
    private fun ensureCaptionSchema(db: SQLiteDatabase) {
        val sql = tableSql(db, Tables.MD_CAPTIONS)
        if (sql == null || sql.contains("CANCELLED")) return

        runCatching {
            db.setForeignKeyConstraintsEnabled(false)
            db.beginTransaction()
            try {
                db.execSQL("ALTER TABLE ${Tables.MD_CAPTIONS} RENAME TO md_captions_old")
                db.execSQL(SQL_CREATE_MD_CAPTIONS)
                db.execSQL(
                    """
                    INSERT INTO ${Tables.MD_CAPTIONS}
                        (id, store_id, caption_number, caption_text, font_size, is_bold, is_enabled,
                         caption_type, created_at, modified_at, created_by, modified_by)
                    SELECT id, store_id, caption_number, caption_text, font_size, is_bold, is_enabled,
                           caption_type, created_at, modified_at, created_by, modified_by
                    FROM md_captions_old
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE md_captions_old")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { android.util.Log.e("DBMigrate", "Failed to rebuild md_captions", it) }
    }

    /** The stored CREATE statement for [table], or null if it doesn't exist. */
    private fun tableSql(db: SQLiteDatabase, table: String): String? =
        db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /** True if [table] has a column named [column]. */
    private fun columnExists(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(nameIdx) else null }.any { it == column }
        }

    /** True if [table] has a foreign key on [fromColumn] referencing [refTable]. */
    private fun foreignKeyExists(db: SQLiteDatabase, table: String, fromColumn: String, refTable: String): Boolean =
        db.rawQuery("PRAGMA foreign_key_list($table)", null).use { c ->
            val tableIdx = c.getColumnIndex("table")
            val fromIdx = c.getColumnIndex("from")
            generateSequence { if (c.moveToNext()) c.getString(tableIdx) to c.getString(fromIdx) else null }
                .any { it.first == refTable && it.second == fromColumn }
        }

    /**
     * Rebuilds md_products to the current schema when it is out of date - either the
     * old `gst_rate` column is still present, or the `store_id` foreign key is missing.
     * Rebuilding is the portable way to drop a column / add a constraint (SQLite has no
     * in-place support that older Android builds carry). Data is preserved; foreign
     * keys are toggled off around the rebuild as SQLite requires.
     */
    private fun ensureProductsSchema(db: SQLiteDatabase) {
        val needsRebuild = columnExists(db, Tables.MD_PRODUCTS, "gst_rate") ||
            !foreignKeyExists(db, Tables.MD_PRODUCTS, "store_id", Tables.MD_REGISTRATION)
        if (!needsRebuild) return
        runCatching {
            db.setForeignKeyConstraintsEnabled(false)
            db.beginTransaction()
            try {
                db.execSQL("ALTER TABLE ${Tables.MD_PRODUCTS} RENAME TO md_products_old")
                db.execSQL(SQL_CREATE_MD_PRODUCTS)
                db.execSQL(
                    """
                    INSERT INTO ${Tables.MD_PRODUCTS}
                        (id, store_id, product_name, sku, brand, hsn_code, stock_alert_qty,
                         bar_code, category_id, product_image, created_at, modified_at,
                         created_by, modified_by)
                    SELECT id, store_id, product_name, sku, brand, hsn_code, stock_alert_qty,
                           bar_code, category_id, product_image, created_at, modified_at,
                           created_by, modified_by
                    FROM md_products_old
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE md_products_old")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            createIndexes(db)
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { android.util.Log.e("DBMigrate", "Failed to rebuild md_products", it) }
    }

    /**
     * Physically re-writes [Tables.MD_APP_SETTINGS] so its rows are stored grouped
     * by setting_type (then setting_name). New auto ids are assigned in that order,
     * so a plain `SELECT *` (e.g. in the DB Inspector) shows the rows grouped.
     */
    /**
     * THE MASTER PASSWORD, seeded once: an md_app_settings row ("master_password",
     * type 'A') holding a BCrypt hash of [AppSettingsDao.DEFAULT_MASTER_PASSWORD].
     *
     * A hash, not the password and not reversible encryption - the same BCrypt the
     * user passwords use (see UserDao). Anyone who opens the database file, a backup
     * of it, or the Database Inspector sees "$2a$10$...", never "1234"; the app only
     * ever asks "does what was typed match?" (AppSettingsDao.verifyMasterPassword).
     *
     * Added only when the row is missing, so a password a shop has since changed is
     * never put back to the default. Runs on every open, so a till upgraded from a
     * build without it gets one too.
     */
    private fun ensureMasterPassword(db: SQLiteDatabase) {
        val name = AppSettingsDao.KEY_MASTER_PASSWORD
        // A row saved under the earlier name keeps its password and takes the new one.
        db.update(Tables.MD_APP_SETTINGS, ContentValues().apply { put("setting_name", name) },
            "setting_name = ?", arrayOf(AppSettingsDao.OLD_KEY_MASTER_PASSWORD))
        db.rawQuery("SELECT 1 FROM ${Tables.MD_APP_SETTINGS} WHERE setting_name = ? LIMIT 1", arrayOf(name))
            .use { if (it.moveToFirst()) return }
        var storeId: Long? = null
        var deviceId: String? = null
        db.rawQuery("SELECT store_id, device_id FROM ${Tables.MD_REGISTRATION} ORDER BY store_id ASC LIMIT 1", null)
            .use { c ->
                if (c.moveToFirst()) {
                    storeId = if (c.isNull(0)) null else c.getLong(0)
                    deviceId = c.getString(1)
                }
            }
        db.insert(Tables.MD_APP_SETTINGS, null, ContentValues().apply {
            put("store_id", storeId)
            put("device_id", deviceId)
            put("setting_name", name)
            put("setting_value", AppSettingsDao.hashMasterPassword(AppSettingsDao.DEFAULT_MASTER_PASSWORD))
            put("setting_type", "A")
        })
    }

    fun regroupAppSettingsByType() {
        val db = writableDatabase
        val table = Tables.MD_APP_SETTINGS
        db.beginTransaction()
        try {
            val rows = mutableListOf<ContentValues>()
            db.query(table, null, null, null, null, null, "setting_type ASC, setting_name ASC").use { c ->
                while (c.moveToNext()) {
                    val cv = ContentValues()
                    android.database.DatabaseUtils.cursorRowToContentValues(c, cv)
                    cv.remove("id")   // let AUTOINCREMENT assign fresh ids in order
                    rows.add(cv)
                }
            }
            if (rows.isEmpty()) { db.setTransactionSuccessful(); return }
            db.delete(table, null, null)
            db.execSQL("DELETE FROM sqlite_sequence WHERE name = ?", arrayOf(table))
            rows.forEach { db.insert(table, null, it) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- One device, one store ---------------------------------------------
    //
    // A till serves a single shop, and md_registration is meant to hold a single row
    // for it. Everything store-scoped depends on that: settings, masters and bills
    // are all read back with "the registered store's id", which every DAO resolves
    // the same way - the first row of md_registration.
    //
    // A second row breaks all of it at once. The server issues the real store_id at
    // verification, which is rarely the placeholder the local registration created,
    // so the device ends up holding both. The DAOs then read under one id while the
    // data is written and re-pointed under the other, and every setting comes back
    // as its default - a saved Restaurant mode reads as Grocery, the mode's own
    // default. Nothing is lost; it is simply being looked for under the wrong store.
    //
    // So the rule is enforced rather than assumed: the verified store absorbs any
    // other, and the rows that named the other are carried over to it.

    /** The store ids md_registration currently holds, lowest first. */
    fun registrationStoreIds(db: SQLiteDatabase): List<Long> {
        val ids = mutableListOf<Long>()
        runCatching {
            db.query(
                Tables.MD_REGISTRATION, arrayOf("store_id"),
                null, null, null, null, "store_id ASC"
            ).use { c -> while (c.moveToNext()) if (!c.isNull(0)) ids.add(c.getLong(0)) }
        }
        return ids
    }

    /**
     * Makes [keep] the only store on the device: every store-scoped row is carried
     * over to it and the other registration rows are dropped.
     *
     * Children are re-pointed before their parent goes, so nothing is orphaned and
     * the foreign key on md_users.store_id holds throughout. Runs in the caller's
     * transaction - [saveVerifiedStore] does this as part of recording the store.
     */
    fun consolidateStores(db: SQLiteDatabase, keep: Long) {
        val others = registrationStoreIds(db).filter { it != keep }
        if (others.isEmpty()) return
        val orphaned = others.joinToString(",")
        for (t in tablesWithStoreId(db)) {
            runCatching {
                db.execSQL(
                    "UPDATE $t SET store_id = ? WHERE store_id IS NULL OR store_id IN ($orphaned)",
                    arrayOf<Any>(keep)
                )
            }
        }
        runCatching {
            db.execSQL("DELETE FROM ${Tables.MD_REGISTRATION} WHERE store_id IN ($orphaned)")
        }
        dedupeAppSettings(db)
    }

    /**
     * Collapses a device that already holds two stores, on the next open.
     *
     * The verified row is the one to keep: it carries the store_id the server issued
     * and the one the signed-in user belongs to. With no verified row, the newest is
     * kept - a placeholder that was superseded is the older of the two.
     */
    /**
     * Moves any name written into the old single `md_products.regional_name` column
     * into [Tables.MD_PRODUCT_NAMES], under the language the Products master is set to.
     *
     * ## The language is a guess, and the best one available
     *
     * The old column recorded a name and not the language it was in - which is the
     * fault the table exists to fix - so nothing in the database can say what those
     * names are. What CAN be said is that they were typed under whatever the master's
     * selector was on, and unless that has since been moved, it still is.
     *
     * A shop that has already changed the selector and re-typed some names would have
     * the untouched ones stamped with the new language. That is the same mixing the
     * old column suffered from, and this cannot undo it - but it happens ONCE, and
     * every name written from here on carries its own language. The names are visible
     * and editable in the master, so a wrong stamp is a correction rather than a loss.
     *
     * Runs on every open and is idempotent: the INSERT skips a product that already
     * has a row for that language, and the source column is cleared as it goes, so a
     * second pass finds nothing to do.
     */

    /**
     * Puts back the bill-level VAT that the restaurant save used to drop.
     *
     * `RestaurantOrdersFragment.persistBill` passed cgst and sgst but not VAT, so
     * `tot_vat_amount` saved as 0 on every restaurant bill however much VAT the sale
     * had actually charged. The LINES carried it correctly all along; only the bill's
     * own column was empty.
     *
     * That is invisible on the original slip, which prints from the live figures, and
     * shows on the DUPLICATE - a reprint reconciles its tax against these columns (see
     * BillReceiptRenderer.reconcileWithStoredTax), so a bill whose tax was all VAT
     * reprinted with no tax at all.
     *
     * Fixing the save only helps bills written from now on. This repairs the ones
     * already saved, from the bill's OWN LINES - the figures that were right - so a
     * duplicate of an old bill prints what the customer was actually charged.
     *
     * Narrow on purpose: only a bill whose stored VAT is zero while its lines total
     * more than zero. A bill that genuinely charged no VAT has nothing to sum and is
     * not touched, and one already correct is left alone, so this can run on every
     * open without ever moving a figure twice.
     */
    private fun repairMissingBillVat(db: SQLiteDatabase): Boolean =
        runCatching {
            db.execSQL(
                """
                UPDATE ${Tables.TD_BILLS}
                   SET tot_vat_amount = (
                         SELECT ROUND(SUM(COALESCE(bi.vat_amount, 0)), 2)
                           FROM ${Tables.TD_BILL_ITEMS} bi
                          WHERE bi.bill_id = ${Tables.TD_BILLS}.receipt_no
                       ),
                       vat_flag = 1
                 WHERE COALESCE(tot_vat_amount, 0) = 0
                   AND (
                         SELECT SUM(COALESCE(bi.vat_amount, 0))
                           FROM ${Tables.TD_BILL_ITEMS} bi
                          WHERE bi.bill_id = ${Tables.TD_BILLS}.receipt_no
                       ) > 0
                """.trimIndent()
            )
        }.onFailure { android.util.Log.e("DBMigrate", "Could not repair bill VAT totals", it) }
            .isSuccess

    /** One-off repairs already done on this install - see [onOpen] and [afterRestore]. */
    private val maintenance by lazy {
        appContext.getSharedPreferences(MAINTENANCE_PREFS, Context.MODE_PRIVATE)
    }

    /**
     * The store every row on this device was last stamped with at login, or null
     * when that has to be done again. See LoginFragment.alignMasterDataToStore.
     */
    fun alignedStoreId(): Int? =
        maintenance.getInt(KEY_ALIGNED_STORE, 0).takeIf { it > 0 }

    fun markAligned(storeId: Int) {
        maintenance.edit().putInt(KEY_ALIGNED_STORE, storeId).apply()
    }

    /** The next login re-stamps every table - the device's rows have been replaced or re-homed. */
    fun forgetAlignment() {
        maintenance.edit().remove(KEY_ALIGNED_STORE).apply()
    }

    /**
     * What a restore has to redo. The rows it brought in may be from an older build
     * - bills written before VAT was recorded - or from another store, so the
     * once-only repair runs again on them and the next login re-stamps them.
     */
    fun afterRestore(db: SQLiteDatabase) {
        forgetAlignment()
        if (repairMissingBillVat(db)) maintenance.edit().putBoolean(KEY_BILL_VAT_REPAIRED, true).apply()
    }

    private fun migrateRegionalNamesToTable(db: SQLiteDatabase) {
        runCatching {
            val pending = db.rawQuery(
                "SELECT COUNT(*) FROM ${Tables.MD_PRODUCTS} " +
                    "WHERE regional_name IS NOT NULL AND TRIM(regional_name) <> ''",
                null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            if (pending == 0) return

            val lang = com.example.synergic_pos_offline.utils.AppLanguage.of(appContext).code
            db.execSQL(
                "INSERT OR IGNORE INTO ${Tables.MD_PRODUCT_NAMES} " +
                    "(store_id, product_id, lang_code, regional_name) " +
                    "SELECT store_id, id, ?, TRIM(regional_name) FROM ${Tables.MD_PRODUCTS} " +
                    "WHERE regional_name IS NOT NULL AND TRIM(regional_name) <> ''",
                arrayOf<Any>(lang)
            )
            // Emptied so this runs once. The column is left in place rather than
            // dropped - SQLite makes that a table rebuild, and an unused column costs
            // a byte a row.
            db.execSQL("UPDATE ${Tables.MD_PRODUCTS} SET regional_name = NULL")
        }
    }

    private fun repairDuplicateStores(db: SQLiteDatabase) {
        val ids = registrationStoreIds(db)
        if (ids.size < 2) return
        val keep = verifiedStoreId(db) ?: ids.max()
        db.beginTransaction()
        try {
            consolidateStores(db, keep)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun verifiedStoreId(db: SQLiteDatabase): Long? {
        runCatching {
            db.query(
                Tables.MD_REGISTRATION, arrayOf("store_id"),
                "verify_flag = 1", null, null, null, "store_id DESC", "1"
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0) }
        }
        return null
    }

    /**
     * Every table carrying a store_id, md_ and td_ alike, except md_registration -
     * there store_id is the primary key that identifies the store rather than a
     * reference to it, so it is moved by [consolidateStores] and never re-stamped.
     */
    fun tablesWithStoreId(db: SQLiteDatabase): List<String> {
        val tables = mutableListOf<String>()
        runCatching {
            db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'", null
            ).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    if (name == Tables.MD_REGISTRATION) continue
                    if (columnExists(db, name, "store_id")) tables.add(name)
                }
            }
        }
        return tables
    }

    /**
     * Drops the copies a split store left behind.
     *
     * While the two ids were live, a save read nothing under the id it looked under
     * and so inserted where it meant to update - once per save, per setting. The
     * newest row is the one that was last written, and is the one kept.
     */
    private fun dedupeAppSettings(db: SQLiteDatabase) {
        runCatching {
            db.execSQL(
                "DELETE FROM ${Tables.MD_APP_SETTINGS} WHERE id NOT IN " +
                    "(SELECT MAX(id) FROM ${Tables.MD_APP_SETTINGS} GROUP BY setting_name)"
            )
        }
    }

    /**
     * Adds [column] to [table] if it isn't already present, leaving data intact.
     * Returns true when the column was actually added (so callers can backfill it).
     */
    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, type: String): Boolean {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(nameIdx) else null }.any { it == column }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $type")
        }
        return !exists
    }

    override fun onCreate(db: SQLiteDatabase) {
        // Master tables
        db.execSQL(SQL_CREATE_MD_REGISTRATION)
        db.execSQL(SQL_CREATE_MD_USERS)
        db.execSQL(SQL_CREATE_MD_CATEGORY)
        db.execSQL(SQL_CREATE_MD_UNITS)
        db.execSQL(SQL_CREATE_MD_SHIFTS)
        db.execSQL(SQL_CREATE_MD_RATE_NAME)
        db.execSQL(SQL_CREATE_MD_PRODUCTS)
        db.execSQL(SQL_CREATE_MD_PRODUCT_RATES)
        db.execSQL(SQL_CREATE_MD_CUSTOMERS)
        db.execSQL(SQL_CREATE_MD_DESCRIPTION)
        db.execSQL(SQL_CREATE_MD_WAITERS)
        db.execSQL(SQL_CREATE_MD_HEADERS)
        db.execSQL(SQL_CREATE_MD_FOOTERS)
        db.execSQL(SQL_CREATE_MD_CAPTIONS)
        db.execSQL(SQL_CREATE_MD_LOGOS)
        db.execSQL(SQL_CREATE_MD_QR)
        db.execSQL(SQL_CREATE_MD_APP_SETTINGS)
        db.execSQL(SQL_CREATE_MD_SUPPLIER)
        db.execSQL(SQL_CREATE_MD_BATCH_STOCK)
        db.execSQL(SQL_CREATE_MD_VERSION)
        db.execSQL(SQL_CREATE_MD_PRINTER)
        seedDefaultPrinters(db)
        db.execSQL("UPDATE ${Tables.MD_PRINTER} SET is_selected = 1")
        addExtraPrinterTypes(db)
        addWifiForKotAndBarcode(db)
        db.execSQL(SQL_CREATE_MD_OPERATING_PRINTER)
        db.execSQL(SQL_CREATE_MD_SECTION)
        db.execSQL(SQL_CREATE_MD_TABLE)
        db.execSQL(SQL_CREATE_MD_TABLE_UNIT)
        db.execSQL(SQL_CREATE_MD_SUBTABLE)
        db.execSQL(SQL_CREATE_TD_ASSIGN_WAITER)
        db.execSQL(SQL_CREATE_TD_RUNNING_ORDER)
        db.execSQL(SQL_CREATE_TD_RUNNING_ORDER_ITEMS)

        // Transaction tables
        db.execSQL(SQL_CREATE_TD_PURCHASE)
        db.execSQL(SQL_CREATE_TD_PURCHASE_RETURN)
        db.execSQL(SQL_CREATE_TD_WRITE_OFF)
        // Before the bill tables: both reference it.
        db.execSQL(SQL_CREATE_TD_BILL_SETTINGS)
        db.execSQL(SQL_CREATE_TD_BILLS)
        db.execSQL(SQL_CREATE_TD_BILL_ITEMS)
        db.execSQL(SQL_CREATE_TD_BILLS_DELETE)
        db.execSQL(SQL_CREATE_TD_BILL_ITEMS_DELETE)
        db.execSQL(SQL_CREATE_TD_PAYMENTS)
        db.execSQL(SQL_CREATE_TD_SALE_RETURNS)
        db.execSQL(SQL_CREATE_TD_RETURN_ITEMS)
        db.execSQL(SQL_CREATE_TD_STOCK_TRANSACTIONS)
        db.execSQL(SQL_CREATE_TD_CUSTOMER_LEDGER)
        db.execSQL(SQL_CREATE_TD_ADVANCE_PAYMENTS)
        db.execSQL(SQL_CREATE_TD_KOT)
        db.execSQL(SQL_CREATE_TD_KOT_ITEMS)
        db.execSQL(SQL_CREATE_TD_BILL_PRINTS)

        createIndexes(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // cumulative migrations to preserve data.
        if (oldVersion < 2) migrateV2AllowCardBillType(db)
        if (oldVersion < 3) migrateV3ProductGstSlab(db)
        if (oldVersion < 4) migrateV4AllowCreditPaymentMode(db)
        if (oldVersion < 5) migrateV5RecordBalanceDue(db)
        if (oldVersion < 6) migrateV6AddPrinterTable(db)
        if (oldVersion < 7) migrateV7AddPrinterIp(db)
        if (oldVersion < 8) migrateV8ImportSavedPrinterIp(db)
        if (oldVersion < 9) migrateV9AddPaperWidth(db)
        if (oldVersion < 10) migrateV10AddPrinterTypes(db)
        if (oldVersion < 11) migrateV11AddOperatingPrinterTable(db)
        if (oldVersion < 12) migrateV12AddOperatingPrinterDefaultFlag(db)
        if (oldVersion < 13) migrateV13AddOperatingPrinterPaperWidth(db)
        if (oldVersion < 14) {
            // Ensure md_printer exists before adding column in v7 if we jumped directly from < 6 to 14
            db.execSQL(SQL_CREATE_MD_PRINTER)
            addColumnIfMissing(db, Tables.MD_APP_SETTINGS, "device_id", "TEXT")
        }
        if (oldVersion < 17) {
            db.execSQL(SQL_CREATE_TD_BILLS_DELETE)
            db.execSQL(SQL_CREATE_TD_BILL_ITEMS_DELETE)
        }
        if (oldVersion < 18) {
            addColumnIfMissing(db, Tables.MD_CHARGES, "charge_type", "TEXT DEFAULT 'PERCENTAGE'")
        }
        if (oldVersion < 19) {
            addColumnIfMissing(db, Tables.MD_CHARGES, "applicability", "TEXT DEFAULT 'BOTH'")
        }
        if (oldVersion < 20) {
            // Parcel Charge lives in the same table as Extra Charges, told apart by
            // this flag - see ChargeDao.Kind. Every existing row predates the
            // feature and is an extra charge.
            addColumnIfMissing(db, Tables.MD_CHARGES, "charge_kind", "TEXT DEFAULT 'EXTRA'")
        }
        if (oldVersion < 21) migrateV21AllowSplitBillType(db)
        if (oldVersion < 22) migrateV22RenameOthersPrinterToBarcode(db)
        if (oldVersion < 23) migrateV23ExtractBillSettings(db)
        if (oldVersion < 24) addWifiForKotAndBarcode(db)
        // gst_rate is dropped in onOpen via a portable table rebuild (see
        // dropProductGstRateIfPresent), which works on every SQLite version.
    }

    /**
     * A database left behind by a NEWER build of the app than the one now installed.
     *
     * ## Why this exists at all
     *
     * SQLiteOpenHelper's own answer is to throw `SQLiteException: Can't downgrade
     * database from version N to M`, and because everything in this app reads the
     * database, that throw lands on whatever touched it first - which is the Login
     * button. The till then cannot be signed into at all. Not a screen broken: the
     * shop shut.
     *
     * It is not a hypothetical. It happens whenever a build is rolled back - a feature
     * pulled before release, a tester moved back to the last good APK, a device given
     * an older version than the one it was set up with. The data is the shop's and is
     * perfectly readable; the only thing wrong is a number.
     *
     * ## Why accepting it is safe HERE
     *
     * Every migration in [onUpgrade] only ever ADDS - a column, a table, a wider CHECK
     * constraint, a renamed lookup value. None drops a column or narrows a type. So a
     * database written by a later build is a superset of what this build expects: the
     * extra columns sit there unread, and everything this build looks for is present.
     *
     * [onOpen] then tops up anything genuinely missing through `addColumnIfMissing`,
     * which is how this schema has always healed itself.
     *
     * Android stamps the version down to [DATABASE_VERSION] after this returns, so a
     * device that later takes the newer build again simply replays that build's own
     * migrations. Those are written to be safe to re-run - see the ones above, which
     * check for what they are about to add.
     *
     * ## What it deliberately does NOT do
     *
     * Wipe and recreate. That is the other common answer to a downgrade and it would
     * destroy a shop's bills, customers and stock to fix a version number - the one
     * outcome worse than the crash it replaces.
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        android.util.Log.w(
            "DatabaseHelper",
            "Database is from a newer build (v$oldVersion) than this one (v$newVersion); " +
                "opening it as it is. Its extra columns are simply not read."
        )
    }

    /**
     * v6: adds the md_printer lookup, mapping each print purpose (BILL/KOT/OTHERS)
     * to its connection type. Created and seeded here for existing databases; fresh
     * installs get the same from onCreate.
     */
    private fun migrateV6AddPrinterTable(db: SQLiteDatabase) {
        db.execSQL(SQL_CREATE_MD_PRINTER)
        seedDefaultPrinters(db)
    }

    /** v7: holds each printer's saved address (WIFI/LAN IP). Null until configured. */
    private fun migrateV7AddPrinterIp(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE ${Tables.MD_PRINTER} ADD COLUMN printer_ip TEXT")
    }

    /**
     * v8: brings the WiFi printer address saved by the old settings flow
     * (md_app_settings.printer_wifi_ip) into md_printer, against the BILL slot - the
     * purpose that printer was used for. Only fills an empty slot, so an address
     * already set through the new Printer Settings screen is left untouched.
     */
    private fun migrateV8ImportSavedPrinterIp(db: SQLiteDatabase) {
        val savedIp = db.query(
            Tables.MD_APP_SETTINGS, arrayOf("setting_value"),
            "setting_name = ?", arrayOf("printer_wifi_ip"), null, null, "id DESC", "1"
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

        if (savedIp.isNullOrBlank()) return

        db.execSQL(
            "UPDATE ${Tables.MD_PRINTER} SET printer_ip = ? " +
                "WHERE printer_purpose = 'BILL' AND (printer_ip IS NULL OR printer_ip = '')",
            arrayOf(savedIp)
        )
    }

    /**
     * v9: adds paper_mm (58 or 80) to md_printer and brings across the paper width
     * saved by the old settings flow (md_app_settings.printer_paper_width_mm) for the
     * BILL slot. Only fills an empty value.
     */
    private fun migrateV9AddPaperWidth(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE ${Tables.MD_PRINTER} ADD COLUMN paper_mm INTEGER")

        val savedPaper = db.query(
            Tables.MD_APP_SETTINGS, arrayOf("setting_value"),
            "setting_name = ?", arrayOf("printer_paper_width_mm"), null, null, "id DESC", "1"
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }?.toIntOrNull()

        if (savedPaper != null) {
            db.execSQL(
                "UPDATE ${Tables.MD_PRINTER} SET paper_mm = ? " +
                    "WHERE printer_purpose = 'BILL' AND paper_mm IS NULL",
                arrayOf(savedPaper.toString())
            )
        }
    }

    /**
     * v10: each purpose can now be connected several ways. Adds is_selected (the
     * connection currently chosen for a purpose), normalises the old 'BT' label to
     * 'BLUETOOTH', keeps whatever single row each purpose already had as its selected
     * choice, and adds BLUETOOTH and USB options alongside it.
     */
    private fun migrateV10AddPrinterTypes(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE ${Tables.MD_PRINTER} ADD COLUMN is_selected INTEGER DEFAULT 0")
        db.execSQL("UPDATE ${Tables.MD_PRINTER} SET printer_type = 'BLUETOOTH' WHERE printer_type = 'BT'")
        // The rows already present are the one-per-purpose choices - keep them selected.
        db.execSQL("UPDATE ${Tables.MD_PRINTER} SET is_selected = 1")
        addExtraPrinterTypes(db)
    }

    /** v11: adds md_operating_printer. */
    private fun migrateV11AddOperatingPrinterTable(db: SQLiteDatabase) {
        db.execSQL(SQL_CREATE_MD_OPERATING_PRINTER)
    }

    /** v12: adds default_flag to md_operating_printer, marking the default printer. */
    private fun migrateV12AddOperatingPrinterDefaultFlag(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE ${Tables.MD_OPERATING_PRINTER} ADD COLUMN default_flag INTEGER DEFAULT 0")
    }

    /**
     * v13: adds paper_mm to md_operating_printer - 58 (2 inch) or 80 (3 inch) -
     * so each named printer carries its own paper width instead of borrowing
     * whatever md_printer's connection row happens to have.
     */
    private fun migrateV13AddOperatingPrinterPaperWidth(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE ${Tables.MD_OPERATING_PRINTER} ADD COLUMN paper_mm INTEGER DEFAULT 80")
    }

    /** Ensures every purpose has a BLUETOOTH and a USB option (unselected). */
    private fun addExtraPrinterTypes(db: SQLiteDatabase) {
        for (purpose in listOf("BILL", "KOT", "BARCODE")) {
            for (type in listOf("BLUETOOTH", "USB")) {
                db.execSQL(
                    "INSERT INTO ${Tables.MD_PRINTER} (printer_purpose, printer_type, is_selected) " +
                        "SELECT ?, ?, 0 WHERE NOT EXISTS (" +
                        "SELECT 1 FROM ${Tables.MD_PRINTER} WHERE printer_purpose = ? AND printer_type = ?)",
                    arrayOf(purpose, type, purpose, type)
                )
            }
        }
    }

    /**
     * v24: KOT and BARCODE printers can also be connected over WIFI (unselected).
     * BILL already has WIFI; it is left alone. Idempotent - it adds only missing rows.
     */
    private fun addWifiForKotAndBarcode(db: SQLiteDatabase) {
        for (purpose in listOf("KOT", "BARCODE")) {
            db.execSQL(
                "INSERT INTO ${Tables.MD_PRINTER} (printer_purpose, printer_type, is_selected) " +
                    "SELECT ?, 'WIFI', 0 WHERE NOT EXISTS (" +
                    "SELECT 1 FROM ${Tables.MD_PRINTER} WHERE printer_purpose = ? AND printer_type = 'WIFI')",
                arrayOf(purpose, purpose)
            )
        }
    }

    /**
     * Empties [Tables.MD_APP_SETTINGS] - every setting on the till, for every store.
     *
     * Only ever called on the way to writing the defaults back
     * ([com.example.synergic_pos_offline.utils.DefaultSettings.restore]), which is
     * why it takes no store id: a key written before the till was registered carries
     * a null store and would survive a scoped delete, then sit alongside the row the
     * restore inserts against the real store and be read back at random.
     */
    fun clearAppSettings() {
        writableDatabase.delete(Tables.MD_APP_SETTINGS, null, null)
    }

    /**
     * Puts the printers back to how a newly installed app has them.
     *
     * Both tables, because they are one setup: [Tables.MD_OPERATING_PRINTER] holds
     * the shop's named printers and each points at a connection row in
     * [Tables.MD_PRINTER], so rebuilding the connections while leaving the named
     * printers behind would leave every one of them pointing at a row that no longer
     * exists. They go together and are set up again together.
     *
     * The rebuilt state is exactly what [onCreate] lays down: WIFI for BILL, LAN for
     * KOT and OTHERS, each with no address and no paper width, plus the unselected
     * Bluetooth and USB alternatives.
     */
    fun resetPrintersToDefaults() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(Tables.MD_OPERATING_PRINTER, null, null)
            db.delete(Tables.MD_PRINTER, null, null)
            seedDefaultPrinters(db)
            db.execSQL("UPDATE ${Tables.MD_PRINTER} SET is_selected = 1")
            addExtraPrinterTypes(db)
            addWifiForKotAndBarcode(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** The default purpose-to-type printer rows. Idempotent via the sl_no primary key. */
    private fun seedDefaultPrinters(db: SQLiteDatabase) {
        db.execSQL(
            """
            INSERT OR IGNORE INTO ${Tables.MD_PRINTER} (sl_no, printer_purpose, printer_type)
            VALUES (1, 'BILL', 'WIFI'), (2, 'KOT', 'LAN'), (3, 'BARCODE', 'LAN')
            """.trimIndent()
        )
    }

    /**
     * Records what is still owed on a bill, so it can be chased later.
     *
     * Adds a PARTIAL payment status - previously a customer who paid some of a
     * credit bill was indistinguishable from one who paid none - and a
     * `balance_amount` holding the shortfall on each bill. Outstanding bills are
     * then written into td_customer_ledger as DEBIT entries with a running balance,
     * and each customer's `balance_amount` is set to what they owe in total.
     *
     * This also re-runs the payment_status repair from v4. That statement was added
     * to [migrateV4AllowCreditPaymentMode] after v4 had already been applied, so any
     * database that upgraded in between never saw it.
     */
    private fun migrateV5RecordBalanceDue(db: SQLiteDatabase) {
        // Rebuilt rather than altered: payment_status gains a value, and a CHECK
        // cannot be changed in place. Relies on foreign keys being off for the
        // upgrade (see [onConfigure]) - td_customer_ledger references td_payments.
        db.execSQL(
            """
            CREATE TABLE td_payments_v5 (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                receipt_no INTEGER,
                bill_id INTEGER,
                payment_mode TEXT CHECK(payment_mode IN ('CASH','UPI','CARD','CHEQUE','ONLINE','CREDIT')),
                amount_paid REAL DEFAULT 0,
                change_amount REAL DEFAULT 0,
                upi_transaction_id TEXT,
                card_last_four TEXT,
                cheque_number TEXT,
                payment_status TEXT CHECK(payment_status IN ('PENDING','PARTIAL','COMPLETED','FAILED')) DEFAULT 'PENDING',
                balance_amount REAL DEFAULT 0,
                payment_date TEXT,
                cust_name TEXT,
                cust_gstin TEXT,
                cust_phone TEXT,
                cust_id INTEGER,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(cust_id) REFERENCES md_customers(id)
            )
            """
        )
        // balance_amount is new, so the columns are listed rather than SELECT *.
        db.execSQL(
            """
            INSERT INTO td_payments_v5 (
                id, receipt_no, bill_id, payment_mode, amount_paid, change_amount,
                upi_transaction_id, card_last_four, cheque_number, payment_status,
                payment_date, cust_name, cust_gstin, cust_phone, cust_id,
                created_at, created_by, modified_by
            )
            SELECT id, receipt_no, bill_id, payment_mode, amount_paid, change_amount,
                   upi_transaction_id, card_last_four, cheque_number, payment_status,
                   payment_date, cust_name, cust_gstin, cust_phone, cust_id,
                   created_at, created_by, modified_by
            FROM ${Tables.TD_PAYMENTS}
            """.trimIndent()
        )
        db.execSQL("DROP TABLE ${Tables.TD_PAYMENTS}")
        db.execSQL("ALTER TABLE td_payments_v5 RENAME TO ${Tables.TD_PAYMENTS}")

        // What each bill still owes. Change is not deducted: the customer handing
        // over more than the total settles it in full.
        db.execSQL(
            """
            UPDATE ${Tables.TD_PAYMENTS} SET balance_amount = MAX(
                COALESCE((SELECT b.net_amount FROM ${Tables.TD_BILLS} b
                          WHERE b.receipt_no = ${Tables.TD_PAYMENTS}.bill_id), 0)
                - amount_paid, 0)
            """.trimIndent()
        )

        // Restate the status from what was actually collected.
        db.execSQL(
            """
            UPDATE ${Tables.TD_PAYMENTS} SET payment_status = CASE
                WHEN balance_amount <= 0.001 THEN 'COMPLETED'
                WHEN amount_paid > 0.001     THEN 'PARTIAL'
                ELSE 'PENDING'
            END
            WHERE payment_status <> 'FAILED'
            """.trimIndent()
        )

        // Ledger the outstanding bills so they can be recovered. The running balance
        // is summed per customer up to each bill; a correlated subquery rather than a
        // window function, which SQLite only gained after this app's minimum API.
        db.execSQL(
            """
            INSERT INTO ${Tables.TD_CUSTOMER_LEDGER} (
                customer_id, bill_id, payment_id, transaction_type, amount, balance,
                transaction_date, created_by
            )
            SELECT b.customer_id, b.receipt_no, p.id, 'DEBIT', p.balance_amount,
                   (SELECT SUM(p2.balance_amount)
                      FROM ${Tables.TD_PAYMENTS} p2
                      JOIN ${Tables.TD_BILLS} b2 ON b2.receipt_no = p2.bill_id
                     WHERE b2.customer_id = b.customer_id
                       AND b2.receipt_no <= b.receipt_no
                       AND p2.balance_amount > 0.001),
                   COALESCE(b.bill_date_time, b.bill_date),
                   'MIGRATION'
            FROM ${Tables.TD_BILLS} b
            JOIN ${Tables.TD_PAYMENTS} p ON p.bill_id = b.receipt_no
            WHERE b.customer_id IS NOT NULL
              AND p.balance_amount > 0.001
              AND NOT EXISTS (
                  SELECT 1 FROM ${Tables.TD_CUSTOMER_LEDGER} l WHERE l.bill_id = b.receipt_no
              )
            """.trimIndent()
        )

        // And what each customer owes in total.
        db.execSQL(
            """
            UPDATE ${Tables.MD_CUSTOMERS} SET balance_amount = COALESCE((
                SELECT SUM(p.balance_amount)
                FROM ${Tables.TD_PAYMENTS} p
                JOIN ${Tables.TD_BILLS} b ON b.receipt_no = p.bill_id
                WHERE b.customer_id = ${Tables.MD_CUSTOMERS}.id
                  AND p.balance_amount > 0.001
            ), 0)
            """.trimIndent()
        )
        createIndexes(db)   // the old table's indexes went with it
    }

    /**
     * Adds 'CREDIT' to the `payment_mode` CHECK, and repairs the payment rows that
     * were written before credit could be recorded honestly.
     *
     * Two corrections, both reading from figures already stored on the bill rather
     * than guessing: a credit sale had nowhere legal to record itself so it was
     * written as CASH, and every payment was stamped COMPLETED even when nothing
     * was collected.
     */
    private fun migrateV4AllowCreditPaymentMode(db: SQLiteDatabase) {
        // Same rebuild as v2: a CHECK cannot be altered in place. Relies on foreign
        // keys being off for the upgrade (see [onConfigure]) - td_customer_ledger
        // references td_payments, so the old table cannot be dropped with them on.
        db.execSQL(
            """
            CREATE TABLE td_payments_v4 (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                receipt_no INTEGER,
                bill_id INTEGER,
                payment_mode TEXT CHECK(payment_mode IN ('CASH','UPI','CARD','CHEQUE','ONLINE','CREDIT')),
                amount_paid REAL DEFAULT 0,
                change_amount REAL DEFAULT 0,
                upi_transaction_id TEXT,
                card_last_four TEXT,
                cheque_number TEXT,
                payment_status TEXT CHECK(payment_status IN ('PENDING','COMPLETED','FAILED')) DEFAULT 'PENDING',
                payment_date TEXT,
                cust_name TEXT,
                cust_gstin TEXT,
                cust_phone TEXT,
                cust_id INTEGER,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(cust_id) REFERENCES md_customers(id)
            )
            """
        )
        db.execSQL("INSERT INTO td_payments_v4 SELECT * FROM ${Tables.TD_PAYMENTS}")
        db.execSQL("DROP TABLE ${Tables.TD_PAYMENTS}")
        db.execSQL("ALTER TABLE td_payments_v4 RENAME TO ${Tables.TD_PAYMENTS}")

        // Re-label the credit sales that had to masquerade as cash.
        db.execSQL(
            """
            UPDATE ${Tables.TD_PAYMENTS} SET payment_mode = 'CREDIT'
            WHERE payment_mode = 'CASH' AND bill_id IN (
                SELECT receipt_no FROM ${Tables.TD_BILLS} WHERE bill_type = 'CREDIT'
            )
            """.trimIndent()
        )

        // Every payment used to be stamped COMPLETED regardless of what was taken.
        // Anything that does not cover its bill is money still owed, not settled.
        db.execSQL(
            """
            UPDATE ${Tables.TD_PAYMENTS} SET payment_status = 'PENDING'
            WHERE payment_status = 'COMPLETED' AND amount_paid + 0.001 < (
                SELECT b.net_amount FROM ${Tables.TD_BILLS} b
                WHERE b.receipt_no = ${Tables.TD_PAYMENTS}.bill_id
            )
            """.trimIndent()
        )
        createIndexes(db)   // the old table's indexes went with it
    }

    /**
     * Gives md_products a single `gst_rate` holding the slab the product is taxed
     * at, from which CGST and SGST are each derived as half.
     *
     * Adding a column is an in-place change, so unlike [migrateV2AllowCardBillType]
     * this needs no table rebuild. Existing products are back-filled from the rates
     * already captured against them, but only where CGST+SGST lands on a legal slab
     * - anything else would be rejected by the new CHECK, so it starts at 0 and has
     * to be set deliberately.
     */
    private fun migrateV3ProductGstSlab(db: SQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE ${Tables.MD_PRODUCTS} ADD COLUMN gst_rate REAL DEFAULT 0 " +
                "CHECK(gst_rate IN ($GST_SLABS_SQL))"
        )
        db.execSQL(
            """
            UPDATE ${Tables.MD_PRODUCTS} SET gst_rate = COALESCE((
                SELECT r.cgst_rate + r.sgst_rate
                FROM ${Tables.MD_PRODUCT_RATES} r
                WHERE r.product_id = ${Tables.MD_PRODUCTS}.id
                  AND (r.cgst_rate + r.sgst_rate) IN ($GST_SLABS_SQL)
                LIMIT 1
            ), 0)
            """.trimIndent()
        )
    }

    /**
     * Adds 'CARD' to the `bill_type` CHECK constraint. SQLite cannot alter a CHECK
     * in place, so the table is rebuilt and the rows copied across.
     *
     * The DDL below is deliberately a frozen copy of the v2 schema rather than a
     * reference to [SQL_CREATE_TD_BILLS] - a migration has to keep describing the
     * shape the table had at *this* version, even after the live schema moves on.
     */
    private fun migrateV2AllowCardBillType(db: SQLiteDatabase) {
        // Relies on foreign keys being off for the upgrade (see [onConfigure]):
        // dropping the old parent would otherwise fail against the child rows in
        // td_bill_items / td_payments.
        db.execSQL(
            """
            CREATE TABLE td_bills_v2 (
                receipt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','VOID')),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(operator_id) REFERENCES md_users(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
            """
        )
        // v1 and v2 have identical columns in identical order - only the CHECK moved.
        db.execSQL("INSERT INTO td_bills_v2 SELECT * FROM td_bills")
        db.execSQL("DROP TABLE td_bills")
        db.execSQL("ALTER TABLE td_bills_v2 RENAME TO td_bills")
        createIndexes(db)   // the old table's indexes went with it
    }

    /**
     * v21: adds 'CASH SPLIT' to the `bill_type` CHECK on td_bills and its delete mirror.
     *
     * The name keeps CASH in it deliberately. A part payment at these counters always
     * has cash in it - it is the notes in the customer's hand plus the rest from their
     * phone - so the bill IS a cash sale, of a particular kind, and a bare "SPLIT" threw
     * away the one word anybody scanning the column is looking for. "CASH SPLIT" says
     * both: money came into the drawer, and it was not all of it.
     *
     * A bill settled ₹100 in cash and ₹50 over UPI was being stored as `bill_type =
     * 'CASH'` - whichever part the operator had entered first - so the bills table
     * called a part-paid sale a cash sale. The division itself has always been in
     * td_payments, a row per mode; what was wrong is that nothing on the bill said to
     * look there, and every reader that takes bill_type at face value was told a cash
     * sale had happened.
     *
     * Both tables are done together. td_bills_delete is a mirror of td_bills and
     * carries the same constraint, so leaving it behind would mean a split bill could
     * be written but never deleted - the copy into the mirror would fail the CHECK.
     *
     * EXISTING SPLITS ARE REPAIRED, and that is a restatement rather than a guess. A
     * bill carrying more than one payment row was settled more than one way - there is
     * no other way for a second row to exist - so calling it CASH was already wrong on
     * the books, and the rows themselves say so. Only bills that are NOT voided and
     * NOT on account are touched: a VOID or CREDIT bill means something about the sale
     * rather than about how the money came in, and neither is a split.
     *
     * A bill with one payment row is left exactly as it is.
     */
    /**
     * v22: renames the third printer purpose from OTHERS to BARCODE.
     *
     * "OTHERS" was a spare slot with nothing pointed at it. It has a job now - it is the
     * label printer, the TSC the Barcode screen sends TSPL to - and a shop setting one
     * up was being asked to work out that the label printer is the one called "other".
     *
     * Renamed in the table rather than relabelled on screen, so there is one name for
     * it everywhere: the dropdown, the saved row and the code that looks it up all say
     * BARCODE. Any row the shop already configured under OTHERS keeps its address and
     * its connection type and simply answers to the new name.
     */
    /**
     * Moves `td_bills.settings_snapshot` out into [Tables.TD_BILL_SETTINGS] and leaves a
     * `settings_id` behind in its place.
     *
     * ## The order matters
     *
     * The snapshots have to be READ and mapped before the rebuild drops the column they
     * live in. So: make the table, add the id columns, backfill, and only then rebuild
     * the two bill tables into their new shape.
     *
     * ## The JSON is parsed here rather than by BillSettingsSnapshot
     *
     * Deliberately, and for the reason the frozen `SQL_CREATE_*_V21` constants exist: a
     * migration describes a database as it was on the day it was written. Calling into
     * app code would tie this to whatever that code becomes later - add a field to the
     * snapshot in a year and this migration, running against a database saved before that
     * field existed, would start behaving differently. What is inlined below cannot
     * change under it.
     *
     * A row whose JSON will not parse - or was never written, on a bill older than the
     * snapshot itself - keeps a NULL `settings_id`. That is the case the renderer has
     * always had to handle, and it renders as it did before.
     */
    private fun migrateV23ExtractBillSettings(db: SQLiteDatabase) {
        db.execSQL(SQL_CREATE_TD_BILL_SETTINGS)
        addColumnIfMissing(db, Tables.TD_BILLS, "settings_id", "INTEGER")
        addColumnIfMissing(db, Tables.TD_BILLS_DELETE, "settings_id", "INTEGER")

        // Both tables, and only the snapshots that actually differ: a shop's whole
        // history is usually a handful of distinct combinations.
        listOf(Tables.TD_BILLS, Tables.TD_BILLS_DELETE).forEach { table ->
            if (!columnExists(db, table, "settings_snapshot")) return@forEach
            val snapshots = mutableListOf<String>()
            db.rawQuery(
                "SELECT DISTINCT settings_snapshot FROM $table " +
                    "WHERE settings_snapshot IS NOT NULL AND TRIM(settings_snapshot) <> ''",
                null
            ).use { c -> while (c.moveToNext()) c.getString(0)?.let { snapshots.add(it) } }

            snapshots.forEach { json ->
                val id = billSettingsIdForJson(db, json) ?: return@forEach
                db.execSQL(
                    "UPDATE $table SET settings_id = ? WHERE settings_snapshot = ?",
                    arrayOf<Any>(id, json)
                )
            }
        }

        // Now the column can go. Relies on foreign keys being off for the upgrade (see
        // onConfigure): td_bill_items and td_payments reference td_bills.
        rebuildPreservingColumns(db, Tables.TD_BILLS, "td_bills_v23", SQL_CREATE_TD_BILLS_V23)
        rebuildPreservingColumns(
            db, Tables.TD_BILLS_DELETE, "td_bills_delete_v23", SQL_CREATE_TD_BILLS_DELETE_V23
        )
        createIndexes(db)   // the old tables' indexes went with them
    }

    /**
     * The id of the [Tables.TD_BILL_SETTINGS] row matching [json], inserting one if this
     * combination has not been seen before. Null if [json] is not readable.
     *
     * INSERT OR IGNORE then SELECT, rather than checking first: the UNIQUE constraint
     * across every column is what decides whether this is a new combination, so letting
     * it decide is both shorter and free of the gap between a check and an insert.
     */
    private fun billSettingsIdForJson(db: SQLiteDatabase, json: String): Long? {
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        // EVERY DEFAULT BELOW MIRRORS BillSettingsSnapshot.parse EXACTLY.
        //
        // They are not "false unless stated": a field an older bill never wrote falls
        // back to whatever was true before that field existed, and three of them fall
        // back to ON. Get one wrong and the bill still migrates, still reprints, and
        // quietly reprints DIFFERENTLY from the day it was sold - which is the one thing
        // a snapshot exists to prevent. Read them together with parse() if either moves.
        val values = arrayOf<Any>(
            if (o.optBoolean("hsnCode")) 1 else 0,
            // Bills made before this was a choice were all numbered.
            if (o.optBoolean("productSerialNumber", true)) 1 else 0,
            // ...and all printed with the time beside the date.
            if (o.optBoolean("timeOnBill", true)) 1 else 0,
            o.optString("customerDetails", "ONLY_MOBILE").ifBlank { "ONLY_MOBILE" },
            if (o.optBoolean("customerAddressPrinting")) 1 else 0,
            o.optString("totalAmountFontSize", "REGULAR").ifBlank { "REGULAR" },
            if (o.optBoolean("roundOff")) 1 else 0,
            if (o.optBoolean("amountInWords")) 1 else 0,
            // An older bill carries no "taxEnabled" - only "taxRegime" (GST/VAT/NONE).
            if (taxEnabledIn(o)) 1 else 0,
            if (o.optBoolean("discountPreTax", true)) 1 else 0,
            if (o.optBoolean("inclusive", false)) 1 else 0,
            // Item-wise, matching TaxSettingsDao's own default - the choice most likely
            // to have been active before this field existed to record it.
            if (o.optBoolean("itemwiseDiscount", true)) 1 else 0
        )
        val columns = "hsn_code, product_serial_number, time_on_bill, customer_details, " +
            "customer_address_printing, total_amount_font_size, round_off, amount_in_words, " +
            "tax_enabled, discount_pre_tax, inclusive, itemwise_discount"
        db.execSQL(
            "INSERT OR IGNORE INTO ${Tables.TD_BILL_SETTINGS} ($columns) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            values
        )
        val where = columns.split(", ").joinToString(" AND ") { "$it = ?" }
        return db.rawQuery(
            "SELECT id FROM ${Tables.TD_BILL_SETTINGS} WHERE $where LIMIT 1",
            values.map { it.toString() }.toTypedArray()
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    }

    /**
     * Whether tax was on for the bill whose snapshot is [o] - the same reading
     * `BillSettingsSnapshot.parse` makes.
     *
     * New bills write `taxEnabled` outright. One written before that field existed has
     * only `taxRegime`, where NONE means off and anything else means on; and a bill with
     * neither predates the whole question, when tax was always on.
     */
    private fun taxEnabledIn(o: org.json.JSONObject): Boolean {
        if (o.has("taxEnabled")) return o.optBoolean("taxEnabled", true)
        val regime = runCatching { o.getString("taxRegime") }.getOrNull() ?: return true
        return !regime.equals("NONE", ignoreCase = true)
    }

    private fun migrateV22RenameOthersPrinterToBarcode(db: SQLiteDatabase) {
        db.execSQL(
            "UPDATE ${Tables.MD_PRINTER} SET printer_purpose = 'BARCODE' " +
                "WHERE UPPER(TRIM(printer_purpose)) = 'OTHERS'"
        )
    }

    private fun migrateV21AllowSplitBillType(db: SQLiteDatabase) {
        // Relies on foreign keys being off for the upgrade (see [onConfigure]):
        // td_bill_items and td_payments reference td_bills.
        rebuildPreservingColumns(db, Tables.TD_BILLS, "td_bills_v21", SQL_CREATE_TD_BILLS_V21)
        rebuildPreservingColumns(
            db, Tables.TD_BILLS_DELETE, "td_bills_delete_v21", SQL_CREATE_TD_BILLS_DELETE_V21
        )
        createIndexes(db)   // the old tables' indexes went with them

        // Run AFTER the rebuild, because until then the CHECK would refuse the word.
        db.execSQL(
            """
            UPDATE ${Tables.TD_BILLS} SET bill_type = 'CASH SPLIT'
            WHERE bill_type NOT IN ('VOID', 'CREDIT')
              AND (SELECT COUNT(*) FROM ${Tables.TD_PAYMENTS} p
                    WHERE p.bill_id = ${Tables.TD_BILLS}.receipt_no
                      AND p.payment_mode IS NOT NULL) > 1
            """.trimIndent()
        )
    }

    /**
     * Rebuilds [table] under [newDdl] and copies the rows across, carrying over every
     * column the two shapes have in common.
     *
     * The columns are INTERSECTED at run time rather than listed in the migration,
     * because td_bills does not have one fixed shape to list: [onOpen] tops it up with
     * `addColumnIfMissing` for a dozen columns added over the app's life, and onOpen
     * runs AFTER onUpgrade. So the table this migration finds on any given device has
     * whatever subset that device's history left it with, in whatever order, and both
     * `SELECT *` and a hard-coded column list would fail on some of them - the first on
     * order, the second on a column that is not there yet.
     *
     * Anything the old table is missing is simply left at its default in the new one,
     * and onOpen adds back anything the new shape does not yet declare.
     */
    private fun rebuildPreservingColumns(
        db: SQLiteDatabase, table: String, tempName: String, newDdl: String
    ) {
        db.execSQL(newDdl)
        val old = columnsOf(db, table)
        // Ordered by the NEW table's own declaration, so the INSERT and the SELECT
        // cannot drift apart.
        val shared = columnsOf(db, tempName).filter { it in old }
        if (shared.isNotEmpty()) {
            val cols = shared.joinToString(", ")
            db.execSQL("INSERT INTO $tempName ($cols) SELECT $cols FROM $table")
        }
        db.execSQL("DROP TABLE $table")
        db.execSQL("ALTER TABLE $tempName RENAME TO $table")
    }

    /** The column names on [table], in declaration order. */
    private fun columnsOf(db: SQLiteDatabase, table: String): List<String> =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(nameIdx) else null }.toList()
        }

    private fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_md_products_category ON md_products(category_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_md_products_store ON md_products(store_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_md_product_rates_product ON md_product_rates(product_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_md_batch_stock_product ON md_batch_stock(product_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_purchase_product ON td_purchase(product_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_purchase_supplier ON td_purchase(supp_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_bills_store_outlet ON td_bills(store_id, outlet_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_bills_customer ON td_bills(customer_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_bill_items_bill ON td_bill_items(bill_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_bill_items_product ON td_bill_items(product_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_payments_bill ON td_payments(bill_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_stock_transactions_product ON td_stock_transactions(product_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_customer_ledger_customer ON td_customer_ledger(customer_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_kot_bill ON td_kot(bill_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_td_kot_items_kot ON td_kot_items(kot_id)")
        createBillLookupIndexes(db)
    }

    /**
     * The indexes a long bill book needs to stay quick: Bill History pages through
     * td_bills by date, the next bill number is a MAX(bill_seq_no) in the reset
     * period, and every history row asks whether a return was taken against it.
     * Without these each of those is a scan of every bill ever written - fine at a
     * few thousand, seconds at a lakh.
     *
     * Also run from [onOpen], so a database created before they existed gets them
     * too; IF NOT EXISTS makes that a no-op on every open after the first. One at a
     * time and each allowed to fail, so a table an older schema lacks costs only
     * its own index.
     */
    private fun createBillLookupIndexes(db: SQLiteDatabase) {
        listOf(
            "CREATE INDEX IF NOT EXISTS idx_td_bills_date_seq ON td_bills(bill_date, bill_seq_no)",
            "CREATE INDEX IF NOT EXISTS idx_td_bills_seq ON td_bills(bill_seq_no)",
            // The next take-away token is the highest token in the reset period - a
            // range on bill_date reading table_number. Covering both lets that be read
            // from this index alone, never the bill rows; see TokenNumberDao. Without it
            // a month of a busy counter was every bill row read on each Take Away tap.
            "CREATE INDEX IF NOT EXISTS idx_td_bills_date_table ON td_bills(bill_date, table_number)",
            "CREATE INDEX IF NOT EXISTS idx_td_bills_delete_date ON td_bills_delete(bill_date)",
            "CREATE INDEX IF NOT EXISTS idx_td_bill_items_delete_bill ON td_bill_items_delete(bill_id)",
            "CREATE INDEX IF NOT EXISTS idx_td_sale_returns_original ON td_sale_returns(original_bill_id)",
            "CREATE INDEX IF NOT EXISTS idx_td_sale_returns_date_seq ON td_sale_returns(return_date, bill_seq_no)",
            // Every item put on a table's order looks up that order's lines and its OPEN
            // KOT. Unindexed, both were a scan of every KOT ever cut on each tap - the
            // add got slower with every bill in the book.
            "CREATE INDEX IF NOT EXISTS idx_td_running_order_items_order ON td_running_order_items(running_order_id)",
            "CREATE INDEX IF NOT EXISTS idx_td_kot_running_order ON td_kot(running_order_id, status)"
        ).forEach { sql ->
            runCatching { db.execSQL(sql) }
                .onFailure { android.util.Log.w("DBMigrate", "Index skipped: $sql", it) }
        }
    }

    /**
     * Wipes the mode-specific business data when the app switches Grocery ↔ Restaurant:
     * the product/category masters, the units and rate names those products used,
     * restaurant masters (section/table/waiter), and all sales transactions (bills,
     * KOTs, payments, returns, running orders), and the stock, purchases and
     * write-offs that belonged to those products. Registration, users, customers and
     * settings are left intact. Children are cleared before parents.
     *
     * ## All or nothing
     *
     * Each delete used to be allowed to fail on its own, inside a transaction that was
     * then committed anyway. With foreign keys on, a delete fails whenever anything
     * still points at the rows - and several did: bills went before the KOTs that name
     * them, and products before their stock batches, stock movements and purchases,
     * none of which were cleared at all. So the switch "worked" while leaving the old
     * mode's bills, waiters, categories and every product behind, with their rates,
     * units and rate names gone from under them - a catalogue the new mode could not
     * price, which is what took the sale screen down after the switch.
     *
     * Now the order is right, and the first failure throws and rolls the whole erase
     * back: the till is either fully switched or exactly as it was.
     *
     * Slow on a long book - a year of bills is a lot of rows - so it is run off the
     * main thread, and [onProgress] is told 0-100 as each table goes.
     */
    fun eraseBusinessDataForModeChange(onProgress: (Int) -> Unit = {}) {
        val db = writableDatabase
        val order = listOf(
            // The sale and everything hanging off it.
            Tables.TD_PAYMENTS, Tables.TD_BILL_PRINTS,
            Tables.TD_RETURN_ITEMS, Tables.TD_SALE_RETURNS,
            Tables.TD_KOT_ITEMS, Tables.TD_KOT,
            Tables.TD_BILL_ITEMS, Tables.TD_BILLS,
            Tables.TD_BILL_ITEMS_DELETE, Tables.TD_BILLS_DELETE,
            Tables.TD_RUNNING_ORDER_ITEMS, Tables.TD_RUNNING_ORDER,
            Tables.TD_ASSIGN_WAITER,
            // The products' own stock trail, which goes with the products.
            Tables.TD_STOCK_TRANSACTIONS, Tables.TD_WRITE_OFF,
            Tables.TD_PURCHASE_RETURN, Tables.TD_PURCHASE,
            Tables.MD_BATCH_STOCK, Tables.MD_PRODUCT_NAMES,
            // Product rates reference units and rate names, so those go after it.
            Tables.MD_PRODUCT_RATES, Tables.MD_PRODUCTS, Tables.MD_CATEGORY,
            Tables.MD_UNITS, Tables.MD_RATE_NAME,
            // The floor: sub-tables and units before tables, tables before sections
            // and the waiters they are assigned to.
            Tables.MD_SUBTABLE, Tables.MD_TABLE_UNIT, Tables.MD_TABLE, Tables.MD_SECTION,
            Tables.MD_WAITERS
        )
        val present = HashSet<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
            while (c.moveToNext()) present.add(c.getString(0))
        }
        onProgress(0)
        db.beginTransaction()
        try {
            // A customer's ledger is the customer's, not the mode's: what they owe is
            // still owed after a switch. Its entries are kept with their balances and
            // only let go of the bills and payments being erased.
            if (Tables.TD_CUSTOMER_LEDGER in present) {
                db.execSQL(
                    "UPDATE ${Tables.TD_CUSTOMER_LEDGER} SET bill_id = NULL, payment_id = NULL " +
                        "WHERE bill_id IS NOT NULL OR payment_id IS NOT NULL"
                )
            }
            order.forEachIndexed { i, table ->
                // A table an older schema never had has nothing in it to erase.
                if (table in present) db.delete(table, null, null)
                onProgress(((i + 1) * 100) / order.size)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Table names, in FK-safe creation order. */
    object Tables {
        const val MD_REGISTRATION = "md_registration"
        const val MD_USERS = "md_users"
        const val MD_CATEGORY = "md_category"
        const val MD_UNITS = "md_units"
        const val MD_SHIFTS = "md_shifts"
        const val MD_RATE_NAME = "md_rate_name"
        const val MD_CHARGES = "md_charges"
        const val MD_PRODUCTS = "md_products"
        const val MD_PRODUCT_RATES = "md_product_rates"
        const val MD_CUSTOMERS = "md_customers"
        const val MD_DESCRIPTION = "md_description"
        const val MD_WAITERS = "md_waiters"
        const val MD_HEADERS = "md_headers"
        const val MD_FOOTERS = "md_footers"
        const val MD_CAPTIONS = "md_captions"
        const val MD_LOGOS = "md_logos"
        const val MD_QR = "md_qr"
        const val MD_APP_SETTINGS = "md_app_settings"
        const val MD_SUPPLIER = "md_supplier"
        const val MD_BATCH_STOCK = "md_batch_stock"
        const val MD_VERSION = "md_version"
        const val MD_PRINTER = "md_printer"
        const val MD_OPERATING_PRINTER = "md_operating_printer"
        const val MD_SECTION = "md_section"
        const val MD_TABLE = "md_table"
        const val MD_TABLE_UNIT = "md_table_unit"
        const val MD_SUBTABLE = "md_subtable"
        /** A product name in one language - see SQL_CREATE_MD_PRODUCT_NAMES. */
        const val MD_PRODUCT_NAMES = "md_product_names"

        const val TD_PURCHASE = "td_purchase"
        const val TD_PURCHASE_RETURN = "td_purchase_return"
        const val TD_WRITE_OFF = "td_write_off"
        const val TD_BILLS = "td_bills"
        const val TD_BILL_SETTINGS = "td_bill_settings"
        const val TD_BILL_ITEMS = "td_bill_items"

        /**
         * Where a deleted bill and its lines go.
         *
         * Deleting a bill moves it out of [TD_BILLS] rather than erasing it, so it
         * leaves every sales report at once - each of them reads td_bills, and none
         * of them has to learn a new exclusion - while the record of it survives for
         * Bill History and the Void Bill Report to show.
         */
        const val TD_BILLS_DELETE = "td_bills_delete"
        const val TD_BILL_ITEMS_DELETE = "td_bill_items_delete"
        const val TD_PAYMENTS = "td_payments"
        const val TD_SALE_RETURNS = "td_sale_returns"
        const val TD_RETURN_ITEMS = "td_return_items"
        const val TD_STOCK_TRANSACTIONS = "td_stock_transactions"
        const val TD_CUSTOMER_LEDGER = "td_customer_ledger"
        const val TD_ADVANCE_PAYMENTS = "td_advance_payments"
        const val TD_KOT = "td_kot"
        const val TD_KOT_ITEMS = "td_kot_items"
        const val TD_BILL_PRINTS = "td_bill_prints"
        const val TD_ASSIGN_WAITER = "td_assign_waiter"
        // Live restaurant billing: running (open) table orders + their items.
        const val TD_RUNNING_ORDER = "td_running_order"
        const val TD_RUNNING_ORDER_ITEMS = "td_running_order_items"
    }

    companion object {
        private const val DATABASE_NAME = "synergic_pos.db"
        private const val DATABASE_VERSION = 24

        private const val MAINTENANCE_PREFS = "db_maintenance"
        private const val KEY_BILL_VAT_REPAIRED = "bill_vat_repaired"
        private const val KEY_ALIGNED_STORE = "aligned_store_id"

        /**
         * The GST slabs a product may be taxed at. CGST and SGST are always half of
         * the chosen slab each, so only this one figure is captured per product.
         */
        val GST_SLABS = listOf(0.0, 0.25, 3.0, 5.0, 12.0, 18.0, 28.0)

        /** The slab list as a SQL `IN (...)` body, so schema and UI cannot diverge. */
        private val GST_SLABS_SQL = GST_SLABS.joinToString(",") {
            if (it % 1.0 == 0.0) it.toInt().toString() else it.toString()
        }

        @Volatile
        private var instance: DatabaseHelper? = null

        fun getInstance(context: Context): DatabaseHelper =
            instance ?: synchronized(this) {
                instance ?: DatabaseHelper(context).also { instance = it }
            }

        private val ALL_TABLES = listOf(
            Tables.MD_REGISTRATION, Tables.MD_USERS, Tables.MD_CATEGORY, Tables.MD_UNITS,
            Tables.MD_PRODUCTS, Tables.MD_PRODUCT_RATES, Tables.MD_CUSTOMERS, Tables.MD_DESCRIPTION,
            Tables.MD_WAITERS, Tables.MD_HEADERS, Tables.MD_FOOTERS, Tables.MD_CAPTIONS, Tables.MD_LOGOS,
            Tables.MD_QR,
            Tables.MD_APP_SETTINGS, Tables.MD_SUPPLIER, Tables.MD_BATCH_STOCK, Tables.MD_VERSION,
            Tables.MD_PRINTER, Tables.MD_OPERATING_PRINTER,
            Tables.TD_PURCHASE, Tables.TD_PURCHASE_RETURN, Tables.TD_WRITE_OFF,
            Tables.TD_BILL_SETTINGS, Tables.TD_BILLS,
            Tables.TD_BILL_ITEMS, Tables.TD_PAYMENTS, Tables.TD_SALE_RETURNS, Tables.TD_RETURN_ITEMS,
            Tables.TD_STOCK_TRANSACTIONS, Tables.TD_CUSTOMER_LEDGER, Tables.TD_ADVANCE_PAYMENTS,
            Tables.TD_KOT, Tables.TD_KOT_ITEMS, Tables.TD_BILL_PRINTS,
            Tables.TD_BILLS_DELETE, Tables.TD_BILL_ITEMS_DELETE
        )

        // ---------------------------------------------------------------
        // Master tables (md_)
        // ---------------------------------------------------------------

        private const val SQL_CREATE_MD_REGISTRATION = """
            CREATE TABLE IF NOT EXISTS md_registration (
                store_id INTEGER PRIMARY KEY AUTOINCREMENT,
                outlet_id INTEGER,
                store_name TEXT,
                address TEXT,
                phone_no TEXT,
                store_gstin TEXT,
                device_id TEXT,
                registration_dt TEXT,
                registration_upto TEXT,
                verify_flag INTEGER NOT NULL DEFAULT 0,
                verified_by TEXT,
                verified_at TEXT
            )
        """

        private const val SQL_CREATE_MD_USERS = """
            CREATE TABLE IF NOT EXISTS md_users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                user_id TEXT UNIQUE,
                password TEXT,
                user_name TEXT,
                phone_no TEXT,
                role TEXT CHECK(role IN ('S','A','G')),
                is_blocked INTEGER NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(store_id) REFERENCES md_registration(store_id)
            )
        """

        private const val SQL_CREATE_MD_CATEGORY = """
            CREATE TABLE IF NOT EXISTS md_category (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                category_name TEXT,
                category_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        /**
         * The shifts a shop runs, and who is on them.
         *
         * from_time / to_time are stored as "HH:mm" - the clock face rather than a
         * timestamp, because a shift is a shape of the day that repeats rather than
         * an event that happened once. A night shift whose to_time is earlier than
         * its from_time is one that crosses midnight, which the master accepts and
         * nothing here has to resolve: the shift is attached to a user, and it is the
         * user that a bill is counted under.
         */
        private const val SQL_CREATE_MD_SHIFTS = """
            CREATE TABLE IF NOT EXISTS md_shifts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                shift_name TEXT,
                from_time TEXT,
                to_time TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_UNITS = """
            CREATE TABLE IF NOT EXISTS md_units (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                unit_name TEXT,
                unit_symbol TEXT,
                fraction_flag INTEGER NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        // Master list of rate names (Rate 1 / Rate 2 / MRP …), chosen per product rate.
        private const val SQL_CREATE_MD_RATE_NAME = """
            CREATE TABLE IF NOT EXISTS md_rate_name (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                rate_name TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        /**
         * The extra-charges master: a shop's own additions to a bill - service,
         * packing, delivery - each a NAME and a PERCENTAGE, switched on and off one
         * at a time.
         *
         * A percentage rather than a flat amount because that is what these charges
         * are in practice: packing a large order costs more than packing a small one.
         * What it is a percentage OF is the bill's item lines before any tax - see
         * ChargeDao.
         *
         * is_enabled is deliberately separate from is_active. Active is whether the
         * row exists at all (deleting clears it); enabled is whether a charge that
         * exists is currently being applied. A shop that stops charging for delivery
         * for a month wants the row back afterwards with its rate intact, not retyped.
         */
        private const val SQL_CREATE_MD_CHARGES = """
            CREATE TABLE IF NOT EXISTS md_charges (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                charge_name TEXT NOT NULL,
                percentage REAL NOT NULL DEFAULT 0,
                -- Whether [percentage] is read as a percentage or as rupees.
                charge_type TEXT DEFAULT 'PERCENTAGE',
                -- Which order modes the charge applies to, as a comma list of
                -- ChargeDao.Mode names. See ChargeDao.amountsOn.
                applicability TEXT DEFAULT 'BOTH',
                -- Extra Charge or the shop's one Parcel Charge - ChargeDao.Kind.
                charge_kind TEXT DEFAULT 'EXTRA',
                is_enabled INTEGER NOT NULL DEFAULT 1,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private val SQL_CREATE_MD_PRODUCTS = """
            CREATE TABLE IF NOT EXISTS md_products (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                product_name TEXT,
                sku TEXT,
                brand TEXT,
                hsn_code TEXT,
                stock_alert_qty REAL DEFAULT 0,
                bar_code TEXT,
                category_id INTEGER,
                product_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(store_id) REFERENCES md_registration(store_id),
                FOREIGN KEY(category_id) REFERENCES md_category(id)
            )
        """

        // Note: product_id was not explicitly listed in the spec but is required to link
        // a product's up-to-3 rates/units back to md_products.
        private const val SQL_CREATE_MD_PRODUCT_RATES = """
            CREATE TABLE IF NOT EXISTS md_product_rates (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                product_id INTEGER,
                sku TEXT,
                batch_no TEXT,
                rate_name TEXT,
                rate_name_id INTEGER,
                rate REAL,
                unit_id INTEGER,
                cgst_rate REAL,
                sgst_rate REAL,
                igst_rate REAL,
                vat_rate REAL,
                discount REAL DEFAULT 0,
                discount_type TEXT CHECK(discount_type IN ('P','A')),
                sale_price REAL,
                sell_price REAL,
                purchase_price REAL,
                "default" INTEGER DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_CUSTOMERS = """
            CREATE TABLE IF NOT EXISTS md_customers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                customer_name TEXT,
                customer_address TEXT,
                phone_number TEXT,
                customer_type TEXT CHECK(customer_type IN ('N','R','H')) DEFAULT 'N',
                dob TEXT,
                dom TEXT,
                gstin TEXT,
                credit_enabled INTEGER NOT NULL DEFAULT 0,
                credit_limit REAL DEFAULT 0,
                credit_days INTEGER DEFAULT 0,
                balance_amount REAL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_DESCRIPTION = """
            CREATE TABLE IF NOT EXISTS md_description (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                description_name TEXT,
                description_type TEXT CHECK(description_type IN ('RECEIPT','PAYMENT')),
                description_id_auto TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_WAITERS = """
            CREATE TABLE IF NOT EXISTS md_waiters (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                waiter_name TEXT,
                table_no_from TEXT,
                table_no_to TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_HEADERS = """
            CREATE TABLE IF NOT EXISTS md_headers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                header_number INTEGER CHECK(header_number BETWEEN 1 AND 10),
                header_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                header_type TEXT CHECK(header_type IN ('BILL','KOT')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_FOOTERS = """
            CREATE TABLE IF NOT EXISTS md_footers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                footer_number INTEGER CHECK(footer_number BETWEEN 1 AND 10),
                footer_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                footer_type TEXT CHECK(footer_type IN ('BILL','KOT')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        /**
         * Captions are header/footer lines by another name - same columns, same
         * limits - but keyed to what the slip *is* rather than where on it the line
         * sits: an ordinary bill, a credit bill, or a reprint of one already issued.
         */
        private const val SQL_CREATE_MD_CAPTIONS = """
            CREATE TABLE IF NOT EXISTS md_captions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                caption_number INTEGER CHECK(caption_number BETWEEN 1 AND 10),
                caption_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                caption_type TEXT CHECK(caption_type IN ('BILL','DUPLICATE','CREDIT','CANCELLED')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_LOGOS = """
            CREATE TABLE IF NOT EXISTS md_logos (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                logo_type TEXT CHECK(logo_type IN ('BILL_HEADER','BILL_FOOTER','KOT_HEADER','KOT_FOOTER')),
                logo_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_QR = """
            CREATE TABLE IF NOT EXISTS md_qr (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                qr_code TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_APP_SETTINGS = """
            CREATE TABLE IF NOT EXISTS md_app_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                device_id TEXT,
                setting_name TEXT,
                setting_value TEXT,
                setting_type TEXT CHECK(setting_type IN ('G','B','T','I','A')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_SUPPLIER = """
            CREATE TABLE IF NOT EXISTS md_supplier (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                sup_name TEXT,
                contact_person TEXT,
                sup_phone TEXT,
                sup_addr TEXT,
                sup_gstin TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_MD_BATCH_STOCK = """
            CREATE TABLE IF NOT EXISTS md_batch_stock (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                product_id INTEGER,
                batch_no TEXT,
                mfg_date TEXT,
                expiry_date TEXT,
                current_quantity REAL DEFAULT 0,
                last_stock_update TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            )
        """

        private const val SQL_CREATE_MD_VERSION = """
            CREATE TABLE IF NOT EXISTS md_version (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                version TEXT,
                last_updated_on TEXT
            )
        """

        private const val SQL_CREATE_MD_PRINTER = """
            CREATE TABLE IF NOT EXISTS md_printer (
                sl_no INTEGER PRIMARY KEY,
                printer_purpose TEXT,
                printer_type TEXT,
                printer_ip TEXT,
                paper_mm INTEGER,
                is_selected INTEGER DEFAULT 0
            )
        """

        private const val SQL_CREATE_MD_OPERATING_PRINTER = """
            CREATE TABLE IF NOT EXISTS md_operating_printer (
                sl_no INTEGER PRIMARY KEY,
                printer_name TEXT,
                printer TEXT,
                value TEXT,
                print_flag INTEGER DEFAULT 0,
                default_flag INTEGER DEFAULT 0,
                paper_mm INTEGER DEFAULT 80
            )
        """

        // Restaurant sections/floors. price_list_id references a product rate tier
        // (md_product_rates.rate_name — Rate 1 / Rate 2 …) shown in a dropdown.
        private const val SQL_CREATE_MD_SECTION = """
            CREATE TABLE IF NOT EXISTS md_section (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                section_name TEXT NOT NULL,
                no_of_tables INTEGER DEFAULT 0,
                price_list_id INTEGER,
                service_charge REAL DEFAULT 0,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        // Restaurant tables, each belonging to a section (md_section).
        private const val SQL_CREATE_MD_TABLE = """
            CREATE TABLE IF NOT EXISTS md_table (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                section_id INTEGER,
                no_of_tables INTEGER DEFAULT 0,
                from_table_no INTEGER,
                to_table_no INTEGER,
                table_code TEXT,
                floor_no TEXT,
                seating_capacity INTEGER DEFAULT 0,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Available',
                waiter_id INTEGER,
                remarks TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(section_id) REFERENCES md_section(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """

        // Assigned waiters (restaurant): only the waiter id and name are kept.
        private const val SQL_CREATE_TD_ASSIGN_WAITER = """
            CREATE TABLE IF NOT EXISTS td_assign_waiter (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                waiter_id INTEGER,
                waiter_name TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """

        // A running (open) table order — the live bill before payment.
        private const val SQL_CREATE_TD_RUNNING_ORDER = """
            CREATE TABLE IF NOT EXISTS td_running_order (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                table_code TEXT,
                section TEXT,
                waiter_id INTEGER,
                order_type TEXT,
                customer_phone TEXT,
                cashier TEXT,
                order_note TEXT,
                merged_tables TEXT,
                status TEXT NOT NULL DEFAULT 'RUNNING',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        // Items on a running order; kot_printed flags what has gone to the kitchen.
        private const val SQL_CREATE_TD_RUNNING_ORDER_ITEMS = """
            CREATE TABLE IF NOT EXISTS td_running_order_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                running_order_id INTEGER,
                product_id INTEGER,
                product_name TEXT,
                quantity REAL DEFAULT 1,
                rate REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                kot_printed INTEGER NOT NULL DEFAULT 0,
                kot_qty REAL NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                FOREIGN KEY(running_order_id) REFERENCES td_running_order(id)
            )
        """

        // Individual tables belonging to a table allocation (md_table).
        private const val SQL_CREATE_MD_TABLE_UNIT = """
            CREATE TABLE IF NOT EXISTS md_table_unit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                table_id INTEGER,
                section_id INTEGER,
                table_code TEXT,
                floor_no TEXT,
                seating_capacity INTEGER DEFAULT 0,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Available',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(table_id) REFERENCES md_table(id),
                FOREIGN KEY(section_id) REFERENCES md_section(id)
            )
        """

        // Split sub-tables: parts of a table (101 A, 101 B, …) created on Table Split.
        /**
         * A product's name in one language - one row per product per language.
         *
         * ## Why a table and not a column
         *
         * It began as `md_products.regional_name`, a single box holding whatever the
         * shop last typed. That works until the shop changes the Products master's
         * language: with one slot, writing the Bangla name DESTROYS the Hindi one, and
         * a catalogue half-way through being re-entered holds some rows in each with
         * nothing saying which is which - so one bill prints both languages.
         *
         * A row per language costs a table and settles all of it. Switching the master
         * to Bangla shows an empty box for Bangla and leaves the Hindi row alone;
         * switching back brings the Hindi names straight back, because they were never
         * overwritten.
         *
         * UNIQUE(product_id, lang_code) is the whole point - it is what makes a name
         * belong to a language rather than to a product.
         */
        private const val SQL_CREATE_MD_PRODUCT_NAMES = """
            CREATE TABLE IF NOT EXISTS md_product_names (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                product_id INTEGER NOT NULL,
                lang_code TEXT NOT NULL,
                regional_name TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                UNIQUE(product_id, lang_code),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            )
        """

        private const val SQL_CREATE_MD_SUBTABLE = """
            CREATE TABLE IF NOT EXISTS md_subtable (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                table_id INTEGER,
                parent_code TEXT,
                sub_code TEXT,
                suffix TEXT,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Occupied',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(table_id) REFERENCES md_table(id)
            )
        """

        // ---------------------------------------------------------------
        // Transaction tables (td_)
        // ---------------------------------------------------------------

        private const val SQL_CREATE_TD_PURCHASE = """
            CREATE TABLE IF NOT EXISTS td_purchase (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                transaction_id TEXT,
                purchase_dt TEXT,
                supp_id INTEGER,
                product_id INTEGER,
                batch_no TEXT,
                expiry_dt TEXT,
                quantity REAL,
                purchase_price REAL,
                purchase_cgst REAL DEFAULT 0,
                purchase_sgst REAL DEFAULT 0,
                purchase_igst REAL DEFAULT 0,
                purchase_vat REAL DEFAULT 0,
                purchase_discount REAL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(supp_id) REFERENCES md_supplier(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            )
        """

        private const val SQL_CREATE_TD_PURCHASE_RETURN = """
            CREATE TABLE IF NOT EXISTS td_purchase_return (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                purchase_id INTEGER,
                return_id TEXT,
                return_dt TEXT,
                quantity REAL,
                adjust_price REAL,
                ret_cgst REAL DEFAULT 0,
                ret_sgst REAL DEFAULT 0,
                ret_igst REAL DEFAULT 0,
                ret_vat REAL DEFAULT 0,
                ret_discount REAL DEFAULT 0,
                remarks TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(purchase_id) REFERENCES td_purchase(id)
            )
        """

        private const val SQL_CREATE_TD_WRITE_OFF = """
            CREATE TABLE IF NOT EXISTS td_write_off (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                trans_id TEXT,
                trans_dt TEXT,
                prod_id INTEGER,
                quantity REAL,
                write_off_price REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(prod_id) REFERENCES md_products(id)
            )
        """

        /**
         * The bill-display settings a bill was made under, one row per DISTINCT
         * combination - see [Tables.TD_BILL_SETTINGS].
         *
         * ## Why this is not a column on the bill any more
         *
         * It was: `td_bills.settings_snapshot`, a JSON object of these twelve fields
         * written out again for every bill. A shop changes these settings a handful of
         * times in its life, so a year of trading wrote the same few hundred characters
         * across every row of the busiest table in the database - and stored them in a
         * form nothing could query, so "which bills were made with HSN on?" meant reading
         * every bill and parsing each one.
         *
         * ## Why DISTINCT rather than one row per bill
         *
         * These rows are written once and never edited: a bill freezes the settings it
         * was made under, and changing a setting afterwards creates a NEW combination
         * rather than altering the old one. So two bills made under identical settings
         * can share a row without either being able to affect the other, and a busy till
         * ends up with a lookup table of a dozen rows instead of one per sale. The UNIQUE
         * constraint across every column is what makes that sharing automatic: the writer
         * inserts and takes whatever id comes back, new or existing.
         *
         * A bill with no row - `settings_id IS NULL` - is one made before any of this
         * existed. That already had to be handled, and still reads as it always did.
         */
        private const val SQL_CREATE_TD_BILL_SETTINGS = """
            CREATE TABLE IF NOT EXISTS td_bill_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                hsn_code INTEGER NOT NULL DEFAULT 0,
                product_serial_number INTEGER NOT NULL DEFAULT 1,
                time_on_bill INTEGER NOT NULL DEFAULT 1,
                customer_details TEXT NOT NULL DEFAULT 'ONLY_MOBILE',
                customer_address_printing INTEGER NOT NULL DEFAULT 0,
                total_amount_font_size TEXT NOT NULL DEFAULT 'REGULAR',
                round_off INTEGER NOT NULL DEFAULT 0,
                amount_in_words INTEGER NOT NULL DEFAULT 0,
                tax_enabled INTEGER NOT NULL DEFAULT 1,
                discount_pre_tax INTEGER NOT NULL DEFAULT 1,
                inclusive INTEGER NOT NULL DEFAULT 0,
                itemwise_discount INTEGER NOT NULL DEFAULT 1,
                UNIQUE(
                    hsn_code, product_serial_number, time_on_bill, customer_details,
                    customer_address_printing, total_amount_font_size, round_off,
                    amount_in_words, tax_enabled, discount_pre_tax, inclusive,
                    itemwise_discount
                )
            )
        """

        private const val SQL_CREATE_TD_BILLS = """
            CREATE TABLE IF NOT EXISTS td_bills (
                receipt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(operator_id) REFERENCES md_users(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """

        private const val SQL_CREATE_TD_BILL_ITEMS = """
            CREATE TABLE IF NOT EXISTS td_bill_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                receipt_no INTEGER,
                trans_dt TEXT,
                bill_id INTEGER,
                product_id INTEGER,
                -- What this line was SOLD as. The bill's own record of the name,
                -- not a pointer into a catalogue that may have moved on - see the
                -- note in onOpen. Nullable: bills written before it existed have
                -- none, and fall back to the join as they always did.
                product_name TEXT,
                batch_id INTEGER,
                quantity REAL,
                unit_id INTEGER,
                rate REAL,
                item_subtotal REAL,
                discount_amount REAL DEFAULT 0,
                discount_percentage REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                cgst_amount REAL DEFAULT 0,
                sgst_amount REAL DEFAULT 0,
                igst_amount REAL DEFAULT 0,
                vat_amount REAL DEFAULT 0,
                item_total REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(product_id) REFERENCES md_products(id),
                FOREIGN KEY(batch_id) REFERENCES md_batch_stock(id),
                FOREIGN KEY(unit_id) REFERENCES md_units(id)
            )
        """

        /**
         * A deleted bill, kept exactly as it was billed.
         *
         * The same columns as td_bills so a row moves across whole, but without its
         * foreign keys: a deleted bill may outlive the customer or operator it named,
         * and refusing the archive because a master row has since gone would leave
         * the till unable to delete the bill at all.
         */
        /**
         * The v21 shapes of td_bills and its delete mirror - the live schemas above
         * with 'CASH SPLIT' in the `bill_type` CHECK, under a temporary name.
         *
         * Frozen copies, deliberately not built from [SQL_CREATE_TD_BILLS]: a migration
         * has to keep describing the shape the table had at *this* version even after
         * the live schema moves on, or replaying it on an old device would create a
         * table from a future the rest of that upgrade does not know about.
         *
         * No `IF NOT EXISTS` and no indexes: the rebuild wants to fail loudly if a
         * previous run left the temporary table behind, and
         * [rebuildPreservingColumns]'s caller recreates the indexes afterwards.
         */
        /**
         * Frozen copies naming the TEMP tables, deliberately not built from
         * [SQL_CREATE_TD_BILLS] - the same rule the V21 pair follow. A migration has to
         * keep describing the shape it moved the database TO, whatever that shape
         * becomes afterwards. rebuildPreservingColumns executes this to create the temp
         * table, so the name here must be the temp name, not the real one.
         */
        private const val SQL_CREATE_TD_BILLS_V23 = """
            CREATE TABLE td_bills_v23 (
                receipt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(operator_id) REFERENCES md_users(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """


        private const val SQL_CREATE_TD_BILLS_DELETE_V23 = """
            CREATE TABLE td_bills_delete_v23 (
                receipt_no INTEGER PRIMARY KEY,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_TD_BILLS_V21 = """
            CREATE TABLE td_bills_v21 (
                receipt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_snapshot TEXT,
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(operator_id) REFERENCES md_users(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """

        private const val SQL_CREATE_TD_BILLS_DELETE_V21 = """
            CREATE TABLE td_bills_delete_v21 (
                receipt_no INTEGER PRIMARY KEY,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_snapshot TEXT,
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_TD_BILLS_DELETE = """
            CREATE TABLE IF NOT EXISTS td_bills_delete (
                receipt_no INTEGER PRIMARY KEY,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        /**
         * A deleted bill's lines. No foreign key to td_bills for the plain reason
         * that the bill is no longer there - it is in td_bills_delete beside these.
         */
        private const val SQL_CREATE_TD_BILL_ITEMS_DELETE = """
            CREATE TABLE IF NOT EXISTS td_bill_items_delete (
                id INTEGER PRIMARY KEY,
                store_id INTEGER,
                receipt_no INTEGER,
                trans_dt TEXT,
                bill_id INTEGER,
                product_id INTEGER,
                -- Carried over with the line it archives, so a cancelled bill still
                -- knows what it sold. See td_bill_items.
                product_name TEXT,
                batch_id INTEGER,
                quantity REAL,
                unit_id INTEGER,
                rate REAL,
                item_subtotal REAL,
                discount_amount REAL DEFAULT 0,
                discount_percentage REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                cgst_amount REAL DEFAULT 0,
                sgst_amount REAL DEFAULT 0,
                igst_amount REAL DEFAULT 0,
                vat_amount REAL DEFAULT 0,
                item_total REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            )
        """

        private const val SQL_CREATE_TD_PAYMENTS = """
            CREATE TABLE IF NOT EXISTS td_payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                receipt_no INTEGER,
                bill_id INTEGER,
                payment_mode TEXT CHECK(payment_mode IN ('CASH','UPI','CARD','CHEQUE','ONLINE','CREDIT')),
                amount_paid REAL DEFAULT 0,
                change_amount REAL DEFAULT 0,
                upi_transaction_id TEXT,
                card_last_four TEXT,
                cheque_number TEXT,
                payment_status TEXT CHECK(payment_status IN ('PENDING','PARTIAL','COMPLETED','FAILED')) DEFAULT 'PENDING',
                balance_amount REAL DEFAULT 0,
                payment_date TEXT,
                cust_name TEXT,
                cust_gstin TEXT,
                cust_phone TEXT,
                cust_id INTEGER,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(cust_id) REFERENCES md_customers(id)
            )
        """

        private const val SQL_CREATE_TD_SALE_RETURNS = """
            CREATE TABLE IF NOT EXISTS td_sale_returns (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                original_bill_id INTEGER,
                return_bill_number TEXT UNIQUE,
                return_date TEXT,
                return_time TEXT,
                operator_id INTEGER,
                total_return_amount REAL DEFAULT 0,
                return_status TEXT CHECK(return_status IN ('PENDING','APPROVED','COMPLETED','REJECTED')) DEFAULT 'PENDING',
                return_reason TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(original_bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(operator_id) REFERENCES md_users(id)
            )
        """

        private const val SQL_CREATE_TD_RETURN_ITEMS = """
            CREATE TABLE IF NOT EXISTS td_return_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                return_id INTEGER,
                bill_item_id INTEGER,
                product_id INTEGER,
                return_quantity REAL,
                return_amount REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(return_id) REFERENCES td_sale_returns(id),
                FOREIGN KEY(bill_item_id) REFERENCES td_bill_items(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            )
        """

        private const val SQL_CREATE_TD_STOCK_TRANSACTIONS = """
            CREATE TABLE IF NOT EXISTS td_stock_transactions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                product_id INTEGER,
                batch_id INTEGER,
                transaction_type TEXT CHECK(transaction_type IN ('PURCHASE','SALE','RETURN','ADJUSTMENT','DAMAGE_WRITEOFF')),
                stock_flow TEXT CHECK(stock_flow IN ('IN','OUT')),
                quantity REAL,
                reference_number TEXT,
                transaction_date TEXT,
                notes TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(product_id) REFERENCES md_products(id),
                FOREIGN KEY(batch_id) REFERENCES md_batch_stock(id)
            )
        """

        private const val SQL_CREATE_TD_CUSTOMER_LEDGER = """
            CREATE TABLE IF NOT EXISTS td_customer_ledger (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_id INTEGER,
                bill_id INTEGER,
                payment_id INTEGER,
                transaction_type TEXT CHECK(transaction_type IN ('DEBIT','CREDIT')),
                amount REAL,
                balance REAL,
                transaction_date TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(payment_id) REFERENCES td_payments(id)
            )
        """

        private const val SQL_CREATE_TD_ADVANCE_PAYMENTS = """
            CREATE TABLE IF NOT EXISTS td_advance_payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_id INTEGER,
                receipt_number TEXT,
                advance_amount REAL,
                remaining_balance REAL,
                payment_date TEXT,
                payment_mode TEXT,
                notes TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id)
            )
        """

        private const val SQL_CREATE_TD_KOT = """
            CREATE TABLE IF NOT EXISTS td_kot (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                bill_id INTEGER,
                running_order_id INTEGER,
                kot_number TEXT,
                table_number TEXT,
                waiter_id INTEGER,
                kot_date TEXT,
                kot_time TEXT,
                status TEXT CHECK(status IN ('OPEN','RECEIVED','PREPARING','READY','SERVED','CLOSED','CANCELLED')) DEFAULT 'OPEN',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            )
        """

        private const val SQL_CREATE_TD_KOT_ITEMS = """
            CREATE TABLE IF NOT EXISTS td_kot_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kot_id INTEGER,
                product_id INTEGER,
                quantity REAL,
                special_instructions TEXT,
                status TEXT CHECK(status IN ('PENDING','COMPLETE','CANCELLED','PREPARED','DELIVERED')) DEFAULT 'PENDING',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(kot_id) REFERENCES td_kot(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            )
        """

        private const val SQL_CREATE_TD_BILL_PRINTS = """
            CREATE TABLE IF NOT EXISTS td_bill_prints (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                bill_id INTEGER,
                print_type TEXT CHECK(print_type IN ('ORIGINAL','DUPLICATE','REPRINT')),
                print_date TEXT,
                printer_name TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no)
            )
        """
    }
}
