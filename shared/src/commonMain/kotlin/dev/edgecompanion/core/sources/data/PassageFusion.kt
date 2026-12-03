package dev.edgecompanion.core.sources.data

import dev.edgecompanion.core.sources.model.*

internal data class FusionPlan(val requested: RetrievalMode, val executed: RetrievalMode,
    val semanticStatus: SemanticLegStatus?, val candidates: List<PassageCandidate>,
    val semanticIds: List<Long> = emptyList())

/**
 * Hybrid ranking plumbing. Equal-weight reciprocal rank fusion: score = sum of 1 / (FUSION_K + rank), rank 1-based,
 * exact ties by ascending passage ID (the lexical heap's own order). Fusion never changes the lexical stop reason,
 * so QUERY_LIMIT, SCAN_LIMIT and other caps stay visible. Any semantic leg that is not a completed leg for the same
 * context epoch degrades to the unchanged lexical ranking, reported as LEXICAL execution.
 */
internal object PassageFusion {
    fun plan(lexical: List<PassageCandidate>, semantic: SemanticLeg?, contextEpoch: Long): FusionPlan {
        if (lexical.size > PassageLimits.CANDIDATES) throw SourceException(SourceError.LIMIT)
        if (semantic == null) return FusionPlan(RetrievalMode.LEXICAL, RetrievalMode.LEXICAL, null, lexical)
        val status = when {
            semantic.status != SemanticLegStatus.COMPLETED -> semantic.status
            semantic.contextEpoch != contextEpoch -> SemanticLegStatus.STALE
            else -> SemanticLegStatus.COMPLETED
        }
        if (status != SemanticLegStatus.COMPLETED) return lexicalFallback(lexical, status)
        val dense = semantic.candidates
        if (dense.size > PassageLimits.VECTOR_CANDIDATES || dense.map { it.passageId }.toSet().size != dense.size ||
            dense.any { it.passageId <= 0 || !it.score.isFinite() } || lexical.map { it.id }.toSet().size != lexical.size) {
            return lexicalFallback(lexical, SemanticLegStatus.FAILED)
        }
        val rankedDense = dense.sortedWith(compareByDescending<SemanticCandidate> { it.score }.thenBy { it.passageId })
        val scores = LinkedHashMap<Long, Double>()
        lexical.forEachIndexed { index, it -> scores[it.id] = (scores[it.id] ?: 0.0) + reciprocal(index) }
        rankedDense.forEachIndexed { index, it -> scores[it.passageId] = (scores[it.passageId] ?: 0.0) + reciprocal(index) }
        check(scores.size <= PassageLimits.MERGED_CANDIDATES)
        val fused = scores.map { (id, score) -> PassageCandidate(id, score) }
            .sortedWith(compareByDescending<PassageCandidate> { it.score }.thenBy { it.id })
        return FusionPlan(RetrievalMode.HYBRID, RetrievalMode.HYBRID, SemanticLegStatus.COMPLETED, fused,
            rankedDense.map { it.passageId })
    }

    fun lexicalFallback(lexical: List<PassageCandidate>, status: SemanticLegStatus) =
        FusionPlan(RetrievalMode.HYBRID, RetrievalMode.LEXICAL, status, lexical)

    private fun reciprocal(index: Int) = 1.0 / (PassageLimits.FUSION_K + index + 1)
}
