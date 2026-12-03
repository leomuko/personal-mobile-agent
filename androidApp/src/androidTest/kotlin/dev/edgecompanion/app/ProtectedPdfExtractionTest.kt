package dev.edgecompanion.app

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.integration.android.AndroidKeystore
import dev.edgecompanion.app.support.SyntheticPdfs
import dev.edgecompanion.core.sources.storage.*
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/**
 * Spike evidence for the platform text-PDF path over the authenticated protected descriptor.
 * Both the API 35+ class and the API 31-34 extension class (present on API 35+ too) are exercised.
 * Synthetic documents only; nothing here is written to disk in plaintext.
 */
class ProtectedPdfExtractionTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val modes = listOf(PdfSupport.PLATFORM, PdfSupport.PLATFORM_EXTENSION)

    private class Fixture(val context: Context) {
        val namespace = "pdf-extract-${UUID.randomUUID()}"
        val root = File(context.noBackupFilesDir, namespace)
        val files = TinkDocumentFiles(root, DocumentKeyVault(context, namespace).streamingAead())
        fun extractor(mode: PdfSupport, deadline: Long = PdfLimits.EXTRACT_MILLIS) =
            AndroidPdfTextExtractor(context, { files }, deadlineMillis = deadline, supportOverride = mode)
        suspend fun store(bytes: ByteArray, binding: DocumentBinding = DocumentBinding("pdf", UUID.randomUUID().toString())): DocumentBinding {
            files.write(binding, object : DocumentInput {
                val stream = ByteArrayInputStream(bytes)
                override val declaredBytes = bytes.size.toLong()
                override fun read(buffer: ByteArray) = stream.read(buffer)
                override fun close() = stream.close()
            })
            return binding
        }
        /** Both reader slots free means every parser/descriptor/reader was released. */
        suspend fun assertReadersReleased(binding: DocumentBinding, bytes: Long) {
            val first = files.openVerified(binding, bytes); val second = files.openVerified(binding, bytes)
            first.close(); second.close()
        }
        fun close() {
            root.deleteRecursively()
            AndroidKeystore.deleteKey("dev.edgecompanion.$namespace.streaming-key-v1")
        }
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture(context)
        try { fixture.block() } finally { fixture.close() }
    }

    private suspend fun failure(block: suspend () -> Unit): ImportFailure = try {
        block(); fail("Expected an import failure"); error("unreachable")
    } catch (expected: ImportException) { expected.failure }

    @Test fun deviceSupportIsReported() {
        val support = AndroidPdfTextExtractor.deviceSupport()
        Log.i(TAG, "sdk=${android.os.Build.VERSION.SDK_INT} support=$support")
        if (android.os.Build.VERSION.SDK_INT >= 35) assertEquals(PdfSupport.PLATFORM, support)
    }

    /**
     * Platform characterization (observed on API 37, both renderer classes): when a page's only text is two
     * closely spaced short lines, PDFium classifies the page's text flow as vertical and returns one glyph per
     * line, dropping spaces. No glyph is lost and page identity holds; word-level search on such a page is
     * degraded, and the page is marked SEARCH_DEGRADED. The exact layout is not asserted, so another PDFium build
     * may read it horizontally (then the page must stay TEXT).
     */
    @Test fun twoTightLinesKeepEveryGlyphInOrder() = fixture {
        val bytes = SyntheticPdfs.platform(listOf(listOf("Gamma synthetic page three.", "Second line.")))
        val binding = store(bytes)
        for (mode in modes) {
            val raw = extractor(mode).extract(binding, bytes.size.toLong())
            assertEquals(listOf(1), raw.map { it.number })
            val revision = PdfTextRules.assemble(raw)
            val horizontal = revision.text.contains("Gamma synthetic page three.")
            val status = revision.pages.single().status
            Log.i(TAG, "two-tight-lines sdk=${android.os.Build.VERSION.SDK_INT} mode=$mode " +
                "horizontal=$horizontal lines=${revision.text.lines().size} status=$status")
            // The degraded-search rule must flag the single-glyph reading and leave a horizontal one alone.
            assertEquals(if (horizontal) PdfPageStatus.TEXT else PdfPageStatus.SEARCH_DEGRADED, status)
            val glyphs = revision.text.filterNot { it.isWhitespace() }
            assertEquals("GammasyntheticpagethreeSecondline", glyphs.filter { it.isLetter() })
            assertReadersReleased(binding, bytes.size.toLong())
        }
    }

    @Test fun pagesKeepIdentityAndNoTextPagesAreReported() = fixture {
        // Page 3 has three lines: a page holding exactly two 12-unit-spaced 8-unit lines triggers PDFium's
        // vertical text-flow heuristic (see twoTightLinesKeepEveryGlyphInOrder and the API 37 note in
        // docs/P2_PDF_INGESTION_RESULTS.md), which is a layout property, not a page-identity one.
        val bytes = SyntheticPdfs.platform(listOf(listOf("Alpha synthetic page one."), null,
            listOf("Gamma synthetic page three.", "Second line.", "Third line.")))
        val binding = store(bytes)
        for (mode in modes) {
            val progress = mutableListOf<PdfProgress>()
            val raw = extractor(mode).extract(binding, bytes.size.toLong()) { progress += it }
            assertEquals(listOf(1, 2, 3), raw.map { it.number })
            val revision = PdfTextRules.assemble(raw)
            assertEquals(listOf(2), revision.noTextPages)
            assertTrue(revision.degradedSearchPages.isEmpty())
            val third = revision.pages[2]
            assertTrue(revision.text.substring(third.startUtf16, third.endUtf16).contains("Gamma synthetic page three."))
            assertTrue(revision.text.substring(revision.pages[0].startUtf16, revision.pages[0].endUtf16).contains("Alpha"))
            assertEquals(PdfProgress(3, 3), progress.last())
            assertReadersReleased(binding, bytes.size.toLong())
        }
    }

    @Test fun rawStandardFontTextIsExtracted() = fixture {
        val bytes = SyntheticPdfs.rawText("Raw synthetic text")
        val binding = store(bytes)
        for (mode in modes) assertTrue(extractor(mode).extract(binding, bytes.size.toLong()).single().text.contains("Raw synthetic text"))
    }

    @Test fun documentWithoutAnyTextLayerIsNotSuccess() = fixture {
        val bytes = SyntheticPdfs.platform(listOf(null, null))
        val binding = store(bytes)
        for (mode in modes) {
            val raw = extractor(mode).extract(binding, bytes.size.toLong())
            assertEquals(ImportFailure.NO_TEXT_LAYER, failure { PdfTextRules.assemble(raw) })
        }
    }

    @Test fun passwordProtectedDocumentIsTyped() = fixture {
        val bytes = SyntheticPdfs.passwordProtected()
        val binding = store(bytes)
        for (mode in modes) {
            assertEquals(ImportFailure.PASSWORD_PROTECTED, failure { extractor(mode).extract(binding, bytes.size.toLong()) })
            assertReadersReleased(binding, bytes.size.toLong())
        }
    }

    @Test fun malformedDocumentsAreTyped() = fixture {
        val garbage = "%PDF-1.7\n".toByteArray() + ByteArray(4096) { (it * 37).toByte() }
        val notPdf = "plain synthetic text, not a PDF".toByteArray()
        for (bytes in listOf(garbage, notPdf)) {
            val binding = store(bytes)
            for (mode in modes) {
                assertEquals(ImportFailure.MALFORMED, failure { extractor(mode).extract(binding, bytes.size.toLong()) })
                assertReadersReleased(binding, bytes.size.toLong())
            }
        }
        // Truncation of the plaintext before intake: the parser may recover or reject, never crash or hang.
        val whole = SyntheticPdfs.dense(3)
        val truncated = whole.copyOf(whole.size / 2)
        val binding = store(truncated)
        for (mode in modes) {
            val outcome = try { "pages=" + extractor(mode).extract(binding, truncated.size.toLong()).size }
            catch (failure: ImportException) { failure.failure.name }
            Log.i(TAG, "truncated-plaintext mode=$mode outcome=$outcome")
            assertTrue(outcome, outcome == ImportFailure.MALFORMED.name || outcome.startsWith("pages="))
            assertReadersReleased(binding, truncated.size.toLong())
        }
    }

    @Test fun pageLimitIsEnforcedBeforePagesAreRead() = fixture {
        val bytes = SyntheticPdfs.platform((1..PdfLimits.PAGES + 1).map { listOf("page $it") })
        val binding = store(bytes)
        for (mode in modes) {
            val progress = mutableListOf<PdfProgress>()
            assertEquals(ImportFailure.TOO_MANY_PAGES, failure { extractor(mode).extract(binding, bytes.size.toLong()) { progress += it } })
            assertTrue(progress.isEmpty())
        }
    }

    @Test fun storedCorruptionTruncationAndWrongKeyFailBeforeParsing() = fixture {
        val bytes = SyntheticPdfs.dense(2)
        val binding = store(bytes)
        val file = root.listFiles()!!.single { it.extension == "enc" && it.name != "keyset.enc" }
        val original = file.readBytes()
        for (damaged in listOf(original.copyOf().apply { this[lastIndex - 5] = (this[lastIndex - 5].toInt() xor 1).toByte() },
            original.copyOf(original.size - 100))) {
            file.writeBytes(damaged)
            for (mode in modes) assertEquals(ImportFailure.INTEGRITY, failure { extractor(mode).extract(binding, bytes.size.toLong()) })
        }
        file.writeBytes(original)
        val otherNamespace = "pdf-extract-${UUID.randomUUID()}"
        try {
            val wrongKey = TinkDocumentFiles(root, DocumentKeyVault(context, otherNamespace).streamingAead())
            val extractor = AndroidPdfTextExtractor(context, { wrongKey }, supportOverride = PdfSupport.PLATFORM)
            assertEquals(ImportFailure.INTEGRITY, failure { extractor.extract(binding, bytes.size.toLong()) })
        } finally {
            File(context.noBackupFilesDir, otherNamespace).deleteRecursively()
            AndroidKeystore.deleteKey("dev.edgecompanion.$otherNamespace.streaming-key-v1")
        }
        assertReadersReleased(binding, bytes.size.toLong())
    }

    @Test fun unsupportedVersionIsTyped() = fixture {
        val bytes = SyntheticPdfs.rawText("x")
        val binding = store(bytes)
        assertEquals(ImportFailure.UNSUPPORTED_VERSION, failure { extractor(PdfSupport.UNSUPPORTED).extract(binding, bytes.size.toLong()) })
    }

    @Test fun cancellationAndDeadlineReleaseParserDescriptorAndReader() = fixture {
        val bytes = SyntheticPdfs.dense(PdfLimits.PAGES)
        val binding = store(bytes)
        for (mode in modes) {
            val started = CompletableDeferred<Unit>()
            var lastPage = 0
            val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async {
                extractor(mode).extract(binding, bytes.size.toLong()) { lastPage = it.pagesDone; if (it.pagesDone == 2) started.complete(Unit) }
            }
            withTimeout(30_000) { started.await() }
            val cancelAt = SystemClock.elapsedRealtime()
            job.cancel()
            job.join()
            val stopMillis = SystemClock.elapsedRealtime() - cancelAt
            Log.i(TAG, "cancel mode=$mode stoppedAfterPage=$lastPage stopMillis=$stopMillis")
            assertTrue(job.isCancelled)
            assertTrue("Extraction must stop well before the last page", lastPage < PdfLimits.PAGES)
            assertReadersReleased(binding, bytes.size.toLong())
            assertEquals(ImportFailure.TIMEOUT, failure { extractor(mode, deadline = 1).extract(binding, bytes.size.toLong()) })
            assertReadersReleased(binding, bytes.size.toLong())
        }
    }

    /** Measures the proposed 100-page / ~480k-character bound. Single runs on the emulator, not percentiles. */
    @Test fun maximumPageAndTextBoundsAreMeasured() = fixture {
        val bytes = SyntheticPdfs.dense(PdfLimits.PAGES, linesPerPage = 60, lineChars = 80)
        val binding = store(bytes)
        for (mode in modes) {
            System.gc()
            val nativeBase = Debug.getNativeHeapAllocatedSize()
            val javaBase = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            val nativePeak = AtomicLong(nativeBase); val javaPeak = AtomicLong(javaBase)
            val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
            val sampler = thread {
                while (sampling.get()) {
                    nativePeak.accumulateAndGet(Debug.getNativeHeapAllocatedSize(), ::maxOf)
                    javaPeak.accumulateAndGet(Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }, ::maxOf)
                    Thread.sleep(10)
                }
            }
            val start = SystemClock.elapsedRealtime()
            val raw = try { extractor(mode).extract(binding, bytes.size.toLong()) } finally { sampling.set(false); sampler.join() }
            val elapsed = SystemClock.elapsedRealtime() - start
            val revision = PdfTextRules.assemble(raw)
            Log.i(TAG, "bounds mode=$mode fileBytes=${bytes.size} pages=${raw.size} chars=${revision.text.length} " +
                "elapsedMs=$elapsed nativePeakDeltaKiB=${(nativePeak.get() - nativeBase) / 1024} " +
                "javaPeakDeltaKiB=${(javaPeak.get() - javaBase) / 1024}")
            assertEquals(PdfLimits.PAGES, raw.size)
            assertTrue(revision.text.length <= PdfLimits.TEXT_UTF16_UNITS)
            assertTrue(elapsed < PdfLimits.EXTRACT_MILLIS)
            assertReadersReleased(binding, bytes.size.toLong())
        }
    }

    @Test fun protectedExtractionLeavesNoPdfBytesInBoundedAppStorageScan() = fixture {
        val marker = "Synthetic PDF scan ${UUID.randomUUID()}"
        val pdf = SyntheticPdfs.rawText(marker)
        val textNeedle = marker.toByteArray()
        val markerAt = find(pdf, pdf.size, textNeedle)
        assertTrue("The uncompressed fixture must contain the runtime marker", markerAt >= 16)
        val windowStart = markerAt - 16
        val pdfWindow = pdf.copyOfRange(windowStart, windowStart + 64)
        val needles = mapOf("PDF byte window" to pdfWindow, "extracted text" to textNeedle)
        // Positive controls exercise the same streaming matcher, including a split PDF window.
        // These controls stay in memory and never create a plaintext file.
        val padding = ByteArray(SCAN_BUFFER_BYTES - windowStart - 8)
        assertEquals(needles.keys, matches(ByteArrayInputStream(padding + pdf), needles) {})
        assertEquals(setOf("extracted text"), matches(ByteArrayInputStream(textNeedle), needles) {})

        val binding = store(pdf)
        for (mode in modes) {
            val raw = extractor(mode).extract(binding, pdf.size.toLong())
            assertTrue(PdfTextRules.assemble(raw).text.contains(marker))
            assertReadersReleased(binding, pdf.size.toLong())
        }
        assertNoPersistedMarkers(needles)
    }

    private fun assertNoPersistedMarkers(needles: Map<String, ByteArray>) {
        val root = context.dataDir.toPath()
        var visited = 0
        var bytesScanned = 0L
        Files.walk(root, SCAN_DEPTH).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                assertTrue("App-data scan exceeded its path budget", ++visited <= SCAN_PATHS)
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    assertTrue("App-data scan exceeded its directory-depth budget",
                        root.relativize(path).nameCount < SCAN_DEPTH)
                    continue
                }
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue
                Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                    val found = matches(input, needles) { count ->
                        bytesScanned += count
                        assertTrue("App-data scan exceeded its byte budget", bytesScanned <= SCAN_BYTES)
                    }
                    assertTrue("Persisted $found in ${root.relativize(path)}", found.isEmpty())
                }
            }
        }
    }

    /** Read fixed-size blocks with enough overlap to catch a marker across two reads. */
    private fun matches(input: InputStream, needles: Map<String, ByteArray>, onRead: (Int) -> Unit): Set<String> {
        val overlap = needles.values.maxOf { it.size } - 1
        val buffer = ByteArray(SCAN_BUFFER_BYTES + overlap)
        val hits = mutableSetOf<String>()
        var carry = 0
        while (true) {
            val read = input.read(buffer, carry, SCAN_BUFFER_BYTES)
            if (read < 0) return hits
            check(read > 0)
            onRead(read)
            val count = carry + read
            for ((label, needle) in needles) {
                if (label !in hits && find(buffer, count, needle) >= 0) hits += label
            }
            if (hits.size == needles.size) return hits
            carry = minOf(count, overlap)
            buffer.copyInto(buffer, 0, count - carry, count)
        }
    }

    private fun find(haystack: ByteArray, count: Int, needle: ByteArray): Int {
        outer@ for (i in 0..count - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private companion object {
        const val TAG = "PdfSpike"
        const val SCAN_BUFFER_BYTES = 64 * 1024
        const val SCAN_BYTES = 256L * 1024 * 1024
        const val SCAN_PATHS = 512
        const val SCAN_DEPTH = 12
    }
}
