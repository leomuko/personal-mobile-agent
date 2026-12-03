package dev.edgecompanion.core.memory.data

import dev.edgecompanion.core.memory.model.*
import kotlinx.coroutines.flow.StateFlow

/** Session-owned memory access for UI hosts; durable writes and context fencing stay in the session. */
interface MemoryLibrary {
    val memoryChanges: StateFlow<Long>
    suspend fun listMemories(query: String = "", before: Long? = null): MemoryPage
    suspend fun memoryDetail(id: Long): MemoryDetail
    /** Explicit entry, or (with [originMessageId]) a selection the user reviewed from that message. */
    suspend fun remember(text: String, originMessageId: Long? = null): MemoryItem
    /** Supersedes [revision]; fences prior chat context. */
    suspend fun correctMemory(id: Long, revision: Long, text: String): MemoryItem
    /** Forgets the memory at [revision]; fences prior chat context. */
    suspend fun forgetMemory(id: Long, revision: Long)
    /** Removes the exact reviewed linked turn, optionally forgetting the selected memory in the same transaction. */
    suspend fun removeLinkedChat(link: MemoryLinkedChat, forgetMemory: Boolean = false) {
        throw MemoryException(MemoryError.UNAVAILABLE)
    }
}
