package dev.edgecompanion.app

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.session.ConversationController
import dev.edgecompanion.core.conversation.session.ConversationSession
import dev.edgecompanion.core.memory.data.MemoryRepository
import dev.edgecompanion.core.storage.database.EncryptedDatabaseFactory
import dev.edgecompanion.db.CompanionDatabase
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * P2-07 persistence across a real process restart (debuggable build, synthetic text only). B-F8: the test owns an
 * isolated encrypted database ([NAME]) and its own session, so the app's chat, draft, fences and memories are
 * never read or written. Seed remembers two facts, saves a chat turn, corrects one and forgets the other;
 * verify runs in a new process. Verify or a failed seed deletes the isolated storage.
 * Phases: -e memoryRestartPhase seed|verify, with am force-stop between them.
 */
class MemoryRestartTest {
    @Test fun memoriesCorrectionForgetAndContextFenceSurviveProcessRestart(): Unit = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("memoryRestartPhase")
        assumeTrue(phase == "seed" || phase == "verify")
        withIsolatedDatabase(testContext(), NAME, keepSuccessfulSeed = phase == "seed") { db ->
            var clock = System.currentTimeMillis()
            val controller = ConversationController(SqlConversationStore(db)) { clock++ }
            val session = ConversationSession(Dispatchers.IO, { controller }, {},
                memoryProvider = { MemoryRepository(db) { clock++ } })
            try {
                session.start()
                withTimeout(30_000) { session.state.first { it.ready } }
                if (phase == "seed") {
                    val kept = session.remember("Synthetic zqrestart kept fact is amber")
                    val forgotten = session.remember("Synthetic zqrestart forgotten fact is violet")
                    controller.editDraft("Synthetic zqrestart chat turn violet")
                    val user = checkNotNull(controller.submit())
                    controller.editDraft("Synthetic zqrestart unsent draft")
                    val corrected = session.correctMemory(kept.id, kept.revision, "Synthetic zqrestart kept fact is teal")
                    assertEquals(2L, corrected.revision)
                    session.forgetMemory(forgotten.id, forgotten.revision)
                    assertTrue(session.state.value.messageFence >= user.id)
                    assertEquals(listOf("Synthetic zqrestart kept fact is teal"), session.listMemories("zqrestart").items.map { it.text })
                } else {
                    val state = session.state.value
                    val turn = state.messages.single { it.text == "Synthetic zqrestart chat turn violet" }
                    assertTrue("pre-forget turn stays visible but fenced", turn.id <= state.messageFence)
                    assertEquals(2L, state.contextEpoch)
                    assertEquals("Synthetic zqrestart unsent draft", state.draft)
                    val memories = session.listMemories("zqrestart").items
                    assertEquals(listOf("Synthetic zqrestart kept fact is teal"), memories.map { it.text })
                    assertTrue(session.listMemories("violet").items.isEmpty())
                    assertEquals(listOf(true, false), session.memoryDetail(memories.single().id).history.map { it.current })
                }
            } finally {
                withContext(NonCancellable) { session.shutdown() }
            }
        }
    }

    @Test fun failedSeedDeletesItsDatabaseKeyAndAlias(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("memoryRestartPhase") == "seed")
        val context = testContext()
        val name = "memory-restart-failed-seed-test.db"
        val expected = AssertionError("Synthetic seed failure")
        val thrown = runCatching {
            withIsolatedDatabase(context, name, keepSuccessfulSeed = true) { db ->
                MemoryRepository(db) { 1 }.create("Synthetic incomplete seed")
                assertTrue(context.getDatabasePath(name).exists())
                assertTrue(File(context.noBackupFilesDir, "$name.key").exists())
                assertTrue(keyStore().containsAlias("dev.edgecompanion.database.$name"))
                throw expected
            }
        }.exceptionOrNull()
        assertSame(expected, thrown)
        assertIsolatedStorageAbsent(context, name)
    }

    private fun testContext(): Context = InstrumentationRegistry.getInstrumentation().targetContext.also { context ->
        check(BuildConfig.DEBUG && context.packageName == BuildConfig.APPLICATION_ID)
    }

    private suspend fun withIsolatedDatabase(context: Context, name: String, keepSuccessfulSeed: Boolean,
        block: suspend (CompanionDatabase) -> Unit) {
        var passed = false
        var originalFailure: Throwable? = null
        try {
            if (keepSuccessfulSeed) deleteIsolatedStorage(context, name)
            EncryptedDatabaseFactory.open(context, name).use { block(CompanionDatabase(it)) }
            passed = true
        } catch (failure: Throwable) {
            originalFailure = failure
            throw failure
        } finally {
            if (!passed || !keepSuccessfulSeed) {
                try { deleteIsolatedStorage(context, name) }
                catch (cleanup: Throwable) {
                    if (originalFailure == null) throw cleanup
                    originalFailure.addSuppressed(cleanup)
                }
            }
        }
    }

    private fun deleteIsolatedStorage(context: Context, name: String) {
        context.deleteDatabase(name)
        listOf(".key", ".key.bak", ".key.new").forEach { File(context.noBackupFilesDir, name + it).delete() }
        keyStore().deleteEntry("dev.edgecompanion.database.$name")
        assertIsolatedStorageAbsent(context, name)
    }

    private fun assertIsolatedStorageAbsent(context: Context, name: String) {
        val path = context.getDatabasePath(name).path
        listOf("", "-wal", "-shm", "-journal").forEach { check(!File(path + it).exists()) }
        listOf(".key", ".key.bak", ".key.new").forEach { check(!File(context.noBackupFilesDir, name + it).exists()) }
        check(!keyStore().containsAlias("dev.edgecompanion.database.$name"))
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object { const val NAME = "memory-restart-test.db" }
}
