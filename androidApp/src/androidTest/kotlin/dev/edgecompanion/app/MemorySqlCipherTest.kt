package dev.edgecompanion.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.edgecompanion.core.memory.data.MemoryRepository
import dev.edgecompanion.core.memory.model.MemoryLimits
import dev.edgecompanion.core.storage.database.EncryptedDatabaseFactory
import dev.edgecompanion.db.CompanionDatabase
import java.io.Closeable
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * P2-07 memory search on the real SQLCipher driver: the unicode61 tokenizer is available and folds non-ASCII
 * case, recall ranks relevance before its cap, and correction/forget leave no old terms in the FTS shadow
 * tables. Synthetic, randomly named fixtures only; never resolves the app's database or session, so it may run in
 * the debug or secureQa test application on a designated emulator. Requires p2MemorySqlCipher=true.
 */
@RunWith(AndroidJUnit4::class)
class MemorySqlCipherTest {
    @Before fun requireSecureQaOptInBeforeContextAccess() {
        assumeTrue("Memory SQLCipher gate requires a debuggable test application", BuildConfig.DEBUG &&
            BuildConfig.BUILD_TYPE in setOf("debug", "secureQa"))
        assumeTrue("Memory SQLCipher gate requires p2MemorySqlCipher=true",
            InstrumentationRegistry.getArguments().getString("p2MemorySqlCipher") == "true")
    }

    @Test fun unicodeRecallAndSearchFoldCaseOnSqlCipher() = fixture().use { f ->
        assertTrue(f.text("SELECT sql FROM sqlite_master WHERE name = 'memory_search'").contains("tokenize=unicode61"))
        val repo = f.repository
        val city = repo.create("Synthetic home city is Москва")
        val friend = repo.create("Synthetic friend Émile plays chess")
        val marked = repo.create("Synthetic राहुल visits the archive")
        repo.create("Synthetic र marker ह marker ल")
        assertEquals(listOf(city.id), repo.recall("What about москва?").memories.map { it.id })
        assertEquals(listOf(city.id), repo.recall("МОСКВА").memories.map { it.id })
        assertEquals(listOf(friend.id), repo.recall("emile").memories.map { it.id })
        assertEquals(listOf(city), repo.list("москва").items)
        assertEquals(listOf(friend), repo.list("ÉMILE").items)
        assertEquals(listOf(marked.id), repo.recall("Where does राहुल live?").memories.map { it.id })
        assertEquals(listOf(marked), repo.list("राहुल").items)
        f.assertEncryptedOnDisk("Москва".toByteArray(Charsets.UTF_8))
    }

    @Test fun recallRanksRelevanceBeforeTheCapOnSqlCipher() = fixture().use { f ->
        val repo = f.repository
        val best = repo.create("Synthetic garden roses are red")
        repeat(30) { repo.create("Synthetic garden fact $it") }
        val recall = repo.recall("Are the garden roses red?")
        assertEquals(MemoryLimits.RECALL_CANDIDATES, recall.memories.size)
        assertEquals(best.id, recall.memories.first().id)
    }

    @Test fun correctionAndForgetLeaveNoShadowTermsOnSqlCipher() = fixture().use { f ->
        val repo = f.repository
        fun shadowHits(term: String) = f.scalar("""SELECT
            (SELECT count(*) FROM memory_search_segdir WHERE instr(root, CAST('$term' AS BLOB)) > 0) +
            (SELECT count(*) FROM memory_search_segments WHERE instr(block, CAST('$term' AS BLOB)) > 0)""")
        val old = repo.create("zebraterm")
        val kept = repo.create("balconyterm")
        assertTrue(shadowHits("zebraterm") > 0)
        val corrected = repo.correct(old.id, old.revision, "citrasterm")
        assertEquals(0L, shadowHits("zebraterm"))
        assertTrue(shadowHits("citrasterm") > 0)
        repo.forget(corrected.id, corrected.revision)
        assertEquals(0L, shadowHits("citrasterm"))
        assertTrue(shadowHits("balconyterm") > 0)
        assertEquals(listOf(kept), repo.list("balconyterm").items)
    }

    private fun fixture(): Fixture {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(BuildConfig.APPLICATION_ID, context.packageName)
        return Fixture(context)
    }

    private class Fixture(private val context: Context) : Closeable {
        private val name = "memory-sqlcipher-test-${UUID.randomUUID()}.db"
        private var driver: SqlDriver? = null
        private var clock = 100L
        val repository get() = MemoryRepository(CompanionDatabase(checkNotNull(driver))) { clock++ }

        init {
            try {
                driver = EncryptedDatabaseFactory.open(context, name)
                check(scalar("PRAGMA user_version") == CompanionDatabase.Schema.version)
            } catch (failure: Exception) {
                try { close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun scalar(sql: String): Long = checkNotNull(driver).executeQuery(null, sql, { cursor ->
            check(cursor.next().value)
            QueryResult.Value(checkNotNull(cursor.getLong(0)))
        }, 0).value

        fun text(sql: String): String = checkNotNull(driver).executeQuery(null, sql, { cursor ->
            check(cursor.next().value)
            QueryResult.Value(checkNotNull(cursor.getString(0)))
        }, 0).value

        fun assertEncryptedOnDisk(marker: ByteArray) {
            val previous = driver
            driver = null
            previous?.close()
            val bytes = context.getDatabasePath(name).readBytes()
            try {
                assertFalse(bytes.toString(Charsets.ISO_8859_1).startsWith("SQLite format 3"))
                assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(marker.toString(Charsets.ISO_8859_1)))
            } finally { bytes.fill(0) }
        }

        override fun close() {
            val cleanup = listOf<() -> Unit>(
                { val previous = driver; driver = null; previous?.close(); Unit },
                {
                    context.deleteDatabase(name)
                    val path = context.getDatabasePath(name).path
                    listOf("", "-wal", "-shm", "-journal").forEach { check(!File(path + it).exists()) }
                },
                { listOf(".key", ".key.bak", ".key.new").forEach { val file = File(context.noBackupFilesDir, name + it)
                    file.delete(); check(!file.exists()) } },
                { KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    deleteEntry("dev.edgecompanion.database.$name")
                    check(!containsAlias("dev.edgecompanion.database.$name"))
                }; Unit },
            )
            var failure: Exception? = null
            cleanup.forEach { action ->
                try { action() }
                catch (error: Exception) {
                    val first = failure
                    if (first == null) failure = error else first.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
}
