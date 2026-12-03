package dev.edgecompanion.core.sources.bakeoff

import app.cash.sqldelight.db.QueryResult
import dev.edgecompanion.core.conversation.model.RequestScope
import dev.edgecompanion.core.conversation.session.GroundedPrompt
import dev.edgecompanion.core.conversation.session.PromptTitles
import dev.edgecompanion.core.conversation.session.SourcesPromptText
import dev.edgecompanion.core.inference.ChatContextProfile
import dev.edgecompanion.core.inference.ChatMessage
import dev.edgecompanion.core.inference.ChatRole
import dev.edgecompanion.core.inference.GemmaChatBudget
import dev.edgecompanion.core.sources.data.PassageIndex
import dev.edgecompanion.core.sources.data.PassageTestDatabase
import dev.edgecompanion.core.sources.model.PassageControl
import dev.edgecompanion.core.sources.model.PassageLimits
import dev.edgecompanion.core.sources.model.PassageRetrieval
import dev.edgecompanion.core.sources.model.RetrievedPassage
import dev.edgecompanion.core.sources.model.SemanticCandidate
import dev.edgecompanion.core.sources.model.SemanticLeg
import dev.edgecompanion.core.sources.model.SemanticLegStatus
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in export over the three explicitly allowed synthetic fixtures. Writes JSON only; it starts no other process.
 * Run `node scripts/retrieval_bakeoff/run.mjs prepare` first, then this test with P2_S1_EXPORT=1, then `... score`.
 */
class RetrievalBakeoffExportTest {
    private val semantic = "semantic-retrieval-v1"
    private val fixtures = listOf(semantic, "answer-quality-v1", "answer-quality-dev-v1")
    private val denseConfigurations = listOf("use-qa", "use-qa-calibrated")
    private val hybrid = "hybrid"
    private val noDeadline = PassageControl(monotonicMillis = { 0L })
    // Android's default CHAT_CONTEXT_TOKENS for ordinary and source-scoped requests.
    private val profile get() = ChatContextProfile.EXTENDED_4096
    private val scope = RequestScope.SOURCES
    private val textBudget by lazy { GroundedPrompt.retrievalTextBudget(profile) }
    private val prompt get() = SourcesPromptText.V1

    @Test
    fun exportRetrievalStudy() {
        if (System.getenv("P2_S1_EXPORT") != "1") return
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val workDir = System.getenv("RETRIEVAL_BAKEOFF_WORK_DIR").orEmpty().ifEmpty { "build/retrieval-bakeoff" }
        val output = root.resolve(workDir)
        fixtures.forEach { name ->
            check(File(output, "$name-inputs.tsv").isFile) { "Run `node scripts/retrieval_bakeoff/run.mjs prepare` first" }
        }
        check(File(output, "$semantic-dense.tsv").isFile) { "Run `node scripts/retrieval_bakeoff/run.mjs prepare` first" }
        val sourceSha256 = productionSourceSha256(root)
        fixtures.forEach { exportLexical(output, readInputs(output, it), sourceSha256) }
        assertEquals(sourceSha256, productionSourceSha256(root), "Production source changed during the JVM export")
    }

    private data class UnitSpan(val id: String, val start: Long, val end: Long)
    private data class Source(val id: String, val title: String, val text: String)
    private data class Query(val id: String, val text: String)
    private data class Inputs(val name: String, val sha: String, val sources: List<Source>,
        val expected: Map<String, List<UnitSpan>>, val queries: List<Query>)
    private data class Indexed(val passage: RetrievedPassage, val source: String, val id: String)
    private data class SemanticInputs(val inputs: Inputs, val indexed: List<Indexed>)

    private fun readInputs(output: File, name: String): Inputs {
        val rows = File(output, "$name-inputs.tsv").readLines().map { it.split('\t') }.groupBy { it[0] }
        val header = rows.getValue("H").single()
        assertEquals(name, header[1])
        val sources = rows.getValue("S").map { Source(it[1], it[2], decode(it[3])) }
        val expected = rows.getValue("E").groupBy({ it[1] }, { UnitSpan(it[2], it[3].toLong(), it[4].toLong()) })
        val queries = rows.getValue("Q").map { Query(it[1], decode(it[2])) }
        return Inputs(name, header[2], sources, expected, queries)
    }

    private fun exportLexical(output: File, inputs: Inputs, sourceSha256: String) = PassageTestDatabase().use { database ->
        val sourceIds = inputs.sources.associateBy { database.add(it.text, it.title).id }
        val indexed = database.driver.executeQuery(null, "SELECT id FROM source_passage ORDER BY id", { cursor ->
            QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getLong(0)!!) })
        }, 0).value.map { id ->
            val row = database.sql.fetchPassage(id).executeAsOne()
            val source = sourceIds.getValue(row.source_id)
            val exact = inputs.expected.getValue(source.id).singleOrNull {
                it.start == row.start_utf16 && it.end == row.end_utf16
            }
            val spanId = exact?.id ?: "${source.id}:${row.start_utf16}-${row.end_utf16}"
            val text = source.text.substring(row.start_utf16.toInt(), row.end_utf16.toInt())
            assertEquals(text, row.text, "Stored text at ${source.id}/$spanId")
            Indexed(RetrievedPassage(row.source_id, row.title, row.revision_id, row.passage_id,
                row.start_utf16, row.end_utf16, row.text, 0.0), source.id, spanId)
        }
        val byId = indexed.associateBy { it.passage.passageId }
        val segmentation = inputs.sources.mapNotNull { source ->
            val expected = inputs.expected.getValue(source.id)
            val actual = indexed.filter { it.source == source.id }.map {
                UnitSpan(it.id, it.passage.startUtf16, it.passage.endUtf16)
            }
            if (expected == actual) null else mapOf("source" to source.id,
                "expected" to expected.map(::spanJson), "actual" to actual.map(::spanJson))
        }
        val queries = inputs.queries.map { query ->
            val rowsBefore = database.postingRowsRead
            val retrieval = database.repo.retrievePassages(query.text, PassageLimits.RESULT_PASSAGES, textBudget,
                // Keep output independent of host throughput. The deadline is a production bound, not measured here.
                noDeadline)
            assertEquals(retrieval.scannedMatches, database.postingRowsRead - rowsBefore, query.id)
            val ids = retrieval.passages.map { byId.getValue(it.passageId).id }
            mapOf(
                "id" to query.id, "textSha256" to sha256(query.text),
                "ranked" to retrieval.passages.zip(ids).map { (passage, id) -> mapOf("id" to id, "score" to passage.score) },
                "retrieval" to retrievalJson(retrieval, minOf(retrieval.scannedMatches, indexed.size, PassageLimits.CANDIDATES)),
                "pack" to pack(query, ids, retrieval.passages, byId),
                "titledPack" to titledPack(query, retrieval.passages, byId),
            )
        }
        writeJson(output, "${inputs.name}-lexical.json", mapOf(
            "schema" to 1, "fixture" to inputs.name, "fixtureSha256" to inputs.sha, "sourceSha256" to sourceSha256,
            "budgetProfile" to mapOf(
                "contextTokens" to profile.contextTokens, "outputTokens" to profile.outputTokens,
                "retrievalTextBudget" to textBudget, "maxPacked" to GroundedPrompt.MAX_PASSAGES,
                "scope" to scope.name, "promptVersion" to prompt.version, "budgetVersion" to GemmaChatBudget.VERSION,
            ),
            "peakOpenCursors" to database.peakCursors, "segmentationDifferences" to segmentation,
            "passages" to indexed.map {
                spanJson(UnitSpan(it.id, it.passage.startUtf16, it.passage.endUtf16)) + mapOf(
                    "source" to it.source, "sqliteId" to it.passage.passageId, "textSha256" to sha256(it.passage.text))
            },
            "queries" to queries,
        ))
        if (inputs.name == semantic) exportAlternatives(output, SemanticInputs(inputs, indexed), database, sourceSha256)
    }

    /** Dense rankings come from the retained, identity-checked vectors via `run.mjs prepare`; nothing is encoded here. */
    private fun exportAlternatives(output: File, run: SemanticInputs, database: PassageTestDatabase, sourceSha256: String) {
        val byName = run.indexed.associateBy { it.id }
        val byId = run.indexed.associateBy { it.passage.passageId }
        val queries = run.inputs.queries.associateBy { it.id }
        val dense = File(output, "$semantic-dense.tsv").readLines().map { it.split('\t') }
        val epoch = database.repo.retrievePassages("probe", 1, textBudget, noDeadline).contextEpoch
        val index = PassageIndex(database.db) {}
        val hybridRows = dense.filter { it[0] == "use-qa" }.map { fields ->
            val query = queries.getValue(fields[1])
            val leg = SemanticLeg(SemanticLegStatus.COMPLETED, epoch, fields.drop(2).chunked(2).map { (id, score) ->
                SemanticCandidate(byName.getValue(id).passage.passageId, score.toDouble()) })
            val retrieval = index.retrieve(query.text, PassageLimits.RESULT_PASSAGES, textBudget, noDeadline, leg)
            val ids = retrieval.passages.map { byId.getValue(it.passageId).id }
            mapOf("configuration" to hybrid, "id" to query.id,
                "ranked" to retrieval.passages.zip(ids).map { (passage, id) -> mapOf("id" to id, "score" to passage.score) },
                "retrieval" to retrievalJson(retrieval, minOf(retrieval.scannedMatches, run.indexed.size, PassageLimits.CANDIDATES)),
                "pack" to pack(query, ids, retrieval.passages, byId))
        }
        val rows = dense.map { fields ->
            val (configuration, queryId) = fields
            val candidateIds = fields.drop(2).chunked(2).map { it[0] }.take(PassageLimits.RESULT_PASSAGES)
            assertTrue(configuration in denseConfigurations)
            val candidatePassages = candidateIds.map { byName.getValue(it).passage }
            // These candidates are already in memory. Apply the same whole-row text-admission quota
            // as the lexical fetch boundary before calling the shared prompt assembler.
            var textLeft = textBudget
            val admitted = buildList {
                for (passage in candidatePassages) {
                    if (textLeft == 0) break
                    val bytes = passage.text.encodeToByteArray().size
                    if (bytes <= textLeft) {
                        add(passage)
                        textLeft -= bytes
                    }
                }
            }
            mapOf("configuration" to configuration, "id" to queryId,
                "pack" to pack(queries.getValue(queryId), candidateIds, admitted, byId))
        }
        assertEquals(queries.size * denseConfigurations.size, rows.size)
        assertEquals(queries.size, hybridRows.size)
        writeJson(output, "$semantic-packs.json", mapOf(
            "schema" to 2, "fixture" to semantic, "fixtureSha256" to run.inputs.sha, "sourceSha256" to sourceSha256,
            "rows" to rows, "hybrid" to hybridRows,
        ))
    }

    private fun pack(query: Query, candidateIds: List<String>, passages: List<RetrievedPassage>,
        byId: Map<Long, Indexed>): Map<String, Any> {
        val assembly = GroundedPrompt.assemble(query.text, emptyList(), query.id, profile, scope, passages, prompt)
        val packedIds = assembly.consulted.map { byId.getValue(it.passageId).id }
        val plainBound = GemmaChatBudget.inputBound(listOf(ChatMessage(ChatRole.USER, query.text)))
        val emptyGroundedBound = GemmaChatBudget.inputBound(listOf(
            ChatMessage(ChatRole.USER, GroundedPrompt.render(scope, query.text, emptyList(), prompt))))
        val bound = GemmaChatBudget.validate(assembly.request)
        return mapOf(
            "candidateIds" to candidateIds, "offeredIds" to passages.map { byId.getValue(it.passageId).id },
            "packedIds" to packedIds, "excludedPassages" to assembly.excludedPassages,
            "unfitPassages" to assembly.unfitPassages, "textUtf8Bytes" to passages.sumOf { it.text.encodeToByteArray().size },
            "plainInputBound" to plainBound, "instructionAndDelimitersBound" to emptyGroundedBound - plainBound,
            "passageAndLabelsBound" to if (packedIds.isEmpty()) 0L else bound - emptyGroundedBound,
            "inputBound" to bound, "remainingInputBudget" to profile.contextTokens - profile.outputTokens - bound,
            "historyMessages" to assembly.request.messages.size - 1, "titleBytes" to 0,
        )
    }

    private fun retrievalJson(retrieval: PassageRetrieval, keywordCandidatesUpperBound: Int) = mapOf(
        "status" to retrieval.status.name, "reason" to retrieval.reason?.name,
        "queryTermsTruncated" to retrieval.queryTermsTruncated,
        "coverageComplete" to retrieval.coverage.complete,
        "indexedRevisions" to retrieval.coverage.indexedRevisions,
        "totalRevisions" to retrieval.coverage.totalRevisions,
        "contextEpoch" to retrieval.contextEpoch, "scannedMatches" to retrieval.scannedMatches,
        "keywordCandidatesUpperBound" to keywordCandidatesUpperBound,
        "fetchedPassages" to retrieval.fetchedPassages, "textUtf8Bytes" to retrieval.textUtf8Bytes,
        "requestedMode" to retrieval.requestedMode.name, "executedMode" to retrieval.executedMode.name,
        "semanticStatus" to retrieval.semanticStatus?.name,
    )

    /** The same packing with opt-in source titles (not adopted): records what the titles cost and displace. */
    private fun titledPack(query: Query, passages: List<RetrievedPassage>, byId: Map<Long, Indexed>): Map<String, Any?> {
        val assembly = GroundedPrompt.assemble(query.text, emptyList(), query.id, profile, scope, passages, prompt,
            PromptTitles.QUOTED_V1)
        return mapOf(
            "titleVersion" to assembly.titleVersion,
            "packedIds" to assembly.consulted.map { byId.getValue(it.passageId).id },
            "shownTitles" to assembly.shownTitles.count { it != null },
            "titleUtf8Bytes" to assembly.shownTitles.sumOf { it?.let(GroundedPrompt::titleMarkerUtf8Bytes) ?: 0 },
            "offeredTitleUtf8Bytes" to passages.map { GroundedPrompt.titleMarkerUtf8Bytes(it.sourceTitle) },
            "passageAndLabelsBound" to assembly.consulted.sumOf {
                val text = byId.getValue(it.passageId).passage.text
                ("${GroundedPrompt.label(it.position)}\n$text\n").encodeToByteArray().size
            },
            "unfitPassages" to assembly.unfitPassages,
            "inputBound" to GemmaChatBudget.validate(assembly.request),
        )
    }

    private fun spanJson(span: UnitSpan) = mapOf("id" to span.id, "startUtf16" to span.start, "endUtf16" to span.end)
    private fun decode(text: String) = Base64.getDecoder().decode(text).decodeToString(throwOnInvalidSequence = true)
    private fun sha256(text: String) = sha256(text.encodeToByteArray())
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun productionSourceSha256(root: File): String {
        val paths = root.resolve("scripts/retrieval_bakeoff/production-sources.txt").readLines()
        return sha256(paths.joinToString("") { path -> "$path\t${sha256(root.resolve(path).readBytes())}\n" })
    }

    private fun writeJson(output: File, name: String, value: Map<String, Any?>) =
        File(output, name).writeText(json(value) + "\n")

    // All textual fields are fixed field names, ASCII fixture IDs, hashes or enum names.
    private fun json(value: Any?): String = when (value) {
        null -> "null"
        is String -> {
            require(value.all { it in ' '..'~' && it != '"' && it != '\\' })
            "\"$value\""
        }
        is Number, is Boolean -> value.toString()
        is List<*> -> value.joinToString(",", "[", "]") { json(it) }
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, entry) -> "${json(key)}:${json(entry)}" }
        else -> error("Unsupported export value")
    }
}
