package dev.edgecompanion.core.sources.storage

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The library's protected document store, opened on first use (Keystore/keyset I/O never runs while
 * the DI graph is built). Same `sources-v1` no-backup directory that the library footprint measures.
 */
class ProtectedLibraryFiles(context: Context) {
    private val app = context.applicationContext
    private val capacity = AndroidLibraryCapacity(app)
    private val lock = Mutex()
    private var files: ProtectedDocumentFiles? = null

    suspend fun get(): ProtectedDocumentFiles = lock.withLock {
        files ?: withContext(Dispatchers.IO) {
            TinkDocumentFiles(File(app.noBackupFilesDir, NAMESPACE), DocumentKeyVault(app, NAMESPACE).streamingAead(),
                requireGrowthRoom = { remaining ->
                    val indexedText = ImportQuota.INDEXED_TEXT_UTF8_BYTES * ImportQuota.TEXT_DB_FACTOR
                    if (!ImportQuota.hasGrowthRoom(capacity.measure(), indexedText, remaining))
                        throw DocumentException(DocumentError.QUOTA)
                })
        }.also { files = it }
    }

    companion object { const val NAMESPACE = "sources-v1" }
}

/** Process-lifetime PDF import owner for the app graph. */
fun androidPdfImports(context: Context, access: IngestionAccess,
    now: () -> Long = System::currentTimeMillis): PdfImportCoordinator {
    val files = ProtectedLibraryFiles(context)
    return PdfImportCoordinator(access, files::get, AndroidPdfTextExtractor(context.applicationContext, files::get),
        now, { UUID.randomUUID().toString() }, Dispatchers.IO)
}
