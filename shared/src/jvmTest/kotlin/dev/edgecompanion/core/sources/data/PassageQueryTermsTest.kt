package dev.edgecompanion.core.sources.data

import dev.edgecompanion.core.conversation.model.RequestScope
import dev.edgecompanion.core.conversation.session.GroundedPrompt
import dev.edgecompanion.core.inference.ChatContextProfile
import dev.edgecompanion.core.sources.model.*
import kotlin.test.*

/**
 * Synthetic long-query and multi-entity regression cases (P2-S1 phase 2). They pin current query-term selection and
 * QUERY_LIMIT truthfulness so later selection changes are measured, not assumed. Coined names only.
 */
class PassageQueryTermsTest {
    private val profile = ChatContextProfile.EXTENDED_4096
    private fun packed(f: PassageTestDatabase, question: String): List<Long> {
        val retrieval = f.repo.retrievePassages(question, PassageLimits.RESULT_PASSAGES, GroundedPrompt.retrievalTextBudget(profile))
        return GroundedPrompt.assemble(question, emptyList(), "id", profile, RequestScope.SOURCES, retrieval.passages)
            .consulted.map { it.sourceId }
    }

    @Test fun exactlyEightContentTermsIsCompleteAndNineIsTruthfullyIncomplete() = PassageTestDatabase().use { f ->
        f.add("amber birch cedar dahlia elm fern grove hazel iris", "Words")
        val eight = f.repo.retrievePassages("amber birch cedar dahlia elm fern grove hazel")
        assertFalse(eight.queryTermsTruncated); assertEquals(PassageStatus.COMPLETE, eight.status)
        val nine = f.repo.retrievePassages("amber birch cedar dahlia elm fern grove hazel iris")
        assertTrue(nine.queryTermsTruncated)
        assertEquals(PassageStopReason.QUERY_LIMIT, nine.reason); assertEquals(PassageStatus.INCOMPLETE, nine.status)
        assertTrue(nine.passages.isNotEmpty(), "a capped query still returns its best passages, marked incomplete")
    }

    @Test fun repeatedWordsAndBoilerplateDoNotConsumeContentSlotsOrSetQueryLimit() = PassageTestDatabase().use { f ->
        f.add("Quillon ledger total is 41.", "Ledger")
        val result = f.repo.retrievePassages(
            "Please tell me what is the Quillon ledger total, the QUILLON ledger total, and the quillon LEDGER total?")
        assertFalse(result.queryTermsTruncated); assertNull(result.reason)
        val boilerplate = f.repo.retrievePassages("What is it that you can tell me about where and when and how?")
        assertFalse(boilerplate.queryTermsTruncated)
    }

    /** Known limitation, pinned: terms are taken in question order, so an entity after eight content words is not searched. */
    @Test fun entityAfterTheEighthContentTermIsNotSearchedAndTheResultSaysSo() = PassageTestDatabase().use { f ->
        val answer = f.add("Vortrel storage code is 5521.", "Vortrel")
        repeat(3) { f.add("Storage code notes for a different project, number $it.", "Other $it") }
        val question = "Could you look up the storage code number listed somewhere inside saved archive notes for Vortrel?"
        val result = f.repo.retrievePassages(question)
        assertTrue(result.queryTermsTruncated)
        assertEquals(PassageStopReason.QUERY_LIMIT, result.reason)
        assertNotEquals(answer.id, result.passages.firstOrNull()?.sourceId, "the cap is visible in ranking, not hidden")
        // The same entity inside the first eight content terms ranks first and completes.
        val short = f.repo.retrievePassages("What is the Vortrel storage code?")
        assertEquals(answer.id, short.passages.first().sourceId); assertNull(short.reason)
    }

    @Test fun twoRareEntitiesWithTheirOwnAttributesBothPack() = PassageTestDatabase().use { f ->
        val seal = f.add("Bench seal for Velkorin is 6837.", "Velkorin workbook")
        val bay = f.add("Zembrath pickup bay is Temvok.", "Zembrath handover")
        repeat(6) { f.add("Bench seal and pickup bay rota, week $it, applies to every project.", "Rota $it") }
        val packed = packed(f, "What are the Velkorin bench seal and the Zembrath pickup bay?")
        assertTrue(seal.id in packed && bay.id in packed, "both required passages within the four packed: $packed")
    }

    /**
     * Pinned multi-entity case: a common entity (13 passages, weight 1/13) still packs its attribute passage, because
     * that passage also carries both attribute words; attribute-only passages fill the remaining slots.
     */
    @Test fun commonEntityAttributePassageOutranksAttributeOnlyPassages() = PassageTestDatabase().use { f ->
        val common = (1..12).map { f.add("Harlan project note $it about scheduling and staffing.", "Harlan $it") }
        val target = f.add("Harlan badge colour is teal.", "Harlan badge")
        val rare = f.add("Quorvex badge colour is amber.", "Quorvex badge")
        val policy = (0 until 4).map { f.add("Badge colour policy for visitors, revision $it, colour chart attached.", "Badge policy $it") }
        val packed = packed(f, "What badge colour do Harlan and Quorvex use?")
        assertEquals(listOf(rare.id, target.id, policy[0].id, policy[1].id), packed)
        assertTrue(common.none { it.id in packed })
    }
}
