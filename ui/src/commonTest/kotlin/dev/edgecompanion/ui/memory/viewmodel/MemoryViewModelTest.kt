package dev.edgecompanion.ui.memory.viewmodel

import androidx.lifecycle.viewModelScope
import dev.edgecompanion.core.attachments.model.Attachment
import dev.edgecompanion.core.conversation.model.LinkedChatTurn
import dev.edgecompanion.core.conversation.model.Message
import dev.edgecompanion.core.conversation.model.MessageRole
import dev.edgecompanion.core.memory.data.MemoryLibrary
import dev.edgecompanion.core.memory.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryViewModelTest {
    private class Library : MemoryLibrary {
        override val memoryChanges = MutableStateFlow(0L)
        val items = mutableListOf<MemoryItem>()
        var failure: MemoryError? = null
        var gate: CompletableDeferred<Unit>? = null
        val writes = mutableListOf<String>()
        override suspend fun listMemories(query: String, before: Long?) =
            MemoryPage(items.filter { query.isBlank() || it.text.contains(query) }, null)
        override suspend fun memoryDetail(id: Long): MemoryDetail {
            val item = items.firstOrNull { it.id == id } ?: throw MemoryException(MemoryError.MISSING)
            return MemoryDetail(item, listOf(MemoryRevisionInfo(item.revision, true, item.origin, item.originMessageId, 1, null)),
                item.originMessageId?.let { link != null }, link?.takeIf { it.memoryId == id && it.revision == item.revision })
        }
        var link: MemoryLinkedChat? = null
        private suspend fun write(label: String) { writes += label; gate?.await(); failure?.let { throw MemoryException(it) } }
        override suspend fun remember(text: String, originMessageId: Long?): MemoryItem {
            write("remember:$text:$originMessageId")
            return MemoryItem(items.size + 1L, 1, text, MemoryOrigin.USER_ENTRY, originMessageId, 1, 1).also { items += it; memoryChanges.value++ }
        }
        override suspend fun correctMemory(id: Long, revision: Long, text: String): MemoryItem {
            write("correct:$id:$revision:$text")
            val updated = items.single { it.id == id }.copy(revision = revision + 1, text = text,
                origin = MemoryOrigin.CORRECTION, originMessageId = null)
            items.replaceAll { if (it.id == id) updated else it }; memoryChanges.value++
            return updated
        }
        override suspend fun forgetMemory(id: Long, revision: Long) {
            write("forget:$id:$revision"); items.removeAll { it.id == id }; memoryChanges.value++
        }
        override suspend fun removeLinkedChat(link: MemoryLinkedChat, forgetMemory: Boolean) {
            write("removeChat:${link.originMessageId}:$forgetMemory")
            if (this.link != link) throw MemoryException(MemoryError.LINK_CHANGED)
            this.link = null
            if (forgetMemory) items.removeAll { it.id == link.memoryId }
            memoryChanges.value++
        }
    }
    private fun run(block: suspend TestScope.(Library, MemoryViewModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val library = Library(); val model = MemoryViewModel(library)
        try { block(library, model) }
        finally { library.gate?.complete(Unit); model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun emptyThenAddShowsTheNewMemory() = run { library, model ->
        runCurrent()
        assertTrue(model.state.value.page.items.isEmpty()); assertFalse(model.state.value.loading)
        model.add(); model.editText("Synthetic tea without sugar"); model.save(); runCurrent()
        assertEquals(listOf("remember:Synthetic tea without sugar:null"), library.writes)
        assertNull(model.state.value.editor)
        assertEquals(listOf("Synthetic tea without sugar"), model.state.value.page.items.map { it.text })
    }

    @Test fun rememberFromMessageOpensAReviewAndOnlySavesOnConfirm() = run { library, model ->
        runCurrent()
        model.reviewMessage(Message(9, "Synthetic assistant claim", 1, MessageRole.ASSISTANT))
        assertEquals(MemoryEditor.FromMessage(9, MessageRole.ASSISTANT), model.state.value.editor)
        assertEquals("Synthetic assistant claim", model.state.value.editorText)
        assertTrue(library.writes.isEmpty())
        model.dismissEditor()
        assertTrue(library.writes.isEmpty())
        model.reviewMessage(Message(9, "Synthetic assistant claim", 1, MessageRole.ASSISTANT))
        model.editText("Synthetic edited fact"); model.save(); runCurrent()
        assertEquals(listOf("remember:Synthetic edited fact:9"), library.writes)
        model.reviewMessage(Message(10, "  ", 1)); assertNull(model.state.value.editor)
    }

    @Test fun failedSaveKeepsTheEditorAndDoesNotDoubleSubmit() = run { library, model ->
        runCurrent(); model.add(); model.editText("x")
        library.gate = CompletableDeferred(); library.failure = MemoryError.LIMIT
        model.save(); model.save(); runCurrent()
        assertEquals(1, library.writes.size); assertTrue(model.state.value.writing)
        library.gate!!.complete(Unit); runCurrent()
        assertEquals(MemoryEditor.Add, model.state.value.editor)
        assertEquals(MemoryError.LIMIT, model.state.value.editorError)
        assertFalse(model.state.value.writing)
    }

    @Test fun oversizedRememberDraftStaysIntactAndCountsNormalizedUtf8BeforeSaving() = run { library, model ->
        runCurrent()
        val longReply = "Synthetic detail ".repeat(MemoryLimits.TEXT_UTF8_BYTES)
        model.reviewMessage(Message(9, longReply, 1, MessageRole.ASSISTANT))
        assertEquals(longReply, model.state.value.editorText)
        model.editText(longReply + "edited")
        assertEquals(longReply + "edited", model.state.value.editorText)
        assertNull(model.state.value.editorTextBytes)
        model.save(); runCurrent()
        assertEquals(MemoryError.LIMIT, model.state.value.editorError)
        assertTrue(library.writes.isEmpty())

        val budget = MemoryLimits.TEXT_UTF8_BYTES
        val exact = "é".repeat((budget - 2) / 2) + "x".repeat((budget - 2) % 2) + "\u2028  x"
        model.editText(exact + "x")
        assertEquals(budget + 1, model.state.value.editorTextBytes)
        model.save(); runCurrent()
        assertTrue(library.writes.isEmpty())
        model.editText(exact)
        assertEquals(budget, model.state.value.editorTextBytes)
        model.save(); runCurrent()
        assertEquals(listOf("remember:$exact:9"), library.writes)
    }

    @Test fun correctAndForgetUseTheInspectedRevisionAndForgetNeedsConfirmation() = run { library, model ->
        library.items += MemoryItem(1, 3, "Synthetic old value", MemoryOrigin.USER_ENTRY, null, 1, 1)
        runCurrent()
        model.inspect(library.items.single()); runCurrent()
        val selected = model.state.value.selected!!.memory
        model.correct(selected)
        assertEquals(MemoryEditor.Correct(1, 3), model.state.value.editor)
        model.editText("Synthetic new value"); model.save(); runCurrent()
        assertEquals("correct:1:3:Synthetic new value", library.writes.last())
        assertEquals(4, model.state.value.selected!!.memory.revision)
        model.requestForget(model.state.value.selected!!.memory)
        assertEquals("Synthetic new value", model.state.value.forgetting!!.text)
        model.dismissForget(); assertEquals(1, library.writes.size)
        model.requestForget(model.state.value.selected!!.memory); model.confirmForget(); runCurrent()
        assertEquals("forget:1:4", library.writes.last())
        assertNull(model.state.value.selected)
        assertTrue(model.state.value.page.items.isEmpty())
    }

    @Test fun staleCorrectionRebindsTheOpenEditorSoTheNextExplicitSaveCanSucceed() = run { library, model ->
        library.items += MemoryItem(1, 3, "Synthetic old value", MemoryOrigin.USER_ENTRY, null, 1, 1)
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.correct(model.state.value.selected!!.memory)
        model.editText("Synthetic my value")
        // Another window corrected the memory meanwhile.
        library.items[0] = library.items[0].copy(revision = 4, text = "Synthetic elsewhere value")
        library.failure = MemoryError.STALE
        model.save(); runCurrent()
        assertEquals(MemoryError.STALE, model.state.value.editorError)
        assertEquals(MemoryEditor.Correct(1, 4), model.state.value.editor)
        assertEquals("Synthetic my value", model.state.value.editorText)
        assertEquals("Synthetic elsewhere value", model.state.value.editorCurrentText)
        library.failure = null
        model.save(); runCurrent()
        assertEquals("correct:1:4:Synthetic my value", library.writes.last())
        assertNull(model.state.value.editor)
        assertNull(model.state.value.editorCurrentText)
    }

    @Test fun staleCorrectionOfAMemoryForgottenElsewhereClosesTheEditor() = run { library, model ->
        library.items += MemoryItem(1, 1, "Synthetic", MemoryOrigin.USER_ENTRY, null, 1, 1)
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.correct(model.state.value.selected!!.memory)
        library.items.clear(); library.failure = MemoryError.STALE
        model.save(); runCurrent()
        assertNull(model.state.value.editor)
        assertEquals(MemoryError.MISSING, model.state.value.error)
        assertNull(model.state.value.selected)
    }

    @Test fun searchAndAvailabilityErrorsKeepTheirOwnTypes() = run { library, model ->
        runCurrent(); model.add(); model.editText("x")
        for (error in listOf(MemoryError.UNAVAILABLE, MemoryError.BUSY, MemoryError.SEARCH_LIMIT)) {
            library.failure = error; model.save(); runCurrent()
            assertEquals(error, model.state.value.editorError)
        }
    }

    @Test fun durableChangeWithUncertainChatCleanupIsReportedAndListed() = run { library, model ->
        library.items += MemoryItem(1, 1, "Synthetic", MemoryOrigin.USER_ENTRY, null, 1, 1)
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        library.failure = MemoryError.CHAT_RESTART
        model.requestForget(library.items.single()); model.confirmForget(); runCurrent()
        assertEquals(MemoryError.CHAT_RESTART, model.state.value.error)
        assertNull(model.state.value.selected)
    }

    @Test fun detailOfAMemoryForgottenElsewhereClosesOnTheNextChange() = run { library, model ->
        library.items += MemoryItem(1, 1, "Synthetic", MemoryOrigin.USER_ENTRY, null, 1, 1)
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        assertNotNull(model.state.value.selected)
        library.items.clear(); library.memoryChanges.value++; runCurrent()
        assertNull(model.state.value.selected)
        assertNull(model.state.value.error)
    }

    private fun Library.linkedMemory(): MemoryLinkedChat {
        items += MemoryItem(1, 2, "Synthetic fact", MemoryOrigin.USER_MESSAGE, 5, 1, 1)
        return MemoryLinkedChat(1, 2, 5, LinkedChatTurn(5, listOf(Message(5, "Synthetic question", 1),
            Message(6, "Synthetic reply", 2, MessageRole.ASSISTANT, 5)), listOf(Attachment("f", "synthetic.txt", "text/plain"))))
            .also { link = it }
    }

    @Test fun forgetKeepsTheLinkedChatUnlessItsRemovalIsExplicitlyChosen() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        assertEquals(link, model.state.value.selected!!.linkedChat)
        model.requestForget(model.state.value.selected!!.memory)
        assertEquals(link, model.state.value.forgetLink)
        assertFalse(model.state.value.alsoRemoveLinkedChat)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("forget:1:2"), library.writes)
        assertEquals(link, library.link) // the chat turn is untouched
    }

    @Test fun choosingAlsoRemoveForgetsAndRemovesTheTurnInOneWrite() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestForget(model.state.value.selected!!.memory)
        model.alsoRemoveLinkedChat(true); assertTrue(model.state.value.alsoRemoveLinkedChat)
        model.dismissForget()
        assertNull(model.state.value.forgetting); assertFalse(model.state.value.alsoRemoveLinkedChat)
        model.requestForget(model.state.value.selected!!.memory)
        assertFalse(model.state.value.alsoRemoveLinkedChat) // never pre-selected
        model.alsoRemoveLinkedChat(true); model.alsoRemoveLinkedChat(false); model.alsoRemoveLinkedChat(true)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("removeChat:${link.originMessageId}:true"), library.writes)
        assertNull(model.state.value.selected)
        assertTrue(model.state.value.page.items.isEmpty())
    }

    @Test fun removingTheLinkedChatFromDetailNeedsConfirmationAndKeepsTheMemory() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestRemoveLinkedChat(link.copy(originMessageId = 99))
        assertNull(model.state.value.removingLink) // only the shown snapshot can be confirmed
        model.requestRemoveLinkedChat(link)
        assertEquals(link, model.state.value.removingLink)
        model.dismissRemoveLinkedChat()
        assertNull(model.state.value.removingLink); assertTrue(library.writes.isEmpty())
        model.requestRemoveLinkedChat(link); model.confirmRemoveLinkedChat(); runCurrent()
        assertEquals(listOf("removeChat:5:false"), library.writes)
        val detail = model.state.value.selected!!
        assertEquals("Synthetic fact", detail.memory.text)
        assertNull(detail.linkedChat)
        assertEquals(false, detail.originMessageVisible)
        assertNull(model.state.value.error)
    }

    @Test fun forgetFromTheListOffersNoLinkedChat() = run { library, model ->
        library.linkedMemory()
        runCurrent()
        model.requestForget(library.items.single())
        assertNull(model.state.value.forgetLink)
        model.alsoRemoveLinkedChat(true)
        assertFalse(model.state.value.alsoRemoveLinkedChat)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("forget:1:2"), library.writes)
    }

    @Test fun correctingAMemoryRemovesBothLinkedChatEntryPoints() = run { library, model ->
        val originalLink = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        assertEquals(originalLink, model.state.value.selected?.linkedChat)
        model.correct(model.state.value.selected!!.memory)
        model.editText("Synthetic corrected fact"); model.save(); runCurrent()

        val detail = assertNotNull(model.state.value.selected)
        assertEquals(MemoryOrigin.CORRECTION, detail.memory.origin)
        assertNull(detail.linkedChat)
        model.requestRemoveLinkedChat(originalLink)
        assertNull(model.state.value.removingLink)
        model.requestForget(detail.memory)
        assertNull(model.state.value.forgetLink)
        model.alsoRemoveLinkedChat(true)
        assertFalse(model.state.value.alsoRemoveLinkedChat)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("correct:1:2:Synthetic corrected fact", "forget:1:3"), library.writes)
        assertEquals(originalLink, library.link)
    }

    @Test fun aCorrectionElsewhereClosesTheOpenRemoveChatConfirmation() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestRemoveLinkedChat(link)
        assertEquals(link, model.state.value.removingLink)
        model.refresh(); runCurrent()
        assertEquals(link, model.state.value.removingLink)

        val corrected = library.correctMemory(link.memoryId, link.revision, "Synthetic corrected fact")
        runCurrent()
        assertEquals(corrected, model.state.value.selected?.memory)
        assertNull(model.state.value.removingLink)
        model.confirmRemoveLinkedChat(); runCurrent()
        assertEquals(listOf("correct:1:2:Synthetic corrected fact"), library.writes)
    }

    @Test fun aCorrectionElsewhereClosesTheOpenForgetConfirmation() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestForget(model.state.value.selected!!.memory)
        model.alsoRemoveLinkedChat(true)
        assertEquals(link, model.state.value.forgetLink)
        assertTrue(model.state.value.alsoRemoveLinkedChat)
        model.refresh(); runCurrent()
        assertTrue(model.state.value.alsoRemoveLinkedChat)

        val corrected = library.correctMemory(link.memoryId, link.revision, "Synthetic corrected fact")
        runCurrent()
        assertEquals(corrected, model.state.value.selected?.memory)
        assertNull(model.state.value.forgetting)
        assertNull(model.state.value.forgetLink)
        assertFalse(model.state.value.alsoRemoveLinkedChat)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("correct:1:2:Synthetic corrected fact"), library.writes)
    }

    @Test fun aCorrectionElsewhereClosesForgetForAnUnlinkedMemory() = run { library, model ->
        val memory = MemoryItem(1, 1, "Synthetic fact", MemoryOrigin.USER_ENTRY, null, 1, 1)
        library.items += memory
        runCurrent(); model.inspect(memory); runCurrent()
        model.requestForget(memory)
        assertEquals(memory, model.state.value.forgetting)
        assertNull(model.state.value.forgetLink)

        val corrected = library.correctMemory(memory.id, memory.revision, "Synthetic corrected fact")
        runCurrent()
        assertEquals(corrected, model.state.value.selected?.memory)
        assertNull(model.state.value.selected?.linkedChat)
        assertNull(model.state.value.forgetting)
        model.confirmForget(); runCurrent()
        assertEquals(listOf("correct:1:1:Synthetic corrected fact"), library.writes)
    }

    @Test fun changedTurnDetailsCloseBothConfirmationsWithoutARevisionChange() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestForget(model.state.value.selected!!.memory)
        model.alsoRemoveLinkedChat(true)
        val changed = link.copy(turn = link.turn.copy(attachments = emptyList()))
        library.link = changed
        library.memoryChanges.value++
        runCurrent()
        assertEquals(changed, model.state.value.selected?.linkedChat)
        assertNull(model.state.value.forgetting)
        assertNull(model.state.value.forgetLink)
        assertFalse(model.state.value.alsoRemoveLinkedChat)

        model.requestRemoveLinkedChat(changed)
        assertEquals(changed, model.state.value.removingLink)
        library.link = link
        library.memoryChanges.value++
        runCurrent()
        assertEquals(link, model.state.value.selected?.linkedChat)
        assertNull(model.state.value.removingLink)
        assertTrue(library.writes.isEmpty())
    }

    @Test fun aChangedLinkIsReportedAndTheCurrentTurnIsShown() = run { library, model ->
        val link = library.linkedMemory()
        runCurrent(); model.inspect(library.items.single()); runCurrent()
        model.requestRemoveLinkedChat(link)
        val changed = link.copy(turn = link.turn.copy(attachments = emptyList()))
        library.link = changed
        model.confirmRemoveLinkedChat(); runCurrent()
        assertEquals(MemoryError.LINK_CHANGED, model.state.value.error)
        assertEquals(changed, model.state.value.selected!!.linkedChat)
        assertEquals(changed, library.link)
    }
}
