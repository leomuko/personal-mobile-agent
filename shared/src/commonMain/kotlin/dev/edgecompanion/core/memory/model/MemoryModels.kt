package dev.edgecompanion.core.memory.model

import dev.edgecompanion.core.conversation.session.GroundedPrompt
import dev.edgecompanion.core.conversation.model.LinkedChatTurn

/** First-version ceilings (P2-03). No proposed/suggested records exist yet, so confirmed records carry the quota. */
object MemoryLimits {
    /** Confirmed plus proposed memory records combined. */
    const val RECORDS = 1_000L
    const val PAGE = 50
    const val QUERY_UTF16_UNITS = 256
    const val QUERY_TERMS = 8
    /**
     * At most this many ranked memory texts are read for one prompt (never the whole store). Ranking reads only
     * IDs and timestamps: at most [QUERY_TERMS] term lookups of at most [RECORDS] rows each.
     */
    const val RECALL_CANDIDATES = 20
    /** Memory block sub-budget inside the single verified prompt budget. */
    const val RECALL_PROMPT_UTF8_BYTES = GroundedPrompt.MEMORY_UTF8_BYTES
    /** Maximum text of a single fact after charging its actual header, bullet and separator. */
    val TEXT_UTF8_BYTES = RECALL_PROMPT_UTF8_BYTES - GroundedPrompt.withMemories("", listOf("")).encodeToByteArray().size
    /** Superseded revisions keep metadata (no text); older metadata rows beyond this are pruned. */
    const val SUPERSEDED_KEPT = 10
}

enum class MemoryError { INVALID_TEXT, LIMIT,
    /** A Memory screen search has more than [MemoryLimits.QUERY_TERMS] words or [MemoryLimits.QUERY_UTF16_UNITS] units. */
    SEARCH_LIMIT,
    QUOTA, MISSING, STALE, LINK_CHANGED, STORAGE, UNAVAILABLE, BUSY,
    /** The change is durable, but chat cleanup was uncertain: new chat requests need an app restart. */
    CHAT_RESTART }

class MemoryException(val error: MemoryError, cause: Throwable? = null) : Exception(error.name, cause)

/** Where a revision's text came from. Opaque IDs only; the origin's text is never copied besides the reviewed fact. */
enum class MemoryOrigin { USER_ENTRY, USER_MESSAGE, ASSISTANT_MESSAGE, SOURCE, CORRECTION }

data class MemoryItem(val id: Long, val revision: Long, val text: String, val origin: MemoryOrigin,
    val originMessageId: Long?, val createdAt: Long, val updatedAt: Long)

/** Metadata only: superseded revisions keep no text. */
data class MemoryRevisionInfo(val revision: Long, val current: Boolean, val origin: MemoryOrigin,
    val originMessageId: Long?, val createdAt: Long, val supersededAt: Long?)

/** [originMessageVisible] is null when the memory did not come from a message. */
data class MemoryDetail(val memory: MemoryItem, val history: List<MemoryRevisionInfo>, val originMessageVisible: Boolean?,
    val linkedChat: MemoryLinkedChat? = null)

/** Confirmation snapshot. The repository re-resolves it against the selected memory before deleting anything. */
data class MemoryLinkedChat(val memoryId: Long, val revision: Long, val originMessageId: Long, val turn: LinkedChatTurn)

data class MemoryPage(val items: List<MemoryItem>, val next: Long?)

data class RecalledMemory(val id: Long, val revision: Long, val text: String)

/** Candidates read under one context epoch; a request built from them must start under the same epoch. */
data class MemoryRecall(val contextEpoch: Long, val memories: List<RecalledMemory>)
