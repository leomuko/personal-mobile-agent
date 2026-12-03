package dev.edgecompanion.core.sources.data

import dev.edgecompanion.core.sources.model.*
import kotlin.test.*

/** Hybrid plumbing with fake semantic legs only; no encoder, vectors or enablement. */
class PassageFusionTest {
    private fun lexical(vararg ids: Long) = ids.mapIndexed { index, id -> PassageCandidate(id, 1.0 / (index + 1)) }
    private fun leg(vararg ids: Long, status: SemanticLegStatus = SemanticLegStatus.COMPLETED, epoch: Long = 7) =
        SemanticLeg(status, epoch, ids.mapIndexed { index, id -> SemanticCandidate(id, 0.9 - index / 100.0) })

    @Test fun noSemanticLegIsPlainLexical() {
        val input = lexical(3, 1, 2)
        val plan = PassageFusion.plan(input, null, 7)
        assertEquals(RetrievalMode.LEXICAL, plan.requested); assertEquals(RetrievalMode.LEXICAL, plan.executed)
        assertNull(plan.semanticStatus); assertSame(input, plan.candidates)
    }

    @Test fun reciprocalRankFusionUsesKSixtyAndAscendingIdTies() {
        val plan = PassageFusion.plan(lexical(10, 20), leg(20, 30), 7)
        assertEquals(RetrievalMode.HYBRID, plan.executed)
        assertEquals(listOf(20L, 10L, 30L), plan.candidates.map { it.id })
        assertEquals(1.0 / 62 + 1.0 / 61, plan.candidates[0].score, 1e-15)
        assertEquals(1.0 / 61, plan.candidates[1].score, 1e-15)
        // Mirror-image lists tie exactly; the lower ID wins regardless of which leg ranked it first.
        assertEquals(listOf(4L, 9L), PassageFusion.plan(lexical(9, 4), leg(4, 9), 7).candidates.map { it.id })
        assertEquals(listOf(4L, 9L), PassageFusion.plan(lexical(4, 9), leg(9, 4), 7).candidates.map { it.id })
        val unordered = SemanticLeg(SemanticLegStatus.COMPLETED, 7, listOf(
            SemanticCandidate(17, 0.3), SemanticCandidate(9, 0.7), SemanticCandidate(4, 0.7)))
        assertEquals(listOf(4L, 9L, 17L), PassageFusion.plan(emptyList(), unordered, 7).candidates.map { it.id })
    }

    @Test fun mergedCandidatesStayWithinTheContractBound() {
        val keyword = (1L..50L).map { PassageCandidate(it, 1.0) }
        val plan = PassageFusion.plan(keyword, leg(*(101L..150L).toList().toLongArray()), 7)
        assertEquals(PassageLimits.MERGED_CANDIDATES, plan.candidates.size)
        assertEquals(SourceError.LIMIT, assertFailsWith<SourceException> {
            PassageFusion.plan((1L..51L).map { PassageCandidate(it, 1.0) }, null, 7) }.error)
    }

    @Test fun anyIncompleteStaleOrInvalidLegDegradesToUnchangedLexicalAndSaysSo() {
        val input = lexical(3, 1)
        for (status in SemanticLegStatus.entries - SemanticLegStatus.COMPLETED) {
            val plan = PassageFusion.plan(input, leg(5, status = status), 7)
            assertEquals(RetrievalMode.HYBRID, plan.requested)
            assertEquals(RetrievalMode.LEXICAL, plan.executed, "$status is never labelled hybrid")
            assertEquals(status, plan.semanticStatus); assertSame(input, plan.candidates)
        }
        assertEquals(SemanticLegStatus.STALE, PassageFusion.plan(input, leg(5, epoch = 6), 7).semanticStatus)
        val invalid = listOf(
            SemanticLeg(SemanticLegStatus.COMPLETED, 7, listOf(SemanticCandidate(5, 0.5), SemanticCandidate(5, 0.4))),
            SemanticLeg(SemanticLegStatus.COMPLETED, 7, listOf(SemanticCandidate(5, Double.NaN))),
            leg(0),
            leg(*(1L..51L).toList().toLongArray()),
        )
        for (semantic in invalid) {
            val plan = PassageFusion.plan(input, semantic, 7)
            assertEquals(RetrievalMode.LEXICAL, plan.executed); assertEquals(SemanticLegStatus.FAILED, plan.semanticStatus)
            assertSame(input, plan.candidates)
        }
    }

    @Test fun missingSemanticIdFallsBackBeforeAnyHybridTextIsFetched() = PassageTestDatabase().use { f ->
        f.add("The contract deadline is Friday.", "Keyword")
        f.add("The agreement expires in a week.", "Semantic")
        val plain = f.repo.retrievePassages("contract deadline")
        val semanticId = f.spansWithIds().single { it.second.startsWith("The agreement") }.first
        f.queries.clear()
        val result = PassageIndex(f.db) {}.retrieve("contract deadline", PassageLimits.RESULT_PASSAGES,
            PassageLimits.RESULT_TEXT_UTF8_BYTES, PassageControl(), leg(semanticId, Long.MAX_VALUE, epoch = plain.contextEpoch))
        assertEquals(plain.passages, result.passages)
        assertEquals(plain.fetchedPassages, result.fetchedPassages)
        assertEquals(plain.reason, result.reason)
        assertEquals(RetrievalMode.HYBRID, result.requestedMode)
        assertEquals(RetrievalMode.LEXICAL, result.executedMode)
        assertEquals(SemanticLegStatus.STALE, result.semanticStatus)
        assertEquals(1, f.queries.count { "source_passage.text" in it && "source_passage.id = ?" in it })
    }

    @Test fun cancelledHybridRequestReturnsNoTextAndReportsCancelledExecution() = PassageTestDatabase().use { f ->
        f.add("The contract deadline is Friday.")
        val plain = f.repo.retrievePassages("contract deadline")
        val result = PassageIndex(f.db) {}.retrieve("contract deadline", 8, PassageLimits.RESULT_TEXT_UTF8_BYTES,
            PassageControl(continueWork = { false }), leg(plain.passages.first().passageId, epoch = plain.contextEpoch))
        assertEquals(PassageStopReason.CANCELLED, result.reason)
        assertEquals(0, result.fetchedPassages)
        assertTrue(result.passages.isEmpty())
        assertEquals(RetrievalMode.HYBRID, result.requestedMode)
        assertEquals(RetrievalMode.LEXICAL, result.executedMode)
        assertEquals(SemanticLegStatus.CANCELLED, result.semanticStatus)
    }

    @Test fun deadlineDuringSemanticValidationDiscardsResultsAndReportsTimedOut() = PassageTestDatabase().use { f ->
        f.add("The contract deadline is Friday.")
        val plain = f.repo.retrievePassages("contract deadline")
        var now = 0L
        f.afterQuery = { sql -> if (isSemanticEligibilityQuery(sql)) now = PassageLimits.OPERATION_MILLIS }
        val result = PassageIndex(f.db) {}.retrieve("contract deadline", 8, PassageLimits.RESULT_TEXT_UTF8_BYTES,
            PassageControl(monotonicMillis = { now }), leg(plain.passages.single().passageId, epoch = plain.contextEpoch))
        assertEquals(PassageStopReason.DEADLINE, result.reason)
        assertEquals(SemanticLegStatus.TIMED_OUT, result.semanticStatus)
        assertEquals(RetrievalMode.HYBRID, result.requestedMode)
        assertEquals(RetrievalMode.LEXICAL, result.executedMode)
        assertEquals(0, result.fetchedPassages)
        assertTrue(result.passages.isEmpty())
    }

    @Test fun contextChangeDuringSemanticValidationDiscardsResultsAndReportsStale() = PassageTestDatabase().use { f ->
        f.add("The contract deadline is Friday.")
        val plain = f.repo.retrievePassages("contract deadline")
        f.afterQuery = { sql -> if (isSemanticEligibilityQuery(sql)) f.sql.advanceContext() }
        val result = PassageIndex(f.db) {}.retrieve("contract deadline", 8, PassageLimits.RESULT_TEXT_UTF8_BYTES,
            PassageControl(), leg(plain.passages.single().passageId, epoch = plain.contextEpoch))
        assertEquals(PassageStopReason.CONTEXT_CHANGED, result.reason)
        assertEquals(SemanticLegStatus.STALE, result.semanticStatus)
        assertEquals(RetrievalMode.HYBRID, result.requestedMode)
        assertEquals(RetrievalMode.LEXICAL, result.executedMode)
        assertEquals(0, result.fetchedPassages)
        assertTrue(result.passages.isEmpty())
    }

    private fun isSemanticEligibilityQuery(sql: String) =
        "SELECT count(*)" in sql && "source_passage.id IN" in sql && "PASSAGE_READY_V1" in sql

    @Test fun cancellationAtSemanticValidationBoundaryDoesNotReadCandidateMetadata() = PassageTestDatabase().use { f ->
        f.add("The contract deadline is Friday.")
        val question = "deadline" // One term and one hit leave no more FTS pages after scoring.
        val plain = f.repo.retrievePassages(question)
        val dense = leg(plain.passages.single().passageId, epoch = plain.contextEpoch)
        var scored = false
        var cancelled = false
        f.afterQuery = { sql ->
            if ("source_passage_search MATCH" in sql && "source_passage.id IN" in sql) scored = true
            // The final lexical stop check has already tested continueWork() when its epoch read finishes.
            if (scored && "FROM context_eligibility" in sql) cancelled = true
        }
        f.queries.clear()
        val control = PassageControl(continueWork = { !cancelled }, monotonicMillis = { 0L })
        val result = PassageIndex(f.db) {}.retrieve(question, PassageLimits.RESULT_PASSAGES,
            PassageLimits.RESULT_TEXT_UTF8_BYTES, control, dense)
        assertTrue(scored && cancelled, "the lexical SQL hook must fire independently of the hybrid stop check")
        assertEquals(PassageStopReason.CANCELLED, result.reason)
        assertEquals(0, result.fetchedPassages)
        assertTrue(f.queries.none(::isSemanticEligibilityQuery))
    }

    @Test fun retrieverReportsModesKeepsLexicalStatusAndAddsSemanticOnlyPassages() = PassageTestDatabase().use { f ->
        val keyword = f.add("Contract deadline is Friday.", "Keyword")
        val paraphrase = f.add("The agreement must be signed by the end of the week.", "Paraphrase")
        val index = PassageIndex(f.db) {}
        val plain = f.repo.retrievePassages("contract deadline")
        assertEquals(RetrievalMode.LEXICAL, plain.executedMode); assertNull(plain.semanticStatus)
        assertEquals(listOf(keyword.id), plain.passages.map { it.sourceId })
        val semanticId = f.spansWithIds().single { it.second.startsWith("The agreement") }.first
        val hybrid = index.retrieve("contract deadline", 8, 64 * 1024, PassageControl(),
            SemanticLeg(SemanticLegStatus.COMPLETED, plain.contextEpoch, listOf(SemanticCandidate(semanticId, 0.8))))
        assertEquals(RetrievalMode.HYBRID, hybrid.requestedMode); assertEquals(RetrievalMode.HYBRID, hybrid.executedMode)
        assertEquals(setOf(keyword.id, paraphrase.id), hybrid.passages.map { it.sourceId }.toSet())
        assertEquals(PassageStatus.COMPLETE, hybrid.status)
        // Degraded leg: identical passages and scores to the lexical-only call, reported as lexical execution.
        val degraded = index.retrieve("contract deadline", 8, 64 * 1024, PassageControl(),
            SemanticLeg(SemanticLegStatus.TIMED_OUT, plain.contextEpoch, emptyList()))
        assertEquals(plain.passages, degraded.passages)
        assertEquals(RetrievalMode.HYBRID, degraded.requestedMode); assertEquals(RetrievalMode.LEXICAL, degraded.executedMode)
        assertEquals(SemanticLegStatus.TIMED_OUT, degraded.semanticStatus)
        // Fusion does not remove the query-term cap.
        val long = index.retrieve("contract deadline alpha bravo charlie delta echo foxtrot golf", 8, 64 * 1024,
            PassageControl(), SemanticLeg(SemanticLegStatus.COMPLETED, plain.contextEpoch, listOf(SemanticCandidate(semanticId, 0.8))))
        assertEquals(RetrievalMode.HYBRID, long.executedMode)
        assertEquals(PassageStopReason.QUERY_LIMIT, long.reason); assertEquals(PassageStatus.INCOMPLETE, long.status)
    }

    private fun PassageTestDatabase.spansWithIds(): List<Pair<Long, String>> = driver.executeQuery(null,
        "SELECT id, text FROM source_passage ORDER BY id", { cursor ->
            app.cash.sqldelight.db.QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getLong(0)!! to cursor.getString(1)!!) })
        }, 0).value
}
