package com.nilu.billpad

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class BillItem(
    var description: String = "",
    var brandOrigin: String = "",
    var quantity: Double = 0.0,
    var unit: String = "Pcs",
    var unitPrice: Double = 0.0
) {
    val total: Double get() = kotlin.math.floor(quantity * unitPrice * 100.0 + 0.5) / 100.0
}

data class BillDocument(
    var id: Long = 0,
    var documentType: String = "bill",
    var billNumber: String = "",
    var date: String = "",
    var customerName: String = "",
    var customerAddress: String = "",
    var indentNo: String = "",
    var poNo: String = "",
    var remarks: String = "",
    var discountAmount: Double = 0.0,
    var total: Double = 0.0,
    var items: MutableList<BillItem> = mutableListOf()
)

data class CustomerRecord(val id: Long, val name: String, val address: String)

class DocumentStore(private val appContext: Context) : SQLiteOpenHelper(appContext, ProjectBillFormat.databaseName, null, 4) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE app_user (
                id INTEGER PRIMARY KEY,
                username TEXT NOT NULL,
                password_hash TEXT NOT NULL,
                failed_attempts INTEGER NOT NULL DEFAULT 0,
                locked_until INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE documents (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                document_type TEXT NOT NULL,
                bill_number TEXT NOT NULL,
                invoice_date TEXT NOT NULL,
                customer_name TEXT NOT NULL,
                customer_address TEXT NOT NULL DEFAULT '',
                indent_no TEXT NOT NULL DEFAULT '',
                po_no TEXT NOT NULL DEFAULT '',
                remarks TEXT NOT NULL DEFAULT '',
                discount_amount REAL NOT NULL DEFAULT 0,
                total_amount REAL NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE invoice_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                invoice_id INTEGER NOT NULL,
                line_no INTEGER NOT NULL,
                description TEXT NOT NULL,
                brand_origin TEXT NOT NULL DEFAULT '',
                quantity REAL NOT NULL,
                unit TEXT NOT NULL,
                unit_price REAL NOT NULL,
                line_total REAL NOT NULL,
                FOREIGN KEY(invoice_id) REFERENCES documents(id) ON DELETE CASCADE
            )"""
        )
        db.execSQL("CREATE INDEX idx_documents_customer ON documents(customer_name)")
        createCustomersTable(db)
        db.execSQL(
            """CREATE TABLE number_sequences (
                document_type TEXT PRIMARY KEY,
                current_number INTEGER NOT NULL
            )"""
        )
        db.execSQL("INSERT INTO number_sequences(document_type, current_number) VALUES ('bill', 1000)")
        db.execSQL("INSERT INTO number_sequences(document_type, current_number) VALUES ('quotation', 1000)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createCustomersTable(db)
            db.execSQL(
                """INSERT OR IGNORE INTO customers(customer_name, customer_address)
                   SELECT customer_name, customer_address FROM documents
                   WHERE TRIM(customer_name)<>'' GROUP BY customer_name COLLATE NOCASE"""
            )
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE documents ADD COLUMN discount_amount REAL NOT NULL DEFAULT 0")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE documents ADD COLUMN remarks TEXT NOT NULL DEFAULT ''")
        }
    }

    private fun createCustomersTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE customers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_name TEXT NOT NULL COLLATE NOCASE UNIQUE,
                customer_address TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0
            )"""
        )
    }

    fun accountExists(): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM app_user WHERE id=1", null
    ).use { it.moveToFirst() }

    fun createAccount(username: String, password: String): Boolean {
        if (accountExists()) return false
        val values = ContentValues().apply {
            put("username", username.trim())
            put("password_hash", hashPassword(password))
        }
        return writableDatabase.insert("app_user", null, values) > 0
    }

    fun authenticate(username: String, password: String): String {
        val cursor = readableDatabase.rawQuery(
            "SELECT id, username, password_hash, failed_attempts, locked_until FROM app_user WHERE id=1",
            null
        )
        if (!cursor.moveToFirst()) {
            cursor.close()
            return "invalid"
        }
        val id = cursor.getLong(0)
        val expectedUsername = cursor.getString(1)
        val expectedPassword = cursor.getString(2)
        val failed = cursor.getInt(3)
        val lockedUntil = cursor.getLong(4)
        cursor.close()

        val now = System.currentTimeMillis()
        if (lockedUntil > now) return "locked"
        val usernameMatches = MessageDigest.isEqual(
            username.trim().toByteArray(Charsets.UTF_8),
            expectedUsername.toByteArray(Charsets.UTF_8)
        )
        val passwordMatches = verifyPassword(password, expectedPassword)
        if (usernameMatches && passwordMatches) {
            val values = ContentValues().apply {
                put("failed_attempts", 0)
                put("locked_until", 0)
                if (!expectedPassword.startsWith("pbkdf2-sha1:")) {
                    put("password_hash", hashPassword(password))
                }
            }
            writableDatabase.update("app_user", values, "id=?", arrayOf(id.toString()))
            return "success"
        }

        val nextFailed = (if (lockedUntil > 0) 0 else failed) + 1
        val values = ContentValues().apply {
            put("failed_attempts", nextFailed)
            put("locked_until", if (nextFailed >= 5) now + 5L * 60 * 1000 else 0L)
        }
        writableDatabase.update("app_user", values, "id=?", arrayOf(id.toString()))
        return if (nextFailed >= 5) "locked" else "invalid"
    }

    fun changePassword(currentPassword: String, newPassword: String): Boolean {
        val hash = readableDatabase.rawQuery(
            "SELECT password_hash FROM app_user WHERE id=1",
            null
        ).use { if (it.moveToFirst()) it.getString(0) else return false }
        if (!verifyPassword(currentPassword, hash)) return false
        val values = ContentValues().apply {
            put("password_hash", hashPassword(newPassword))
            put("failed_attempts", 0)
            put("locked_until", 0)
        }
        return writableDatabase.update("app_user", values, "id=1", null) == 1
    }

    private fun hashPassword(password: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val spec = PBEKeySpec(password.toCharArray(), salt, 210_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()
        return "pbkdf2-sha1:210000:${salt.toHex()}:${key.toHex()}"
    }

    private fun verifyPassword(password: String, encoded: String): Boolean {
        if (!encoded.startsWith("pbkdf2-sha1:")) {
            val legacy = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
            return MessageDigest.isEqual(legacy, encoded.hexToBytes())
        }
        val parts = encoded.split(':')
        if (parts.size != 4) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations !in 10_000..1_000_000 || parts[0] != "pbkdf2-sha1") return false
        val salt = parts[2].hexToBytes()
        val expected = parts[3].hexToBytes()
        if (salt.size != 16 || expected.size != 32) return false
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, expected.size * 8)
        val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()
        return MessageDigest.isEqual(actual, expected)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytes(): ByteArray {
        if (length % 2 != 0 || !matches(Regex("[0-9a-fA-F]*"))) return byteArrayOf()
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    fun nextDocumentNumber(documentType: String): String {
        require(documentType in listOf("bill", "quotation")) { "A valid document type is required." }
        return (nextSequenceValue(readableDatabase, documentType) + 1).toString()
    }

    private fun nextSequenceValue(db: SQLiteDatabase, documentType: String): Long {
        var highest = 1000L
        db.rawQuery(
            "SELECT current_number FROM number_sequences WHERE document_type=?",
            arrayOf(documentType)
        ).use { cursor ->
            if (cursor.moveToFirst()) highest = maxOf(highest, cursor.getLong(0))
        }
        db.rawQuery(
            "SELECT bill_number FROM documents WHERE document_type=?",
            arrayOf(documentType)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.trim()?.toLongOrNull()?.let { highest = maxOf(highest, it) }
            }
        }
        return highest
    }

    private fun saveSequence(db: SQLiteDatabase, documentType: String, documentNumber: String) {
        val number = documentNumber.toLongOrNull() ?: return
        db.execSQL(
            "INSERT OR IGNORE INTO number_sequences(document_type, current_number) VALUES (?, 1000)",
            arrayOf(documentType)
        )
        db.execSQL(
            "UPDATE number_sequences SET current_number=MAX(current_number, ?) WHERE document_type=?",
            arrayOf(number, documentType)
        )
    }

    fun createDocument(document: BillDocument): Long {
        require(document.documentType in listOf("bill", "quotation")) { "A valid document type is required." }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val subtotal = document.items.sumOf { it.total }
            val discount = if (document.documentType == "bill") document.discountAmount.coerceAtLeast(0.0) else 0.0
            val total = (kotlin.math.floor((subtotal - discount) * 100.0 + 0.5) / 100.0).coerceAtLeast(0.0)
            val number = document.billNumber.trim().ifBlank {
                (nextSequenceValue(db, document.documentType) + 1).toString()
            }
            val values = ContentValues().apply {
                put("document_type", document.documentType)
                put("bill_number", number)
                put("invoice_date", document.date)
                put("customer_name", document.customerName.trim())
                put("customer_address", document.customerAddress.trim())
                put("indent_no", document.indentNo.trim())
                put("po_no", document.poNo.trim())
                put("remarks", document.remarks.trim())
                put("discount_amount", discount)
                put("total_amount", total)
            }
            val id = db.insertOrThrow("documents", null, values)
            insertItems(db, id, document.items)
            saveCustomer(db, document.customerName, document.customerAddress)
            saveSequence(db, document.documentType, number)
            document.billNumber = number
            document.discountAmount = discount
            document.total = total
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun updateDocument(document: BillDocument) {
        require(document.documentType in listOf("bill", "quotation")) { "A valid document type is required." }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val subtotal = document.items.sumOf { it.total }
            val discount = if (document.documentType == "bill") document.discountAmount.coerceAtLeast(0.0) else 0.0
            val total = (kotlin.math.floor((subtotal - discount) * 100.0 + 0.5) / 100.0).coerceAtLeast(0.0)
            val values = ContentValues().apply {
                put("bill_number", document.billNumber.trim())
                put("invoice_date", document.date)
                put("customer_name", document.customerName.trim())
                put("customer_address", document.customerAddress.trim())
                put("indent_no", document.indentNo.trim())
                put("po_no", document.poNo.trim())
                put("remarks", document.remarks.trim())
                put("discount_amount", discount)
                put("total_amount", total)
            }
            db.update("documents", values, "id=?", arrayOf(document.id.toString()))
            db.delete("invoice_items", "invoice_id=?", arrayOf(document.id.toString()))
            insertItems(db, document.id, document.items)
            saveCustomer(db, document.customerName, document.customerAddress)
            saveSequence(db, document.documentType, document.billNumber)
            document.discountAmount = discount
            document.total = total
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertItems(db: SQLiteDatabase, documentId: Long, items: List<BillItem>) {
        items.forEachIndexed { index, item ->
            val values = ContentValues().apply {
                put("invoice_id", documentId)
                put("line_no", index + 1)
                put("description", item.description.trim())
                put("brand_origin", item.brandOrigin.trim())
                put("quantity", item.quantity)
                put("unit", item.unit)
                put("unit_price", item.unitPrice)
                put("line_total", item.total)
            }
            db.insertOrThrow("invoice_items", null, values)
        }
    }

    private fun saveCustomer(db: SQLiteDatabase, name: String, address: String) {
        val customerName = name.trim()
        if (customerName.isEmpty()) return
        val values = ContentValues().apply {
            put("customer_name", customerName)
            put("customer_address", address.trim())
            put("updated_at", System.currentTimeMillis())
        }
        val updated = db.update("customers", values, "customer_name=? COLLATE NOCASE", arrayOf(customerName))
        if (updated == 0) db.insertOrThrow("customers", null, values)
    }

    fun saveCustomerRecord(name: String, address: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            saveCustomer(db, name, address)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateCustomer(id: Long, name: String, address: String): Boolean {
        val values = ContentValues().apply {
            put("customer_name", name.trim())
            put("customer_address", address.trim())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.update("customers", values, "id=?", arrayOf(id.toString())) > 0
    }

    fun deleteCustomer(id: Long): Boolean =
        writableDatabase.delete("customers", "id=?", arrayOf(id.toString())) > 0

    fun customerRecords(): List<CustomerRecord> {
        val result = mutableListOf<CustomerRecord>()
        readableDatabase.rawQuery(
            "SELECT id, customer_name, customer_address FROM customers ORDER BY customer_name COLLATE NOCASE",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += CustomerRecord(cursor.getLong(0), cursor.getString(1), cursor.getString(2))
            }
        }
        return result
    }

    fun productSuggestions(): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        readableDatabase.rawQuery(
            """SELECT description, brand_origin FROM invoice_items
               WHERE TRIM(description)<>'' GROUP BY description COLLATE NOCASE, brand_origin COLLATE NOCASE
               ORDER BY MAX(id) DESC LIMIT 500""",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) result += cursor.getString(0) to cursor.getString(1)
        }
        return result
    }

    fun deleteDocument(id: Long) {
        writableDatabase.delete("documents", "id=?", arrayOf(id.toString()))
    }

    fun recentDocuments(limit: Int = 10): List<BillDocument> {
        require(limit in 1..50) { "Recent document limit must be between 1 and 50." }
        val result = mutableListOf<BillDocument>()
        readableDatabase.rawQuery(
            """SELECT id, document_type, bill_number, invoice_date, customer_name, total_amount
               FROM documents ORDER BY id DESC LIMIT ?""",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += BillDocument(
                    id = cursor.getLong(0),
                    documentType = cursor.getString(1),
                    billNumber = cursor.getString(2),
                    date = cursor.getString(3),
                    customerName = cursor.getString(4),
                    total = cursor.getDouble(5)
                )
            }
        }
        return result
    }

    fun listDocuments(
        documentType: String,
        search: String = "",
        fromDate: String = "",
        toDate: String = ""
    ): List<BillDocument> {
        val result = mutableListOf<BillDocument>()
        val conditions = mutableListOf("document_type=?")
        val arguments = mutableListOf(documentType)
        if (search.isNotBlank()) {
            conditions += "(bill_number LIKE ? OR customer_name LIKE ?)"
            arguments += "%$search%"
            arguments += "%$search%"
        }
        if (fromDate.isNotBlank()) {
            conditions += "invoice_date>=?"
            arguments += fromDate
        }
        if (toDate.isNotBlank()) {
            conditions += "invoice_date<=?"
            arguments += toDate
        }
        readableDatabase.rawQuery(
            "SELECT * FROM documents WHERE ${conditions.joinToString(" AND ")} ORDER BY invoice_date DESC, id DESC",
            arguments.toTypedArray()
        ).use { cursor ->
            val typeIndex = cursor.getColumnIndexOrThrow("document_type")
            val idIndex = cursor.getColumnIndexOrThrow("id")
            val numberIndex = cursor.getColumnIndexOrThrow("bill_number")
            val dateIndex = cursor.getColumnIndexOrThrow("invoice_date")
            val nameIndex = cursor.getColumnIndexOrThrow("customer_name")
            val addressIndex = cursor.getColumnIndexOrThrow("customer_address")
            val indentIndex = cursor.getColumnIndexOrThrow("indent_no")
            val poIndex = cursor.getColumnIndexOrThrow("po_no")
            val totalIndex = cursor.getColumnIndexOrThrow("total_amount")
            while (cursor.moveToNext()) {
                result += BillDocument(
                    id = cursor.getLong(idIndex),
                    documentType = cursor.getString(typeIndex),
                    billNumber = cursor.getString(numberIndex),
                    date = cursor.getString(dateIndex),
                    customerName = cursor.getString(nameIndex),
                    customerAddress = cursor.getString(addressIndex),
                    indentNo = cursor.getString(indentIndex),
                    poNo = cursor.getString(poIndex),
                    remarks = cursor.getString(cursor.getColumnIndexOrThrow("remarks")),
                    discountAmount = cursor.getDouble(cursor.getColumnIndexOrThrow("discount_amount")),
                    total = cursor.getDouble(totalIndex)
                )
            }
        }
        return result
    }

    fun summaryByType(documentType: String): Pair<Int, Double> =
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(total_amount), 0) FROM documents WHERE document_type=?",
            arrayOf(documentType)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) to cursor.getDouble(1) else 0 to 0.0
        }

    fun getDocument(id: Long): BillDocument? {
        val cursor = readableDatabase.rawQuery("SELECT * FROM documents WHERE id=?", arrayOf(id.toString()))
        if (!cursor.moveToFirst()) {
            cursor.close()
            return null
        }
        val document = BillDocument(
            id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
            documentType = cursor.getString(cursor.getColumnIndexOrThrow("document_type")),
            billNumber = cursor.getString(cursor.getColumnIndexOrThrow("bill_number")),
            date = cursor.getString(cursor.getColumnIndexOrThrow("invoice_date")),
            customerName = cursor.getString(cursor.getColumnIndexOrThrow("customer_name")),
            customerAddress = cursor.getString(cursor.getColumnIndexOrThrow("customer_address")),
            indentNo = cursor.getString(cursor.getColumnIndexOrThrow("indent_no")),
            poNo = cursor.getString(cursor.getColumnIndexOrThrow("po_no")),
            remarks = cursor.getString(cursor.getColumnIndexOrThrow("remarks")),
            discountAmount = cursor.getDouble(cursor.getColumnIndexOrThrow("discount_amount")),
            total = cursor.getDouble(cursor.getColumnIndexOrThrow("total_amount"))
        )
        cursor.close()

        readableDatabase.rawQuery(
            "SELECT * FROM invoice_items WHERE invoice_id=? ORDER BY line_no",
            arrayOf(id.toString())
        ).use { itemCursor ->
            while (itemCursor.moveToNext()) {
                document.items += BillItem(
                    description = itemCursor.getString(itemCursor.getColumnIndexOrThrow("description")),
                    brandOrigin = itemCursor.getString(itemCursor.getColumnIndexOrThrow("brand_origin")),
                    quantity = itemCursor.getDouble(itemCursor.getColumnIndexOrThrow("quantity")),
                    unit = itemCursor.getString(itemCursor.getColumnIndexOrThrow("unit")),
                    unitPrice = itemCursor.getDouble(itemCursor.getColumnIndexOrThrow("unit_price"))
                )
            }
        }
        return document
    }

    fun customers(): List<String> {
        return customerRecords().map { it.name }
    }

    fun addressForCustomer(name: String): String? =
        customerRecords().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.address

    fun exportTo(uri: Uri) {
        writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
        close()
        val databaseFile = appContext.getDatabasePath(ProjectBillFormat.databaseName)
        appContext.contentResolver.openOutputStream(uri)?.use { output ->
            databaseFile.inputStream().use { input -> input.copyTo(output) }
        } ?: throw IllegalStateException("Could not open the selected backup destination.")
    }

    fun restoreFrom(uri: Uri) {
        val source = File(appContext.cacheDir, "${ProjectBillFormat.projectCode.lowercase()}-pad-restore-${System.currentTimeMillis()}.sqlite")
        try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(source).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 50L * 1024 * 1024) throw IllegalArgumentException("The backup file must be 50 MB or smaller.")
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IllegalStateException("Could not read the selected backup file.")

            val backup = SQLiteDatabase.openDatabase(source.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                val integrity = backup.rawQuery("PRAGMA integrity_check", null).use {
                    if (it.moveToFirst()) it.getString(0) else ""
                }
                if (integrity != "ok") throw IllegalArgumentException("The selected file failed its SQLite integrity check.")
                val tables = mutableSetOf<String>()
                backup.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { cursor ->
                    while (cursor.moveToNext()) tables += cursor.getString(0)
                }
                if (!tables.containsAll(setOf("app_user", "documents", "invoice_items"))) {
                    throw IllegalArgumentException("The selected file is not a compatible Nilu Bill Pad backup.")
                }
                val requiredColumns = mapOf(
                    "app_user" to setOf("id", "username", "password_hash", "failed_attempts", "locked_until"),
                    "documents" to setOf("id", "document_type", "bill_number", "invoice_date", "customer_name", "customer_address", "indent_no", "po_no", "total_amount"),
                    "invoice_items" to setOf("id", "invoice_id", "line_no", "description", "brand_origin", "quantity", "unit", "unit_price", "line_total")
                )
                requiredColumns.forEach { (table, columns) ->
                    val found = mutableSetOf<String>()
                    backup.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                        while (cursor.moveToNext()) found += cursor.getString(1)
                    }
                    if (!found.containsAll(columns)) throw IllegalArgumentException("The selected file is not a compatible Nilu Bill Pad backup.")
                }
                val accountCount = backup.rawQuery("SELECT COUNT(*) FROM app_user WHERE id=1", null).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
                if (accountCount > 1) throw IllegalArgumentException("The backup contains an invalid legacy account record.")
            } finally {
                backup.close()
            }

            close()
            val databaseFile = appContext.getDatabasePath(ProjectBillFormat.databaseName)
            source.copyTo(databaseFile, overwrite = true)
            File(databaseFile.path + "-wal").delete()
            File(databaseFile.path + "-shm").delete()
        } finally {
            source.delete()
        }
    }
}
