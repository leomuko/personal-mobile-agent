package dev.edgecompanion.app.di

import dev.edgecompanion.app.R
import dev.edgecompanion.app.appearance.AndroidAppearanceStore
import dev.edgecompanion.core.appearance.AppearancePreferences
import dev.edgecompanion.core.appearance.AppearanceStore
import dev.edgecompanion.app.overlay.PresenceCoordinator

import dev.edgecompanion.core.conversation.session.ConversationSession
import dev.edgecompanion.core.di.SessionDispatcher
import dev.edgecompanion.core.sources.data.SourceImports
import dev.edgecompanion.core.sources.storage.IngestionAccess
import dev.edgecompanion.core.sources.storage.IngestionStore
import dev.edgecompanion.core.sources.storage.PdfImportCoordinator
import dev.edgecompanion.core.sources.storage.androidPdfImports
import dev.edgecompanion.ui.conversation.viewmodel.ConversationViewModel
import dev.edgecompanion.ui.sources.viewmodel.SourcesViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.koin.dsl.onClose
import org.koin.android.ext.koin.androidContext

internal fun appModule() = module {
    single { AndroidAppearanceStore(androidContext()) }
    single<AppearanceStore> { get<AndroidAppearanceStore>() }
    single { AppearancePreferences(get(), Dispatchers.Default) } onClose { it?.close() }
    single { dev.edgecompanion.app.capture.audio.AudioCaptureGate() }
    single<CoroutineDispatcher>(SessionDispatcher) { Dispatchers.IO.limitedParallelism(1) }
    single { PresenceCoordinator() }
    viewModel { ConversationViewModel(get()) }
    single<SourceImports> {
        val session = get<ConversationSession>()
        androidPdfImports(androidContext(), access = object : IngestionAccess {
            override suspend fun <T> run(block: (IngestionStore) -> T): T = session.withIngestionStore(block)
        })
    } onClose { (it as? PdfImportCoordinator)?.close() }
    viewModel {
        val context = androidContext()
        SourcesViewModel(
            get<ConversationSession>(),
            get<SourceImports>(),
            fallbackPdfTitle = { context.getString(R.string.imported_pdf_source) },
        )
    }
    viewModel { dev.edgecompanion.ui.memory.viewmodel.MemoryViewModel(get<dev.edgecompanion.core.conversation.session.ConversationSession>()) }
}
