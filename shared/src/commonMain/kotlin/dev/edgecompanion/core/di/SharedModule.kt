package dev.edgecompanion.core.di

import dev.edgecompanion.core.storage.database.SessionDatabase

import dev.edgecompanion.core.time.Clock

import dev.edgecompanion.core.conversation.data.ConversationStore
import dev.edgecompanion.core.conversation.data.SqlConversationStore
import dev.edgecompanion.core.conversation.session.ConversationController
import dev.edgecompanion.core.conversation.session.ConversationSession
import dev.edgecompanion.core.inference.ChatContextProfile
import dev.edgecompanion.core.inference.ChatRuntime
import dev.edgecompanion.core.sources.data.SourcesRepository
import dev.edgecompanion.core.memory.data.MemoryRepository

import dev.edgecompanion.core.*
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.dsl.onClose

val SessionDispatcher = named("sessionDispatcher")

fun sharedModule() = module {
    single { SessionDatabase(get()) }
    single { get<SessionDatabase>().database }
    single<ConversationStore> { SqlConversationStore(get()) }
    single { ConversationController(get(), get<Clock>()::now) }
    single { SourcesRepository(get(), get(), get<Clock>()::now) }
    single { MemoryRepository(get(), get<Clock>()::now) }
    single {
        val storage = get<SessionDatabase>()
        ConversationSession(get<CoroutineDispatcher>(SessionDispatcher),
            controllerProvider = { get<ConversationController>() },
            closeStorage = storage::close, attachmentFiles = getOrNull(), chatRuntime = getOrNull<ChatRuntime>(),
            sourcesProvider = { get<SourcesRepository>() },
            memoryProvider = { get<MemoryRepository>() },
            chatProfile = getOrNull<ChatContextProfile>() ?: ChatContextProfile.STANDARD)
    } onClose { it?.stop() }
}
