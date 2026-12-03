package dev.edgecompanion.core.sources.data

import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.core.sources.storage.*
import dev.edgecompanion.db.CompanionDatabase
import dev.edgecompanion.db.Ingestion_job

/** Internal synchronous DB owner, accessed on ConversationSession's serial storage lane.
 * Pasted/UTF-8 text is stored in the encrypted DB only; PDF originals live in protected storage.
 */
class SourcesRepository(private val db: CompanionDatabase, private val capacity: LibraryCapacity,
    private val now: () -> Long) : IngestionStore {
    private val sql get() = db.libraryQueries
    private val ingest get() = db.ingestionQueries
    private val passages = PassageIndex(db) { checkCapacity() }

    /** Repository-only S3 API. Caller owns the serial storage lane and the stop signal. */
    fun retrievePassages(queryText: String, maxPassages: Int = PassageLimits.RESULT_PASSAGES,
        maxTextUtf8Bytes: Int = PassageLimits.RESULT_TEXT_UTF8_BYTES,
        control: PassageControl = PassageControl()): PassageRetrieval = guarded {
        passages.retrieve(queryText, maxPassages, maxTextUtf8Bytes, control)
    }

    /** Explicit bounded work; no constructor/startup work or background scheduler. */
    fun backfillPassages(maxRevisions: Int = PassageLimits.BACKFILL_REVISIONS,
        control: PassageControl = PassageControl()): PassageBackfill = guarded {
        passages.backfill(maxRevisions, control)
    }

    fun passageCoverage(): PassageCoverage = guarded { passages.coverage() }

    fun spanPreview(span: SourceSpan): SourceSpanPreview? = guarded {
        val passage = findSpan(span) ?: return@guarded null
        val text = passage.text.trim().replace(Regex("\\s+"), " ")
        val preview = if (text.length <= 100) text else text.take(100).dropLastWhile { it.isHighSurrogate() }.trimEnd() + "…"
        SourceSpanPreview(passage.title, preview)
    }

    fun sourceAtSpan(span: SourceSpan): SourceAtSpan? = guarded {
        val passage = findSpan(span) ?: return@guarded null
        val text = sql.passageRevision(span.revisionId).executeAsOneOrNull()?.text ?: return@guarded null
        if (span.startUtf16 < 0 || span.endUtf16 > text.length || span.startUtf16 >= span.endUtf16) return@guarded null
        val start = span.startUtf16.toInt()
        val end = span.endUtf16.toInt()
        val highlight = text.substring(start, end)
        if (highlight != passage.text) return@guarded null
        val pageRows = ingest.pageNumbersForSpan(span.revisionId, span.endUtf16, span.startUtf16).executeAsList()
        val pages = pageRows.firstOrNull()?.let { it.page_number.toInt()..pageRows.last().page_number.toInt() }
        val degradedPages = pageRows.filter { it.status == PdfPageStatus.SEARCH_DEGRADED.name }.map { it.page_number.toInt() }
        SourceAtSpan(passage.title, SourceTextRules.chunks(text.substring(0, start)).map { it.text },
            highlight, SourceTextRules.chunks(text.substring(end)).map { it.text }, pages, degradedPages)
    }

    private fun findSpan(span: SourceSpan) = sql.fetchPassage(span.passageId).executeAsOneOrNull()?.takeIf {
        it.source_id == span.sourceId && it.revision_id == span.revisionId &&
            it.start_utf16 == span.startUtf16 && it.end_utf16 == span.endUtf16
    }

    fun list(query: String = "", after: Long = 0): SourcePage = guarded {
        require(after >= 0)
        val term = if (query.isBlank()) null else SourceTextRules.query(query)
        if (query.isNotBlank() && term == null) return@guarded SourcePage(emptyList(), null)
        val mapper = { id: Long, title: String, kind: String, created: Long, revision: Long, bytes: Long, _: String ->
            SourceSummary(id, title, SourceKind.valueOf(kind), created, revision, bytes) }
        val rows = if (term == null) sql.listSources(after, SourceLimits.PAGE.toLong(), mapper).executeAsList()
            else sql.searchSources(term, after, SourceLimits.PAGE.toLong(), mapper).executeAsList()
        SourcePage(rows, rows.lastOrNull()?.id?.takeIf { rows.size == SourceLimits.PAGE })
    }

    fun text(sourceId: Long, after: Long = 0): SourceTextPage = guarded {
        if (sql.sourceById(sourceId).executeAsOneOrNull() == null) throw SourceException(SourceError.MISSING)
        val rows = sql.readChunks(sourceId, after, SourceLimits.TEXT_PAGE.toLong()) { id, start, end, text ->
            SourceText(id, start, end, text) }.executeAsList()
        SourceTextPage(rows, rows.lastOrNull()?.id?.takeIf { rows.size == SourceLimits.TEXT_PAGE })
    }

    fun importText(title: String, text: String, kind: SourceKind): SourceSummary = guarded {
        val name = SourceTextRules.title(title)
        SourceTextRules.validate(text)
        val chunks = SourceTextRules.chunks(text)
        val created = now()
        // One bounded transaction is the durable job for this pilot. Failure/death rolls it back.
        db.transactionWithResult {
            val counts = ingest.admissionCounts().executeAsOne()
            val reservedRows = counts.active_jobs
            if (counts.sources + reservedRows >= SourceLimits.SOURCES ||
                counts.revisions + reservedRows >= SourceLimits.REVISIONS ||
                counts.chunks + reservedRows * ImportQuota.MAX_CHUNKS + chunks.size > SourceLimits.CHUNKS)
                throw SourceException(SourceError.QUOTA)
            checkCapacity()
            sql.insertSource(name, kind.name, created)
            val id = sql.lastId().executeAsOne()
            val bytes = text.encodeToByteArray().let { encoded -> encoded.size.toLong().also { encoded.fill(0) } }
            sql.insertRevision(id, text, bytes)
            val revision = sql.lastId().executeAsOne()
            chunks.forEach { chunk ->
                sql.insertChunk(revision, chunk.start, chunk.end, chunk.text)
                checkCapacity()
            }
            sql.indexSource(id, name, text)
            passages.publish(revision, text)
            checkCapacity()
            SourceSummary(id, name, kind, created, revision, bytes)
        }
    }

    fun importUtf8(title: String, bytes: ByteArray) = importText(title, SourceTextRules.decode(bytes), SourceKind.UTF8_TEXT)

    fun rename(id: Long, title: String) = guarded {
        db.transaction {
            if (sql.sourceById(id).executeAsOneOrNull() == null) throw SourceException(SourceError.MISSING)
            checkCapacity()
            val name = SourceTextRules.title(title)
            sql.renameSource(name, id)
            sql.renameSearch(name, id)
            checkCapacity()
        }
    }

    /** Caller revokes active generation BEFORE this transaction, then cancels native work. */
    fun delete(id: Long): Boolean = guarded {
        db.transactionWithResult {
            if (sql.sourceById(id).executeAsOneOrNull() == null) return@transactionWithResult false
            sql.advanceContext()
            passages.deleteSource(id)
            // The encrypted original stays charged until the import coordinator confirms its removal.
            ingest.documentKeyBySource(id).executeAsOneOrNull()?.let { ingest.insertCleanup(it, now()) }
            ingest.deletePagesForSource(id); ingest.deleteDocumentForSource(id)
            sql.deleteSearch(id); sql.deleteChunks(id); sql.deleteRevisions(id); sql.deleteSource(id)
            true
        }
    }

    /** Outstanding import reservations are charged against every write except the reserving job's own commit. */
    private fun checkCapacity(ownReservation: Long = 0) {
        val usage = capacity.measure()
        val reserved = ingest.outstandingReservation().executeAsOne() - ownReservation
        if (!ImportQuota.hasGrowthRoom(usage, reserved, 0))
            throw SourceException(SourceError.QUOTA)
    }

    override fun admitJob(job: ImportJob): ImportFailure? = guarded {
        db.transactionWithResult {
            if (ingest.unavailableDocumentKey(job.documentKey).executeAsOne() != 0L) return@transactionWithResult ImportFailure.STORAGE
            val counts = ingest.admissionCounts().executeAsOne()
            val failure = ImportQuota.admit(capacity.measure(), counts.reserved, job.reservedBytes,
                LibraryCounts(counts.sources, counts.revisions, counts.chunks, counts.active_jobs))
            if (failure == null) ingest.insertJob(job.id, job.title, job.documentKey, job.reservedBytes, job.declaredBytes,
                job.createdAt, job.updatedAt)
            failure
        }
    }

    override fun job(id: String): ImportJob? = guarded { ingest.jobById(id).executeAsOneOrNull()?.toJob() }

    override fun unfinishedJobs(): List<ImportJob> = guarded { ingest.unfinishedJobs().executeAsList().map { it.toJob() } }

    override fun updateJob(id: String, stage: ImportStage, plaintextBytes: Long?, pageCount: Int?, pagesDone: Int?, now: Long) = guarded {
        require(!stage.terminal)
        ingest.updateJob(stage.name, plaintextBytes, pageCount?.toLong(), pagesDone?.toLong(), now, id)
        Unit
    }

    override fun abandonJob(id: String, stage: ImportStage, failure: ImportFailure?, now: Long) = guarded {
        require(stage == ImportStage.FAILED || stage == ImportStage.CANCELLED)
        db.transaction {
            val job = ingest.jobById(id).executeAsOneOrNull() ?: return@transaction
            if (ImportStage.valueOf(job.stage).terminal) return@transaction
            ingest.abandonJob(stage.name, failure?.name, now, id)
            ingest.insertCleanup(job.document_key, now)
            ingest.pruneTerminalJobs(ImportQuota.TERMINAL_JOBS)
        }
    }

    override fun commitPdf(id: String, document: ProtectedDocument, revision: PdfRevisionText, now: Long): Long = guarded {
        val extractor = requireNotNull(revision.extractor)
        require(extractor.isNotBlank() && extractor.length <= 128)
        val chunks = PdfTextRules.chunks(revision, SourceLimits.CHUNK_CHARS)
        db.transactionWithResult {
            val job = ingest.jobById(id).executeAsOneOrNull() ?: throw SourceException(SourceError.MISSING)
            if (job.stage != ImportStage.CHUNKING.name || document.binding != job.toJob().binding)
                throw SourceException(SourceError.MISSING)
            if (sql.sourceCount().executeAsOne() >= SourceLimits.SOURCES ||
                sql.revisionCount().executeAsOne() >= SourceLimits.REVISIONS ||
                sql.chunkCount().executeAsOne() + chunks.size > SourceLimits.CHUNKS)
                throw SourceException(SourceError.QUOTA)
            val own = job.reserved_bytes
            checkCapacity(own)
            sql.insertSource(job.title, SourceKind.PDF.name, now)
            val sourceId = sql.lastId().executeAsOne()
            val text = revision.text
            val bytes = PassageRules.utf8Size(text).toLong()
            sql.insertRevision(sourceId, text, bytes)
            val revisionId = sql.lastId().executeAsOne()
            ingest.setRevisionNormalization(PdfLimits.NORMALIZATION, revisionId)
            revision.pages.forEach { page ->
                ingest.insertPage(revisionId, page.number.toLong(), page.startUtf16.toLong(), page.endUtf16.toLong(), page.status.name)
            }
            chunks.forEachIndexed { index, (_, range) ->
                sql.insertChunk(revisionId, range.first.toLong(), range.last + 1L, text.substring(range.first, range.last + 1))
                if (index % 16 == 15) checkCapacity(own)
            }
            sql.indexSource(sourceId, job.title, text)
            PassageIndex(db) { checkCapacity(own) }.publish(revisionId, text)
            ingest.insertDocument(sourceId, revisionId, job.document_key, PdfLimits.MIME_TYPE, document.plaintextBytes,
                document.storedBytes, document.sha256, revision.pages.size.toLong(), PdfLimits.NORMALIZATION, extractor)
            ingest.completeJob(sourceId, revision.pages.size.toLong(), now, id)
            ingest.pruneTerminalJobs(ImportQuota.TERMINAL_JOBS)
            checkCapacity() // own reservation is released by completeJob
            sourceId
        }
    }

    override fun pendingCleanup(): List<String> = guarded { ingest.pendingCleanup().executeAsList() }

    override fun cleanupDone(documentKey: String) = guarded { ingest.deleteCleanup(documentKey); Unit }

    override fun pruneTerminalJobs(keep: Long) = guarded { ingest.pruneTerminalJobs(keep); Unit }

    override fun documentInfo(sourceId: Long): SourceDocumentInfo? = guarded {
        db.transactionWithResult {
            val row = ingest.documentBySource(sourceId).executeAsOneOrNull() ?: return@transactionWithResult null
            SourceDocumentInfo(row.source_id, row.revision_id, row.plaintext_bytes, row.page_count.toInt(),
                ingest.noTextPages(row.revision_id).executeAsList().map { it.toInt() }, row.normalization, row.extractor,
                ingest.degradedSearchPages(row.revision_id).executeAsList().map { it.toInt() })
        }
    }

    override fun pageAt(revisionId: Long, offset: Long): Int? = guarded {
        ingest.pageAt(revisionId, offset).executeAsOneOrNull()?.toInt()
    }

    private fun Ingestion_job.toJob() = ImportJob(id, title, ImportStage.valueOf(stage), failure?.let(ImportFailure::valueOf),
        document_key, reserved_bytes, declared_bytes, plaintext_bytes, page_count?.toInt(), pages_done.toInt(), source_id,
        created_at, updated_at)

    private inline fun <T> guarded(block: () -> T): T = try { block() }
        catch (failure: SourceException) { throw failure }
        catch (failure: Exception) { throw SourceException(SourceError.STORAGE, failure) }
}
