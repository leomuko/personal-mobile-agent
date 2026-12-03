package dev.edgecompanion.app

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.integration.android.AndroidKeystore
import dev.edgecompanion.app.support.SyntheticPdfs
import dev.edgecompanion.core.sources.data.SourcesRepository
import dev.edgecompanion.core.sources.model.LibraryCapacity
import dev.edgecompanion.core.sources.model.LibraryFootprint
import dev.edgecompanion.core.sources.storage.*
import dev.edgecompanion.core.storage.database.EncryptedDatabaseFactory
import dev.edgecompanion.db.CompanionDatabase
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/**
 * End to end on Android: pipe-fed provider stream (unknown length, like many providers) -> Tink
 * protected storage -> authenticated FD -> platform parser -> SQLCipher commit with page provenance.
 * Random synthetic DB/key namespaces only; no production sources, keys or chat are touched.
 */
class PdfImportIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private class Pipe(bytes: ByteArray, override val declaredBytes: Long?, stallAfter: Int? = null) : DocumentInput {
        private val pipe = ParcelFileDescriptor.createPipe()
        private val stream = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
        private val closed = AtomicBoolean()
        init {
            thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                        if (stallAfter == null) out.write(bytes)
                        else { out.write(bytes, 0, stallAfter); Thread.sleep(60_000) }
                    }
                }
            }
        }
        override fun read(buffer: ByteArray): Int = stream.read(buffer)
        override fun close() { if (closed.compareAndSet(false, true)) stream.close() }
    }

    private inner class Fixture : AutoCloseable {
        val name = "pdf-import-${UUID.randomUUID()}.db"
        val namespace = "pdf-import-${UUID.randomUUID()}"
        val root = File(context.noBackupFilesDir, namespace)
        val driver = EncryptedDatabaseFactory.open(context, name)
        val repo = SourcesRepository(CompanionDatabase(driver), LibraryCapacity { LibraryFootprint(0, Long.MAX_VALUE) }) { 1 }
        val files = TinkDocumentFiles(root, DocumentKeyVault(context, namespace).streamingAead())
        val extractor = AndroidPdfTextExtractor(context, { files })
        val access = object : IngestionAccess {
            override suspend fun <T> run(block: (IngestionStore) -> T): T = block(repo)
        }
        val coordinator = PdfImportCoordinator(access, { files }, extractor,
            System::currentTimeMillis, { UUID.randomUUID().toString() }, Dispatchers.IO)
        suspend fun finished() = withTimeout(60_000) { coordinator.status.first { it != null && it.stage.terminal } }!!
        override fun close() {
            coordinator.close(); driver.close()
            context.deleteDatabase(name)
            File(context.noBackupFilesDir, "$name.key").delete()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("dev.edgecompanion.database.$name") }
            root.deleteRecursively()
            AndroidKeystore.deleteKey("dev.edgecompanion.$namespace.streaming-key-v1")
        }
    }

    private fun documents(root: File) = root.listFiles().orEmpty().filter { it.extension == "enc" && it.name != "keyset.enc" }

    @Test fun unknownLengthStreamIsImportedWithPageProvenance() = runBlocking {
        Fixture().use { f ->
            val bytes = SyntheticPdfs.platform(listOf(listOf("Alpha synthetic orchard."), null, listOf("Gamma synthetic telescope.")))
            assertTrue(f.coordinator.importPdf("Synthetic", Pipe(bytes, declaredBytes = null)))
            val status = f.finished()
            assertEquals(status.failure?.name, ImportStage.KEYWORD_READY, status.stage)
            val info = f.repo.documentInfo(status.sourceId!!)!!
            assertEquals(f.extractor.version, info.extractor)
            assertEquals(3, info.pageCount)
            assertEquals(listOf(2), info.noTextPages)
            val telescope = f.repo.text(status.sourceId!!).items.first { "telescope" in it.text }
            assertEquals(3, f.repo.pageAt(info.revisionId, telescope.start))
            assertEquals(status.sourceId, f.repo.list("orchard").items.single().id)
            assertEquals(1, documents(f.root).size)
            assertTrue(f.root.listFiles().orEmpty().none { it.name.startsWith("staging-") })
            // Deletion queues the encrypted original; reconciliation removes it.
            assertTrue(f.repo.delete(status.sourceId!!))
            assertTrue(f.coordinator.reconcile())
            assertTrue(documents(f.root).isEmpty())
        }
    }

    /** A page read as one glyph per line is committed as SEARCH_DEGRADED, with its text kept and located. */
    @Test fun singleGlyphPageIsCommittedAsSearchDegraded() = runBlocking {
        Fixture().use { f ->
            val bytes = SyntheticPdfs.platform(listOf(listOf("Alpha synthetic orchard."),
                listOf("Gamma synthetic page three.", "Second line.")))
            assertTrue(f.coordinator.importPdf("Synthetic", Pipe(bytes, declaredBytes = bytes.size.toLong())))
            val status = f.finished()
            assertEquals(status.failure?.name, ImportStage.KEYWORD_READY, status.stage)
            val info = f.repo.documentInfo(status.sourceId!!)!!
            val text = f.repo.text(status.sourceId!!).items.joinToString("\n") { it.text }
            val horizontal = text.contains("Gamma synthetic page three.")
            assertEquals(if (horizontal) emptyList<Int>() else listOf(2), info.degradedSearchPages)
            assertEquals(info.degradedSearchPages, status.degradedSearchPages)
            assertTrue(info.noTextPages.isEmpty())
            assertEquals("GammasyntheticpagethreeSecondline",
                text.substringAfter("orchard.").filter { it.isLetter() })
            val gamma = f.repo.text(status.sourceId!!).items.first { "G" in it.text && "orchard" !in it.text }
            assertEquals(2, f.repo.pageAt(info.revisionId, gamma.start))
            assertEquals(status.sourceId, f.repo.list("orchard").items.single().id)
        }
    }

    @Test fun falseDeclaredSizePasswordAndMalformedLeaveNothingBehind() = runBlocking {
        Fixture().use { f ->
            val good = SyntheticPdfs.dense(2)
            val cases = listOf(
                Pipe(good, declaredBytes = good.size / 2L) to ImportFailure.SIZE_MISMATCH,
                Pipe(good, declaredBytes = good.size + 10L) to ImportFailure.SIZE_MISMATCH,
                Pipe(SyntheticPdfs.passwordProtected(), null) to ImportFailure.PASSWORD_PROTECTED,
                Pipe("%PDF-1.4 synthetic garbage".toByteArray(), null) to ImportFailure.MALFORMED,
                Pipe(SyntheticPdfs.platform(listOf(null)), null) to ImportFailure.NO_TEXT_LAYER,
                Pipe("not a pdf".toByteArray(), null) to ImportFailure.UNSUPPORTED_TYPE,
            )
            for ((input, expected) in cases) {
                assertTrue(f.coordinator.importPdf("Synthetic", input))
                val status = f.finished()
                assertEquals(expected, status.failure)
                f.coordinator.dismiss()
                assertTrue(documents(f.root).isEmpty())
                assertTrue(f.root.listFiles().orEmpty().none { it.name.startsWith("staging-") })
                assertTrue(f.repo.pendingCleanup().isEmpty())
                assertTrue(f.repo.unfinishedJobs().isEmpty())
            }
            assertTrue(f.repo.list().items.isEmpty())
        }
    }

    @Test fun cancellingAStalledProviderReleasesEverything() = runBlocking {
        Fixture().use { f ->
            val bytes = SyntheticPdfs.dense(5)
            assertTrue(f.coordinator.importPdf("Synthetic", Pipe(bytes, declaredBytes = null, stallAfter = 1024)))
            withTimeout(30_000) { f.coordinator.status.first { (it?.bytesRead ?: 0) > 0 } }
            f.coordinator.cancel()
            val status = f.finished()
            assertEquals(ImportStage.CANCELLED, status.stage)
            assertTrue(f.root.listFiles().orEmpty().none { it.name.startsWith("staging-") || (it.extension == "enc" && it.name != "keyset.enc") })
            assertTrue(f.repo.unfinishedJobs().isEmpty())
            assertEquals(0, f.repo.job(status.jobId)!!.reservedBytes)
            // The next import is admitted: no leaked job, reservation or reader slot.
            assertTrue(f.coordinator.importPdf("Next", Pipe(SyntheticPdfs.rawText("Next synthetic"), null)))
            assertEquals(ImportStage.KEYWORD_READY, f.finished().stage)
        }
    }

    @Test fun reopenAfterSimulatedProcessDeathReconcilesStagingAndJobRows() = runBlocking {
        Fixture().use { f ->
            val job = ImportJob("dead", "Synthetic", ImportStage.IMPORTING, null, "dead-key", ImportQuota.reservation(null), null,
                createdAt = 1, updatedAt = 1)
            assertNull(f.repo.admitJob(job))
            f.root.mkdirs()
            File(f.root, "staging-${UUID.randomUUID()}").writeBytes(ByteArray(64) { 7 })
            assertTrue(f.coordinator.reconcile())
            assertEquals(ImportFailure.INTERRUPTED, f.repo.job("dead")!!.failure)
            assertTrue(f.root.listFiles().orEmpty().none { it.name.startsWith("staging-") })
            assertTrue(File(f.root, "keyset.enc").exists())
        }
    }
}
