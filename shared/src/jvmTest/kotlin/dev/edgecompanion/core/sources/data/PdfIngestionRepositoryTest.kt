package dev.edgecompanion.core.sources.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.session.ConversationController
import dev.edgecompanion.core.conversation.session.ConversationSession
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.core.sources.storage.*
import dev.edgecompanion.db.CompanionDatabase
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic JDBC SQLite fixture; SQLCipher behaviour is covered separately on Android. */
class PdfIngestionRepositoryTest {
    private fun job(id: String, declared: Long? = 1000) = ImportJob(id, "Synthetic PDF $id", ImportStage.IMPORTING, null,
        "doc-$id", ImportQuota.reservation(declared), declared, createdAt = 10, updatedAt = 10)

    private fun revision() = PdfTextRules.assemble(listOf(
        PdfRawPage(1, "Alpha synthetic orchard contract signed in March."),
        PdfRawPage(2, ""),
        PdfRawPage(3, "Gamma synthetic telescope page " + "words ".repeat(500)),
    )).copy(extractor = "synthetic-pdf-v1")

    private fun document(id: String) = ProtectedDocument(DocumentBinding("doc-$id", ImportJob.ORIGINAL_REVISION), 1000, 1200, "ab")

    private fun PassageTestDatabase.commit(id: String = "a"): Long {
        assertNull(repo.admitJob(job(id)))
        repo.updateJob(id, ImportStage.EXTRACTING, plaintextBytes = 1000, now = 11)
        repo.updateJob(id, ImportStage.CHUNKING, pageCount = 3, pagesDone = 3, now = 11)
        assertEquals(3, repo.job(id)!!.pageCount)
        assertEquals(1000L, repo.job(id)!!.plaintextBytes)
        return repo.commitPdf(id, document(id), revision(), 12)
    }

    @Test fun admissionReservesBytesAndAllowsOneActiveJob() = PassageTestDatabase().use { f ->
        assertNull(f.repo.admitJob(job("a")))
        val stored = f.repo.job("a")!!
        assertEquals(ImportStage.IMPORTING, stored.stage)
        assertEquals(ImportQuota.reservation(1000), stored.reservedBytes)
        assertEquals(ImportFailure.BUSY, f.repo.admitJob(job("b")))
        assertEquals(listOf("a"), f.repo.unfinishedJobs().map { it.id })
        f.repo.abandonJob("a", ImportStage.CANCELLED, null, 20)
        assertEquals(0, f.repo.job("a")!!.reservedBytes)
        assertEquals(listOf("doc-a"), f.repo.pendingCleanup())
        assertNull(f.repo.admitJob(job("b")))
    }

    @Test fun outstandingReservationIsChargedAgainstOtherWrites() = PassageTestDatabase().use { f ->
        val reservation = ImportQuota.reservation(null)
        f.footprint = LibraryFootprint(SourceLimits.LIBRARY_BYTES - SourceLimits.TRANSACTION_RESERVE - reservation, Long.MAX_VALUE)
        f.add("fits before the reservation")
        assertNull(f.repo.admitJob(job("a", declared = null)))
        // Any growth beyond the admitted projection now hits the outstanding reservation.
        f.footprint = f.footprint.copy(usedBytes = f.footprint.usedBytes + 1)
        assertEquals(SourceError.QUOTA, assertFailsWith<SourceException> { f.add("now blocked") }.error)
        f.repo.abandonJob("a", ImportStage.FAILED, ImportFailure.PROVIDER, 20)
        f.add("released again")
        f.footprint = LibraryFootprint(SourceLimits.LIBRARY_BYTES - SourceLimits.TRANSACTION_RESERVE - reservation + 1, Long.MAX_VALUE)
        assertEquals(ImportFailure.QUOTA, f.repo.admitJob(job("b", declared = null)))
        assertNull(f.repo.job("b"))
    }

    @Test fun pdfReservationSurvivesOtherWritesIntoTheFreeSpaceAndSourceSlot() = PassageTestDatabase().use { f ->
        val reservation = ImportQuota.reservation(null)
        f.footprint = LibraryFootprint(0, SourceLimits.DISK_RESERVE + SourceLimits.TRANSACTION_RESERVE + reservation)
        assertNull(f.repo.admitJob(job("a", declared = null)))
        f.footprint = f.footprint.copy(freeBytes = f.footprint.freeBytes - 1)
        assertEquals(SourceError.QUOTA, assertFailsWith<SourceException> { f.add("Synthetic blocked by free space") }.error)
        f.footprint = f.footprint.copy(freeBytes = Long.MAX_VALUE)
        repeat((SourceLimits.SOURCES - 1).toInt()) { f.sql.insertSource("Existing", SourceKind.PASTED_TEXT.name, 0) }
        assertEquals(SourceError.QUOTA, assertFailsWith<SourceException> { f.add("Synthetic would consume the last slot") }.error)
        f.repo.abandonJob("a", ImportStage.CANCELLED, null, 20)
        assertEquals(SourceKind.PASTED_TEXT, f.add("Last slot is free again").kind)
    }

    @Test fun commitPersistsPagesSpansChunksAndKeywordIndex() = PassageTestDatabase().use { f ->
        val sourceId = f.commit()
        val summary = f.repo.list().items.single()
        assertEquals(SourceKind.PDF, summary.kind)
        assertEquals(sourceId, summary.id)
        val info = f.repo.documentInfo(sourceId)!!
        assertEquals(3, info.pageCount)
        assertEquals(listOf(2), info.noTextPages)
        assertEquals(PdfLimits.NORMALIZATION, info.normalization)
        assertEquals("synthetic-pdf-v1", info.extractor)
        val expected = revision()
        assertEquals(1, f.repo.pageAt(info.revisionId, 0))
        assertEquals(3, f.repo.pageAt(info.revisionId, expected.pages[2].startUtf16.toLong()))
        assertNull(f.repo.pageAt(info.revisionId, expected.pages[0].endUtf16.toLong()))
        val chunks = generateSequence(f.repo.text(sourceId)) { page -> page.next?.let { f.repo.text(sourceId, it) } }
            .flatMap { it.items }.toList()
        assertEquals(expected.text.length - PdfLimits.PAGE_SEPARATOR.length, chunks.sumOf { (it.end - it.start).toInt() })
        chunks.forEach { chunk -> assertEquals(expected.text.substring(chunk.start.toInt(), chunk.end.toInt()), chunk.text)
            assertEquals(f.repo.pageAt(info.revisionId, chunk.start), f.repo.pageAt(info.revisionId, chunk.end - 1)) }
        assertEquals(sourceId, f.repo.list("orchard").items.single().id)
        val retrieved = f.repo.retrievePassages("telescope").passages
        assertTrue(retrieved.isNotEmpty())
        // PassageRules (Track A) is not page-aligned: a passage maps to the page range of its first/last unit.
        val hit = retrieved.first { "telescope" in it.text }
        assertEquals(sourceId, hit.sourceId)
        val pages = (hit.startUtf16 until hit.endUtf16).mapNotNull { f.repo.pageAt(hit.revisionId, it) }.toSet()
        assertTrue(3 in pages, "pages=$pages")
        val citation = SourceSpan(hit.sourceId, hit.revisionId, hit.passageId, hit.startUtf16, hit.endUtf16)
        val detail = f.repo.sourceAtSpan(citation)!!
        assertEquals(pages.min()..pages.max(), detail.pdfPages)
        assertEquals(hit.text, detail.highlight)
        val at = expected.text.indexOf("telescope").toLong()
        assertEquals(3, f.repo.pageAt(hit.revisionId, at))
        val stored = f.repo.job("a")!!
        assertEquals(ImportStage.KEYWORD_READY, stored.stage)
        assertEquals(0, stored.reservedBytes)
        assertEquals(sourceId, stored.sourceId)
        // A committed job cannot be abandoned into deleting its retained original.
        f.repo.abandonJob("a", ImportStage.CANCELLED, null, 30)
        assertTrue(f.repo.pendingCleanup().isEmpty())
    }

    @Test fun searchDegradedPagesArePersistedLocatedAndReported() = PassageTestDatabase().use { f ->
        // Page 2 is the single-glyph PDFium reading of "Gamma synthetic telescope." (spaces dropped).
        val glyphs = "Gammasynthetictelescope.".map { it.toString() }.joinToString("\r\n")
        val degraded = PdfTextRules.assemble(listOf(PdfRawPage(1, "Alpha synthetic orchard."), PdfRawPage(2, glyphs),
            PdfRawPage(3, ""))).copy(extractor = "synthetic-pdf-v1")
        assertEquals(listOf(2), degraded.degradedSearchPages)
        assertNull(f.repo.admitJob(job("d")))
        f.repo.updateJob("d", ImportStage.EXTRACTING, plaintextBytes = 1000, now = 11)
        f.repo.updateJob("d", ImportStage.CHUNKING, pageCount = 3, pagesDone = 3, now = 11)
        val sourceId = f.repo.commitPdf("d", document("d"), degraded, 12)
        val info = f.repo.documentInfo(sourceId)!!
        assertEquals(listOf(2), info.degradedSearchPages)
        assertEquals(listOf(3), info.noTextPages)
        // The degraded page keeps its text, its page identity and its keyword rows.
        val page = degraded.pages[1]
        assertEquals(2, f.repo.pageAt(info.revisionId, page.startUtf16.toLong()))
        val chunks = f.repo.text(sourceId).items
        assertEquals(degraded.text.length - PdfLimits.PAGE_SEPARATOR.length, chunks.sumOf { (it.end - it.start).toInt() })
        assertTrue(chunks.any { f.repo.pageAt(info.revisionId, it.start) == 2 })
        assertEquals(sourceId, f.repo.list("orchard").items.single().id)
        assertTrue(f.repo.list("telescope").items.isEmpty()) // the limitation the flag reports
        val hit = f.repo.retrievePassages("orchard").passages.single()
        val detail = f.repo.sourceAtSpan(SourceSpan(hit.sourceId, hit.revisionId, hit.passageId, hit.startUtf16, hit.endUtf16))!!
        // A span that reaches the degraded page reports it; a span on page 1 only does not.
        assertEquals(if (detail.pdfPages?.contains(2) == true) listOf(2) else emptyList(), detail.degradedSearchPages)
        val pages = (hit.startUtf16 until hit.endUtf16).mapNotNull { f.repo.pageAt(hit.revisionId, it) }.toSet()
        assertEquals(pages.min()..pages.max(), detail.pdfPages)
    }

    @Test fun commitRequiresTheChunkingJobAndRowCeilings() = PassageTestDatabase().use { f ->
        assertNull(f.repo.admitJob(job("a")))
        assertEquals(SourceError.MISSING, assertFailsWith<SourceException> { f.repo.commitPdf("a", document("a"), revision(), 12) }.error)
        f.repo.updateJob("a", ImportStage.EXTRACTING, now = 11)
        assertEquals(SourceError.MISSING, assertFailsWith<SourceException> { f.repo.commitPdf("a", document("a"), revision(), 12) }.error)
        f.repo.updateJob("a", ImportStage.CHUNKING, now = 11)
        assertEquals(ImportFailure.BUSY, f.repo.admitJob(job("b")))
        assertEquals(SourceError.STORAGE, assertFailsWith<SourceException> {
            f.repo.commitPdf("a", document("a"), revision().copy(extractor = null), 12)
        }.error)
        assertEquals(SourceError.MISSING, assertFailsWith<SourceException> { f.repo.commitPdf("a", document("other"), revision(), 12) }.error)
        repeat(SourceLimits.SOURCES.toInt()) { f.sql.insertSource("Existing", SourceKind.PASTED_TEXT.name, 0) }
        assertEquals(SourceError.QUOTA, assertFailsWith<SourceException> { f.repo.commitPdf("a", document("a"), revision(), 12) }.error)
        assertEquals(0L, f.count("source_page"))
        assertEquals(0L, f.count("source_document"))
        assertEquals(ImportStage.CHUNKING, f.repo.job("a")!!.stage)
    }

    @Test fun deletingAPdfSourceQueuesItsEncryptedOriginalForCleanup() = PassageTestDatabase().use { f ->
        val sourceId = f.commit()
        val epoch = f.sql.readContext().executeAsOneOrNull()?.epoch ?: 0
        assertTrue(f.repo.delete(sourceId))
        assertEquals(listOf("doc-a"), f.repo.pendingCleanup())
        assertEquals(0L, f.count("source_page"))
        assertEquals(0L, f.count("source_document"))
        assertNull(f.repo.documentInfo(sourceId))
        assertEquals(epoch + 1, f.sql.readContext().executeAsOne().epoch)
        f.repo.cleanupDone("doc-a")
        assertTrue(f.repo.pendingCleanup().isEmpty())
    }

    @Test fun terminalJobMetadataIsBounded() = PassageTestDatabase().use { f ->
        repeat(105) { index ->
            val id = "j$index"
            assertNull(f.repo.admitJob(job(id).copy(createdAt = index.toLong())))
            f.repo.abandonJob(id, ImportStage.FAILED, ImportFailure.MALFORMED, index.toLong())
        }
        assertEquals(100L, f.count("ingestion_job"))
        assertNull(f.repo.job("j0"))
        assertEquals(ImportFailure.MALFORMED, f.repo.job("j104")!!.failure)
    }

    @Test fun coordinatorReconcilesInterruptedRowsAgainstTheRealSchema() = PassageTestDatabase().use { f ->
        assertNull(f.repo.admitJob(job("a")))
        f.repo.updateJob("a", ImportStage.CHUNKING, now = 11)
        val removed = mutableListOf<DocumentBinding>()
        val files = object : ProtectedDocumentFiles {
            override suspend fun write(binding: DocumentBinding, input: DocumentInput, limitBytes: Long) = error("unused")
            override suspend fun openVerified(binding: DocumentBinding, expectedBytes: Long) = error("unused")
            override suspend fun remove(binding: DocumentBinding) { removed += binding }
            override suspend fun removeAbandonedStaging() = 1
        }
        val extractor = object : PdfTextExtractor {
            override val version = "synthetic-pdf-v1"
            override fun support() = PdfSupport.PLATFORM
            override suspend fun extract(binding: DocumentBinding, plaintextBytes: Long, progress: (PdfProgress) -> Unit) = error("unused")
        }
        kotlinx.coroutines.test.runTest {
            val access = object : IngestionAccess {
                override suspend fun <T> run(block: (IngestionStore) -> T): T = block(f.repo)
            }
            val coordinator = PdfImportCoordinator(access, { files }, extractor, { 50 }, { "k" },
                kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
            assertTrue(coordinator.reconcile())
            assertEquals(ImportFailure.INTERRUPTED, coordinator.status.value?.failure)
            coordinator.close()
        }
        val reconciled = f.repo.job("a")!!
        assertEquals(ImportStage.FAILED, reconciled.stage)
        assertEquals(ImportFailure.INTERRUPTED, reconciled.failure)
        assertEquals(0, reconciled.reservedBytes)
        assertEquals(listOf(DocumentBinding("doc-a", ImportJob.ORIGINAL_REVISION)), removed)
        assertTrue(f.repo.pendingCleanup().isEmpty())
    }

    @Test fun firstPdfCommitOnSessionLanePublishesTheExistingLibraryChangeSignal() = runTest {
        PassageTestDatabase().use { f ->
            val session = ConversationSession(StandardTestDispatcher(testScheduler),
                { ConversationController(SqlConversationStore(f.db)) { 42 } },
                {}, sourcesProvider = { f.repo })
            try {
                assertEquals(0L, session.sourceChanges.value)
                val sourceId = session.withIngestionStore { database ->
                    assertNull(database.admitJob(job("a")))
                    database.updateJob("a", ImportStage.EXTRACTING, plaintextBytes = 1000, now = 11)
                    database.updateJob("a", ImportStage.CHUNKING, pageCount = 3, pagesDone = 3, now = 11)
                    assertEquals(0L, session.sourceChanges.value)
                    database.commitPdf("a", document("a"), revision(), 12)
                }
                assertEquals(1L, session.sourceChanges.value)
                assertEquals(sourceId, session.listSources().items.single().id)
                assertTrue(session.hasSources())
            } finally { session.shutdown() }
        }
    }

    @Test fun migrationNinePreservesExistingDataAndAddsIngestionTables() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            CompanionDatabase.Schema.migrate(driver, 0, 9)
            fun exec(sql: String) = driver.execute(null, sql, 0)
            exec("INSERT INTO message(id, text, created_at, role, turn_id) VALUES (1, 'synthetic hello', 5, 'USER', 1)")
            exec("INSERT INTO message_search(docid, text) VALUES (1, 'synthetic hello')")
            exec("INSERT INTO assistant_attempt(id, user_id, epoch, status, error, context_epoch) VALUES ('g1', 1, 0, 'DONE', NULL, 3)")
            exec("INSERT INTO attachment(id, name, mime_type, size, status, message_id) VALUES ('att', 'a.txt', 'text/plain', 3, 'READY', 1)")
            exec("INSERT INTO draft(id, text) VALUES (1, 'unsent synthetic draft')")
            exec("INSERT INTO draft_epoch(id, epoch) VALUES (1, 4)")
            exec("INSERT INTO context_eligibility(id, epoch, message_fence) VALUES (1, 3, 1)")
            exec("INSERT INTO source(id, title, kind, created_at) VALUES (1, 'Legacy', 'PASTED_TEXT', 1)")
            exec("INSERT INTO source_revision(id, source_id, text, utf8_bytes) VALUES (1, 1, 'legacy synthetic text', 21)")
            exec("INSERT INTO source_search(docid, title, text) VALUES (1, 'Legacy', 'legacy synthetic text')")
            exec("INSERT INTO memory(id, status, revision, created_at, updated_at) VALUES (1, 'CONFIRMED', 1, 1, 1)")
            CompanionDatabase.Schema.migrate(driver, 9, CompanionDatabase.Schema.version)
            assertEquals(10L, CompanionDatabase.Schema.version)
            fun scalar(sql: String): String? = driver.executeQuery(null, sql, { it.next(); QueryResult.Value(it.getString(0)) }, 0).value
            assertEquals("synthetic hello", scalar("SELECT text FROM message WHERE id = 1"))
            assertEquals("1", scalar("SELECT docid FROM message_search WHERE message_search MATCH 'hello'"))
            assertEquals("DONE", scalar("SELECT status FROM assistant_attempt WHERE id = 'g1'"))
            assertEquals("READY", scalar("SELECT status FROM attachment WHERE id = 'att'"))
            assertEquals("unsent synthetic draft", scalar("SELECT text FROM draft"))
            assertEquals("4", scalar("SELECT epoch FROM draft_epoch"))
            assertEquals("3", scalar("SELECT epoch FROM context_eligibility"))
            assertEquals("1", scalar("SELECT docid FROM source_search WHERE source_search MATCH 'legacy'"))
            assertEquals("CONFIRMED", scalar("SELECT status FROM memory WHERE id = 1"))
            for (table in listOf("ingestion_job", "source_document", "source_page", "document_cleanup"))
                assertEquals("0", scalar("SELECT count(*) FROM $table"))
            // Migration 9 itself carries the per-page SEARCH_DEGRADED status, and only the three declared values.
            exec("INSERT INTO source_page(revision_id, page_number, start_utf16, end_utf16, status) VALUES (1, 1, 0, 5, 'SEARCH_DEGRADED')")
            assertFails { exec("INSERT INTO source_page(revision_id, page_number, start_utf16, end_utf16, status) VALUES (1, 2, 5, 9, 'OCR')") }
            exec("DELETE FROM source_page")
            val repo = SourcesRepository(CompanionDatabase(driver), LibraryCapacity { LibraryFootprint(0, Long.MAX_VALUE) }) { 9 }
            assertEquals("Legacy", repo.list().items.single().title)
            assertNull(repo.documentInfo(1))
            assertNull(repo.admitJob(job("m")))
        } finally { driver.close() }
    }
}
