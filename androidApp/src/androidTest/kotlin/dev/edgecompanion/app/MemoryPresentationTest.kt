package dev.edgecompanion.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewModelScope
import dev.edgecompanion.core.attachments.model.Attachment
import dev.edgecompanion.core.conversation.model.ConversationState
import dev.edgecompanion.core.conversation.model.LinkedChatTurn
import dev.edgecompanion.core.conversation.model.Message
import dev.edgecompanion.core.conversation.model.MessageRole
import dev.edgecompanion.core.memory.data.MemoryLibrary
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.ui.app.CompanionScreen
import dev.edgecompanion.ui.designsystem.theme.CompanionTheme
import dev.edgecompanion.ui.memory.screen.MemoryMessageReview
import dev.edgecompanion.ui.memory.screen.MemoryRoute
import dev.edgecompanion.ui.memory.viewmodel.MemoryEditor
import dev.edgecompanion.ui.memory.viewmodel.MemoryViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Memory screen states with a synthetic in-memory library (no device storage). */
class MemoryPresentationTest {
    @get:Rule val compose = createComposeRule()

    private class Library : MemoryLibrary {
        override val memoryChanges = MutableStateFlow(0L)
        val items = mutableListOf<MemoryItem>()
        val writes = mutableListOf<String>()
        override suspend fun listMemories(query: String, before: Long?) =
            MemoryPage(items.filter { query.isBlank() || it.text.contains(query) }, null)
        override suspend fun memoryDetail(id: Long): MemoryDetail {
            val item = items.firstOrNull { it.id == id } ?: throw MemoryException(MemoryError.MISSING)
            return MemoryDetail(item, listOf(MemoryRevisionInfo(item.revision, true, item.origin, item.originMessageId, 1, null)),
                item.originMessageId?.let { link != null }, link?.takeIf { it.memoryId == id })
        }
        var link: MemoryLinkedChat? = null
        override suspend fun removeLinkedChat(link: MemoryLinkedChat, forgetMemory: Boolean) {
            writes += "removeChat:${link.originMessageId}:$forgetMemory"
            this.link = null
            if (forgetMemory) items.removeAll { it.id == link.memoryId }
            memoryChanges.value++
        }
        override suspend fun remember(text: String, originMessageId: Long?): MemoryItem {
            writes += "remember:$text:$originMessageId"
            return MemoryItem(items.size + 1L, 1, text, if (originMessageId == null) MemoryOrigin.USER_ENTRY else MemoryOrigin.ASSISTANT_MESSAGE,
                originMessageId, 1, 1).also { items += it; memoryChanges.value++ }
        }
        override suspend fun correctMemory(id: Long, revision: Long, text: String): MemoryItem {
            writes += "correct:$id:$revision:$text"
            val updated = items.single { it.id == id }.copy(revision = revision + 1, text = text, origin = MemoryOrigin.CORRECTION)
            items.replaceAll { if (it.id == id) updated else it }; memoryChanges.value++
            return updated
        }
        override suspend fun forgetMemory(id: Long, revision: Long) {
            writes += "forget:$id:$revision"; items.removeAll { it.id == id }; memoryChanges.value++
        }
    }

    @Test fun emptyAddInspectCorrectAndForgetWithContextResetConfirmation() {
        val library = Library(); val model = MemoryViewModel(library)
        try {
            compose.setContent { CompanionTheme { MemoryRoute(model) } }
            compose.onNodeWithTag("memory-empty").assertIsDisplayed()
            compose.onNodeWithText("No memories yet").assertIsDisplayed()
            compose.onNodeWithContentDescription("Add memory").performClick()
            compose.onNodeWithTag("memory-text").performTextInput("Synthetic tea is green")
            compose.onNodeWithTag("memory-save").performClick()
            compose.onNodeWithText("Synthetic tea is green").assertIsDisplayed()
            compose.onNodeWithText("Added by you").assertIsDisplayed()

            compose.onNodeWithText("Synthetic tea is green").performClick()
            compose.onNodeWithTag("memory-detail").assertIsDisplayed()
            compose.onNodeWithText("Stored on this device").assertIsDisplayed()
            compose.onNodeWithContentDescription("Correct memory").performClick()
            compose.onNodeWithText("The correction replaces the old fact", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("memory-text").performTextClearance()
            compose.onNodeWithTag("memory-text").performTextInput("Synthetic tea is black")
            compose.onNodeWithTag("memory-save").performClick()
            compose.onNodeWithText("Synthetic tea is black").assertIsDisplayed()
            compose.onNodeWithText("Revision 2").assertIsDisplayed()

            compose.onNodeWithContentDescription("Forget memory").performClick()
            compose.onNodeWithTag("memory-forget-dialog").assertIsDisplayed()
            compose.onNodeWithText("Visible chat is not erased", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            assertEquals(listOf("remember:Synthetic tea is green:null", "correct:1:1:Synthetic tea is black"), library.writes)
            compose.onNodeWithContentDescription("Forget memory").performClick()
            compose.onNodeWithTag("memory-forget-confirm").performClick()
            compose.onNodeWithTag("memory-empty").assertIsDisplayed()
            assertEquals("forget:1:2", library.writes.last())
        } finally { compose.runOnIdle { model.viewModelScope.cancel() } }
    }

    /** B-F11: linked chat removal is separate, optional and confirmed with exactly what will be deleted. */
    @Test fun linkedChatRemovalIsOptionalAndConfirmsExactlyWhatIsDeleted() {
        val library = Library(); val model = MemoryViewModel(library)
        library.items += MemoryItem(1, 1, "Synthetic locker is on floor three", MemoryOrigin.USER_MESSAGE, 5, 1, 1)
        library.link = MemoryLinkedChat(1, 1, 5, LinkedChatTurn(5, listOf(Message(5, "Synthetic question about the locker", 1),
            Message(6, "Synthetic reply about the locker", 2, MessageRole.ASSISTANT, 5)),
            listOf(Attachment("f", "synthetic-floor-plan.txt", "text/plain"))))
        try {
            compose.setContent { CompanionTheme { MemoryRoute(model) } }
            compose.onNodeWithText("Synthetic locker is on floor three").performClick()
            compose.onNodeWithTag("memory-remove-linked-chat").performClick()
            compose.onNodeWithTag("memory-remove-chat-dialog").assertIsDisplayed()
            compose.onNodeWithText("Synthetic question about the locker").assertIsDisplayed()
            compose.onNodeWithText("Synthetic reply about the locker").assertIsDisplayed()
            compose.onNodeWithText("synthetic-floor-plan.txt").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            assertTrue(library.writes.isEmpty())

            compose.onNodeWithContentDescription("Forget memory").performClick()
            compose.onNodeWithTag("memory-forget-also-remove-chat").assertIsOff()
            compose.onNodeWithText("Synthetic reply about the locker").assertDoesNotExist()
            compose.onNodeWithTag("memory-forget-also-remove-chat").performClick()
            compose.onNodeWithTag("memory-forget-also-remove-chat").assertIsOn()
            compose.onNodeWithText("Synthetic reply about the locker").assertIsDisplayed()
            compose.onNodeWithTag("memory-forget-confirm").performClick()
            compose.onNodeWithTag("memory-empty").assertIsDisplayed()
            assertEquals(listOf("removeChat:5:true"), library.writes)
        } finally { compose.runOnIdle { model.viewModelScope.cancel() } }
    }

    /** User decision 2026-12-02: no per-message icon; long-press menu plus a TalkBack custom action, in both hosts. */
    @Test fun rememberLivesInTheMessageLongPressMenuAndAnAccessibilityActionInBothHosts() {
        val library = Library(); val model = MemoryViewModel(library)
        val drawer = mutableStateOf(true)
        val messages = listOf(Message(3, "Synthetic user says tea is green", 1),
            Message(4, "Synthetic assistant says you like jazz", 2, MessageRole.ASSISTANT, turnId = 3))
        try {
            compose.setContent { CompanionTheme {
                CompanionScreen(ConversationState(ready = true, messages = messages), drawer.value, false, "Synthetic", {}, {}, {}, {}, {}, {}, {}, {},
                    onRememberMessage = model::reviewMessage)
                MemoryMessageReview(model)
            } }
            for (host in listOf(true, false)) {
                compose.runOnIdle { drawer.value = host; model.dismissEditor() }
                // No per-message Remember icon or button remains.
                compose.onAllNodesWithContentDescription("Remember this").assertCountEquals(0)
                compose.onNodeWithTag("remember-4").assertDoesNotExist()
                // Long-press opens the menu; choosing Remember this opens only the review.
                compose.onNodeWithTag("message-ASSISTANT-4").performTouchInput { longClick() }
                compose.onNodeWithTag("message-menu-4").assertIsDisplayed()
                compose.onNodeWithTag("remember-4").assertTextEquals("Remember this").performClick()
                compose.onNodeWithText("Remember from this message?").assertIsDisplayed()
                compose.onNodeWithText("This text was written by the assistant", substring = true).assertIsDisplayed()
                compose.onNodeWithText("Cancel").performClick()
                compose.onNodeWithTag("memory-editor").assertDoesNotExist()
                // TalkBack: the message node reads its text and exposes Remember this without a long-press.
                val user = compose.onNodeWithTag("message-USER-3")
                user.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
                    .assertTextContains("Synthetic user says tea is green")
                val action = user.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
                assertEquals("Remember this", action.label)
                compose.runOnIdle { assertTrue(action.action()) }
                compose.onNodeWithText("Review the text from your message", substring = true).assertIsDisplayed()
                assertEquals(MemoryEditor.FromMessage(3, MessageRole.USER), model.state.value.editor)
            }
            assertTrue("reviews never save on their own", library.writes.isEmpty())
        } finally { compose.runOnIdle { model.viewModelScope.cancel() } }
    }

    @Test fun rememberFromAnAssistantMessageIsAReviewedEdit() {
        val library = Library(); val model = MemoryViewModel(library)
        try {
            compose.setContent { CompanionTheme { MemoryMessageReview(model) } }
            val limit = MemoryLimits.TEXT_UTF8_BYTES
            val oversized = "é".repeat(limit / 2 + 1)
            compose.runOnIdle { model.reviewMessage(Message(7, oversized, 1, MessageRole.ASSISTANT)) }
            compose.onNodeWithText("Remember from this message?").assertIsDisplayed()
            compose.onNodeWithText("This text was written by the assistant", substring = true).assertIsDisplayed()
            compose.onNodeWithText("${oversized.encodeToByteArray().size} of $limit UTF-8 bytes used",
                useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("memory-save").assertIsNotEnabled()
            assertTrue(library.writes.isEmpty())
            compose.onNodeWithTag("memory-text").performTextClearance()
            compose.onNodeWithTag("memory-text").performTextInput("Synthetic I like jazz")
            compose.onNodeWithTag("memory-save").performClick()
            compose.onNodeWithTag("memory-editor").assertDoesNotExist()
            assertEquals(listOf("remember:Synthetic I like jazz:7"), library.writes)
        } finally { compose.runOnIdle { model.viewModelScope.cancel() } }
    }
}
