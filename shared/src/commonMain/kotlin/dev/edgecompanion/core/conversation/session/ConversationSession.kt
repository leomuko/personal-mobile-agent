package dev.edgecompanion.core.conversation.session

import dev.edgecompanion.core.attachments.data.AttachmentFiles
import dev.edgecompanion.core.attachments.model.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

import dev.edgecompanion.core.conversation.model.ConversationError
import dev.edgecompanion.core.conversation.model.ConsultedPassage
import dev.edgecompanion.core.conversation.model.ConversationState
import dev.edgecompanion.core.conversation.model.RequestScope

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import dev.edgecompanion.core.inference.ChatContextProfile
import dev.edgecompanion.core.inference.ChatRuntime
import dev.edgecompanion.core.sources.data.SourcesRepository
import dev.edgecompanion.core.sources.data.SourceLibrary
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.core.sources.storage.IngestionStore
import dev.edgecompanion.core.sources.storage.PdfRevisionText
import dev.edgecompanion.core.sources.storage.ProtectedDocument
import dev.edgecompanion.core.inference.ModelException
import dev.edgecompanion.core.memory.data.MemoryLibrary
import dev.edgecompanion.core.memory.data.MemoryRepository
import dev.edgecompanion.core.memory.data.MemoryRules
import dev.edgecompanion.core.memory.model.MemoryError
import dev.edgecompanion.core.memory.model.MemoryException
import dev.edgecompanion.core.memory.model.MemoryLinkedChat

/** Process-lifetime session; UI hosts may come and go without cancelling writes. */
class ConversationSession(
    dispatcher: CoroutineDispatcher,
    private val controllerProvider: () -> ConversationController,
    private val closeStorage: () -> Unit,
    private val attachmentFiles: AttachmentFiles? = null,
    private val mediaDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val chatRuntime: ChatRuntime? = null,
    private val sourcesProvider: (() -> SourcesRepository)? = null,
    chatProfile: ChatContextProfile = ChatContextProfile.STANDARD,
    /** Monotonic milliseconds for the backfill batch budget; injectable for tests. */
    private val monotonicMillis: () -> Long = PassageControl().monotonicMillis,
    sourcesPromptText: SourcesPromptText = SourcesPromptText.V1,
    private val memoryProvider: (() -> MemoryRepository)? = null,
) : SourceLibrary, MemoryLibrary {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher.limitedParallelism(1))
    private val mutable = MutableStateFlow(ConversationState())
    val state = mutable.asStateFlow()
    private val sourceVersion = MutableStateFlow(0L)
    override val sourceChanges = sourceVersion.asStateFlow()
    private val memoryVersion = MutableStateFlow(0L)
    override val memoryChanges = memoryVersion.asStateFlow()
    private var controller: ConversationController? = null
    private val available = CompletableDeferred<ConversationController?>()
    private val assistant = ConversationAssistant(scope, { available.await() }, chatRuntime, chatProfile,
        sourcesPromptText = sourcesPromptText,
        retriever = sourcesProvider?.let { provider -> { query, textBudget, control ->
            // Runs inside the assistant's coroutine on this session's serial lane.
            // D3: no retrieval while the library has no source revisions (null = skipped).
            val repository = provider()
            if (repository.passageCoverage().totalRevisions == 0L) null
            else repository.retrievePassages(query, PassageLimits.RESULT_PASSAGES, textBudget, control)
        } },
        recall = memoryProvider?.let { provider -> { message -> provider().recall(message) } })
    private val imports = Semaphore(1)
    private val importJobs = mutableMapOf<String, Job>()
    private val startup = scope.launch(start = CoroutineStart.LAZY) {
        try {
            val restored = controllerProvider()
            restored.restore()
            if (restored.state.value.ready) attachmentFiles?.let { files ->
                files.retain(restored.state.value.attachments.map { it.id }.toSet())
                restored.state.value.attachments.filter { it.status == AttachmentStatus.READY && !files.contains(it.id) }
                    .forEach { restored.fail(it.id) }
            }
            controller = restored
            available.complete(restored)
            if (restored.state.value.ready && sourcesProvider != null) scope.launch { backfillPassages() }
            combine(restored.state, assistant.state) { durable, active -> durable.copy(assistant = active) }
                .collect { mutable.value = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.value = ConversationState(error = ConversationError.ENCRYPTED_STORAGE)
        } finally {
            available.complete(null)
            closeStorage()
        }
    }

    fun start() { startup.start() }
    fun attachmentLimitReached() { scope.launch { controller?.attachmentError(limit = true) } }
    fun editDraft(text: String) { scope.launch { controller?.editDraft(text) } }
    fun setDraftScope(scope: RequestScope) { this.scope.launch { controller?.setDraftScope(scope) } }
    fun submitDraft() { assistant.submit(requestScope = null) }
    /** Explicit scope for non-composer callers. */
    fun submit(scope: RequestScope = RequestScope.ORDINARY) { assistant.submit(requestScope = scope) }
    fun retryAssistant(userId: Long) { assistant.submit(userId) }
    fun cancelAssistant() { assistant.cancel() }
    private suspend fun <T> sources(block: suspend (SourcesRepository) -> T): T =
        onLane({ SourceException(SourceError.STORAGE) }) {
            block(sourcesProvider?.invoke() ?: throw SourceException(SourceError.UNAVAILABLE))
        }
    /** Runs one synchronous ingestion database operation on the session's existing storage lane. */
    suspend fun <T> withIngestionStore(block: (IngestionStore) -> T): T = sources { repository ->
        val store = object : IngestionStore by repository {
            override fun commitPdf(id: String, document: ProtectedDocument, revision: PdfRevisionText, now: Long): Long =
                repository.commitPdf(id, document, revision, now).also { sourceVersion.value++ }
        }
        block(store)
    }
    private suspend fun <T> memories(block: suspend (MemoryRepository) -> T): T =
        onLane({ MemoryException(MemoryError.STORAGE) }) {
            block(memoryProvider?.invoke() ?: throw MemoryException(MemoryError.UNAVAILABLE))
        }
    /** Runs [block] on the serial storage lane once storage is ready; caller cancellation cancels and joins it. */
    private suspend fun <T> onLane(notReady: () -> Exception, block: suspend () -> T): T {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val task = scope.async {
            caller.ensureActive()
            start()
            val target = available.await()
            if (target?.state?.value?.ready != true) throw notReady()
            caller.ensureActive()
            block()
        }
        try { return task.await() }
        finally { if (!currentCoroutineContext().isActive) withContext(NonCancellable) { task.cancelAndJoin() } }
    }
    override suspend fun listSources(query: String, after: Long) = sources { it.list(query, after) }
    override suspend fun sourceText(id: Long, after: Long) = sources { it.text(id, after) }
    suspend fun hasSources(): Boolean = listSources().items.isNotEmpty()
    suspend fun consultedPreviews(references: List<ConsultedPassage>): List<SourceSpanPreview?> =
        sources { repository -> references.map { repository.spanPreview(it.span) } }
    override suspend fun sourceAtSpan(span: SourceSpan) = sources { it.sourceAtSpan(span) }
    override suspend fun addTextSource(title: String, text: String) = sources {
        it.importText(title, text, SourceKind.PASTED_TEXT).also { sourceVersion.value++ }
    }
    override suspend fun addUtf8Source(title: String, bytes: ByteArray) = sources {
        it.importUtf8(title, bytes).also { sourceVersion.value++ }
    }
    override suspend fun renameSource(id: Long, title: String) = sources {
        it.rename(id, title).also { sourceVersion.value++ }
    }
    override suspend fun deleteSource(id: Long) = sources { repository ->
        assistant.mutateContext {
            repository.delete(id).also { controller?.refresh(); sourceVersion.value++ }
        }
    }
    override suspend fun listMemories(query: String, before: Long?) = memories { it.list(query, before) }
    override suspend fun memoryDetail(id: Long) = memories { it.detail(id) }
    override suspend fun remember(text: String, originMessageId: Long?) = memories {
        it.create(text, originMessageId).also { memoryVersion.value++ }
    }
    /**
     * Admission barrier shared with source deletion: active generation is revoked, then the correction and the
     * epoch/fence commit in one transaction, then in-flight output is cancelled and discarded. A stale or invalid
     * request is rejected first and does not interrupt chat.
     */
    override suspend fun correctMemory(id: Long, revision: Long, text: String) = memories { repository ->
        val value = MemoryRules.text(text)
        val current = repository.check(id, revision)
        // An unchanged correction writes nothing and must not interrupt chat.
        if (current.text == value) current else mutateMemory { repository.correct(id, revision, text) }
    }
    override suspend fun forgetMemory(id: Long, revision: Long) = memories { repository ->
        repository.check(id, revision)
        mutateMemory { repository.forget(id, revision) }
    }

    override suspend fun removeLinkedChat(link: MemoryLinkedChat, forgetMemory: Boolean) = memories { repository ->
        var removedAttachments = emptyList<String>()
        try {
            mutateMemory(check = { repository.checkLinkedChat(link) }) {
                removedAttachments = repository.removeLinkedChat(link, forgetMemory)
            }
        } finally {
            // IDs become available only after commit. A cancelled caller or uncertain native cleanup still
            // leaves them eligible for removal. Startup retention reconciles files left by a process exit.
            if (removedAttachments.isNotEmpty()) withContext(NonCancellable + mediaDispatcher) {
                removedAttachments.forEach { id -> runCatching { attachmentFiles?.remove(id) } }
            }
        }
    }

    private suspend fun <T> mutateMemory(check: () -> Unit = {}, block: () -> T): T {
        var changed = false
        try {
            return assistant.mutateContext(check) { block().also { changed = true; controller?.refresh() } }
        } catch (failure: ModelException) {
            // Durable change, uncertain native cleanup: chat stays quarantined until restart.
            // Nothing was written: report memory changes as unavailable rather than as a storage read failure.
            if (changed) throw MemoryException(MemoryError.CHAT_RESTART, failure) else throw MemoryException(MemoryError.UNAVAILABLE, failure)
        } finally { if (changed) memoryVersion.value++ }
    }
    fun clear() { scope.launch { assistant.clear {
        val ids = controller?.state?.value?.attachments?.map { it.id }.orEmpty()
        controller?.clear()
        if (controller?.state?.value?.error == null) ids.forEach {
            importJobs[it]?.cancel()
            runCatching { attachmentFiles?.remove(it) }
        }
    } } }
    fun importAttachment(item: Attachment, epoch: Long, load: suspend () -> ByteArray) {
        scope.launch {
            val target = available.await() ?: return@launch
            val files = attachmentFiles ?: return@launch
            if (!target.reserve(item, epoch)) return@launch
            importJobs[item.id] = currentCoroutineContext().job
            try { imports.withPermit {
                if (target.state.value.attachments.none { it.id == item.id }) return@withPermit
                try {
                    val bytes = withContext(mediaDispatcher) { load() }
                    try {
                        withContext(mediaDispatcher) { files.write(item.id, bytes) }
                        if (!target.complete(item.id, bytes.size.toLong())) files.remove(item.id)
                    } finally { bytes.fill(0) }
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable + mediaDispatcher) { runCatching { files.remove(item.id) } }
                    throw cancelled
                }
                catch (_: Exception) {
                    runCatching { files.remove(item.id) }
                    runCatching { target.fail(item.id) }.onFailure { target.attachmentError() }
                }
            } } finally { importJobs.remove(item.id) }
        }
    }
    fun removeAttachment(id: String) { scope.launch {
        val target = controller ?: return@launch
        if (target.state.value.attachments.none { it.id == id && it.messageId == null }) return@launch
        try { target.remove(id); importJobs[id]?.cancel(); attachmentFiles?.remove(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { target.attachmentError() }
    } }
    /**
     * Indexes revisions left unindexed by migration 5 on this lane. A batch publishes one revision
     * at a time and starts another only while [BACKFILL_BATCH_MILLIS] remain, then yields so queued
     * user storage work runs. The budget is checked between revisions, never inside one: the
     * repository rolls back a revision whose control stops mid-publish, so a stop there would
     * discard the work and could never finish a revision slower than the budget. User work
     * therefore waits at most one budget plus one revision publish. Ends when coverage is
     * complete, on quota or storage failure, after repeated calls without progress, or with
     * the session.
     */
    private suspend fun backfillPassages() {
        var stalled = 0
        while (true) {
            val job = currentCoroutineContext().job
            val batchStart = monotonicMillis()
            do {
                job.ensureActive()
                val result = try {
                    val repository = sourcesProvider?.invoke() ?: return
                    repository.backfillPassages(1, PassageControl(continueWork = { job.isActive }, monotonicMillis = monotonicMillis))
                }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { return }
                if (result.coverage.complete) return
                when (result.reason) {
                    PassageStopReason.REVISION_LIMIT, PassageStopReason.CONTEXT_CHANGED, PassageStopReason.DEADLINE -> Unit
                    else -> return
                }
                stalled = if (result.publishedRevisions > 0) 0 else stalled + 1
                if (stalled >= BACKFILL_STALLED_CALLS) return
            } while (monotonicMillis() - batchStart in 0 until BACKFILL_BATCH_MILLIS)
            yield()
        }
    }
    fun stop() { scope.cancel() }

    internal companion object {
        /** Per-batch lane budget for backfill (planner ruling 2026-11-19: at most 250 ms). */
        const val BACKFILL_BATCH_MILLIS = 250L
        const val BACKFILL_STALLED_CALLS = 3
    }

    /** Await outstanding work before disposing an isolated test/application container. */
    suspend fun shutdown() {
        assistant.invalidate()
        scope.coroutineContext.job.cancelAndJoin()
    }
}
