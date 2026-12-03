package dev.edgecompanion.core.sources.data

import dev.edgecompanion.core.sources.model.*
import kotlinx.coroutines.flow.StateFlow

interface SourceLibrary {
    val sourceChanges: StateFlow<Long>
    suspend fun listSources(query: String = "", after: Long = 0): SourcePage
    suspend fun sourceText(id: Long, after: Long = 0): SourceTextPage
    suspend fun sourceAtSpan(span: SourceSpan): SourceAtSpan? = throw SourceException(SourceError.UNAVAILABLE)
    suspend fun addTextSource(title: String, text: String): SourceSummary
    suspend fun addUtf8Source(title: String, bytes: ByteArray): SourceSummary
    suspend fun renameSource(id: Long, title: String)
    suspend fun deleteSource(id: Long): Boolean
}

/** Snapshot of the current or most recent import in this process. */
data class ImportStatus(
    val jobId: String, val title: String, val stage: dev.edgecompanion.core.sources.storage.ImportStage,
    val failure: dev.edgecompanion.core.sources.storage.ImportFailure? = null,
    val bytesRead: Long = 0, val pagesDone: Int = 0, val pageCount: Int? = null, val sourceId: Long? = null,
    val degradedSearchPages: List<Int> = emptyList(),
)

/**
 * Foreground-owned PDF intake: one active job per process; jobs do not survive process death
 * (their rows are reconciled as INTERRUPTED on the next start). Provider and parser work runs
 * outside the session's serial database lane.
 */
interface SourceImports {
    val status: StateFlow<ImportStatus?>
    /** Increments after a committed import or cleanup so library views refresh. */
    val importChanges: StateFlow<Long>
    fun pdfSupport(): dev.edgecompanion.core.sources.storage.PdfSupport
    /**
     * Returns the new job ID, or null if another job owns intake. The opener is only invoked if
     * accepted; it owns a handle until it returns it, including cleanup at a cancelled handoff.
     */
    fun importPdf(title: String, open: suspend () -> dev.edgecompanion.core.sources.storage.DocumentInput): String?
    fun cancel()
    fun dismiss()
    /** Interrupted-job and staging reconciliation; safe to call repeatedly. */
    suspend fun reconcile(): Boolean
    suspend fun documentInfo(sourceId: Long): dev.edgecompanion.core.sources.storage.SourceDocumentInfo?
    suspend fun pageLabels(revisionId: Long, offsets: List<Long>): List<Int?>
}
