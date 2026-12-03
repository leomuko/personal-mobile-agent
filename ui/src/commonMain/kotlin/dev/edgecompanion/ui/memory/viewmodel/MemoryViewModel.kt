package dev.edgecompanion.ui.memory.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.edgecompanion.core.conversation.model.Message
import dev.edgecompanion.core.conversation.model.MessageRole
import dev.edgecompanion.core.memory.data.MemoryLibrary
import dev.edgecompanion.core.memory.data.MemoryRules
import dev.edgecompanion.core.memory.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex

/** What the open editor will write; every write is an explicit, reviewed user action. */
sealed interface MemoryEditor {
    data object Add : MemoryEditor
    data class Correct(val id: Long, val revision: Long) : MemoryEditor
    data class FromMessage(val messageId: Long, val role: MessageRole) : MemoryEditor
}

data class MemoryState(
    val query: String = "", val page: MemoryPage = MemoryPage(emptyList(), null),
    val selected: MemoryDetail? = null, val loading: Boolean = true, val writing: Boolean = false,
    val error: MemoryError? = null, val canGoBack: Boolean = false,
    val editor: MemoryEditor? = null, val editorText: String = "", val editorError: MemoryError? = null,
    /** After a STALE correction: the version saved elsewhere, which the open editor is now bound to. */
    val editorCurrentText: String? = null,
    val forgetting: MemoryItem? = null,
    val forgetLink: MemoryLinkedChat? = null,
    val alsoRemoveLinkedChat: Boolean = false,
    val removingLink: MemoryLinkedChat? = null,
) {
    val editorTextBytes: Int? get() = MemoryRules.draftUtf8Bytes(editorText)
}

/** Host-scoped presentation; the session owns durable writes, context fencing and cross-host change signals. */
class MemoryViewModel(private val library: MemoryLibrary) : ViewModel() {
    private val mutable = MutableStateFlow(MemoryState())
    val state = mutable.asStateFlow()
    private var read: Job? = null
    private var sequence = 0L
    private val cursors = mutableListOf<Long?>(null)
    private val writeAdmission = Mutex()

    init { viewModelScope.launch { library.memoryChanges.collect { refresh() } } }

    fun query(text: String) {
        mutable.update { it.copy(query = text.take(MemoryLimits.QUERY_UTF16_UNITS), selected = null) }
        cursors.clear(); cursors += null; refresh()
    }
    fun next() { if (!state.value.loading && state.value.selected == null) state.value.page.next?.let { cursors += it; refresh() } }
    fun previous() { if (cursors.size > 1) { cursors.removeAt(cursors.lastIndex); refresh() } }
    fun inspect(item: MemoryItem) { refresh(inspect = item.id) }
    fun closeDetail() { mutable.update { it.copy(selected = null) }; refresh() }

    /** Re-reads the list, or the open detail; a memory that no longer exists closes its detail. */
    fun refresh(inspect: Long? = state.value.selected?.memory?.id, keepError: Boolean = false) {
        val id = ++sequence
        read?.cancel()
        val query = state.value.query
        val cursor = cursors.last()
        mutable.update { it.copy(loading = true, error = if (keepError) it.error else null, canGoBack = cursors.size > 1) }
        read = viewModelScope.launch {
            try {
                if (inspect != null) {
                    val detail = try { library.memoryDetail(inspect) }
                        catch (missing: MemoryException) { if (missing.error == MemoryError.MISSING) null else throw missing }
                    if (id != sequence) return@launch
                    mutable.update { current ->
                        val link = detail?.linkedChat
                        val closeForget = current.forgetting != null &&
                            (current.forgetting != detail?.memory || current.forgetLink != link)
                        current.copy(
                            selected = detail, loading = detail == null,
                            removingLink = current.removingLink?.takeIf { it == link },
                            forgetting = current.forgetting.takeUnless { closeForget },
                            forgetLink = current.forgetLink.takeUnless { closeForget },
                            alsoRemoveLinkedChat = current.alsoRemoveLinkedChat && !closeForget,
                        )
                    }
                    if (detail != null) return@launch
                }
                val page = library.listMemories(query, cursor)
                if (id == sequence) mutable.update { it.copy(page = page, loading = false) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (id == sequence) mutable.update { it.copy(loading = false, error = failure.memoryError()) } }
        }
    }

    fun add() = open(MemoryEditor.Add, "")
    fun correct(memory: MemoryItem) = open(MemoryEditor.Correct(memory.id, memory.revision), memory.text)
    /** "Remember this" never saves directly: it opens a review prefilled with the message text. */
    fun reviewMessage(message: Message) {
        if (message.text.isBlank()) return
        open(MemoryEditor.FromMessage(message.id, message.role), message.text)
    }
    private fun open(editor: MemoryEditor, text: String) {
        if (state.value.writing) return
        mutable.update { it.copy(editor = editor, editorText = text, editorError = null, editorCurrentText = null) }
    }
    fun editText(value: String) { mutable.update { it.copy(editorText = value, editorError = null) } }
    fun dismissEditor() { if (!state.value.writing) mutable.update { it.copy(editor = null, editorText = "", editorError = null, editorCurrentText = null) } }
    fun save() {
        val snapshot = state.value
        val editor = snapshot.editor ?: return
        val bytes = snapshot.editorTextBytes
        if (bytes == null || bytes > MemoryLimits.TEXT_UTF8_BYTES) {
            mutable.update { it.copy(editorError = MemoryError.LIMIT) }
            return
        }
        if (bytes == 0) return
        write(onError = { error ->
            mutable.update { it.copy(editorError = error) }
            if (error == MemoryError.STALE && editor is MemoryEditor.Correct) rebindStale(editor)
        }) {
            when (editor) {
                MemoryEditor.Add -> library.remember(snapshot.editorText)
                is MemoryEditor.FromMessage -> library.remember(snapshot.editorText, editor.messageId)
                is MemoryEditor.Correct -> library.correctMemory(editor.id, editor.revision, snapshot.editorText)
            }
            mutable.update { it.copy(editor = null, editorText = "", editorError = null, editorCurrentText = null) }
        }
    }

    /**
     * A correction raced a change made elsewhere. Re-read the memory and bind the still-open editor to its current
     * revision (keeping the user's text and showing the current version), so the next explicit Save can succeed
     * instead of failing STALE until the editor is reopened. A memory forgotten elsewhere closes the editor.
     */
    private suspend fun rebindStale(editor: MemoryEditor.Correct) {
        val detail = try { library.memoryDetail(editor.id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure.memoryError() != MemoryError.MISSING) return
                mutable.update { if (it.editor != editor) it else
                    it.copy(editor = null, editorText = "", editorError = null, editorCurrentText = null, selected = null,
                        error = MemoryError.MISSING) }
                return
            }
        mutable.update { if (it.editor != editor) it else it.copy(editor = MemoryEditor.Correct(editor.id, detail.memory.revision),
            editorCurrentText = detail.memory.text, selected = detail) }
    }

    fun requestForget(memory: MemoryItem) {
        mutable.update { current ->
            if (current.writing) current else current.copy(forgetting = memory,
                forgetLink = current.selected?.takeIf { it.memory == memory }?.linkedChat, alsoRemoveLinkedChat = false)
        }
    }
    fun alsoRemoveLinkedChat(selected: Boolean) {
        mutable.update { it.copy(alsoRemoveLinkedChat = selected && it.forgetLink != null) }
    }
    fun dismissForget() {
        mutable.update { it.copy(forgetting = null, forgetLink = null, alsoRemoveLinkedChat = false) }
    }
    fun confirmForget() {
        val snapshot = state.value
        val target = snapshot.forgetting ?: return
        val link = snapshot.forgetLink.takeIf { snapshot.alsoRemoveLinkedChat }
        dismissForget()
        write(onError = { error -> mutable.update { it.copy(error = error) } }) {
            if (link == null) library.forgetMemory(target.id, target.revision)
            else library.removeLinkedChat(link, forgetMemory = true)
            mutable.update { it.copy(selected = null) }
        }
    }

    fun requestRemoveLinkedChat(link: MemoryLinkedChat) {
        mutable.update { if (it.writing || it.selected?.linkedChat != link) it else it.copy(removingLink = link) }
    }
    fun dismissRemoveLinkedChat() { mutable.update { it.copy(removingLink = null) } }
    fun confirmRemoveLinkedChat() {
        val target = state.value.removingLink ?: return
        dismissRemoveLinkedChat()
        write(onError = { error -> mutable.update { it.copy(error = error) } }) {
            library.removeLinkedChat(target)
        }
    }

    private fun write(onError: suspend (MemoryError) -> Unit, block: suspend () -> Unit) {
        if (!writeAdmission.tryLock()) return
        mutable.update { it.copy(writing = true, error = null) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { block(); refresh() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val error = failure.memoryError()
                if (error == MemoryError.CHAT_RESTART) mutable.update { it.copy(editor = null, selected = null) }
                onError(error)
                if (error in setOf(MemoryError.CHAT_RESTART, MemoryError.STALE, MemoryError.LINK_CHANGED, MemoryError.MISSING))
                    refresh(keepError = true)
            }
            finally { mutable.update { it.copy(writing = false) }; writeAdmission.unlock() }
        }
    }

    private fun Exception.memoryError() = (this as? MemoryException)?.error ?: MemoryError.STORAGE
}
