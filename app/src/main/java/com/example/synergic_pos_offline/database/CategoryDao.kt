package com.example.synergic_pos_offline.database

import android.content.ContentValues
import android.content.Context
import com.example.synergic_pos_offline.utils.SessionManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Data-access layer for the [DatabaseHelper.Tables.MD_CATEGORY] master table.
 *
 * Categories/departments do not carry an explicit code column; the human-facing
 * "Dept Code" is derived deterministically from the row id via [formatCode],
 * so the sequence stays stable and gap-free even across edits.
 */
class CategoryDao(context: Context) {

    private val helper = DatabaseHelper.getInstance(context)
    private val table = DatabaseHelper.Tables.MD_CATEGORY

    /** A single category row. [image] holds the raw JPEG bytes, or null. */
    data class Category(val id: Long, val name: String, val image: ByteArray?) {
        val code: String get() = formatCode(id)
        val hasImage: Boolean get() = image != null && image.isNotEmpty()
    }

    /** All categories, oldest first (so codes read in ascending order). */
    fun getAll(): List<Category> {
        val list = mutableListOf<Category>()
        helper.readableDatabase.query(
            table, arrayOf("id", "category_name", "category_image"),
            (if (currentStoreId() != null) "store_id = ?" else null),
            currentStoreId()?.let { arrayOf(it.toString()) },
            null, null, "id ASC"
        ).use { c ->
            val iId = c.getColumnIndexOrThrow("id")
            val iName = c.getColumnIndexOrThrow("category_name")
            val iImg = c.getColumnIndexOrThrow("category_image")
            while (c.moveToNext()) {
                val img = if (c.isNull(iImg)) null else c.getBlob(iImg)
                list.add(Category(c.getLong(iId), c.getString(iName).orEmpty(), img))
            }
        }
        return list
    }

    /** The stored image bytes for one row, or null when none/absent. */
    fun getImage(id: Long): ByteArray? {
        helper.readableDatabase.query(
            table, arrayOf("category_image"), "id=?", arrayOf(id.toString()),
            null, null, null
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getBlob(0)
        }
        return null
    }

    /** Inserts a new category and returns its new row id (or -1 on failure). */
    fun insert(name: String, image: ByteArray?): Long {
        val values = ContentValues().apply {
            put("store_id", currentStoreId())
            put("category_name", name)
            if (image != null) put("category_image", image) else putNull("category_image")
            put("created_by", currentUser())
        }
        return helper.writableDatabase.insert(table, null, values)
    }

    /** Updates name + image for [id]. Passing a null image clears the stored one. */
    fun update(id: Long, name: String, image: ByteArray?): Int {
        val values = ContentValues().apply {
            put("category_name", name)
            if (image != null) put("category_image", image) else putNull("category_image")
            put("modified_at", now())
            put("modified_by", currentUser())
        }
        return helper.writableDatabase.update(table, values, "id=?", arrayOf(id.toString()))
    }

    /** Deletes every category in [ids]. */
    fun delete(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.map { it.toString() }.toTypedArray()
        return helper.writableDatabase.delete(table, "id IN ($placeholders)", args)
    }

    /**
     * Names of the given categories that products are still filed under. Deleting
     * one is refused by the foreign key on md_products.category_id, so this lets the
     * caller say which category is holding things up instead of failing blindly.
     */
    fun namesInUse(ids: Collection<Long>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.map { it.toString() }.toTypedArray()
        val names = mutableListOf<String>()
        helper.readableDatabase.rawQuery(
            """
            SELECT c.category_name FROM $table c
            WHERE c.id IN ($placeholders)
              AND EXISTS (
                  SELECT 1 FROM ${DatabaseHelper.Tables.MD_PRODUCTS} p
                  WHERE p.category_id = c.id
              )
            ORDER BY c.category_name COLLATE NOCASE
            """.trimIndent(),
            args
        ).use { c ->
            while (c.moveToNext()) {
                names.add(c.getString(0)?.takeIf { it.isNotBlank() } ?: "Unnamed")
            }
        }
        return names
    }

    // ---- Department wise KOT printer --------------------------------------
    //
    // Kept apart from insert/update rather than added to them, so nothing that saves
    // a category today has to change: a category no one has given a printer keeps
    // NULL, and NULL means "the usual KOT printer".

    /**
     * For each product in [productIds], the KOT printer its category is set to.
     * Products whose category has none - or have no category - are left out of the
     * map, which the caller reads as "the usual KOT printer".
     */
    fun kotPrintersForProducts(productIds: Collection<Long>): Map<Long, Long> {
        val ids = productIds.distinct()
        if (ids.isEmpty()) return emptyMap()
        val placeholders = ids.joinToString(",") { "?" }
        val out = mutableMapOf<Long, Long>()
        helper.readableDatabase.rawQuery(
            """
            SELECT p.id, c.kot_printer_sl_no
            FROM ${DatabaseHelper.Tables.MD_PRODUCTS} p
            JOIN $table c ON c.id = p.category_id
            WHERE p.id IN ($placeholders) AND c.kot_printer_sl_no IS NOT NULL
            """.trimIndent(),
            ids.map { it.toString() }.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) out[c.getLong(0)] = c.getLong(1)
        }
        return out
    }

    /** Every category of this store with the KOT printer it is set to (null = none). */
    fun kotPrinterByCategory(): List<Pair<Category, Long?>> {
        val printers = mutableMapOf<Long, Long?>()
        helper.readableDatabase.query(
            table, arrayOf("id", "kot_printer_sl_no"), null, null, null, null, null
        ).use { c ->
            while (c.moveToNext()) printers[c.getLong(0)] = if (c.isNull(1)) null else c.getLong(1)
        }
        return getAll().map { it to printers[it.id] }
    }

    /**
     * Makes [categoryIds] exactly the categories printing on [printerSlNo]: each of
     * them is moved onto it (off whatever printer it was on - a category prints in
     * one place), and any category that was on it but is no longer ticked goes back
     * to NULL, the usual KOT printer. One transaction, so a half-saved list cannot
     * leave a category printing nowhere it was meant to.
     */
    fun setCategoriesForKotPrinter(printerSlNo: Long, categoryIds: Collection<Long>) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.update(table, ContentValues().apply { putNull("kot_printer_sl_no") },
                "kot_printer_sl_no = ?", arrayOf(printerSlNo.toString()))
            categoryIds.forEach { id ->
                db.update(table, ContentValues().apply { put("kot_printer_sl_no", printerSlNo) },
                    "id = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Points every category on any of [printerSlNos] back at the usual KOT printer. */
    fun clearKotPrinters(printerSlNos: Collection<Long>) {
        if (printerSlNos.isEmpty()) return
        val placeholders = printerSlNos.joinToString(",") { "?" }
        helper.writableDatabase.update(
            table, ContentValues().apply { putNull("kot_printer_sl_no") },
            "kot_printer_sl_no IN ($placeholders)", printerSlNos.map { it.toString() }.toTypedArray()
        )
    }

    /** The largest existing id, or null when the table is empty. */
    fun lastId(): Long? {
        helper.readableDatabase.rawQuery("SELECT MAX(id) FROM $table", null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return null
    }

    /**
     * The id the next inserted row will receive. Uses sqlite_sequence so the
     * preview matches AUTOINCREMENT exactly even after deletions.
     */
    fun nextId(): Long {
        helper.readableDatabase.rawQuery(
            "SELECT seq FROM sqlite_sequence WHERE name=?", arrayOf(table)
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0) + 1
        }
        return 1L
    }

    private fun currentStoreId(): Long? {
        // The signed-in user's store is the current store; the registration row is
        // only a fallback (e.g. seeding before anyone has logged in).
        SessionManager.currentUser?.storeId?.takeIf { it != 0 }?.let { return it.toLong() }
        helper.readableDatabase.query(
            DatabaseHelper.Tables.MD_REGISTRATION, arrayOf("store_id"),
            null, null, null, null, "store_id ASC", "1"
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return null
    }

    private fun currentUser(): String? = SessionManager.auditUser

    private fun now(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    companion object {
        /** Renders a stable department code from a row id, e.g. 7 -> "DEPT007". */
        fun formatCode(id: Long): String = "DEPT" + id.toString().padStart(3, '0')
    }
}
