package com.galiais.agent.acceptance

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.fs.SqliteEditorEngine
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class StorageRoundTripTest {
    @Test fun editOneTablePreservesBlobAndOtherTable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = File.createTempFile("editor-", ".db", context.cacheDir)
        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                for (tbl in listOf("first_table", "second_table")) {
                    db.execSQL("CREATE TABLE $tbl(label TEXT, payload BLOB)")
                    db.execSQL("INSERT INTO $tbl VALUES ('before', X'00CAFEFF')")
                }
            }
            val page = SqliteEditorEngine.queryTablePage(dbFile, "first_table")
            assertNull(page.editableTable("second_table", true))
            assertFalse(page.canEditCell(0, 1))
            val id = requireNotNull(page.rowIds.first())
            SqliteEditorEngine.updateCell(dbFile, "first_table", id, "label", "after")
            assertTrue(runCatching { SqliteEditorEngine.updateCell(dbFile, "first_table", id, "payload", "bad") }.isFailure)
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT label,typeof(payload),length(payload),hex(payload) FROM first_table", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("after", it.getString(0))
                    assertEquals("blob", it.getString(1))
                    assertEquals(4, it.getInt(2))
                    assertEquals("00CAFEFF", it.getString(3))
                }
                db.rawQuery("SELECT label FROM second_table", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("before", it.getString(0))
                }
            }
        } finally {
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }
}
