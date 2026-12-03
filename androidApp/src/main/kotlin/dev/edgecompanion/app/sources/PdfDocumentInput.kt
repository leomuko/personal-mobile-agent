package dev.edgecompanion.app.sources

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.edgecompanion.core.sources.storage.DocumentInput
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * Streams a whole provider document. Provider metadata is a claim, so the stream must not be
 * capped at the reported size. Protected storage enforces the actual bytes. close() is idempotent and may be
 * called from another thread to unblock a stalled provider read.
 */
internal class PdfDocumentInput private constructor(
    descriptor: ParcelFileDescriptor,
    override val declaredBytes: Long?,
) : DocumentInput {
    private val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    private val closed = AtomicBoolean()

    override fun read(buffer: ByteArray): Int {
        if (closed.get()) throw java.io.IOException("closed")
        return stream.read(buffer)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stream.close()
    }

    companion object {
        const val MIME_TYPE = "application/pdf"

        /** The provider owns any pipe. The caller owns the returned read end. */
        suspend fun open(resolver: ContentResolver, uri: Uri): PdfDocumentInput {
            val signal = CancellationSignal()
            val published = AtomicReference<PdfDocumentInput?>()
            try {
                return coroutineScope {
                    val finished = AtomicBoolean()
                    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { if (!finished.get()) signal.cancel() }
                    }
                    try {
                        runInterruptible(Dispatchers.IO) {
                            val declared = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null, signal)?.use { cursor ->
                                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it >= 0 } else null
                            }
                            val descriptor = resolver.openFileDescriptor(uri, "r", signal) ?: throw java.io.IOException("no descriptor")
                            try {
                                PdfDocumentInput(descriptor, declared ?: descriptor.statSize.takeIf { it >= 0 }).also(published::set)
                            } catch (failure: Throwable) {
                                runCatching { descriptor.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                                throw failure
                            }
                        }.also { finished.set(true) }
                    } finally {
                        watcher.cancel()
                    }
                }
            } catch (failure: Throwable) {
                // Cancellation can discard a fully opened handle during either dispatcher handoff.
                runCatching { published.getAndSet(null)?.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()

        fun isPdf(resolver: ContentResolver, uri: Uri, name: String?): Boolean =
            name?.endsWith(".pdf", ignoreCase = true) == true || resolver.getType(uri) == MIME_TYPE
    }
}
