package com.galiais.agent.engine.fs

import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import java.io.PushbackReader
import java.io.StringReader

data class SqliteObjectInfo(val type: String, val name: String, val tableName: String, val sql: String, val rowCount: Long = -1L)
data class SqliteSchemaSnapshot(val tables: List<SqliteObjectInfo>, val views: List<SqliteObjectInfo>,
    val indexes: List<SqliteObjectInfo>, val triggers: List<SqliteObjectInfo>, val pageSize: Long, val dbVersion: Int)
data class SqliteColumnMeta(val name: String, val type: String, val notNull: Boolean, val defaultValue: String?, val isPrimaryKey: Boolean)
data class SqliteQueryResult(val columns: List<String>, val rows: List<List<String?>>, val rowIds: List<Long?>,
    val affectedRows: Int = 0, val isMutation: Boolean = false, val elapsedMs: Long = 0L,
    val sourceTable: String? = null, val blobCells: Set<Pair<Int, Int>> = emptySet()) {
    fun editableTable(selected: String?, writable: Boolean): String? =
        sourceTable?.takeIf { writable && it == selected }

    fun canEditCell(row: Int, column: Int): Boolean =
        rowIds.getOrNull(row) != null && column in columns.indices && (row to column) !in blobCells
}

object SqliteEditorEngine {
    private fun db(file: File, write: Boolean = false): SQLiteDatabase {
        require(file.isFile)
        return SQLiteDatabase.openDatabase(file.path, null, if (write) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.OPEN_READONLY)
    }

    private fun id(value: String): String {
        require(value.isNotEmpty() && '\u0000' !in value)
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    private fun SQLiteDatabase.number(sql: String) = DatabaseUtils.longForQuery(this, sql, null)

    private fun objects(db: SQLiteDatabase): List<SqliteObjectInfo> {
        val sql = "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT GLOB 'sqlite_*' ORDER BY name"
        return db.rawQuery(sql, null).use { c -> buildList {
            while (c.moveToNext()) add(SqliteObjectInfo(c.getString(0), c.getString(1), c.getString(2), c.getString(3).orEmpty()))
        } }
    }

    fun inspectSchema(file: File): SqliteSchemaSnapshot = db(file).use { db ->
        val objects = objects(db).groupBy { it.type }
        val tables = objects["table"].orEmpty().map { it.copy(rowCount = db.number("SELECT COUNT(*) FROM ${id(it.name)}")) }
        SqliteSchemaSnapshot(tables, objects["view"].orEmpty(), objects["index"].orEmpty(), objects["trigger"].orEmpty(),
            db.number("PRAGMA page_size"), db.version)
    }

    private fun columns(db: SQLiteDatabase, table: String) =
        db.rawQuery("PRAGMA table_info(${id(table)})", null).use { c -> buildList {
            while (c.moveToNext()) add(SqliteColumnMeta(c.getString(1), c.getString(2).orEmpty(),
                c.getInt(3) != 0, c.getString(4), c.getInt(5) != 0))
        } }

    fun getTableColumns(file: File, table: String): List<SqliteColumnMeta> = db(file).use { columns(it, table) }

    private fun rowIdAlias(db: SQLiteDatabase, table: String): String? {
        val isTable = db.rawQuery("SELECT type FROM sqlite_master WHERE name=? COLLATE NOCASE", arrayOf(table))
            .use { it.moveToFirst() && it.getString(0) == "table" }
        if (!isTable) return null
        val names = db.rawQuery("SELECT * FROM ${id(table)} LIMIT 0", null).use { it.columnNames }
        val alias = listOf("rowid", "_rowid_", "oid").firstOrNull { names.none { name -> name.equals(it, true) } } ?: return null
        return try {
            db.rawQuery("SELECT $alias FROM ${id(table)} LIMIT 0", null).use { it.columnNames }
            alias
        } catch (_: SQLiteException) { null }
    }

    private fun Cursor.cell(index: Int): String? = when (getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_BLOB -> "X'${getBlob(index).toFsHex()}'"
        else -> getString(index)
    }

    private fun Cursor.result(hasId: Boolean = false): SqliteQueryResult {
        val start = if (hasId) 1 else 0
        val rows = mutableListOf<List<String?>>()
        val ids = mutableListOf<Long?>()
        val blobs = mutableSetOf<Pair<Int, Int>>()
        while (moveToNext()) {
            ids += if (hasId) getLong(0) else null
            rows += (start until columnCount).map {
                if (hasId && getType(it) == Cursor.FIELD_TYPE_BLOB) blobs.add(rows.size to (it - start))
                cell(it)
            }
        }
        return SqliteQueryResult(columnNames.drop(start), rows, ids, blobCells = blobs)
    }


    fun queryTablePage(file: File, table: String, limit: Int = 100, offset: Int = 0, search: String? = null,
                       orderBy: String? = null, desc: Boolean = false): SqliteQueryResult = db(file).use { db ->
        require(limit >= 0 && offset >= 0)
        val cols = db.rawQuery("SELECT * FROM ${id(table)} LIMIT 0", null).use { it.columnNames.toList() }
        val alias = rowIdAlias(db, table)
        val filter = !search.isNullOrEmpty()
        val sql = buildString {
            append("SELECT ")
            if (alias != null) append("$alias,")
            append("* FROM ${id(table)}")
            if (filter) append(cols.joinToString(" OR ", " WHERE ") { "instr(lower(CAST(${id(it)} AS TEXT)), lower(?)) > 0" })
            if (orderBy != null) {
                require(orderBy in cols)
                append(" ORDER BY ${id(orderBy)} ${if (desc) "DESC" else "ASC"}")
            } else if (alias != null) append(" ORDER BY $alias")
            append(" LIMIT $limit OFFSET $offset")
        }
        val args = if (filter) Array(cols.size) { search.orEmpty() } else null
        db.rawQuery(sql, args).use { it.result(alias != null).copy(sourceTable = table) }
    }

    fun executeSql(file: File, sql: String, allowWrite: Boolean): SqliteQueryResult = db(file, allowWrite).use { db ->
        val start = System.nanoTime()
        val keyword = sql.trimStart().takeWhile(Char::isLetter).uppercase()
        if (!allowWrite) {
            require(keyword in setOf("SELECT", "WITH", "VALUES", "EXPLAIN") ||
                Regex("""(?i)\s*pragma\s+(?:table_info|table_xinfo|index_list|index_info|foreign_key_list)\s*\([^;]*\)\s*;?\s*""").matches(sql) ||
                Regex("""(?i)\s*pragma\s+(?:page_size|user_version|database_list|schema_version|integrity_check)\s*;?\s*""").matches(sql)) {
                "Write access required"
            }
            db.execSQL("PRAGMA query_only=ON")
        }
        val changesBefore = db.number("SELECT total_changes()")
        val data = db.rawQuery(sql, null).use { c ->
            if (c.columnCount > 0) c.result() else {
                require(allowWrite)
                db.execSQL(sql)
                SqliteQueryResult(emptyList(), emptyList(), emptyList(), isMutation = true)
            }
        }
        val changed = (db.number("SELECT total_changes()") - changesBefore).toInt()
        data.copy(affectedRows = changed, isMutation = data.isMutation || changed > 0, elapsedMs = (System.nanoTime() - start) / 1_000_000)
    }

    fun updateCell(file: File, table: String, rowId: Long, column: String, newValue: String?) = db(file, true).use { db ->
        val alias = requireNotNull(rowIdAlias(db, table)) { "No usable rowid" }
        db.compileStatement("UPDATE ${id(table)} SET ${id(column)}=? WHERE $alias=? AND typeof(${id(column)}) <> 'blob'").use {
            if (newValue == null) it.bindNull(1) else it.bindString(1, newValue)
            it.bindLong(2, rowId)
            it.executeUpdateDelete().also { count -> check(count == 1) { "记录已变化或为二进制字段，请刷新" } }
        }
    }

    private fun insert(db: SQLiteDatabase, table: String, values: Map<String, String?>): Long {
        val clause = if (values.isEmpty()) "DEFAULT VALUES" else
            values.keys.joinToString(",", "(", ")") { id(it) } + " VALUES " + values.keys.joinToString(",", "(", ")") { "?" }
        return db.compileStatement("INSERT INTO ${id(table)} $clause").use { stmt ->
            values.values.forEachIndexed { index, value ->
                if (value == null) stmt.bindNull(index + 1) else stmt.bindString(index + 1, value)
            }
            stmt.executeInsert()
        }
    }

    fun insertRow(file: File, table: String, values: Map<String, String?>): Long = db(file, true).use { insert(it, table, values) }

    private inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        try { return block().also { setTransactionSuccessful() } } finally { endTransaction() }
    }

    fun deleteRows(file: File, table: String, rowIds: List<Long>): Int = db(file, true).use { db ->
        val alias = requireNotNull(rowIdAlias(db, table)) { "No usable rowid" }
        db.transaction {
            rowIds.distinct().chunked(500).sumOf { batch ->
                val marks = batch.joinToString(",") { "?" }
                db.delete(id(table), "$alias IN ($marks)", batch.map(Long::toString).toTypedArray())
            }
        }
    }

    fun escapeCsvField(value: String?): String {
        val s = value.orEmpty()
        return if (s.any { it in ",\"\r\n" }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    private fun record(input: PushbackReader): List<String>? {
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var closed = false
        var started = false
        while (true) {
            val ch = input.read()
            if (ch == -1) {
                require(!quoted) { "Unterminated CSV field" }
                return if (started) fields + field.toString() else null
            }
            started = true
            val c = ch.toChar()
            if (quoted && c == '"') {
                val next = input.read()
                if (next == '"'.code) field.append('"') else {
                    if (next >= 0) input.unread(next)
                    quoted = false
                    closed = true
                }
            } else if (quoted) field.append(c) else when (c) {
                ',' -> { fields += field.toString(); field.clear(); closed = false }
                '\r', '\n' -> {
                    if (c == '\r') {
                        val next = input.read()
                        if (next >= 0 && next != '\n'.code) input.unread(next)
                    }
                    return fields + field.toString()
                }
                '"' -> { require(field.isEmpty() && !closed); quoted = true }
                else -> { require(!closed); field.append(c) }
            }
        }
    }

    fun parseCsvLine(line: String): List<String> = PushbackReader(StringReader(line)).use {
        val row = record(it) ?: listOf("")
        require(it.read() == -1) { "Expected one CSV record" }
        row
    }

    fun exportTableToCsv(file: File, table: String, outFile: File): Int {
        require(file.canonicalFile != outFile.canonicalFile)
        return db(file).use { db -> writeFsAtomically(outFile) { stage ->
            stage.bufferedWriter().use { output -> db.rawQuery("SELECT * FROM ${id(table)}", null).use { c ->
                output.appendLine(c.columnNames.joinToString(",") { escapeCsvField(it) })
                var count = 0
                while (c.moveToNext()) {
                    output.appendLine((0 until c.columnCount).joinToString(",") { escapeCsvField(c.cell(it)) })
                    count++
                }
                count
            } }
        } }
    }

    private fun Cursor.literal(i: Int): String = when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> "NULL"
        Cursor.FIELD_TYPE_INTEGER -> getLong(i).toString()
        Cursor.FIELD_TYPE_FLOAT -> getDouble(i).toString()
        Cursor.FIELD_TYPE_BLOB -> "X'${getBlob(i).toFsHex()}'"
        else -> getString(i).let { if ('\u0000' in it) "CAST(X'${it.toByteArray().toFsHex()}' AS TEXT)"
            else "'" + it.replace("'", "''") + "'" }
    }

    fun exportDatabaseToSql(file: File, outFile: File, tables: List<String>? = null): Int {
        require(file.canonicalFile != outFile.canonicalFile)
        return db(file).use { db -> writeFsAtomically(outFile) { stage ->
            stage.bufferedWriter().use { out ->
                db.execSQL("BEGIN")
                try {
                    out.appendLine("BEGIN TRANSACTION;")
                    val schema = objects(db).filter { tables == null || it.tableName in tables }
                    var count = 0
                    for (table in schema.filter { it.type == "table" }) {
                        out.appendLine(table.sql + ";")
                        val cols = columns(db, table.name).joinToString(",") { id(it.name) }
                        val name = id(table.name)
                        db.rawQuery("SELECT $cols FROM $name", null).use { c ->
                            while (c.moveToNext()) {
                                val values = (0 until c.columnCount).joinToString(",") { c.literal(it) }
                                out.appendLine("INSERT INTO $name ($cols) VALUES ($values);")
                                count++
                            }
                        }
                    }
                    schema.filter { it.type != "table" && it.sql.isNotBlank() }.forEach { out.appendLine(it.sql + ";") }
                    out.appendLine("PRAGMA user_version=${db.version};")
                    out.appendLine("COMMIT;")
                    count
                } finally { db.execSQL("END") }
            }
        } }
    }

    fun importCsvToTable(file: File, table: String, csvFile: File, hasHeader: Boolean = true,
                         emptyAsNull: Boolean = true, columnMapping: Map<Int, String>? = null): Int =
        db(file, true).use { db -> PushbackReader(csvFile.bufferedReader()).use { input ->
            db.transaction {
                val first = record(input) ?: return@transaction 0
                val cols = columns(db, table).map { it.name }
                val header = if (hasHeader) first.mapIndexed { i, s -> if (i == 0) s.removePrefix("\uFEFF") else s } else cols
                val mapping = columnMapping ?: header.withIndex().associate { it.index to it.value }
                require(mapping.isNotEmpty() && mapping.values.all { it in cols } && mapping.values.distinct().size == mapping.size)
                var row = if (hasHeader) record(input) else first
                var count = 0
                while (row != null) {
                    val fields = row
                    if (columnMapping == null) require(fields.size == mapping.size) { "CSV column count mismatch" }
                    insert(db, table, mapping.entries.associate { (i, name) ->
                        name to fields[i].takeUnless { emptyAsNull && it.isEmpty() }
                    })
                    count++
                    row = record(input)
                }
                count
            }
        } }
}
