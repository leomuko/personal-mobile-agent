package dev.edgecompanion.core.memory.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.edgecompanion.core.attachments.data.AttachmentFiles
import dev.edgecompanion.core.attachments.model.Attachment
import dev.edgecompanion.core.attachments.model.AttachmentStatus
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.model.*
import dev.edgecompanion.core.conversation.session.*
import dev.edgecompanion.core.inference.*
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.db.CompanionDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

/**
 * B-F11 (P2-07): separate, optional removal of the chat turn a memory came from. Synthetic text only; the fake
 * runtime records request snapshots and nothing loads a model.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkedChatRemovalTest {
    private class Runtime : ChatRuntime {
        override val enabled = true
        val requests = mutableListOf<ChatRequest>()
        var events = Channel<ChatEvent>(Channel.UNLIMITED)
        var gate: CompletableDeferred<Unit>? = null
        override fun generateChat(request: ChatRequest): Flow<ChatEvent> {
            requests += request; events = Channel(Channel.UNLIMITED); return events.receiveAsFlow()
        }
        fun finish(text: String) {
            val id = requests.last().id
            events.trySend(ChatEvent.Text(id, text)); events.trySend(ChatEvent.Terminal(id, ChatOutcome.COMPLETED)); events.close()
        }
        override suspend fun cancelChat(id: String, interrupted: Boolean) { gate?.await(); events.close() }
        val lastText get() = requests.last().messages.joinToString("\n") { it.text }
    }

    private class Files : AttachmentFiles {
        val values = mutableMapOf<String, ByteArray>()
        override fun write(id: String, bytes: ByteArray) { values[id] = bytes.copyOf() }
        override fun read(id: String) = values.getValue(id).copyOf()
        override fun remove(id: String) { values.remove(id) }
        override fun contains(id: String) = id in values
        override fun retain(ids: Set<String>) { values.keys.retainAll(ids) }
    }

    private class Fixture(val driver: JdbcSqliteDriver, val db: CompanionDatabase) {
        val store = SqlConversationStore(db)
        val memories = MemoryRepository(db) { 7 }
        fun count(sql: String): Long = driver.executeQuery(null, sql, { it.next(); QueryResult.Value(it.getLong(0)!!) }, 0).value
        fun messageSearchRows(): Map<Long, String> =
            driver.executeQuery(null, "SELECT docid, text FROM message_search", { cursor ->
                QueryResult.Value(buildMap {
                    while (cursor.next().value) put(cursor.getLong(0)!!, cursor.getString(1)!!)
                })
            }, 0).value
    }

    private fun fixture(): Fixture {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        CompanionDatabase.Schema.create(driver)
        return Fixture(driver, CompanionDatabase(driver))
    }

    private fun TestScope.session(f: Fixture, runtime: ChatRuntime, files: AttachmentFiles? = null): ConversationSession {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return ConversationSession(dispatcher, { ConversationController(f.store) { 1 } }, {}, files, dispatcher,
            chatRuntime = runtime, memoryProvider = { f.memories })
    }

    private fun TestScope.send(session: ConversationSession, text: String) {
        session.editDraft(text); runCurrent(); session.submit(); runCurrent()
    }

    /** Saves a user message with a PENDING attempt and, when [reply] is set, completes it. */
    private fun Fixture.turn(text: String, reply: String?, attempt: String): Message {
        val user = store.submitUserMessage(text, 1, RequestScope.ORDINARY, attempt)
        if (reply != null) assertTrue(store.completeAssistantTurn(attempt, reply, 2))
        return user
    }

    @Test fun detailOffersTheExactPairedTurnFromAUserOrAssistantOrigin() {
        val f = fixture()
        try {
            val first = f.turn("Synthetic first question", "Synthetic first reply", "a1")
            val second = f.turn("Synthetic second question", "Synthetic second reply", "a2")
            val reply = f.store.messages().last()
            val fromUser = f.memories.create("Synthetic fact from a question", first.id)
            val fromReply = f.memories.create("Synthetic fact from a reply", reply.id)
            val typed = f.memories.create("Synthetic typed fact")

            val userLink = f.memories.detail(fromUser.id).linkedChat!!
            assertEquals(first.id, userLink.originMessageId)
            assertEquals(first.id, userLink.turn.userId)
            assertEquals(listOf("Synthetic first question", "Synthetic first reply"), userLink.turn.messages.map { it.text })
            val replyLink = f.memories.detail(fromReply.id).linkedChat!!
            assertEquals(reply.id, replyLink.originMessageId)
            assertEquals(second.id, replyLink.turn.userId)
            assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), replyLink.turn.messages.map { it.role })
            assertNull(f.memories.detail(typed.id).linkedChat)
        } finally { f.driver.close() }
    }

    @Test fun aCorrectedMemoryDoesNotOfferRemovalEvenWithAnOriginInItsHistory() {
        val f = fixture()
        try {
            val user = f.turn("Synthetic question", "Synthetic reply", "a1")
            val memory = f.memories.create("Synthetic fact", user.id)
            val originalLink = assertNotNull(f.memories.detail(memory.id).linkedChat)
            val corrected = f.memories.correct(memory.id, memory.revision, "Synthetic corrected fact")
            val detail = f.memories.detail(memory.id)
            assertEquals(corrected, detail.memory)
            assertEquals(user.id, detail.history.single { !it.current }.originMessageId)
            assertNull(detail.linkedChat)
            assertEquals(MemoryError.LINK_CHANGED, assertFailsWith<MemoryException> {
                f.memories.removeLinkedChat(originalLink.copy(revision = corrected.revision), forgetMemory = true)
            }.error)
            assertEquals(2, f.store.messages().size)
            assertEquals(corrected, f.memories.detail(memory.id).memory)
        } finally { f.driver.close() }
    }

    @Test fun removalDeletesOnlyThePairedTurnAndKeepsDraftOtherTurnsAndTheMemory() {
        val f = fixture()
        try {
            f.turn("Synthetic kept question", "Synthetic kept reply", "a1")
            f.store.reserve(Attachment("sent-file", "synthetic-sent.txt", "text/plain"))
            f.store.complete("sent-file", 3)
            val removed = f.turn("Synthetic removed question", null, "a2")
            assertTrue(f.store.beginAssistantTurn("a2", TurnGrounding(0, RetrievalSummary(RetrievalStatus.COMPLETE,
                null, 1, 1), listOf(ConsultedPassage(1, 9, 9, 9, 0, 5)))))
            assertTrue(f.store.completeAssistantTurn("a2", "Synthetic removed reply", 3))
            val removedReply = f.store.messages().last()
            val kept = f.memories.create("Synthetic kept-turn fact", 1)
            val memory = f.memories.create("Synthetic removed-turn fact", removed.id)
            f.store.reserve(Attachment("draft-file", "synthetic-draft.txt", "text/plain"))
            f.store.saveDraft("Synthetic unsent draft")
            f.store.saveDraftScope(RequestScope.SOURCES)
            val draftEpoch = f.store.epoch()
            assertEquals(1, f.count("SELECT count(*) FROM consulted_passage"))

            val link = f.memories.detail(memory.id).linkedChat!!
            assertEquals(listOf("sent-file"), link.turn.attachments.map { it.id })
            assertEquals(listOf("sent-file"), f.memories.removeLinkedChat(link, forgetMemory = false))

            assertEquals(listOf("Synthetic kept question", "Synthetic kept reply"), f.store.messages().map { it.text })
            assertEquals(listOf("a1"), f.store.attempts().map { it.id })
            assertEquals(listOf("draft-file"), f.store.attachments().map { it.id })
            assertNull(f.store.attachments().single().messageId)
            assertEquals("Synthetic unsent draft", f.store.draft())
            assertEquals(RequestScope.SOURCES, f.store.draftScope())
            assertEquals(draftEpoch, f.store.epoch()) // in-flight draft imports stay valid
            val ids = "(${removed.id}, ${removedReply.id})"
            assertEquals(0, f.count("SELECT count(*) FROM message_scope WHERE message_id IN $ids"))
            assertEquals(0, f.count("SELECT count(*) FROM message_search WHERE docid IN $ids"))
            assertEquals(0, f.count("SELECT count(*) FROM attempt_grounding WHERE attempt_id = 'a2'"))
            assertEquals(0, f.count("SELECT count(*) FROM consulted_passage"))
            // Fenced at the removed reply (the newest row), so earlier kept chat is no longer prompt history either.
            assertEquals(1, f.store.contextEpoch())
            assertEquals(removedReply.id, f.store.messageFence())
            val after = f.memories.detail(memory.id)
            assertEquals(memory.text, after.memory.text)
            assertEquals(false, after.originMessageVisible)
            assertNull(after.linkedChat)
            assertNotNull(f.memories.detail(kept.id).linkedChat)
            // Message IDs are never reused, so the fence and stale links cannot match a new message.
            assertTrue(f.store.submitUserMessage("Synthetic later question", 4).id > removedReply.id)
        } finally { f.driver.close() }
    }

    @Test fun forgetAndRemoveIsOneTransaction() {
        val f = fixture()
        try {
            val user = f.turn("Synthetic question", "Synthetic reply", "a1")
            val memory = f.memories.create("Synthetic fact", user.id)
            f.memories.removeLinkedChat(f.memories.detail(memory.id).linkedChat!!, forgetMemory = true)
            assertTrue(f.store.messages().isEmpty())
            assertTrue(f.memories.list().items.isEmpty())
            assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { f.memories.detail(memory.id) }.error)
            assertEquals(1, f.store.contextEpoch())
        } finally { f.driver.close() }
    }

    @Test fun aFailedTurnDeleteRollsBackTheForgetAndEarlierDeletes() = assertLinkedRemovalRollsBack("message")

    @Test fun aFailedForgetKeepsTheTurnAndContext() = assertLinkedRemovalRollsBack("memory_revision")

    private fun assertLinkedRemovalRollsBack(table: String) {
        val f = fixture()
        try {
            val user = f.turn("Synthetic question", "Synthetic reply", "a1")
            val memory = f.memories.create("Synthetic fact", user.id)
            val detail = f.memories.detail(memory.id)
            val link = assertNotNull(detail.linkedChat)
            val messages = f.store.messages()
            val attempts = f.store.attempts()
            val epoch = f.store.contextEpoch()
            val fence = f.store.messageFence()
            val indexed = f.messageSearchRows()
            f.driver.execute(null, """
                CREATE TRIGGER refuse_linked_removal BEFORE DELETE ON $table
                BEGIN SELECT RAISE(ABORT, 'Synthetic linked-turn delete failure'); END
            """.trimIndent(), 0)

            assertEquals(MemoryError.STORAGE, assertFailsWith<MemoryException> {
                f.memories.removeLinkedChat(link, forgetMemory = true)
            }.error)
            assertEquals(detail, f.memories.detail(memory.id))
            assertEquals(listOf(memory), f.memories.list("fact").items)
            assertEquals(messages, f.store.messages())
            assertEquals(attempts, f.store.attempts())
            assertEquals(indexed, f.messageSearchRows())
            assertEquals(epoch, f.store.contextEpoch())
            assertEquals(fence, f.store.messageFence())
        } finally { f.driver.close() }
    }

    @Test fun staleOrForgedSnapshotsAreRejectedWithoutWriting() {
        val f = fixture()
        try {
            val user = f.turn("Synthetic question", null, "a1")
            val memory = f.memories.create("Synthetic fact", user.id)
            val other = f.memories.create("Synthetic typed fact")
            val pending = f.memories.detail(memory.id).linkedChat!!
            assertEquals(1, pending.turn.messages.size)
            // The reply arrived after the user reviewed the confirmation: what would be deleted changed.
            assertTrue(f.store.completeAssistantTurn("a1", "Synthetic reply", 2))
            val before = f.store.messages()
            assertEquals(MemoryError.LINK_CHANGED,
                assertFailsWith<MemoryException> { f.memories.removeLinkedChat(pending, false) }.error)
            val current = f.memories.detail(memory.id).linkedChat!!
            assertEquals(MemoryError.LINK_CHANGED, assertFailsWith<MemoryException> {
                f.memories.removeLinkedChat(current.copy(memoryId = other.id), false) }.error)
            assertEquals(MemoryError.LINK_CHANGED, assertFailsWith<MemoryException> {
                f.memories.removeLinkedChat(current.copy(turn = current.turn.copy(messages = current.turn.messages.take(1))), false)
            }.error)
            assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> {
                f.memories.removeLinkedChat(current.copy(revision = 2), false) }.error)
            assertEquals(before, f.store.messages())
            assertEquals(0, f.store.contextEpoch())
            f.memories.forget(memory.id, 1)
            assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { f.memories.removeLinkedChat(current, false) }.error)
            assertEquals(before, f.store.messages())
        } finally { f.driver.close() }
    }

    @Test fun removingTheStreamingTurnRevokesItAndNothingResurrectsIt() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            send(session, "Synthetic zephyr note: my locker is on floor three")
            val user = f.store.messages().single()
            val memory = session.remember("Synthetic locker is on floor three", user.id)
            runtime.events.trySend(ChatEvent.Text(runtime.requests.single().id, "Synthetic partial zephyr"))
            runCurrent()
            assertEquals(AssistantPhase.STREAMING, session.state.value.assistant.phase)
            val link = session.memoryDetail(memory.id).linkedChat!!

            runtime.gate = CompletableDeferred()
            val removing = async { session.removeLinkedChat(link) }; runCurrent()
            // Committed before cancellation finishes: the turn is gone, the epoch moved and the stream is revoked.
            assertEquals(1, f.store.contextEpoch())
            assertTrue(f.store.messages().isEmpty())
            assertTrue(f.store.attempts().isEmpty())
            assertTrue(session.state.value.messages.isEmpty())
            assertEquals(AssistantPhase.IDLE, session.state.value.assistant.phase)
            runtime.finish(" late zephyr completion"); runCurrent()
            send(session, "Queued question") // not admitted while the barrier is held
            assertEquals(1, runtime.requests.size)
            runtime.gate!!.complete(Unit); removing.await(); runCurrent()

            assertTrue(f.store.messages().isEmpty())
            assertTrue(f.store.attempts().isEmpty())
            assertEquals("Queued question", session.state.value.draft)
            session.retryAssistant(user.id); runCurrent()
            assertEquals(1, runtime.requests.size)
            session.editDraft("Where is my locker?"); runCurrent(); session.submit(); runCurrent()
            assertEquals(2, runtime.requests.size)
            assertEquals(1, runtime.requests.last().messages.size)
            assertFalse(runtime.lastText.contains("zephyr"))
            assertTrue(runtime.lastText.contains("- Synthetic locker is on floor three")) // the memory itself stays
            runtime.finish("Floor three"); runCurrent()
        } finally { runtime.gate?.complete(Unit); session.shutdown(); f.driver.close() }
    }

    @Test fun forgetAndRemoveKeepsTheDraftAndItsAttachmentAndDeletesOnlySentFiles() = runTest {
        val f = fixture(); val runtime = Runtime(); val files = Files(); val session = session(f, runtime, files)
        try {
            session.start(); runCurrent()
            session.importAttachment(Attachment("sent-file", "synthetic-sent.txt", "text/plain"),
                session.state.value.draftEpoch) { byteArrayOf(1, 2, 3) }
            runCurrent()
            send(session, "Synthetic zephyr first turn")
            runtime.finish("Synthetic zephyr first reply"); runCurrent()
            send(session, "Synthetic second turn")
            runtime.finish("Synthetic second reply"); runCurrent()
            val reply = session.state.value.messages[1]
            val memory = session.remember("Synthetic zephyr fact", reply.id)
            session.importAttachment(Attachment("draft-file", "synthetic-draft.txt", "text/plain"),
                session.state.value.draftEpoch) { byteArrayOf(4) }
            runCurrent()
            session.editDraft("Synthetic unsent draft"); runCurrent()
            val link = session.memoryDetail(memory.id).linkedChat!!
            assertEquals(listOf("sent-file"), link.turn.attachments.map { it.id })

            session.removeLinkedChat(link, forgetMemory = true); runCurrent()
            assertEquals(listOf("Synthetic second turn", "Synthetic second reply"), session.state.value.messages.map { it.text })
            assertEquals("Synthetic unsent draft", session.state.value.draft)
            assertEquals(listOf("draft-file"), session.state.value.attachments.map { it.id })
            assertEquals(AttachmentStatus.READY, session.state.value.attachments.single().status)
            assertEquals(setOf("draft-file"), files.values.keys)
            assertTrue(session.listMemories().items.isEmpty())
            assertEquals(4, session.state.value.messageFence)

            session.submit(); runCurrent()
            assertEquals(3, runtime.requests.size)
            assertEquals(1, runtime.requests.last().messages.size)
            assertFalse(runtime.lastText.contains("zephyr"))
            runtime.finish("Done"); runCurrent()
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun aStaleLinkDoesNotInterruptAnActiveReply() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            send(session, "Synthetic first turn")
            runtime.finish("Synthetic first reply"); runCurrent()
            val memory = session.remember("Synthetic fact", 1)
            val link = session.memoryDetail(memory.id).linkedChat!!
            send(session, "Synthetic second turn")
            assertEquals(AssistantPhase.LOADING, session.state.value.assistant.phase)
            val forged = link.copy(turn = link.turn.copy(attachments = listOf(Attachment("x", "x.txt", "text/plain"))))
            assertEquals(MemoryError.LINK_CHANGED,
                assertFailsWith<MemoryException> { session.removeLinkedChat(forged) }.error)
            assertEquals(MemoryError.STALE,
                assertFailsWith<MemoryException> { session.removeLinkedChat(link.copy(revision = 3)) }.error)
            runtime.finish("Synthetic second reply"); runCurrent()
            assertEquals(4, f.store.messages().size)
            assertEquals(0, f.store.contextEpoch())
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun aSnapshotTakenBeforeCorrectionWritesNothingAndDoesNotInterruptChat() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            send(session, "Synthetic original question")
            runtime.finish("Synthetic original reply"); runCurrent()
            val origin = f.store.messages().last()
            val memory = session.remember("Synthetic fact", origin.id)
            val snapshot = assertNotNull(session.memoryDetail(memory.id).linkedChat)
            val corrected = session.correctMemory(memory.id, memory.revision, "Synthetic corrected fact")

            send(session, "Synthetic later question")
            val messages = f.store.messages()
            val attempts = f.store.attempts()
            val epoch = f.store.contextEpoch()
            val fence = f.store.messageFence()
            val active = session.state.value.assistant
            assertEquals(AssistantPhase.LOADING, active.phase)
            assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> {
                session.removeLinkedChat(snapshot, forgetMemory = true)
            }.error)
            runCurrent()

            assertEquals(messages, f.store.messages())
            assertEquals(attempts, f.store.attempts())
            assertEquals(epoch, f.store.contextEpoch())
            assertEquals(fence, f.store.messageFence())
            assertEquals(corrected, session.memoryDetail(memory.id).memory)
            assertEquals(active, session.state.value.assistant)
            runtime.finish("Synthetic later reply"); runCurrent()
            assertEquals("Synthetic later reply", f.store.messages().last().text)
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun restartAfterTheRemovalCommitKeepsTheTurnGoneAndOutOfEveryPrompt() = runTest {
        val f = fixture()
        val first = Runtime(); val before = session(f, first)
        try {
            before.start(); runCurrent()
            send(before, "Synthetic zephyr question")
            first.finish("Synthetic zephyr reply"); runCurrent()
            val memory = before.remember("Synthetic zephyr fact", 2)
            send(before, "Synthetic pending question")
            // Process death right after the removal transaction, before the active reply is cancelled.
            f.memories.removeLinkedChat(f.memories.detail(memory.id).linkedChat!!, forgetMemory = false)
        } finally { before.shutdown() }
        val second = Runtime(); val after = session(f, second)
        try {
            after.start(); runCurrent()
            assertEquals(listOf("Synthetic pending question"), after.state.value.messages.map { it.text })
            assertEquals(TurnStatus.INTERRUPTED, f.store.attempts().single().status)
            after.retryAssistant(1); runCurrent()
            after.retryAssistant(3); runCurrent() // fenced: it was saved before the removal committed
            assertTrue(second.requests.isEmpty())
            send(after, "Synthetic new question")
            assertEquals(1, second.requests.single().messages.size)
            assertFalse(second.lastText.contains("zephyr reply"))
            assertFalse(second.lastText.contains("zephyr question"))
            second.finish("Fresh"); runCurrent()
        } finally { after.shutdown(); f.driver.close() }
    }

}
