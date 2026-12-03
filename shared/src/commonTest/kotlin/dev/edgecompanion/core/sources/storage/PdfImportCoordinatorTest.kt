package dev.edgecompanion.core.sources.storage

import dev.edgecompanion.core.sources.model.LibraryFootprint
import dev.edgecompanion.core.sources.model.SourceLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

class PdfImportCoordinatorTest {
    private val pdfBytes = "%PDF-1.7 synthetic".encodeToByteArray()

    private class Input(private val bytes: ByteArray, override val declaredBytes: Long? = bytes.size.toLong()) : DocumentInput {
        var closed = 0
        /** Completes on close: models a blocked provider read that only a close can unblock. */
        val closedSignal = CompletableDeferred<Unit>()
        private var position = 0
        override fun read(buffer: ByteArray): Int {
            if (position == bytes.size) return -1
            val count = minOf(buffer.size, bytes.size - position)
            bytes.copyInto(buffer, 0, position, position + count); position += count
            return count
        }
        override fun close() { closed++; closedSignal.complete(Unit) }
    }

    private class Files : ProtectedDocumentFiles {
        val stored = mutableMapOf<DocumentBinding, ByteArray>()
        var staging = 0
        var failRemove = false
        /**
         * After the first chunk, the next read blocks without observing coroutine cancellation until the
         * provider is closed, then fails with an I/O error that storage maps to STORAGE, as
         * TinkDocumentFiles does for Android's InterruptedIOException.
         */
        var stallUntil: CompletableDeferred<Unit>? = null
        override suspend fun write(binding: DocumentBinding, input: DocumentInput, limitBytes: Long): ProtectedDocument {
            try {
                val buffer = ByteArray(DocumentLimits.BUFFER_BYTES)
                var bytes = ByteArray(0)
                while (true) {
                    if (bytes.isNotEmpty()) stallUntil?.let { closed ->
                        withContext(NonCancellable) { closed.await() }
                        throw DocumentException(DocumentError.STORAGE, IllegalStateException("synthetic read interrupted by close"))
                    }
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += buffer.copyOf(count)
                    if (bytes.size > limitBytes) throw DocumentException(DocumentError.LIMIT)
                }
                stored[binding] = bytes
                return ProtectedDocument(binding, bytes.size.toLong(), bytes.size + 100L, "hash")
            } finally { input.close() }
        }
        override suspend fun openVerified(binding: DocumentBinding, expectedBytes: Long) = error("unused")
        override suspend fun remove(binding: DocumentBinding) {
            if (failRemove) throw DocumentException(DocumentError.STORAGE)
            stored.remove(binding)
        }
        override suspend fun removeAbandonedStaging(): Int = staging.also { staging = 0 }
    }

    private class Extractor(var pages: List<PdfRawPage> = listOf(PdfRawPage(1, "Synthetic one"), PdfRawPage(2, ""))) : PdfTextExtractor {
        override val version = "synthetic-pdf-v1"
        var failure: ImportFailure? = null
        var gate: CompletableDeferred<Unit>? = null
        override fun support() = PdfSupport.PLATFORM
        override suspend fun extract(binding: DocumentBinding, plaintextBytes: Long, progress: (PdfProgress) -> Unit): List<PdfRawPage> {
            progress(PdfProgress(0, pages.size))
            gate?.await()
            failure?.let { throw ImportException(it) }
            progress(PdfProgress(pages.size, pages.size))
            return pages
        }
    }

    private class Store : IngestionStore {
        val jobs = linkedMapOf<String, ImportJob>()
        val cleanup = linkedSetOf<String>()
        val committed = mutableListOf<PdfRevisionText>()
        var footprint = LibraryFootprint(0, Long.MAX_VALUE)
        var counts = LibraryCounts(0, 0, 0, 0)
        var failNextAbandon = false
        override fun admitJob(job: ImportJob): ImportFailure? {
            val active = jobs.values.count { !it.stage.terminal }.toLong()
            val outstanding = jobs.values.filter { !it.stage.terminal }.sumOf { it.reservedBytes }
            return ImportQuota.admit(footprint, outstanding, job.reservedBytes, counts.copy(activeJobs = active))
                ?: run { jobs[job.id] = job; null }
        }
        override fun job(id: String) = jobs[id]
        override fun unfinishedJobs() = jobs.values.filter { !it.stage.terminal }
        override fun updateJob(id: String, stage: ImportStage, plaintextBytes: Long?, pageCount: Int?, pagesDone: Int?, now: Long) {
            jobs[id] = jobs.getValue(id).let { it.copy(stage = stage, plaintextBytes = plaintextBytes ?: it.plaintextBytes, updatedAt = now) }
        }
        override fun abandonJob(id: String, stage: ImportStage, failure: ImportFailure?, now: Long) {
            if (failNextAbandon) {
                failNextAbandon = false
                error("synthetic transaction failure")
            }
            val job = jobs.getValue(id)
            jobs[id] = job.copy(stage = stage, failure = failure, reservedBytes = 0, updatedAt = now)
            cleanup += job.documentKey
        }
        override fun commitPdf(id: String, document: ProtectedDocument, revision: PdfRevisionText, now: Long): Long {
            committed += revision
            jobs[id] = jobs.getValue(id).copy(stage = ImportStage.KEYWORD_READY, reservedBytes = 0, sourceId = 7)
            return 7
        }
        override fun pendingCleanup() = cleanup.toList()
        override fun cleanupDone(documentKey: String) { cleanup.remove(documentKey) }
        override fun pruneTerminalJobs(keep: Long) {
            val terminal = jobs.values.filter { it.stage.terminal }
            terminal.take((terminal.size - keep).toInt().coerceAtLeast(0)).forEach { jobs.remove(it.id) }
        }
        override fun documentInfo(sourceId: Long): SourceDocumentInfo? = null
        override fun pageAt(revisionId: Long, offset: Long): Int? = null
    }

    private class Fixture(scope: TestScope, intakeMillis: Long = PdfLimits.INTAKE_MILLIS,
        accessFor: ((IngestionStore) -> IngestionAccess)? = null) {
        val store = Store(); val files = Files(); val extractor = Extractor()
        private var keys = 0
        private val access = accessFor?.invoke(store) ?: object : IngestionAccess {
            override suspend fun <T> run(block: (IngestionStore) -> T): T = block(store)
        }
        val coordinator = PdfImportCoordinator(access, { files }, extractor, { 1000L }, { "job-${++keys}" },
            StandardTestDispatcher(scope.testScheduler), intakeMillis)
    }

    @Test fun successfulImportCommitsPagesAndReleasesReservation() = runTest {
        val f = Fixture(this)
        val input = Input(pdfBytes)
        assertTrue(f.coordinator.importPdf("Synthetic", input))
        assertEquals(ImportStage.IMPORTING, f.coordinator.status.value!!.stage)
        advanceUntilIdle()
        val status = f.coordinator.status.value!!
        assertEquals(ImportStage.KEYWORD_READY, status.stage)
        assertEquals(7L, status.sourceId)
        assertEquals(2, status.pageCount)
        assertEquals(pdfBytes.size.toLong(), status.bytesRead)
        assertEquals(listOf(2), f.store.committed.single().noTextPages)
        assertEquals(f.extractor.version, f.store.committed.single().extractor)
        assertEquals(0, f.store.jobs.values.single().reservedBytes)
        assertEquals(1L, f.coordinator.importChanges.value)
        assertTrue(input.closed >= 1)
        assertTrue(f.files.stored.isNotEmpty())
        f.coordinator.close()
    }

    @Test fun readyStatusReportsSearchDegradedPagesAndOrdinaryImportsReportNone() = runTest {
        val f = Fixture(this)
        val glyphs = "Gammasyntheticpagethree.Secondline.".map { it.toString() }.joinToString("\r\n")
        f.extractor.pages = listOf(PdfRawPage(1, "Synthetic one"), PdfRawPage(2, glyphs))
        assertTrue(f.coordinator.importPdf("Synthetic", Input(pdfBytes)))
        advanceUntilIdle()
        val status = f.coordinator.status.value!!
        assertEquals(ImportStage.KEYWORD_READY, status.stage)
        assertEquals(listOf(2), status.degradedSearchPages)
        assertEquals(listOf(2), f.store.committed.single().degradedSearchPages)
        f.extractor.pages = listOf(PdfRawPage(1, "Synthetic one"), PdfRawPage(2, ""))
        assertTrue(f.coordinator.importPdf("Synthetic again", Input(pdfBytes)))
        advanceUntilIdle()
        assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
        assertTrue(f.coordinator.status.value!!.degradedSearchPages.isEmpty())
        f.coordinator.close()
    }

    @Test fun nextImportReconcilesAnAbandonWriteFailureWithoutRestart() = runTest {
        val f = Fixture(this)
        try {
            f.store.failNextAbandon = true
            f.extractor.failure = ImportFailure.MALFORMED
            assertTrue(f.coordinator.importPdf("First", Input(pdfBytes)))
            advanceUntilIdle()
            val prior = f.store.jobs.getValue("job-1")
            assertEquals(ImportStage.EXTRACTING, prior.stage)
            assertTrue(prior.binding in f.files.stored)
            f.extractor.failure = null

            assertTrue(f.coordinator.importPdf("Retry", Input(pdfBytes)))
            advanceUntilIdle()
            assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
            val recovered = f.store.jobs.getValue("job-1")
            assertEquals(ImportFailure.INTERRUPTED, recovered.failure)
            assertEquals(0L, recovered.reservedBytes)
            assertFalse(prior.binding in f.files.stored)
            assertEquals(setOf(f.store.jobs.getValue("job-2").binding), f.files.stored.keys)
        } finally { f.coordinator.close() }
    }

    @Test fun secondImportIsBusyAndItsInputIsClosed() = runTest {
        val f = Fixture(this)
        f.extractor.gate = CompletableDeferred()
        assertTrue(f.coordinator.importPdf("First", Input(pdfBytes)))
        advanceUntilIdle()
        val second = Input(pdfBytes)
        assertFalse(f.coordinator.importPdf("Second", second))
        assertEquals(1, second.closed)
        f.extractor.gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(f.coordinator.importPdf("Third", Input(pdfBytes)))
        advanceUntilIdle()
        f.coordinator.close()
    }

    @Test fun admissionPrecedesOpeningAndCancellationBeforeDispatchClosesOwnedInputOnce() = runTest {
        val f = Fixture(this)
        try {
            val eager = Input(pdfBytes)
            assertTrue(f.coordinator.importPdf("First", eager))
            assertNull(f.coordinator.importPdf("Busy") { error("busy intake opened a provider") })
            f.coordinator.cancel()
            advanceUntilIdle()
            assertEquals(1, eager.closed)
            assertEquals(ImportStage.CANCELLED, f.coordinator.status.value!!.stage)
            assertTrue(f.store.jobs.isEmpty())
            val next = Input(pdfBytes)
            assertNotNull(f.coordinator.importPdf("Next") { next })
            advanceUntilIdle()
            assertEquals(1, next.closed)
            assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
        } finally { f.coordinator.close() }
    }

    @Test fun cancellationAtStorageHandoffAfterCommitKeepsThePublishedOriginal() = runTest {
        val f = Fixture(this) { delegate ->
            object : IngestionAccess {
                override suspend fun <T> run(block: (IngestionStore) -> T): T {
                    val result = block(delegate)
                    if (delegate.job("job-1")?.stage == ImportStage.KEYWORD_READY)
                        throw CancellationException("synthetic cancellation during result delivery")
                    return result
                }
            }
        }
        try {
            val input = Input(pdfBytes)
            assertNotNull(f.coordinator.importPdf("Synthetic") { input })
            advanceUntilIdle()
            assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
            assertEquals(1L, f.coordinator.importChanges.value)
            assertTrue(f.files.stored.isNotEmpty())
            assertTrue(f.store.cleanup.isEmpty())
            assertEquals(1, input.closed)
        } finally { f.coordinator.close() }
    }

    @Test fun quotaRejectionWritesNothing() = runTest {
        val f = Fixture(this)
        f.store.footprint = LibraryFootprint(SourceLimits.LIBRARY_BYTES - SourceLimits.TRANSACTION_RESERVE - 1024, Long.MAX_VALUE)
        val input = Input(pdfBytes)
        f.coordinator.importPdf("Synthetic", input)
        advanceUntilIdle()
        assertEquals(ImportFailure.QUOTA, f.coordinator.status.value!!.failure)
        assertTrue(f.files.stored.isEmpty())
        assertTrue(f.store.jobs.isEmpty())
        assertEquals(1, input.closed)
        f.coordinator.close()
    }

    @Test fun parserFailureRemovesTheProtectedOriginal() = runTest {
        for (failure in listOf(ImportFailure.PASSWORD_PROTECTED, ImportFailure.MALFORMED, ImportFailure.UNSUPPORTED_VERSION)) {
            val f = Fixture(this)
            f.extractor.failure = failure
            f.coordinator.importPdf("Synthetic", Input(pdfBytes))
            advanceUntilIdle()
            assertEquals(ImportStage.FAILED, f.coordinator.status.value!!.stage)
            assertEquals(failure, f.coordinator.status.value!!.failure)
            assertTrue(f.files.stored.isEmpty())
            assertTrue(f.store.cleanup.isEmpty())
            assertEquals(failure, f.store.jobs.values.single().failure)
            assertEquals(0, f.store.jobs.values.single().reservedBytes)
            f.coordinator.close()
        }
    }

    @Test fun noTextLayerAndIndexCapacityAreFailuresNotSuccess() = runTest {
        val f = Fixture(this)
        f.extractor.pages = listOf(PdfRawPage(1, " "), PdfRawPage(2, ""))
        f.coordinator.importPdf("Scanned", Input(pdfBytes))
        advanceUntilIdle()
        assertEquals(ImportFailure.NO_TEXT_LAYER, f.coordinator.status.value!!.failure)
        f.extractor.pages = listOf(PdfRawPage(1, "x".repeat(ImportQuota.INDEXED_TEXT_UTF8_BYTES.toInt() + 1)))
        f.coordinator.importPdf("Large", Input(pdfBytes))
        advanceUntilIdle()
        assertEquals(ImportFailure.INDEX_CAPACITY, f.coordinator.status.value!!.failure)
        assertTrue(f.store.committed.isEmpty())
        assertTrue(f.files.stored.isEmpty())
        f.coordinator.close()
    }

    @Test fun nonPdfContentIsRejectedAfterIntake() = runTest {
        val f = Fixture(this)
        f.coordinator.importPdf("Text", Input("plain synthetic text".encodeToByteArray()))
        advanceUntilIdle()
        assertEquals(ImportFailure.UNSUPPORTED_TYPE, f.coordinator.status.value!!.failure)
        assertTrue(f.files.stored.isEmpty())
        f.coordinator.close()
    }

    @Test fun cancellationDuringExtractionRemovesStagedDataAndRecordsCancelled() = runTest {
        val f = Fixture(this)
        f.extractor.gate = CompletableDeferred()
        f.coordinator.importPdf("Synthetic", Input(pdfBytes))
        advanceUntilIdle()
        assertEquals(ImportStage.EXTRACTING, f.coordinator.status.value!!.stage)
        assertEquals(ImportStage.EXTRACTING, f.store.jobs.values.single().stage)
        f.coordinator.cancel()
        advanceUntilIdle()
        assertEquals(ImportStage.CANCELLED, f.coordinator.status.value!!.stage)
        assertNull(f.coordinator.status.value!!.failure)
        assertEquals(ImportStage.CANCELLED, f.store.jobs.values.single().stage)
        assertTrue(f.files.stored.isEmpty())
        f.coordinator.dismiss()
        assertNull(f.coordinator.status.value)
        f.coordinator.close()
    }

    @Test fun cancellingAStalledProviderReadRecordsCancelledNotStorage() = runTest {
        val f = Fixture(this)
        val input = Input(pdfBytes, declaredBytes = null)
        f.files.stallUntil = input.closedSignal
        assertTrue(f.coordinator.importPdf("Synthetic", input))
        runCurrent() // not advanceUntilIdle: that would also reach the intake deadline
        assertEquals(ImportStage.IMPORTING, f.coordinator.status.value!!.stage)
        assertEquals(pdfBytes.size.toLong(), f.coordinator.status.value!!.bytesRead)
        f.coordinator.cancel()
        advanceUntilIdle()
        assertEquals(ImportStage.CANCELLED, f.coordinator.status.value!!.stage)
        assertNull(f.coordinator.status.value!!.failure)
        assertEquals(ImportStage.CANCELLED, f.store.jobs.values.single().stage)
        assertEquals(0, f.store.jobs.values.single().reservedBytes)
        assertTrue(f.store.pendingCleanup().isEmpty())
        assertTrue(f.files.stored.isEmpty())
        assertEquals(1, input.closed)
        f.files.stallUntil = null
        assertTrue(f.coordinator.importPdf("Next", Input(pdfBytes)))
        advanceUntilIdle()
        assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
        f.coordinator.close()
    }

    @Test fun aStalledProviderReadPastTheIntakeDeadlineRecordsTimeoutNotStorage() = runTest {
        val f = Fixture(this, intakeMillis = 5_000)
        val input = Input(pdfBytes, declaredBytes = null)
        f.files.stallUntil = input.closedSignal
        assertTrue(f.coordinator.importPdf("Synthetic", input))
        advanceUntilIdle()
        assertEquals(ImportStage.FAILED, f.coordinator.status.value!!.stage)
        assertEquals(ImportFailure.TIMEOUT, f.coordinator.status.value!!.failure)
        assertEquals(ImportFailure.TIMEOUT, f.store.jobs.values.single().failure)
        assertEquals(0, f.store.jobs.values.single().reservedBytes)
        assertTrue(f.files.stored.isEmpty())
        assertEquals(1, input.closed)
        f.coordinator.close()
    }

    @Test fun reopenReconcilesInterruptedJobsStagingAndCleanup() = runTest {
        val f = Fixture(this)
        val interrupted = ImportJob("old", "Old", ImportStage.EXTRACTING, null, "old", 5000, null, createdAt = 1, updatedAt = 1)
        f.store.jobs["old"] = interrupted
        f.files.stored[interrupted.binding] = pdfBytes
        f.files.staging = 2
        assertTrue(f.coordinator.reconcile())
        assertEquals(ImportFailure.INTERRUPTED, f.store.jobs.getValue("old").failure)
        assertEquals(0, f.store.jobs.getValue("old").reservedBytes)
        assertTrue(f.files.stored.isEmpty())
        assertEquals(0, f.files.staging)
        f.coordinator.close()
    }

    @Test fun failedCleanupStaysChargedAndBlocksNewImports() = runTest {
        val f = Fixture(this)
        f.store.jobs["old"] = ImportJob("old", "Old", ImportStage.IMPORTING, null, "old", 5000, null, createdAt = 1, updatedAt = 1)
        f.files.failRemove = true
        assertFalse(f.coordinator.reconcile())
        assertEquals(listOf("old"), f.store.pendingCleanup())
        f.coordinator.importPdf("New", Input(pdfBytes))
        advanceUntilIdle()
        assertEquals(ImportFailure.STORAGE, f.coordinator.status.value!!.failure)
        f.files.failRemove = false
        assertTrue(f.coordinator.reconcile())
        assertTrue(f.store.pendingCleanup().isEmpty())
        f.coordinator.importPdf("New", Input(pdfBytes))
        advanceUntilIdle()
        assertEquals(ImportStage.KEYWORD_READY, f.coordinator.status.value!!.stage)
        f.coordinator.close()
    }

    @Test fun quotaCeilingsApplyTogether() {
        val ok = LibraryFootprint(0, Long.MAX_VALUE)
        val counts = LibraryCounts(0, 0, 0, 0)
        val unknown = ImportQuota.reservation(null)
        assertEquals(ImportQuota.reservation(PdfLimits.FILE_BYTES), unknown)
        assertTrue(ImportQuota.reservation(1000) < unknown)
        assertTrue(ImportQuota.reservation(PdfLimits.FILE_BYTES + 1) == unknown)
        assertNull(ImportQuota.admit(ok, 0, unknown, counts))
        assertEquals(ImportFailure.BUSY, ImportQuota.admit(ok, 0, unknown, counts.copy(activeJobs = 1)))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(ok, 0, unknown, counts.copy(sources = SourceLimits.SOURCES)))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(ok, 0, unknown, counts.copy(revisions = SourceLimits.REVISIONS)))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(ok, 0, unknown, counts.copy(chunks = SourceLimits.CHUNKS - ImportQuota.MAX_CHUNKS + 1)))
        assertNull(ImportQuota.admit(ok, 0, unknown, counts.copy(chunks = SourceLimits.CHUNKS - ImportQuota.MAX_CHUNKS)))
        val budget = SourceLimits.LIBRARY_BYTES - SourceLimits.TRANSACTION_RESERVE
        assertNull(ImportQuota.admit(LibraryFootprint(budget - unknown, Long.MAX_VALUE), 0, unknown, counts))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(LibraryFootprint(budget - unknown + 1, Long.MAX_VALUE), 0, unknown, counts))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(LibraryFootprint(budget - unknown, Long.MAX_VALUE), 1, unknown, counts))
        val disk = SourceLimits.DISK_RESERVE + SourceLimits.TRANSACTION_RESERVE + unknown
        assertNull(ImportQuota.admit(LibraryFootprint(0, disk), 0, unknown, counts))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(LibraryFootprint(0, disk - 1), 0, unknown, counts))
        assertEquals(ImportFailure.QUOTA, ImportQuota.admit(LibraryFootprint(-1, disk), 0, unknown, counts))
    }

    @Test fun titlesAreSanitizedAndBounded() {
        assertEquals("a b", PdfImportCoordinator.sanitizeTitle(" a\u0000b \n"))
        assertEquals(180, PdfImportCoordinator.sanitizeTitle("x".repeat(500)).length)
    }
}
