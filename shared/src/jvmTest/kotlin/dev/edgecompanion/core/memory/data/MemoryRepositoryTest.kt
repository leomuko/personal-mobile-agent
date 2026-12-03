package dev.edgecompanion.core.memory.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.model.*
import dev.edgecompanion.core.conversation.session.GroundedPrompt
import dev.edgecompanion.core.inference.ChatContextProfile
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.core.sources.data.SourcesRepository
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.db.CompanionDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.*

/** Synthetic facts only. */
class MemoryRepositoryTest {
    private var clock = 100L
    private fun withDb(block: (JdbcSqliteDriver, CompanionDatabase, MemoryRepository) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            CompanionDatabase.Schema.create(driver)
            val db = CompanionDatabase(driver)
            block(driver, db, MemoryRepository(db) { clock++ })
        } finally { driver.close() }
    }
    private fun JdbcSqliteDriver.scalar(sql: String): Long = executeQuery(null, sql, {
        it.next(); QueryResult.Value(it.getLong(0)!!) }, 0).value
    private fun JdbcSqliteDriver.texts(sql: String): List<String?> = executeQuery(null, sql, { cursor ->
        QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0)) }) }, 0).value

    @Test fun createInspectSearchAndPageConfirmedMemories() = withDb { _, db, repo ->
        val store = SqlConversationStore(db)
        val user = store.submitUserMessage("Synthetic: my cat is called Pixel", 1)
        val entry = repo.create("  Synthetic   favourite\ncolour is teal ")
        assertEquals("Synthetic favourite colour is teal", entry.text)
        assertEquals(MemoryOrigin.USER_ENTRY, entry.origin)
        val fromMessage = repo.create("Synthetic cat is called Pixel", user.id)
        assertEquals(MemoryOrigin.USER_MESSAGE, fromMessage.origin)
        assertEquals(listOf(fromMessage, entry), repo.list().items)
        assertEquals(listOf(entry), repo.list("teal").items)
        assertEquals(emptyList(), repo.list("absent").items)
        assertEquals(emptyList(), repo.list("!!!").items)
        val detail = repo.detail(fromMessage.id)
        assertEquals(true, detail.originMessageVisible)
        assertEquals(listOf(MemoryRevisionInfo(1, true, MemoryOrigin.USER_MESSAGE, user.id, fromMessage.createdAt, null)), detail.history)
        assertNull(repo.detail(entry.id).originMessageVisible)
        // Clearing visible chat keeps memories; provenance then reads as no longer visible.
        store.clear()
        assertEquals(false, repo.detail(fromMessage.id).originMessageVisible)
        assertEquals(2, repo.list().items.size)
        repeat(MemoryLimits.PAGE) { repo.create("Synthetic paged fact $it") }
        val first = repo.list()
        assertEquals(MemoryLimits.PAGE, first.items.size)
        assertEquals(2, repo.list(before = first.next).items.size)
    }

    @Test fun assistantMessageOriginIsRecordedAndMissingOriginsAreRejected() = withDb { _, db, repo ->
        val store = SqlConversationStore(db)
        val user = store.submitUserMessage("Question", 1, RequestScope.ORDINARY, "turn")
        assertTrue(store.completeAssistantTurn("turn", "Synthetic assistant statement", 2))
        val assistant = store.messages().last()
        assertEquals(MemoryOrigin.ASSISTANT_MESSAGE, repo.create("Synthetic reviewed statement", assistant.id).origin)
        assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { repo.create("Synthetic", 999) }.error)
        assertTrue(user.id < assistant.id)
    }

    @Test fun invalidTextIsRejectedBeforeAnyWrite() = withDb { driver, _, repo ->
        for (bad in listOf("", "   ", "a\u0000b", "x <|turn> y", "@@@ PASSAGE 1", "BEGIN PASSAGES", "\uD800 broken"))
            assertEquals(MemoryError.INVALID_TEXT, assertFailsWith<MemoryException> { repo.create(bad) }.error, bad)
        assertEquals(MemoryError.LIMIT, assertFailsWith<MemoryException> { repo.create("é".repeat(201)) }.error)
        assertEquals(0, driver.scalar("SELECT count(*) FROM memory"))
    }

    @Test fun savedWhitespaceMatchesTheOneLinePromptContract() = withDb { _, _, repo ->
        val fact = repo.create("\tSynthetic\u000B\u000C\r\nlocker\u0085is\u2028in\u2029hall\u00A0B\t")
        assertEquals("Synthetic locker is in hall B", fact.text)
        assertEquals(listOf(fact.text), repo.recall("locker").memories.map { it.text })
        for (control in listOf('\u001C', '\u001D', '\u001E', '\u001F', '\u007F', '\u0081', '\u009F', '\u200D')) {
            assertEquals(MemoryError.INVALID_TEXT,
                assertFailsWith<MemoryException> { repo.create("Before${control}after") }.error)
        }
    }

    @Test fun saveRejectsJoinControlsAndSupplementaryFormatCharacters() = withDb { _, _, repo ->
        val original = repo.create("Synthetic reviewed fact")
        for (text in listOf("می\u200Cروم", "👩\u200D💻", "Synthetic\uDB40\uDC20 fact", "Synthetic\uD804\uDCBD fact")) {
            assertEquals(MemoryError.INVALID_TEXT, assertFailsWith<MemoryException> { repo.create(text) }.error)
            assertEquals(MemoryError.INVALID_TEXT, assertFailsWith<MemoryException> {
                repo.correct(original.id, original.revision, text)
            }.error)
        }
        assertEquals(listOf(original), repo.list().items)
    }

    @Test fun individuallyRecallableByteLimitAgreesWithThePromptAssembler() = withDb { _, _, repo ->
        val bodyBytes = MemoryLimits.TEXT_UTF8_BYTES - "Locker ".length
        val text = "Locker " + "é".repeat(bodyBytes / 2) + "x".repeat(bodyBytes % 2)
        assertEquals(MemoryLimits.TEXT_UTF8_BYTES, text.encodeToByteArray().size)
        val saved = repo.create(text)
        val candidates = repo.recall("locker").memories.map { it.text }
        val grounded = GroundedPrompt.assemble("Where is my locker?", emptyList(), "boundary", ChatContextProfile.STANDARD,
            RequestScope.ORDINARY, emptyList(), memories = candidates)
        assertEquals(listOf(0), grounded.memoriesUsed)
        assertContains(grounded.request.messages.last().text, text)
        assertEquals(MemoryError.LIMIT, assertFailsWith<MemoryException> { repo.create(text + "x") }.error)
        assertEquals(MemoryError.LIMIT, assertFailsWith<MemoryException> { repo.correct(saved.id, 1, text + "x") }.error)
    }

    @Test fun correctionSupersedesKeepsIdRemovesOldTextAndSearchAndAdvancesTheFence() = withDb { driver, db, repo ->
        val store = SqlConversationStore(db)
        val memory = repo.create("Synthetic dentist is on Tuesday")
        store.submitUserMessage("Synthetic chat about Tuesday", 2)
        val corrected = repo.correct(memory.id, 1, "Synthetic dentist is on Thursday")
        assertEquals(memory.id, corrected.id)
        assertEquals(2, corrected.revision)
        assertEquals(MemoryOrigin.CORRECTION, corrected.origin)
        assertEquals(1, store.contextEpoch())
        assertEquals(store.messages().last().id, store.messageFence())
        assertEquals(listOf("Synthetic dentist is on Thursday", null),
            driver.texts("SELECT text FROM memory_revision WHERE memory_id = ${memory.id} ORDER BY revision DESC"))
        assertEquals(emptyList(), repo.list("Tuesday").items)
        assertEquals(listOf(corrected), repo.list("Thursday").items)
        assertTrue(repo.recall("When is the dentist Tuesday").memories.none { it.text.contains("Tuesday") })
        assertEquals(listOf(true, false), repo.detail(memory.id).history.map { it.current })
        // A stale revision cannot apply a guessed change; an unchanged text does not reset context.
        assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> { repo.correct(memory.id, 1, "Other") }.error)
        assertEquals(corrected, repo.correct(memory.id, 2, "Synthetic dentist is on Thursday"))
        assertEquals(1, store.contextEpoch())
        // Superseded metadata is bounded.
        var revision = 2L
        repeat(15) { revision = repo.correct(memory.id, revision, "Synthetic value $it").revision }
        assertEquals(1L + MemoryLimits.SUPERSEDED_KEPT, driver.scalar("SELECT count(*) FROM memory_revision WHERE memory_id = ${memory.id}"))
        assertEquals(16, store.contextEpoch())
    }

    @Test fun forgetLeavesATextFreeTombstoneAndKeepsIndependentMemories() = withDb { driver, db, repo ->
        val store = SqlConversationStore(db)
        val user = store.submitUserMessage("Synthetic: my locker code is nine", 1)
        val forgotten = repo.create("Synthetic locker code is nine", user.id)
        val kept = repo.create("Synthetic locker is in hall B")
        assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> { repo.forget(forgotten.id, 2) }.error)
        assertEquals(0, store.contextEpoch())
        repo.forget(forgotten.id, 1)
        assertEquals(1, store.contextEpoch())
        assertEquals(user.id, store.messageFence())
        assertEquals(listOf(kept), repo.list().items)
        assertEquals(listOf(kept.id), repo.recall("locker").memories.map { it.id })
        assertEquals(0, driver.scalar("SELECT count(*) FROM memory_revision WHERE memory_id = ${forgotten.id}"))
        assertEquals(0, driver.scalar("SELECT count(*) FROM memory_search WHERE text MATCH 'nine'"))
        assertEquals(1, driver.scalar("SELECT count(*) FROM memory WHERE status = 'FORGOTTEN'"))
        assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { repo.detail(forgotten.id) }.error)
        assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { repo.forget(forgotten.id, 1) }.error)
        assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { repo.correct(forgotten.id, 1, "x") }.error)
        // Visible history is unchanged; IDs are never reused.
        assertEquals(listOf("Synthetic: my locker code is nine"), store.messages().map { it.text })
        assertTrue(repo.create("Synthetic new fact").id > kept.id)
    }

    @Test fun correctionAndForgetRemoveLogicalFtsShadowTermsWithOtherMemoriesPresent() = withDb { driver, _, repo ->
        fun shadowHits(term: String) = driver.scalar("""SELECT
            (SELECT count(*) FROM memory_search_segdir WHERE instr(root, CAST('$term' AS BLOB)) > 0) +
            (SELECT count(*) FROM memory_search_segments WHERE instr(block, CAST('$term' AS BLOB)) > 0)
        """)
        val old = repo.create("zebraterm")
        val kept = repo.create("balconyterm")
        assertTrue(shadowHits("zebraterm") > 0)
        val corrected = repo.correct(old.id, old.revision, "citrasterm")
        assertEquals(0, shadowHits("zebraterm"))
        assertTrue(shadowHits("citrasterm") > 0)
        assertTrue(shadowHits("balconyterm") > 0)
        assertEquals(listOf(corrected), repo.list("citrasterm").items)
        repo.forget(corrected.id, corrected.revision)
        assertEquals(0, shadowHits("citrasterm"))
        assertTrue(shadowHits("balconyterm") > 0)
        assertEquals(listOf(kept), repo.list("balconyterm").items)
    }

    @Test fun quotaCountsConfirmedRecordsOnly() = withDb { driver, _, repo ->
        driver.execute(null, "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ${MemoryLimits.RECORDS - 1}) " +
            "INSERT INTO memory(status, revision, created_at, updated_at) SELECT 'CONFIRMED', 1, 1, 1 FROM n", 0)
        val last = repo.create("Synthetic thousandth fact")
        assertEquals(MemoryError.QUOTA, assertFailsWith<MemoryException> { repo.create("Synthetic overflow") }.error)
        repo.forget(last.id, 1)
        repo.create("Synthetic fits again")
        assertEquals(MemoryLimits.RECORDS, driver.scalar("SELECT count(*) FROM memory WHERE status = 'CONFIRMED'"))
    }

    @Test fun recallIsBoundedToContentTermMatchesAndRanksCoverage() = withDb { _, db, repo ->
        repeat(30) { repo.create("Synthetic garden fact $it") }
        val best = repo.create("Synthetic garden roses are red")
        val recall = repo.recall("What colour are the garden roses?")
        assertEquals(MemoryLimits.RECALL_CANDIDATES, recall.memories.size)
        assertEquals(best.id, recall.memories.first().id)
        assertEquals(emptyList(), repo.recall("what is it?").memories)
        db.libraryQueries.advanceContext()
        assertEquals(1, repo.recall("garden").contextEpoch)
    }

    @Test fun recallRanksRelevanceBeforeTheCandidateCapWhenTheBestMatchIsOldest() = withDb { _, _, repo ->
        val best = repo.create("Synthetic garden roses are red")
        repeat(30) { repo.create("Synthetic garden fact $it") }
        val recall = repo.recall("Are the garden roses red?")
        assertEquals(MemoryLimits.RECALL_CANDIDATES, recall.memories.size)
        assertEquals(best.id, recall.memories.first().id)
        // Equal coverage falls back to the most recently updated memory, deterministically.
        assertEquals((30 downTo 12).map { "Synthetic garden fact ${it - 1}" }, recall.memories.drop(1).map { it.text })
    }

    @Test fun recallAndSearchFoldCaseAndDiacriticsForNonAsciiScripts() = withDb { driver, _, repo ->
        assertContains(driver.texts("SELECT sql FROM sqlite_master WHERE name = 'memory_search'").single()!!, "tokenize=unicode61")
        val city = repo.create("Synthetic home city is Москва")
        val friend = repo.create("Synthetic friend Émile plays chess")
        assertEquals(listOf(city.id), repo.recall("What about москва?").memories.map { it.id })
        assertEquals(listOf(city.id), repo.recall("МОСКВА").memories.map { it.id })
        assertEquals(listOf(friend.id), repo.recall("Does émile like chess?").memories.map { it.id })
        assertEquals(listOf(friend.id), repo.recall("emile").memories.map { it.id })
        assertEquals(listOf(city), repo.list("москва").items)
        assertEquals(listOf(friend), repo.list("ÉMILE").items)
    }

    @Test fun recallAndSearchKeepCombiningMarksInAWord() = withDb { _, _, repo ->
        val fact = repo.create("Synthetic राहुल visits the archive")
        repo.create("Synthetic र marker ह marker ल")
        assertEquals(listOf("राहुल", "live"), MemoryRules.recallTerms("Where does राहुल live?"))
        assertEquals(listOf(fact.id), repo.recall("Where does राहुल live?").memories.map { it.id })
        assertEquals(listOf(fact), repo.list("राहुल").items)
    }

    @Test fun overlongSearchesReportASearchLimitNotAMemoryLimit() = withDb { _, _, repo ->
        assertEquals(MemoryError.SEARCH_LIMIT, assertFailsWith<MemoryException> {
            repo.list((1..MemoryLimits.QUERY_TERMS + 1).joinToString(" ") { "word$it" }) }.error)
        assertEquals(MemoryError.SEARCH_LIMIT, assertFailsWith<MemoryException> {
            repo.list("x".repeat(MemoryLimits.QUERY_UTF16_UNITS + 1)) }.error)
    }

    @Test fun schemaEightDataMigratesWithMessagesAttemptsAttachmentsDraftSourcesSearchAndEpoch() {
        val temporary = Files.createTempDirectory("memory-migration-").toFile()
        try {
            val project = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
            val copy = File(temporary, "synthetic.db")
            Files.copy(File(project, "shared/src/commonMain/sqldelight/dev/edgecompanion/db/8.db").toPath(), copy.toPath())
            val driver = JdbcSqliteDriver("jdbc:sqlite:${copy.absolutePath}")
            try {
                listOf(
                    "INSERT INTO message(id, text, created_at, role, turn_id) VALUES (1, 'Synthetic question', 10, 'USER', 1)",
                    "INSERT INTO message(id, text, created_at, role, turn_id, generation_id) VALUES (2, 'Synthetic answer', 11, 'ASSISTANT', 1, 'done')",
                    "INSERT INTO message_search(docid, text) VALUES (1, 'Synthetic question')",
                    "INSERT INTO assistant_attempt(id, user_id, epoch, status, context_epoch) VALUES ('done', 1, 0, 'COMPLETED', 3)",
                    "INSERT INTO attachment(id, name, mime_type, size, status, message_id) VALUES ('a', 'synthetic.txt', 'text/plain', 4, 'READY', 1)",
                    "INSERT INTO draft VALUES (1, 'Synthetic draft')",
                    "INSERT INTO draft_scope VALUES (1, 'SOURCES')",
                    "INSERT INTO context_eligibility VALUES (1, 3, 2)",
                    "INSERT INTO source(id, title, kind, created_at) VALUES (4, 'Synthetic source', 'PASTED_TEXT', 5)",
                    "INSERT INTO source_revision(id, source_id, text, utf8_bytes) VALUES (6, 4, 'Synthetic garden notes', 22)",
                    "INSERT INTO source_search(docid, title, text) VALUES (4, 'Synthetic source', 'Synthetic garden notes')",
                ).forEach { driver.execute(null, it, 0) }
                CompanionDatabase.Schema.migrate(driver, 8, CompanionDatabase.Schema.version)
                assertTrue(CompanionDatabase.Schema.version >= 9L)
                val db = CompanionDatabase(driver)
                val store = SqlConversationStore(db)
                assertEquals(listOf("Synthetic question", "Synthetic answer"), store.messages().map { it.text })
                assertEquals(listOf(TurnStatus.COMPLETED), store.attempts().map { it.status })
                assertEquals(listOf("a"), store.attachments().map { it.id })
                assertEquals("Synthetic draft", store.draft())
                assertEquals(RequestScope.SOURCES, store.draftScope())
                assertEquals(3, store.contextEpoch()); assertEquals(2, store.messageFence())
                assertEquals("Synthetic question", db.conversationQueries.search("question").executeAsOne().text)
                val sources = SourcesRepository(db, LibraryCapacity { LibraryFootprint(0, Long.MAX_VALUE) }) { 5 }
                assertEquals(listOf(4L to "Synthetic source"), sources.list("garden").items.map { it.id to it.title })
                val memories = MemoryRepository(db) { 6 }
                assertEquals(emptyList(), memories.list().items)
                memories.forget(memories.create("Synthetic migrated fact", 1).id, 1)
                assertEquals(4, store.contextEpoch())
            } finally { driver.close() }
        } finally { temporary.deleteRecursively() }
    }
}
