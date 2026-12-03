package dev.edgecompanion.core.sources.storage

import dev.edgecompanion.core.sources.data.ImportStatus
import dev.edgecompanion.core.sources.data.SourceImports
import dev.edgecompanion.core.sources.model.SourceError
import dev.edgecompanion.core.sources.model.SourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Foreground-owned, checkpointed PDF import: the job lives in this process-lifetime scope (no OS
 * background scheduling). Stages are persisted at each transition; in-page progress is memory only.
 * After process death the job is not resumed: the next start's reconciliation marks it INTERRUPTED,
 * removes its staging/original files and releases its reservation. Encrypted storage is never reset.
 */
class PdfImportCoordinator(
    private val access: IngestionAccess,
    private val files: suspend () -> ProtectedDocumentFiles,
    private val extractor: PdfTextExtractor,
    private val now: () -> Long,
    private val newKey: () -> String,
    dispatcher: CoroutineDispatcher,
    private val intakeMillis: Long = PdfLimits.INTAKE_MILLIS,
) : SourceImports {
    private val lane = dispatcher.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private val mutableStatus = MutableStateFlow<ImportStatus?>(null)
    override val status: StateFlow<ImportStatus?> = mutableStatus.asStateFlow()
    private val changes = MutableStateFlow(0L)
    override val importChanges: StateFlow<Long> = changes.asStateFlow()
    private val active = MutableStateFlow<CompletableJob?>(null)
    private val reconciliation = Mutex()
    private var reconciled = false

    override fun pdfSupport(): PdfSupport = extractor.support()

    override fun importPdf(title: String, open: suspend () -> DocumentInput): String? = start(title, null, open)

    /** Owned-input entry point for callers which already have a descriptor. */
    fun importPdf(title: String, input: DocumentInput): Boolean = start(title, CloseOnceInput(input)) { input } != null

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun start(title: String, input: CloseOnceInput?, open: suspend () -> DocumentInput): String? {
        val job = Job(scope.coroutineContext[Job])
        if (!scope.isActive || !active.compareAndSet(null, job)) {
            job.complete()
            input?.let(::closeQuietly)
            return null
        }
        val binding = try { DocumentBinding(newKey(), ImportJob.ORIGINAL_REVISION) } catch (_: Exception) {
            input?.let(::closeQuietly)
            active.compareAndSet(job, null)
            job.complete()
            return null
        }
        val key = binding.sourceId
        mutableStatus.value = ImportStatus(key, title, ImportStage.IMPORTING)
        scope.launch(job, start = CoroutineStart.ATOMIC) {
            try { run(binding, title, input, open) } finally {
                active.compareAndSet(job, null)
                job.complete()
            }
        }
        return key
    }

    override fun cancel() { active.value?.cancel() }

    override fun dismiss() { mutableStatus.update { current -> current?.takeIf { !it.stage.terminal } } }

    override suspend fun reconcile(): Boolean = withContext(lane) {
        try { ensureReconciled(retryCleanup = true); true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    override suspend fun documentInfo(sourceId: Long): SourceDocumentInfo? =
        withContext(lane) { withStore { it.documentInfo(sourceId) } }

    override suspend fun pageLabels(revisionId: Long, offsets: List<Long>): List<Int?> =
        withContext(lane) { withStore { s -> offsets.map { s.pageAt(revisionId, it) } } }

    /** Test/teardown only: cancels the process-lifetime scope. */
    fun close() { scope.cancel() }

    private suspend fun run(binding: DocumentBinding, title: String, input: CloseOnceInput?, open: suspend () -> DocumentInput) {
        var ownedInput = input
        var admitted = false
        var committed = false
        val key = binding.sourceId
        try {
            currentCoroutineContext().ensureActive()
            if (pdfSupport() == PdfSupport.UNSUPPORTED) throw ImportException(ImportFailure.UNSUPPORTED_VERSION)
            if (!runCatchingStorage { ensureReconciled() }) throw ImportException(ImportFailure.STORAGE)
            val name = sanitizeTitle(title)
            val document = try {
                withTimeout(intakeMillis) {
                    val source = ownedInput ?: openProvider(open).also { ownedInput = it }
                    val declaredBytes = source.declaredBytes
                    if (declaredBytes != null && declaredBytes !in 0..PdfLimits.FILE_BYTES)
                        throw ImportException(ImportFailure.TOO_LARGE)
                    val created = now()
                    val job = ImportJob(key, name, ImportStage.IMPORTING, null, key, ImportQuota.reservation(declaredBytes),
                        declaredBytes, createdAt = created, updatedAt = created)
                    val caller = currentCoroutineContext()
                    withStore { database ->
                        caller.ensureActive()
                        database.admitJob(job)?.let { throw ImportException(it) }
                        admitted = true
                    }
                    val counted = CountingInput(source) { bytes -> progress(key) { it.copy(bytesRead = bytes) } }
                    try {
                        val written = closeOnCancellation(source) {
                            // Protected storage applies the declared byte ceiling independently
                            // of the absolute size limit, so it can distinguish their failures.
                            files().write(binding, counted)
                        }
                        if (!counted.looksLikePdf()) throw ImportException(ImportFailure.UNSUPPORTED_TYPE)
                        written
                    } finally {
                        counted.clearPrefix()
                    }
                }
            } catch (timeout: TimeoutCancellationException) { throw ImportException(ImportFailure.TIMEOUT, timeout) }
            catch (failure: DocumentException) { throw ImportException(failure.error.toImportFailure(), failure) }
            withStore { it.updateJob(key, ImportStage.EXTRACTING, plaintextBytes = document.plaintextBytes, now = now()) }
            progress(key) { it.copy(stage = ImportStage.EXTRACTING) }
            val raw = extractor.extract(binding, document.plaintextBytes) { page ->
                progress(key) { it.copy(pagesDone = page.pagesDone, pageCount = page.pageCount) }
            }
            // Extraction checkpoint: page identity is known even if normalization or commit fails next.
            withStore { it.updateJob(key, ImportStage.CHUNKING, pageCount = raw.size, pagesDone = raw.size, now = now()) }
            progress(key) { it.copy(stage = ImportStage.CHUNKING) }
            val revision = PdfTextRules.assemble(raw).copy(extractor = extractor.version)
            if (utf8Bytes(revision.text) > ImportQuota.INDEXED_TEXT_UTF8_BYTES) throw ImportException(ImportFailure.INDEX_CAPACITY)
            val caller = currentCoroutineContext()
            withStore { database ->
                caller.ensureActive()
                val sourceId = database.commitPdf(key, document, revision, now())
                // A cancellation of the lane handoff after commit must not delete the published document.
                committed = true
                progress(key) { it.copy(stage = ImportStage.KEYWORD_READY, sourceId = sourceId, pagesDone = raw.size,
                    pageCount = raw.size, degradedSearchPages = revision.degradedSearchPages) }
                changes.update { it + 1 }
            }
        } catch (cancelled: CancellationException) {
            if (!committed) withContext(NonCancellable) { abandon(key, binding, admitted, ImportStage.CANCELLED, null) }
            throw cancelled
        } catch (failure: Exception) {
            val typed = when (failure) {
                is ImportException -> failure.failure
                is SourceException -> if (failure.error == SourceError.QUOTA) ImportFailure.QUOTA else ImportFailure.STORAGE
                else -> ImportFailure.STORAGE
            }
            if (!committed) withContext(NonCancellable) { abandon(key, binding, admitted, ImportStage.FAILED, typed) }
        } finally { ownedInput?.let(::closeQuietly) }
    }

    private suspend fun openProvider(open: suspend () -> DocumentInput): CloseOnceInput =
        try { CloseOnceInput(open()) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw ImportException(ImportFailure.PROVIDER, failure) }

    private suspend fun <T> withStore(block: (IngestionStore) -> T): T = access.run(block)

    /** Queue cleanup before deleting an original; an unavailable database leaves it for recovery. */
    private suspend fun abandon(key: String, binding: DocumentBinding, admitted: Boolean, stage: ImportStage, failure: ImportFailure?) {
        if (admitted) {
            var queued = false
            val persisted = runCatchingStorage {
                withStore { database ->
                    val durable = database.job(key) ?: return@withStore
                    if (durable.stage == ImportStage.KEYWORD_READY) {
                        progress(key) { it.copy(stage = ImportStage.KEYWORD_READY, sourceId = durable.sourceId,
                            pageCount = durable.pageCount, pagesDone = durable.pagesDone) }
                    } else if (!durable.stage.terminal) {
                        database.abandonJob(key, stage, failure, now())
                        queued = true
                    }
                }
            }
            if (!persisted) reconciliation.withLock { reconciled = false }
            if (queued) runCatchingStorage { files().remove(binding); withStore { it.cleanupDone(key) } }
        }
        progress(key) { if (it.stage == ImportStage.KEYWORD_READY) it else it.copy(stage = stage, failure = failure) }
    }

    /**
     * Runs once per process before the first job: no job can be running yet, so any unfinished row
     * was interrupted by process death and any staging file is abandoned.
     */
    private suspend fun ensureReconciled(retryCleanup: Boolean = false) = reconciliation.withLock {
        if (reconciled) {
            if (retryCleanup) processCleanup()
            return@withLock
        }
        files().removeAbandonedStaging()
        val interrupted = withStore { database ->
            val unfinished = database.unfinishedJobs()
            for (job in unfinished) database.abandonJob(job.id, ImportStage.FAILED, ImportFailure.INTERRUPTED, now())
            database.pruneTerminalJobs()
            unfinished.lastOrNull()
        }
        processCleanup()
        reconciled = true
        if (active.value == null && interrupted != null) {
            mutableStatus.compareAndSet(null,
                ImportStatus(interrupted.id, interrupted.title, ImportStage.FAILED, ImportFailure.INTERRUPTED))
        }
    }

    private suspend fun processCleanup() {
        while (true) {
            val keys = withStore { it.pendingCleanup() }
            if (keys.isEmpty()) return
            for (key in keys) {
                files().remove(DocumentBinding(key, ImportJob.ORIGINAL_REVISION))
                withStore { it.cleanupDone(key) }
            }
        }
    }

    private fun progress(id: String, change: (ImportStatus) -> ImportStatus) =
        mutableStatus.update { current -> if (current?.jobId == id) change(current) else current }

    private suspend fun <T> closeOnCancellation(input: DocumentInput, block: suspend () -> T): T = coroutineScope {
        // A provider read can block indefinitely; closing it from here unblocks the copy loop.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { closeQuietly(input) }
        }
        try { block() }
        catch (failure: Exception) {
            // The unblocked read then fails with an I/O error (Android: InterruptedIOException), which storage
            // reports as STORAGE. Once this scope is cancelled (user cancel or intake deadline), that failure
            // is the cancellation's consequence, so surface the cancellation instead.
            if (failure !is CancellationException) ensureActive()
            throw failure
        } finally { watcher.cancel() }
    }

    private suspend fun runCatchingStorage(block: suspend () -> Unit): Boolean = try { block(); true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }

    private class CountingInput(private val delegate: DocumentInput, private val onBytes: (Long) -> Unit) : DocumentInput {
        private val head = ByteArray(1024)
        private var headSize = 0
        private var total = 0L
        override val declaredBytes: Long? get() = delegate.declaredBytes
        override fun read(buffer: ByteArray): Int {
            val count = delegate.read(buffer)
            if (count > 0) {
                val copy = minOf(count, head.size - headSize)
                if (copy > 0) { buffer.copyInto(head, headSize, 0, copy); headSize += copy }
                total += count
                onBytes(total)
            }
            return count
        }
        override fun close() = delegate.close()
        fun looksLikePdf(): Boolean = head.copyOf(headSize).let { prefix ->
            try { PdfTextRules.looksLikePdf(prefix) } finally { prefix.fill(0) }
        }
        fun clearPrefix() = head.fill(0)
    }

    private class CloseOnceInput(private val delegate: DocumentInput) : DocumentInput by delegate {
        private val closed = MutableStateFlow(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) delegate.close()
        }
    }

    companion object {
        fun sanitizeTitle(value: String): String {
            val cleaned = value.map { if (it.code < 32 || it.code == 0x7F) ' ' else it }.joinToString("").trim()
            val bounded = cleaned.take(180).let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }
            if (bounded.isBlank()) throw ImportException(ImportFailure.STORAGE)
            return bounded
        }
        private fun utf8Bytes(text: String): Long = text.encodeToByteArray().let { bytes -> bytes.size.toLong().also { bytes.fill(0) } }
        private fun closeQuietly(input: DocumentInput) { try { input.close() } catch (_: Exception) {} }
    }
}
