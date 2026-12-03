package dev.edgecompanion.core.sources.storage

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/**
 * Platform PDF text extraction (no third-party parser). API 35+ uses [PdfRenderer] page text;
 * API 31-34 uses [PdfRendererPreV], which exists only with the S SDK extension 13+ (updated PDF
 * mainline module). Without either, extraction is a typed UNSUPPORTED_VERSION failure.
 *
 * The parser reads only through [ProtectedDocumentDescriptor]: the whole document is authenticated
 * before the descriptor exists, every later read re-authenticates its segment, and no plaintext file
 * is written. All parser calls run on one thread. Cancellation aborts pending descriptor reads and
 * stops between pages. Once the platform call returns, the page, renderer, descriptor and reader
 * close. An in-process native call that stops reading cannot be forcibly preempted.
 */
class AndroidPdfTextExtractor(
    private val context: Context,
    private val files: suspend () -> ProtectedDocumentFiles,
    private val parserDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val deadlineMillis: Long = PdfLimits.EXTRACT_MILLIS,
    /** Test seam only: PdfRendererPreV also exists on API 35+, so its path can be exercised there. */
    private val supportOverride: PdfSupport? = null,
) : PdfTextExtractor {
    private val extractionMode = supportOverride ?: deviceSupport()
    override val version = "android-pdf-v1:${extractionMode.name}:sdk${Build.VERSION.SDK_INT}:" +
        "ext${SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)}"

    override fun support(): PdfSupport = extractionMode

    override suspend fun extract(binding: DocumentBinding, plaintextBytes: Long,
        progress: (PdfProgress) -> Unit): List<PdfRawPage> {
        val mode = support()
        if (mode == PdfSupport.UNSUPPORTED) throw ImportException(ImportFailure.UNSUPPORTED_VERSION)
        return try { withTimeout(deadlineMillis) { extractOwned(binding, plaintextBytes, mode, progress) } }
        catch (timeout: TimeoutCancellationException) { throw ImportException(ImportFailure.TIMEOUT, timeout) }
    }

    private suspend fun extractOwned(binding: DocumentBinding, bytes: Long, mode: PdfSupport,
        progress: (PdfProgress) -> Unit): List<PdfRawPage> = coroutineScope {
        val protected = try { ProtectedDocumentDescriptor.open(context, files(), binding, bytes) }
        catch (failure: DocumentException) { throw ImportException(failure.error.toImportFailure(), failure) }
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { protected.abort() }
        }
        try {
            runInterruptible(parserDispatcher) { parse(protected, mode, progress) }
        } finally {
            watcher.cancel()
            protected.close()
        }
    }

    private fun parse(protected: ProtectedDocumentDescriptor, mode: PdfSupport,
        progress: (PdfProgress) -> Unit): List<PdfRawPage> {
        fun failed(failure: Throwable, otherwise: ImportFailure): Nothing {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            throw ImportException(if (protected.integrityFailed) ImportFailure.INTEGRITY else otherwise, failure)
        }
        val document = try { open(protected.descriptor, mode) }
        catch (failure: SecurityException) { failed(failure, ImportFailure.PASSWORD_PROTECTED) }
        catch (failure: IOException) { failed(failure, ImportFailure.MALFORMED) }
        catch (failure: IllegalArgumentException) { failed(failure, ImportFailure.MALFORMED) }
        document.use {
            val count = try { it.pageCount } catch (failure: RuntimeException) { failed(failure, ImportFailure.MALFORMED) }
            if (count <= 0) throw ImportException(ImportFailure.MALFORMED)
            if (count > PdfLimits.PAGES) throw ImportException(ImportFailure.TOO_MANY_PAGES)
            progress(PdfProgress(0, count))
            val pages = ArrayList<PdfRawPage>(count)
            var remainingUnits = 2 * PdfLimits.TEXT_UTF16_UNITS
            for (index in 0 until count) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val text = try { it.pageText(index, remainingUnits) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: RuntimeException) { failed(failure, ImportFailure.MALFORMED) }
                if (protected.integrityFailed) throw ImportException(ImportFailure.INTEGRITY)
                remainingUnits -= text.length
                pages += PdfRawPage(index + 1, text)
                progress(PdfProgress(index + 1, count))
            }
            return pages
        }
    }

    private interface Document : AutoCloseable {
        val pageCount: Int
        fun pageText(index: Int, remainingUnits: Int): String
    }

    @SuppressLint("NewApi")
    private fun open(descriptor: ParcelFileDescriptor, mode: PdfSupport): Document = when (mode) {
        PdfSupport.PLATFORM -> object : Document {
            val renderer = PdfRenderer(descriptor)
            override val pageCount get() = renderer.pageCount
            override fun pageText(index: Int, remainingUnits: Int) = renderer.openPage(index).use { page ->
                joinWithinLimit(page.textContents.asSequence().map { it.text }, remainingUnits)
            }
            override fun close() = renderer.close()
        }
        PdfSupport.PLATFORM_EXTENSION -> object : Document {
            val renderer = PdfRendererPreV(descriptor)
            override val pageCount get() = renderer.pageCount
            override fun pageText(index: Int, remainingUnits: Int) = renderer.openPage(index).use { page ->
                joinWithinLimit(page.textContents.asSequence().map { it.text }, remainingUnits)
            }
            override fun close() = renderer.close()
        }
        PdfSupport.UNSUPPORTED -> throw ImportException(ImportFailure.UNSUPPORTED_VERSION)
    }

    private fun joinWithinLimit(parts: Sequence<String>, limit: Int): String = buildString {
        for ((index, part) in parts.withIndex()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val separator = if (index == 0) 0 else 1
            if (part.length > limit - length - separator) throw ImportException(ImportFailure.TEXT_LIMIT)
            if (separator != 0) append('\n')
            append(part)
        }
    }

    companion object {
        fun deviceSupport(): PdfSupport = when {
            Build.VERSION.SDK_INT >= 35 -> PdfSupport.PLATFORM
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13 -> PdfSupport.PLATFORM_EXTENSION
            else -> PdfSupport.UNSUPPORTED
        }
    }
}
