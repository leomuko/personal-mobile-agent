package dev.edgecompanion.core.memory.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.model.*
import dev.edgecompanion.core.conversation.session.*
import dev.edgecompanion.core.inference.*
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.core.sources.data.SourcesRepository
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.db.CompanionDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

/** Fake-runtime request snapshots: synthetic facts only, nothing loads a model. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemorySessionTest {
    private class Runtime : ChatRuntime {
        override val enabled = true
        val requests = mutableListOf<ChatRequest>()
        var events = Channel<ChatEvent>(Channel.UNLIMITED)
        var gate: CompletableDeferred<Unit>? = null
        var failCleanup = false
        override fun generateChat(request: ChatRequest): Flow<ChatEvent> {
            requests += request; events = Channel(Channel.UNLIMITED); return events.receiveAsFlow()
        }
        fun finish(text: String) {
            val id = requests.last().id
            events.trySend(ChatEvent.Text(id, text)); events.trySend(ChatEvent.Terminal(id, ChatOutcome.COMPLETED)); events.close()
        }
        override suspend fun cancelChat(id: String, interrupted: Boolean) {
            gate?.await()
            if (failCleanup) throw ModelException(ModelError.RELEASE_FAILED)
            events.close()
        }
        val lastText get() = requests.last().messages.joinToString("\n") { it.text }
    }

    private class Fixture(val driver: JdbcSqliteDriver, val db: CompanionDatabase) {
        val store = SqlConversationStore(db)
        val memories = MemoryRepository(db) { 7 }
    }

    private fun TestScope.session(f: Fixture, runtime: ChatRuntime, sources: SourcesRepository? = null) =
        ConversationSession(StandardTestDispatcher(testScheduler), { ConversationController(f.store) { 1 } }, {},
            chatRuntime = runtime, sourcesProvider = sources?.let { repo -> { repo } }, memoryProvider = { f.memories })

    private fun fixture(): Fixture {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        CompanionDatabase.Schema.create(driver)
        return Fixture(driver, CompanionDatabase(driver))
    }

    private suspend fun TestScope.send(session: ConversationSession, text: String) {
        session.editDraft(text); runCurrent(); session.submit(); runCurrent()
    }

    @Test fun forgetRemovesRecallAndFencesHistoryWhileHistoryDraftAndOtherMemoriesSurvive() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val cat = session.remember("Synthetic cat is called Pixel")
            session.remember("Synthetic garden roses are red")
            send(session, "What is my cat called?")
            assertTrue(runtime.lastText.contains(GroundedPrompt.MEMORY_HEADER))
            assertTrue(runtime.lastText.contains("- Synthetic cat is called Pixel"))
            assertEquals("What is my cat called?", f.store.messages().single().text) // the saved message is not rewritten
            runtime.finish("Synthetic reply: Pixel"); runCurrent()
            session.editDraft("Unsent draft about Pixel"); runCurrent()

            session.forgetMemory(cat.id, cat.revision); runCurrent()
            assertEquals("Unsent draft about Pixel", session.state.value.draft)
            assertEquals(1, session.state.value.contextEpoch)
            assertEquals(2, session.state.value.messageFence)
            assertEquals(listOf("What is my cat called?", "Synthetic reply: Pixel"), session.state.value.messages.map { it.text })

            session.retryAssistant(1); runCurrent()
            assertEquals(1, runtime.requests.size)
            send(session, "Tell me about my cat and my garden roses")
            assertEquals(2, runtime.requests.size)
            assertFalse(runtime.lastText.contains("Pixel"))
            assertTrue(runtime.lastText.contains("- Synthetic garden roses are red"))
            assertEquals(1, runtime.requests.last().messages.size)
            runtime.finish("Synthetic reply without the forgotten fact"); runCurrent()

            // New text the user explicitly submits after the fence may reintroduce the fact.
            send(session, "My cat is called Pixel")
            assertTrue(runtime.lastText.contains("My cat is called Pixel"))
            runtime.finish("Noted"); runCurrent()
            send(session, "And my cat again?")
            // Post-fence turns are eligible again; the fenced turn never returns.
            assertEquals(listOf("Tell me about my cat and my garden roses", "Synthetic reply without the forgotten fact",
                "My cat is called Pixel", "Noted"), runtime.requests.last().messages.dropLast(1).map { it.text })
            runtime.finish("Done"); runCurrent()
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun correctionReplacesTheRecalledValueAndFencesTheOldAnswer() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val dentist = session.remember("Synthetic dentist appointment is on Tuesday")
            send(session, "When is my dentist appointment?")
            assertTrue(runtime.lastText.contains("Tuesday"))
            runtime.finish("Synthetic: it is on Tuesday"); runCurrent()
            val corrected = session.correctMemory(dentist.id, 1, "Synthetic dentist appointment is on Thursday")
            assertEquals(dentist.id, corrected.id)
            assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> { session.correctMemory(dentist.id, 1, "x y") }.error)
            send(session, "When is my dentist appointment?")
            assertTrue(runtime.lastText.contains("Thursday"))
            assertFalse(runtime.lastText.contains("Tuesday"))
            runtime.finish("Thursday"); runCurrent()
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun correctionDuringStreamingDiscardsLateOutputAndRecallsOnlyTheNewRevision() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val memory = session.remember("Synthetic appointment is on Tuesday")
            send(session, "When is the appointment?")
            val activeId = runtime.requests.single().id
            assertContains(runtime.lastText, "Tuesday")
            runtime.events.trySend(ChatEvent.Text(activeId, "Synthetic partial Tuesday"))
            runCurrent()
            assertEquals(AssistantPhase.STREAMING, session.state.value.assistant.phase)

            runtime.gate = CompletableDeferred()
            val changing = async { session.correctMemory(memory.id, memory.revision, "Synthetic appointment is on Thursday") }
            runCurrent()
            assertEquals(1L, f.store.contextEpoch())
            assertEquals(AssistantPhase.IDLE, session.state.value.assistant.phase)
            runtime.finish("late Tuesday completion"); runCurrent()
            runtime.gate!!.complete(Unit)
            assertEquals(memory.revision + 1, changing.await().revision)
            assertTrue(f.store.messages().none { it.role == MessageRole.ASSISTANT })
            assertEquals(TurnStatus.INTERRUPTED, f.store.attempts().single().status)

            send(session, "When is the appointment?")
            assertEquals(2, runtime.requests.size)
            assertContains(runtime.lastText, "Thursday")
            assertFalse(runtime.lastText.contains("Tuesday"))
            runtime.finish("Thursday"); runCurrent()
        } finally { runtime.gate?.complete(Unit); session.shutdown(); f.driver.close() }
    }

    @Test fun forgetDuringStreamingDiscardsLateCompletionAndBlocksQueuedAndRetriedRequests() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val code = session.remember("Synthetic locker code is nine")
            send(session, "What is my locker code?")
            runtime.events.trySend(ChatEvent.Text(runtime.requests.last().id, "Synthetic partial nine"))
            runCurrent()
            assertEquals(AssistantPhase.STREAMING, session.state.value.assistant.phase)
            runtime.gate = CompletableDeferred()
            val forgetting = async { session.forgetMemory(code.id, 1) }; runCurrent()
            // Durable before cancellation: epoch and fence moved, the stream is revoked.
            assertEquals(1, f.store.contextEpoch())
            assertEquals(AssistantPhase.IDLE, session.state.value.assistant.phase)
            // A late completion cannot publish or persist.
            runtime.finish(" late forgotten completion"); runCurrent()
            // A request queued while the barrier is held is not admitted.
            send(session, "Queued question")
            assertEquals(1, runtime.requests.size)
            runtime.gate!!.complete(Unit); forgetting.await(); runCurrent()
            assertTrue(f.store.messages().none { it.role == MessageRole.ASSISTANT })
            assertEquals(TurnStatus.INTERRUPTED, f.store.attempts().single().status)
            assertEquals("Queued question", session.state.value.draft) // unsent, never auto-submitted
            session.retryAssistant(1); runCurrent()
            assertEquals(1, runtime.requests.size)
            session.submit(); runCurrent()
            assertEquals(2, runtime.requests.size)
            assertEquals(listOf("Queued question"), runtime.requests.last().messages.map { it.text })
            runtime.finish("Fresh"); runCurrent()
        } finally { runtime.gate?.complete(Unit); session.shutdown(); f.driver.close() }
    }

    @Test fun staleOrMissingForgetDoesNotInterruptAnActiveReply() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val memory = session.remember("Synthetic bike is blue")
            send(session, "What colour is my bike?")
            assertEquals(MemoryError.STALE, assertFailsWith<MemoryException> { session.forgetMemory(memory.id, 2) }.error)
            assertEquals(MemoryError.MISSING, assertFailsWith<MemoryException> { session.forgetMemory(404, 1) }.error)
            assertEquals(MemoryError.INVALID_TEXT, assertFailsWith<MemoryException> { session.correctMemory(memory.id, 1, " ") }.error)
            assertEquals(memory, session.correctMemory(memory.id, 1, " Synthetic  bike is blue "))
            runtime.finish("Blue"); runCurrent()
            assertEquals("Blue", f.store.messages().last().text)
            assertEquals(0, f.store.contextEpoch())
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun restartReconstructionAfterForgetExcludesFencedHistoryAndForgottenMemory() = runTest {
        val f = fixture()
        val first = Runtime(); val before = session(f, first)
        val code: MemoryItem
        try {
            before.start(); runCurrent()
            code = before.remember("Synthetic alarm code is four")
            before.remember("Synthetic alarm is in the hallway")
            send(before, "Where is my alarm and what is the code?")
            first.finish("Synthetic: hallway, code four"); runCurrent()
            send(before, "Repeat the alarm code")
            // Process death right after the forget transaction, before cancellation completes.
            f.memories.forget(code.id, 1)
        } finally { before.shutdown() }
        val second = Runtime(); val after = session(f, second)
        try {
            after.start(); runCurrent()
            assertEquals(TurnStatus.INTERRUPTED, f.store.attempts().last().status)
            assertEquals(3, after.state.value.messages.size)
            after.retryAssistant(3); runCurrent()
            assertTrue(second.requests.isEmpty())
            send(after, "Tell me about my alarm")
            assertEquals(1, second.requests.single().messages.size)
            assertFalse(second.lastText.contains("four"))
            assertTrue(second.lastText.contains("- Synthetic alarm is in the hallway"))
            second.finish("Hallway"); runCurrent()
        } finally { after.shutdown(); f.driver.close() }
    }

    @Test fun sourcesScopedRequestsCarryNoMemories() = runTest {
        val f = fixture(); val runtime = Runtime()
        val sources = SourcesRepository(f.db, LibraryCapacity { LibraryFootprint(0, Long.MAX_VALUE) }) { 1 }
        val session = session(f, runtime, sources)
        try {
            session.start(); runCurrent()
            session.addTextSource("Synthetic", "Synthetic garden roses bloom in June.")
            session.remember("Synthetic garden roses are red")
            session.editDraft("When do garden roses bloom?"); runCurrent()
            session.submit(RequestScope.SOURCES); runCurrent()
            assertFalse(runtime.lastText.contains(GroundedPrompt.MEMORY_HEADER))
            runtime.finish("June"); runCurrent()
            send(session, "When do garden roses bloom?")
            assertTrue(runtime.lastText.contains("- Synthetic garden roses are red"))
            assertTrue(runtime.lastText.contains(GroundedPrompt.BEGIN))
            runtime.finish("June"); runCurrent()
        } finally { session.shutdown(); f.driver.close() }
    }

    @Test fun uncertainCleanupKeepsTheForgetDurableAndQuarantinesChat() = runTest {
        val f = fixture(); val runtime = Runtime(); val session = session(f, runtime)
        try {
            session.start(); runCurrent()
            val memory = session.remember("Synthetic badge number is twelve")
            send(session, "What is my badge number?")
            runtime.failCleanup = true
            assertEquals(MemoryError.CHAT_RESTART, assertFailsWith<MemoryException> { session.forgetMemory(memory.id, 1) }.error)
            assertTrue(session.listMemories().items.isEmpty())
            assertEquals(1, f.store.contextEpoch())
            send(session, "Another question")
            assertEquals(1, runtime.requests.size)
            assertEquals(ModelError.RESTART_REQUIRED, session.state.value.assistant.error)
        } finally { session.shutdown(); f.driver.close() }
    }

}
