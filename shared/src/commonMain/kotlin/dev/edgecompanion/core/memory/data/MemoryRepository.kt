package dev.edgecompanion.core.memory.data

import dev.edgecompanion.core.attachments.model.Attachment
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.db.CompanionDatabase

/**
 * Durable owner of explicit memories, in the existing encrypted database. Synchronous: accessed only on
 * ConversationSession's serial storage lane. Corrections and forgets advance the shared context-eligibility
 * epoch/fence in the same transaction; the caller revokes active generation before calling them.
 */
class MemoryRepository(private val db: CompanionDatabase, private val now: () -> Long) {
    private val sql get() = db.memoryQueries
    private val chat = SqlConversationStore(db)

    private val row = { id: Long, revision: Long, text: String?, origin: String, message: Long?, created: Long, updated: Long ->
        MemoryItem(id, revision, text ?: throw MemoryException(MemoryError.STORAGE), MemoryOrigin.valueOf(origin), message, created, updated)
    }

    fun list(query: String = "", before: Long? = null): MemoryPage = guarded {
        val cursor = before ?: Long.MAX_VALUE
        require(cursor > 0)
        val term = if (query.isBlank()) null else MemoryRules.query(query) ?: return@guarded MemoryPage(emptyList(), null)
        val rows = if (term == null) sql.listMemories(cursor, MemoryLimits.PAGE.toLong(), row).executeAsList()
            else sql.searchMemories(term, cursor, MemoryLimits.PAGE.toLong(), row).executeAsList()
        MemoryPage(rows, rows.lastOrNull()?.id?.takeIf { rows.size == MemoryLimits.PAGE })
    }

    fun detail(id: Long): MemoryDetail = guarded {
        db.transactionWithResult {
            val memory = sql.memoryById(id, row).executeAsOneOrNull() ?: throw MemoryException(MemoryError.MISSING)
            val history = history(id)
            val visible = memory.originMessageId?.let { sql.messageRole(it).executeAsOneOrNull() != null }
            MemoryDetail(memory, history, visible, linkedChat(memory))
        }
    }

    private fun history(id: Long) = sql.revisionHistory(id).executeAsList().map {
        MemoryRevisionInfo(it.revision, it.status == CONFIRMED, MemoryOrigin.valueOf(it.origin), it.origin_message_id,
            it.created_at, it.superseded_at)
    }

    private fun linkedChat(memory: MemoryItem): MemoryLinkedChat? {
        val originId = memory.originMessageId ?: return null
        val turn = chat.linkedChatTurn(originId) ?: return null
        return MemoryLinkedChat(memory.id, memory.revision, originId, turn)
    }

    private fun requireLinkedChat(link: MemoryLinkedChat): MemoryLinkedChat {
        val memory = current(link.memoryId, link.revision)
        val actual = linkedChat(memory)
        if (actual == null || actual != link) throw MemoryException(MemoryError.LINK_CHANGED)
        return actual
    }

    /** Rejects stale or forged snapshots before revoking active generation. */
    internal fun checkLinkedChat(link: MemoryLinkedChat) = guarded {
        db.transactionWithResult { requireLinkedChat(link) }
    }

    /** Removes the exact linked turn and, if confirmed, the selected memory. Returns only its sent attachment IDs. */
    internal fun removeLinkedChat(link: MemoryLinkedChat, forgetMemory: Boolean): List<String> = guarded {
        db.transactionWithResult {
            val actual = requireLinkedChat(link)
            // Take the high-water mark while the turn still exists, including when its reply is the newest row.
            db.libraryQueries.advanceContext()
            if (forgetMemory) forgetConfirmed(actual.memoryId)
            chat.removeLinkedChatTurn(actual.turn)
            actual.turn.attachments.map(Attachment::id)
        }
    }

    /** Explicit entry, or a user-reviewed selection from a message ([originMessageId]); the role is read here. */
    fun create(text: String, originMessageId: Long? = null): MemoryItem = guarded {
        val value = MemoryRules.text(text)
        db.transactionWithResult {
            if (sql.confirmedCount().executeAsOne() >= MemoryLimits.RECORDS) throw MemoryException(MemoryError.QUOTA)
            val origin = if (originMessageId == null) MemoryOrigin.USER_ENTRY else
                when (sql.messageRole(originMessageId).executeAsOneOrNull()) {
                    "USER" -> MemoryOrigin.USER_MESSAGE
                    "ASSISTANT" -> MemoryOrigin.ASSISTANT_MESSAGE
                    else -> throw MemoryException(MemoryError.MISSING)
                }
            val at = now()
            sql.insertMemory(at)
            val id = sql.lastMemoryId().executeAsOne()
            sql.insertRevision(id, 1, value, origin.name, originMessageId, at)
            sql.indexMemory(id, value)
            MemoryItem(id, 1, value, origin, originMessageId, at, at)
        }
    }

    /** Validates a correction/forget target without writing, so a stale request never interrupts chat. */
    fun check(id: Long, expectedRevision: Long): MemoryItem = guarded { current(id, expectedRevision) }

    /** Supersedes the confirmed revision with the user's new assertion; the old text is not retained. */
    fun correct(id: Long, expectedRevision: Long, text: String): MemoryItem = guarded {
        val value = MemoryRules.text(text)
        db.transactionWithResult {
            val existing = current(id, expectedRevision)
            if (existing.text == value) return@transactionWithResult existing
            db.libraryQueries.advanceContext()
            val at = now()
            val next = expectedRevision + 1
            sql.supersede(at, id)
            sql.insertRevision(id, next, value, MemoryOrigin.CORRECTION.name, null, at)
            sql.advanceRevision(next, at, id)
            sql.pruneSuperseded(id, next - 1 - MemoryLimits.SUPERSEDED_KEPT)
            rebuildSearch()
            existing.copy(revision = next, text = value, origin = MemoryOrigin.CORRECTION, originMessageId = null, updatedAt = at)
        }
    }

    /** Deletes the fact, its revisions and its search row; keeps a text-free tombstone so the ID is never reused. */
    fun forget(id: Long, expectedRevision: Long) = guarded {
        db.transaction {
            current(id, expectedRevision)
            db.libraryQueries.advanceContext()
            forgetConfirmed(id)
        }
    }

    private fun forgetConfirmed(id: Long) {
        sql.deleteRevisions(id)
        sql.markForgotten(now(), id)
        rebuildSearch()
    }

    /** A single-row FTS4 delete leaves terms in shadow segments. Rebuild from at most 1,000 live facts. */
    private fun rebuildSearch() {
        sql.clearMemorySearch()
        sql.rebuildMemorySearch()
    }

    /**
     * Bounded recall, ranked before the cap: each memory scores the number of distinct content terms it matches
     * (then most recently updated, then newest ID). Ranking reads only IDs and timestamps, at most
     * [MemoryLimits.QUERY_TERMS] lookups of at most [MemoryLimits.RECORDS] rows each; text is read only for
     * the best [MemoryLimits.RECALL_CANDIDATES].
     */
    fun recall(message: String): MemoryRecall = guarded {
        db.transactionWithResult {
            val epoch = db.libraryQueries.readContext().executeAsOneOrNull()?.epoch ?: 0L
            val terms = MemoryRules.recallTerms(message)
            if (terms.isEmpty()) return@transactionWithResult MemoryRecall(epoch, emptyList())
            val matched = HashMap<Long, Int>()
            val updated = HashMap<Long, Long>()
            for (term in terms) {
                sql.recallTermMatches(MemoryRules.recallPhrase(term), MemoryLimits.RECORDS).executeAsList().forEach {
                    matched[it.id] = (matched[it.id] ?: 0) + 1
                    updated[it.id] = it.updated_at
                }
            }
            val ranked = matched.keys.sortedWith(compareByDescending<Long> { matched.getValue(it) }
                .thenByDescending { updated.getValue(it) }.thenByDescending { it })
                .take(MemoryLimits.RECALL_CANDIDATES)
            if (ranked.isEmpty()) return@transactionWithResult MemoryRecall(epoch, emptyList())
            val texts = sql.recallTexts(ranked).executeAsList().associateBy { it.id }
            MemoryRecall(epoch, ranked.mapNotNull { id ->
                texts[id]?.let { row -> row.text?.let { RecalledMemory(row.id, row.revision, it) } }
            })
        }
    }

    private fun current(id: Long, expectedRevision: Long): MemoryItem {
        val state = sql.memoryState(id).executeAsOneOrNull()
        if (state == null || state.status != CONFIRMED) throw MemoryException(MemoryError.MISSING)
        if (state.revision != expectedRevision) throw MemoryException(MemoryError.STALE)
        return sql.memoryById(id, row).executeAsOneOrNull() ?: throw MemoryException(MemoryError.MISSING)
    }

    private inline fun <T> guarded(block: () -> T): T = try { block() }
        catch (failure: MemoryException) { throw failure }
        catch (failure: IllegalArgumentException) { throw MemoryException(MemoryError.INVALID_TEXT, failure) }
        catch (failure: Exception) { throw MemoryException(MemoryError.STORAGE, failure) }

    private companion object { const val CONFIRMED = "CONFIRMED" }
}
