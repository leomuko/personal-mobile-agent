package dev.edgecompanion.core.sources.storage

import dev.edgecompanion.core.sources.model.LibraryFootprint
import dev.edgecompanion.core.sources.model.SourceLimits

/** Persisted job stages. Only KEYWORD_READY, FAILED and CANCELLED are terminal. */
enum class ImportStage { IMPORTING, EXTRACTING, CHUNKING, KEYWORD_READY, FAILED, CANCELLED;
    val terminal: Boolean get() = this == KEYWORD_READY || this == FAILED || this == CANCELLED
}

data class ImportJob(
    val id: String, val title: String, val stage: ImportStage, val failure: ImportFailure?,
    val documentKey: String, val reservedBytes: Long, val declaredBytes: Long?,
    val plaintextBytes: Long? = null, val pageCount: Int? = null, val pagesDone: Int = 0,
    val sourceId: Long? = null, val createdAt: Long, val updatedAt: Long,
) {
    val binding: DocumentBinding get() = DocumentBinding(documentKey, ORIGINAL_REVISION)
    companion object { const val ORIGINAL_REVISION = "original-v1" }
}

/** Row counts the import must fit under, read in the same transaction as the admission decision. */
data class LibraryCounts(val sources: Long, val revisions: Long, val chunks: Long, val activeJobs: Long)

/**
 * Conservative storage admission for one PDF import. The reservation is charged from admission until
 * the job is terminal; the live footprint already includes staged/promoted files, so the active job
 * is double-counted rather than under-counted while it runs.
 */
object ImportQuota {
    /** Tink AES128-GCM-HKDF-1MB adds a 24-byte header and a 16-byte tag per 1 MiB segment, plus our 16-byte header. */
    const val ENCRYPTION_OVERHEAD = DocumentLimits.CONTAINER_OVERHEAD_RESERVE
    /**
     * Normalized text admitted to the existing keyword/passage index today. PassageRules (Track A)
     * validates revisions against the 64 KiB text-pilot ceiling, so larger PDF text is rejected
     * with INDEX_CAPACITY instead of being stored unindexed.
     */
    const val INDEXED_TEXT_UTF8_BYTES = SourceLimits.TEXT_BYTES.toLong()
    /** Revision text, inspection chunks, source FTS, passages and passage FTS each copy or index the text. */
    const val TEXT_DB_FACTOR = 16L
    /** One chunk per started 2048-unit block per page, bounded by the indexed text and the page limit. */
    val MAX_CHUNKS: Long = INDEXED_TEXT_UTF8_BYTES / SourceLimits.CHUNK_CHARS + PdfLimits.PAGES
    const val ACTIVE_JOBS = 1L
    const val TERMINAL_JOBS = 100L

    /** Unknown provider lengths reserve the maximum; a declared length is enforced exactly during the copy. */
    fun reservation(declaredBytes: Long?): Long {
        val file = declaredBytes?.takeIf { it in 0..PdfLimits.FILE_BYTES } ?: PdfLimits.FILE_BYTES
        return file + ENCRYPTION_OVERHEAD + INDEXED_TEXT_UTF8_BYTES * TEXT_DB_FACTOR
    }

    /** Returns the first ceiling that blocks admission, or null. All ceilings apply together. */
    fun admit(footprint: LibraryFootprint, outstanding: Long, reservation: Long, counts: LibraryCounts): ImportFailure? {
        if (counts.activeJobs >= ACTIVE_JOBS) return ImportFailure.BUSY
        if (footprint.usedBytes < 0 || footprint.freeBytes < 0 || outstanding < 0) return ImportFailure.QUOTA
        if (counts.sources >= SourceLimits.SOURCES || counts.revisions >= SourceLimits.REVISIONS ||
            counts.chunks > SourceLimits.CHUNKS - MAX_CHUNKS) return ImportFailure.QUOTA
        return if (hasGrowthRoom(footprint, outstanding, reservation)) null else ImportFailure.QUOTA
    }

    /** Bounds both the device free-space reserve and the charged library footprint. */
    fun hasGrowthRoom(footprint: LibraryFootprint, outstanding: Long, growth: Long): Boolean {
        val budget = SourceLimits.LIBRARY_BYTES - SourceLimits.TRANSACTION_RESERVE
        if (outstanding !in 0..budget || growth !in 0..(budget - outstanding)) return false
        return footprint.usedBytes in 0..(budget - outstanding - growth) &&
            footprint.freeBytes >= SourceLimits.DISK_RESERVE + SourceLimits.TRANSACTION_RESERVE + outstanding + growth
    }
}

/** Committed PDF metadata for inspection, including pages with missing or degraded text. */
data class SourceDocumentInfo(val sourceId: Long, val revisionId: Long, val plaintextBytes: Long,
    val pageCount: Int, val noTextPages: List<Int>, val normalization: String, val extractor: String,
    val degradedSearchPages: List<Int> = emptyList())

/** Dispatch only synchronous database work through the session's existing storage lane. */
interface IngestionAccess {
    suspend fun <T> run(block: (IngestionStore) -> T): T
}

/**
 * Durable job/quota/commit operations, each one SQLite transaction. Implemented by the source
 * repository so that commit, quota counts and the keyword/passage index share one owner.
 */
interface IngestionStore {
    /** Atomically checks [ImportQuota.admit] against live counts/footprint and inserts the IMPORTING row. */
    fun admitJob(job: ImportJob): ImportFailure?
    fun job(id: String): ImportJob?
    fun unfinishedJobs(): List<ImportJob>
    fun updateJob(id: String, stage: ImportStage, plaintextBytes: Long? = null, pageCount: Int? = null,
        pagesDone: Int? = null, now: Long)
    /** Terminal non-success: releases the reservation and records the document key for retryable file cleanup. */
    fun abandonJob(id: String, stage: ImportStage, failure: ImportFailure?, now: Long)
    /** One transaction: source, revision, page spans, chunks, keyword index, passages, document row, job KEYWORD_READY. */
    fun commitPdf(id: String, document: ProtectedDocument, revision: PdfRevisionText, now: Long): Long
    fun pendingCleanup(): List<String>
    fun cleanupDone(documentKey: String)
    fun pruneTerminalJobs(keep: Long = ImportQuota.TERMINAL_JOBS)
    fun documentInfo(sourceId: Long): SourceDocumentInfo?
    /** Page number containing UTF-16 offset [offset] of [revisionId], or null for non-PDF revisions. */
    fun pageAt(revisionId: Long, offset: Long): Int?
}
