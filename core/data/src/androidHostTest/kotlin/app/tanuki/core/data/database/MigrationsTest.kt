package app.tanuki.core.data.database

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Builds a database from each exported schema N.json (1..17), migrates it to the current version with
 * the real [MIGRATIONS], and lets Room's open-time validation throw on any schema mismatch. Version 1
 * is also seeded with a manga and a chapter that must survive.
 */
class MigrationsTest {
    private val schemaDir = File("schemas/app.tanuki.core.data.database.TanukiDatabase")

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(File(schemaDir, "$version.json").readText()).jsonObject["database"]!!.jsonObject

    private fun <T> SQLiteConnection.query(sql: String, read: (androidx.sqlite.SQLiteStatement) -> T): List<T> {
        val stmt = prepare(sql)
        try {
            return buildList { while (stmt.step()) add(read(stmt)) }
        } finally {
            stmt.close()
        }
    }

    /** Creates [file] exactly as Room would have at [version], optionally running [seed] on it. */
    private fun createAt(version: Int, file: File, seed: (SQLiteConnection) -> Unit = {}) {
        val db = schema(version)
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            for (e in db["entities"]!!.jsonArray) {
                val entity = e.jsonObject
                val table = entity["tableName"]!!.jsonPrimitive.content
                conn.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                for (i in entity["indices"]?.jsonArray.orEmpty()) {
                    conn.execSQL(i.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            for (v in db["views"]?.jsonArray.orEmpty()) {
                conn.execSQL(v.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${VIEW_NAME}", v.jsonObject["viewName"]!!.jsonPrimitive.content))
            }
            for (q in db["setupQueries"]!!.jsonArray) conn.execSQL(q.jsonPrimitive.content)
            seed(conn)
            conn.execSQL("PRAGMA user_version = $version")
        } finally {
            conn.close()
        }
    }

    /** Opens [file] through Room with the real migrations; returns the stored identity hash. */
    private fun migrate(file: File): String {
        // Room's Android builder only needs a Context to resolve the db path; the bundled driver does the I/O.
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val db = Room.databaseBuilder<TanukiDatabase>(context, file.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .addMigrations(*MIGRATIONS)
            .build()
        try {
            return runBlocking {
                db.useReaderConnection { c ->
                    c.usePrepared("SELECT identity_hash FROM room_master_table") { it.step(); it.getText(0) }
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun everyVersionMigratesToLatestAndKeepsData() {
        val latest = schema(18)
        for (from in 1..17) {
            val file = File.createTempFile("migration-$from-", ".db")
            try {
                createAt(from, file) { c ->
                    if (from == 1) {
                        c.execSQL("INSERT INTO sources (id, source_id, lang, name, url) VALUES ('s1', 'src', 'en', 'Src', 'https://s')")
                        c.execSQL(
                            "INSERT INTO manga (id, source, title, author, description, cover_url, cover_last_modified, url, reading_mode, publish_status) " +
                                "VALUES ('m1', 's1', 'Title', 'Auth', 'Desc', 'https://c', 7, '/m1', 'Default', 'Ongoing')",
                        )
                        c.execSQL("INSERT INTO chapters (id, manga_id, chapter_number, name, url, date_upload, date_fetch) VALUES ('c1', 'm1', 1.5, 'Ch 1.5', '/c1', 100, 200)")
                    }
                }
                assertEquals(latest["identityHash"]!!.jsonPrimitive.content, migrate(file), "identity hash after migrating from v$from")
                if (from == 1) {
                    val conn = BundledSQLiteDriver().open(file.absolutePath)
                    try {
                        assertEquals(listOf("Title|Auth|/m1|https://c"), conn.query("SELECT title, author, url, cover_url FROM manga WHERE id='m1'") { "${it.getText(0)}|${it.getText(1)}|${it.getText(2)}|${it.getText(3)}" })
                        assertEquals(listOf("Ch 1.5|/c1|1.5|200"), conn.query("SELECT name, url, chapter_number, date_fetch FROM chapters WHERE id='c1'") { "${it.getText(0)}|${it.getText(1)}|${it.getDouble(2)}|${it.getLong(3)}" })
                    } finally {
                        conn.close()
                    }
                }
            } finally {
                file.delete()
                File(file.path + "-wal").delete()
                File(file.path + "-shm").delete()
            }
        }
    }
}
