package dev.edgecompanion.ui.sources.viewmodel

import androidx.lifecycle.viewModelScope
import dev.edgecompanion.core.sources.data.ImportStatus
import dev.edgecompanion.core.sources.data.SourceImports
import dev.edgecompanion.core.sources.data.SourceLibrary
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.core.sources.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SourcesPdfViewModelTest {
    private val pdf = SourceSummary(9, "Synthetic PDF", SourceKind.PDF, 0, 4, 100)

    private class Library(val item: SourceSummary) : SourceLibrary {
        override val sourceChanges = MutableStateFlow(0L)
        var lists = 0
        override suspend fun listSources(query: String, after: Long): SourcePage { lists++; return SourcePage(listOf(item), null) }
        override suspend fun sourceText(id: Long, after: Long) = SourceTextPage(listOf(SourceText(1, 0, 5, "alpha"), SourceText(2, 7, 12, "gamma")), null)
        override suspend fun addTextSource(title: String, text: String) = item
        override suspend fun addUtf8Source(title: String, bytes: ByteArray) = item
        override suspend fun renameSource(id: Long, title: String) = Unit
        override suspend fun deleteSource(id: Long) = true
    }

    private class Imports(private val scope: CoroutineScope) : SourceImports {
        override val status = MutableStateFlow<ImportStatus?>(null)
        override val importChanges = MutableStateFlow(0L)
        var support = PdfSupport.PLATFORM
        var accept = true
        var reconciles = 0
        private var nextJob = 0
        private var intake: Job? = null
        val started = mutableListOf<String>()
        override fun pdfSupport() = support
        override fun importPdf(title: String, open: suspend () -> DocumentInput): String? {
            if (!accept || status.value?.stage?.terminal == false) return null
            val current = ImportStatus("job-${++nextJob}", title, ImportStage.IMPORTING)
            status.value = current
            intake = scope.launch {
                if (support == PdfSupport.UNSUPPORTED) {
                    status.value = current.copy(stage = ImportStage.FAILED, failure = ImportFailure.UNSUPPORTED_VERSION)
                    return@launch
                }
                try {
                    open().close()
                    started += title
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { status.value = current.copy(stage = ImportStage.FAILED, failure = ImportFailure.PROVIDER) }
            }
            return current.jobId
        }
        override fun cancel() { intake?.cancel(); status.value = status.value?.copy(stage = ImportStage.CANCELLED) }
        override fun dismiss() { status.value = status.value?.takeIf { !it.stage.terminal } }
        override suspend fun reconcile(): Boolean { reconciles++; return true }
        override suspend fun documentInfo(sourceId: Long) =
            SourceDocumentInfo(sourceId, 4, 100, 3, listOf(2), PdfLimits.NORMALIZATION, "synthetic-pdf-v1")
        override suspend fun pageLabels(revisionId: Long, offsets: List<Long>) = offsets.map { if (it == 0L) 1 else 3 }
    }

    private object Input : DocumentInput {
        override val declaredBytes: Long? = null
        override fun read(buffer: ByteArray) = -1
        override fun close() = Unit
    }

    private fun run(block: suspend TestScope.(Library, Imports, SourcesViewModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val library = Library(pdf); val imports = Imports(backgroundScope)
        val model = SourcesViewModel(library, imports, fallbackPdfTitle = { "Synthetic localized PDF title" })
        try { runCurrent(); block(library, imports, model) }
        finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun openingSourcesReconcilesInterruptedImports() = run { _, imports, _ -> assertEquals(1, imports.reconciles) }

    @Test fun progressCancelAndTypedFailuresAreExposed() = run { library, imports, model ->
        model.importPdf("Report") { Input }; runCurrent()
        assertEquals(listOf("Report"), imports.started)
        imports.status.value = imports.status.value!!.copy(stage = ImportStage.EXTRACTING, pagesDone = 2, pageCount = 5); runCurrent()
        assertEquals(2, model.state.value.pdfImport!!.pagesDone)
        model.cancelPdfImport(); runCurrent()
        assertEquals(ImportStage.CANCELLED, model.state.value.pdfImport!!.stage)
        imports.status.value = imports.status.value!!.copy(stage = ImportStage.FAILED, failure = ImportFailure.PASSWORD_PROTECTED); runCurrent()
        assertFalse(model.state.value.pdfRetryAvailable)
        imports.status.value = imports.status.value!!.copy(failure = ImportFailure.QUOTA); runCurrent()
        assertTrue(model.state.value.pdfRetryAvailable)
        model.retryPdfImport(); runCurrent()
        assertEquals(listOf("Report", "Report"), imports.started)
        val before = library.lists
        library.sourceChanges.value++; runCurrent()
        assertTrue(library.lists > before)
        imports.status.value = imports.status.value!!.copy(stage = ImportStage.KEYWORD_READY); runCurrent()
        model.dismissPdfImport(); runCurrent()
        assertNull(model.state.value.pdfImport)
    }

    @Test fun unsupportedVersionAndBusyAreTypedWithoutStartingAJob() = run { _, imports, model ->
        imports.support = PdfSupport.UNSUPPORTED
        assertFalse(model.pdfAvailable)
        model.importPdf("Old device") { Input }; runCurrent()
        assertEquals(ImportFailure.UNSUPPORTED_VERSION, model.state.value.pdfImport!!.failure)
        assertTrue(imports.started.isEmpty())
        imports.support = PdfSupport.PLATFORM; imports.accept = false
        assertTrue(model.pdfAvailable)
        model.importPdf("Second") { Input }; runCurrent()
        assertEquals(SourceError.BUSY, model.state.value.importError)
        // While a job runs, another pick keeps the active panel (and its Cancel) visible.
        imports.accept = true
        model.importPdf("Active") { Input }; runCurrent()
        imports.status.value = imports.status.value!!.copy(stage = ImportStage.EXTRACTING); runCurrent()
        model.importPdf("Third") { Input }; runCurrent()
        assertEquals("Active", model.state.value.pdfImport!!.title)
        assertEquals(listOf("Active"), imports.started)
        imports.status.value = null; runCurrent()
        model.importPdf("Provider") { throw IllegalStateException("synthetic provider failure") }; runCurrent()
        assertEquals(ImportFailure.PROVIDER, model.state.value.pdfImport!!.failure)
        assertTrue(model.state.value.pdfRetryAvailable)
    }

    @Test fun pdfPickerCapabilityAndMissingDisplayNameUseLocalizedFallback() = run { library, imports, model ->
        val textOnly = SourcesViewModel(library)
        try { assertFalse(textOnly.pdfAvailable) } finally { textOnly.viewModelScope.cancel() }
        imports.support = PdfSupport.PLATFORM_EXTENSION
        assertTrue(model.pdfAvailable)
        model.importPdf("  .Pdf  ") { Input }
        runCurrent()
        assertEquals(listOf("Synthetic localized PDF title"), imports.started)
    }

    @Test fun rapidSecondPickPreservesTheActivePanelAndFirstRetryClosureAcrossHosts() = run { library, imports, model ->
        val otherHost = SourcesViewModel(library, imports)
        val unblock = CompletableDeferred<Unit>()
        var firstOpens = 0
        var secondOpens = 0
        try {
            model.importPdf("First") {
                firstOpens++
                unblock.await()
                throw IllegalStateException("synthetic provider failure")
            }
            val original = imports.status.value!!.jobId
            otherHost.importPdf("Second") { secondOpens++; Input }
            model.importPdf("Third") { secondOpens++; Input }
            assertEquals(SourceError.BUSY, otherHost.state.value.importError)
            assertEquals(SourceError.BUSY, model.state.value.importError)
            runCurrent()
            assertEquals(original, otherHost.state.value.pdfImport!!.jobId)
            assertEquals("First", model.state.value.pdfImport!!.title)
            assertEquals(1, firstOpens)
            assertEquals(0, secondOpens)
            unblock.complete(Unit)
            runCurrent()
            assertTrue(model.state.value.pdfRetryAvailable)
            assertFalse(otherHost.state.value.pdfRetryAvailable)
            otherHost.retryPdfImport()
            model.retryPdfImport()
            runCurrent()
            assertEquals(2, firstOpens)
            assertEquals(0, secondOpens)
        } finally { otherHost.viewModelScope.cancel() }
    }

    @Test fun pdfDetailCarriesPageLabelsAndNoTextPages() = run { _, _, model ->
        model.inspect(pdf); runCurrent()
        val detail = model.state.value.detail!!
        assertEquals(listOf(2), detail.document!!.noTextPages)
        assertEquals(mapOf(1L to 1, 2L to 3), detail.pages)
    }
}
