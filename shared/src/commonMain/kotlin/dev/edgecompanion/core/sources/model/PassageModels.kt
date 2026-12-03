package dev.edgecompanion.core.sources.model

import kotlin.time.TimeSource

/** Offsets/sizes in this API deliberately name their units. No model-token claim. */
object PassageLimits {
    const val TARGET_UTF16_UNITS = 384
    const val MIN_NONFINAL_UTF16_UNITS = 256
    const val OVERLAP_UTF16_UNITS = 0
    // UTF-16 length <= admitted UTF-8 bytes. 500 * ceil(65,536 / 256) = 128,000.
    const val PER_SOURCE = 256
    const val COUNT = 128_000L
    const val QUERY_UTF16_UNITS = 1024
    const val QUERY_TERMS = 8
    const val SCAN_PAGE_MATCHES = 64
    const val INDEX_QUERIES_PER_PAGE = 1 + QUERY_TERMS
    // One first-page probe per term plus a full-term conjunction seed.
    // All returned rows count against SCAN_MATCHES, including overlapping IDs.
    const val PROBE_MATCHES = SCAN_PAGE_MATCHES
    const val SCAN_MATCHES = 4096
    const val CANDIDATES = 50
    const val RESULT_PASSAGES = 8
    const val FETCH_BATCH_PASSAGES = 8
    const val RESULT_TEXT_UTF8_BYTES = 64 * 1024
    const val OPEN_CURSORS = 1
    const val OPERATION_MILLIS = 5000L
    const val BACKFILL_REVISIONS = 2
    // Hybrid plumbing bounds (P2_SEMANTIC_SEARCH_CONTRACT.md): top-50 vector heap, 100 merged candidates.
    const val VECTOR_CANDIDATES = 50
    const val MERGED_CANDIDATES = 100
    /** Equal-weight reciprocal rank fusion constant, fixed before measurement (P2-S1 study). */
    const val FUSION_K = 60
}

private val passageClockOrigin = TimeSource.Monotonic.markNow()
/** Callbacks must be quick, synchronous signals; invoked on the repository's serial lane. */
data class PassageControl(
    val continueWork: () -> Boolean = { true },
    val monotonicMillis: () -> Long = { passageClockOrigin.elapsedNow().inWholeMilliseconds },
)

enum class PassageStatus { COMPLETE, INCOMPLETE }
enum class PassageStopReason { SCAN_LIMIT, DEADLINE, CANCELLED, CONTEXT_CHANGED, QUERY_LIMIT, TEXT_BUDGET, REVISION_LIMIT, QUOTA }
data class PassageCoverage(val indexedRevisions: Long, val totalRevisions: Long) {
    val complete: Boolean get() = indexedRevisions == totalRevisions
}
data class RetrievedPassage(
    val sourceId: Long, val sourceTitle: String, val revisionId: Long, val passageId: Long,
    val startUtf16: Long, val endUtf16: Long, val text: String, val score: Double,
)
/** Requested and executed modes are reported separately; lexical fallback is never labelled hybrid. */
enum class RetrievalMode { LEXICAL, HYBRID }
enum class SemanticLegStatus { COMPLETED, CANCELLED, TIMED_OUT, UNAVAILABLE, FAILED, STALE }
data class SemanticCandidate(val passageId: Long, val score: Double)
/**
 * At most [PassageLimits.VECTOR_CANDIDATES] distinct ready passage IDs from a semantic index, with finite scores
 * and captured under [contextEpoch]. Fusion ranks these by descending score and then ascending passage ID.
 * No production producer exists:
 * semantic search stays disabled until its enablement requirements pass. Similarity is not factual support.
 */
data class SemanticLeg(val status: SemanticLegStatus, val contextEpoch: Long, val candidates: List<SemanticCandidate>)
data class PassageRetrieval(
    val contextEpoch: Long, val coverage: PassageCoverage, val passages: List<RetrievedPassage>,
    // Posting rows read, including probes and overlaps between terms; <= SCAN_MATCHES.
    val reason: PassageStopReason?, val scannedMatches: Int, val fetchedPassages: Int,
    val textUtf8Bytes: Int, val queryTermsTruncated: Boolean = false,
    val requestedMode: RetrievalMode = RetrievalMode.LEXICAL,
    val executedMode: RetrievalMode = RetrievalMode.LEXICAL,
    /** Null when no semantic leg was requested. */
    val semanticStatus: SemanticLegStatus? = null,
) {
    val status: PassageStatus get() = if (reason == null) PassageStatus.COMPLETE else PassageStatus.INCOMPLETE
}
data class PassageBackfill(val publishedRevisions: Int, val coverage: PassageCoverage, val reason: PassageStopReason?) {
    val status: PassageStatus get() = if (reason == null) PassageStatus.COMPLETE else PassageStatus.INCOMPLETE
}
