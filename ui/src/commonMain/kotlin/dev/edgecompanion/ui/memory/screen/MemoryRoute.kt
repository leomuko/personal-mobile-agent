package dev.edgecompanion.ui.memory.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.edgecompanion.core.conversation.model.MessageRole
import dev.edgecompanion.core.memory.model.*
import dev.edgecompanion.ui.designsystem.components.ToolButton
import dev.edgecompanion.ui.memory.viewmodel.MemoryEditor
import dev.edgecompanion.ui.memory.viewmodel.MemoryState
import dev.edgecompanion.ui.memory.viewmodel.MemoryViewModel
import dev.edgecompanion.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Full-app Memory destination: list/search, inspect with provenance, add, correct and forget. */
@Composable fun MemoryRoute(model: MemoryViewModel, modifier: Modifier = Modifier) {
    val state by model.state.collectAsStateWithLifecycle()
    MemoryContent(state, MemoryActions(model), modifier)
}

/** Renders the "Remember this" review in either host; Add/Correct editors belong to [MemoryRoute]. */
@Composable fun MemoryMessageReview(model: MemoryViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    if (state.editor is MemoryEditor.FromMessage) MemoryEditorDialog(state, MemoryActions(model))
}

internal class MemoryActions(
    val query: (String) -> Unit = {}, val refresh: () -> Unit = {}, val next: () -> Unit = {}, val previous: () -> Unit = {},
    val inspect: (MemoryItem) -> Unit = {}, val close: () -> Unit = {}, val add: () -> Unit = {},
    val correct: (MemoryItem) -> Unit = {}, val editText: (String) -> Unit = {}, val save: () -> Unit = {},
    val dismissEditor: () -> Unit = {}, val forget: (MemoryItem) -> Unit = {}, val confirmForget: () -> Unit = {},
    val dismissForget: () -> Unit = {}, val alsoRemoveLinkedChat: (Boolean) -> Unit = {},
    val removeLinkedChat: (MemoryLinkedChat) -> Unit = {}, val dismissRemoveLinkedChat: () -> Unit = {},
    val confirmRemoveLinkedChat: () -> Unit = {},
) {
    constructor(model: MemoryViewModel) : this(model::query, { model.refresh() }, model::next, model::previous, model::inspect,
        model::closeDetail, model::add, model::correct, model::editText, model::save, model::dismissEditor,
        model::requestForget, model::confirmForget, model::dismissForget, model::alsoRemoveLinkedChat,
        model::requestRemoveLinkedChat, model::dismissRemoveLinkedChat, model::confirmRemoveLinkedChat)
}

@Composable internal fun MemoryContent(state: MemoryState, actions: MemoryActions, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().testTag("memory-screen")) {
        val selected = state.selected
        if (selected == null) {
            OutlinedTextField(state.query, actions.query, Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("memory-search"),
                label = { Text(stringResource(Res.string.memory_search)) }, singleLine = true,
                trailingIcon = { Icon(Icons.Outlined.Search, null) })
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                ToolButton(Icons.Outlined.BookmarkAdd, stringResource(Res.string.memory_add), actions.add, !state.writing)
                Spacer(Modifier.weight(1f))
                ToolButton(Icons.Outlined.Refresh, stringResource(Res.string.memory_refresh), actions.refresh, !state.loading)
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ToolButton(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(Res.string.memory_back), actions.close)
                Text(stringResource(Res.string.memory_detail_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                ToolButton(Icons.Outlined.Edit, stringResource(Res.string.memory_correct), { actions.correct(selected.memory) }, !state.writing)
                ToolButton(Icons.Outlined.Delete, stringResource(Res.string.memory_forget), { actions.forget(selected.memory) }, !state.writing)
            }
        }
        if (state.loading || state.writing) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(stringResource(it.message()), Modifier.padding(16.dp).testTag("memory-error").announced(),
            color = MaterialTheme.colorScheme.error) }
        if (selected == null) MemoryList(state, actions, Modifier.weight(1f))
        else MemoryDetailView(selected, !state.writing, actions.removeLinkedChat, Modifier.weight(1f))
    }
    if (state.editor != null && state.editor !is MemoryEditor.FromMessage) MemoryEditorDialog(state, actions)
    state.forgetting?.let { AlertDialog(onDismissRequest = actions.dismissForget, modifier = Modifier.testTag("memory-forget-dialog"),
        title = { Text(stringResource(Res.string.memory_forget_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(it.text, style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(if (state.alsoRemoveLinkedChat) Res.string.memory_forget_with_chat_detail
                else Res.string.memory_forget_detail))
            state.forgetLink?.let { link ->
                Row(Modifier.fillMaxWidth().testTag("memory-forget-also-remove-chat")
                    .toggleable(state.alsoRemoveLinkedChat, role = Role.Checkbox, onValueChange = actions.alsoRemoveLinkedChat)
                    .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(state.alsoRemoveLinkedChat, onCheckedChange = null)
                    Text(stringResource(Res.string.memory_also_remove_chat), Modifier.padding(start = 8.dp))
                }
                if (state.alsoRemoveLinkedChat) LinkedChatPreview(link)
            }
        } },
        confirmButton = { TextButton(actions.confirmForget, Modifier.testTag("memory-forget-confirm")) {
            Text(stringResource(if (state.alsoRemoveLinkedChat) Res.string.memory_forget_with_chat_confirm
                else Res.string.memory_forget_confirm)) } },
        dismissButton = { TextButton(actions.dismissForget) { Text(stringResource(Res.string.cancel)) } }) }
    state.removingLink?.let { link ->
        AlertDialog(onDismissRequest = actions.dismissRemoveLinkedChat, modifier = Modifier.testTag("memory-remove-chat-dialog"),
            title = { Text(stringResource(Res.string.memory_remove_chat_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.memory_remove_chat_detail))
                LinkedChatPreview(link)
            } },
            confirmButton = { TextButton(actions.confirmRemoveLinkedChat, Modifier.testTag("memory-remove-chat-confirm")) {
                Text(stringResource(Res.string.memory_remove_chat)) } },
            dismissButton = { TextButton(actions.dismissRemoveLinkedChat) { Text(stringResource(Res.string.cancel)) } })
    }
}

@Composable private fun LinkedChatPreview(link: MemoryLinkedChat) {
    for (message in link.turn.messages) {
        Column {
            Text(stringResource(if (message.role == MessageRole.USER) Res.string.memory_linked_user_message
                else Res.string.memory_linked_assistant_reply), style = MaterialTheme.typography.labelMedium)
            if (message.text.isNotBlank()) Text(message.text)
        }
    }
    if (link.turn.attachments.isNotEmpty()) Column {
        Text(stringResource(Res.string.memory_linked_attachments), style = MaterialTheme.typography.labelMedium)
        link.turn.attachments.forEach { Text(it.name) }
    }
}

@Composable private fun MemoryList(state: MemoryState, actions: MemoryActions, modifier: Modifier) {
    Column(modifier) {
        LazyColumn(Modifier.weight(1f)) {
            if (!state.loading && state.error == null && state.page.items.isEmpty()) item {
                if (state.query.isBlank()) Column(Modifier.fillMaxWidth().padding(24.dp).testTag("memory-empty"),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.Bookmarks, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(stringResource(Res.string.no_memories), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(Res.string.memory_empty_hint), Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else Text(stringResource(Res.string.memory_no_results), Modifier.padding(16.dp))
            }
            items(state.page.items, key = { it.id }) { memory ->
                ListItem(modifier = Modifier.clickable(enabled = !state.loading) { actions.inspect(memory) }.testTag("memory-${memory.id}"),
                    leadingContent = { Icon(Icons.Outlined.BookmarkBorder, null, tint = MaterialTheme.colorScheme.primary) },
                    headlineContent = { Text(memory.text, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(stringResource(memory.origin.label())) })
                HorizontalDivider()
            }
        }
        if (state.canGoBack || state.page.next != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ToolButton(Icons.Outlined.ChevronLeft, stringResource(Res.string.memory_previous), actions.previous, state.canGoBack && !state.loading)
            ToolButton(Icons.Outlined.ChevronRight, stringResource(Res.string.memory_next), actions.next, state.page.next != null && !state.loading)
        }
    }
}

@Composable private fun MemoryDetailView(detail: MemoryDetail, actionsEnabled: Boolean,
    removeLinkedChat: (MemoryLinkedChat) -> Unit, modifier: Modifier) {
    LazyColumn(modifier.padding(horizontal = 16.dp).testTag("memory-detail"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { SelectionContainer { Text(detail.memory.text, style = MaterialTheme.typography.headlineSmall) } }
        item {
            Text(stringResource(detail.memory.origin.label()), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            detail.originMessageVisible?.let { visible ->
                Text(stringResource(if (visible) Res.string.memory_origin_message_visible else Res.string.memory_origin_message_removed),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            detail.linkedChat?.let { link ->
                TextButton(onClick = { removeLinkedChat(link) }, enabled = actionsEnabled,
                    modifier = Modifier.testTag("memory-remove-linked-chat")) {
                    Text(stringResource(Res.string.memory_remove_chat))
                }
            }
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.VerifiedUser, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(Res.string.memory_stored_on_device), Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { HorizontalDivider(); Text(stringResource(Res.string.memory_history), Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.titleSmall) }
        items(detail.history, key = { it.revision }) { revision ->
            ListItem(headlineContent = { Text(stringResource(Res.string.memory_revision, revision.revision.toInt())) },
                supportingContent = { Text(stringResource(revision.origin.label()) + " · " +
                    stringResource(if (revision.current) Res.string.memory_history_current else Res.string.memory_history_superseded)) })
        }
    }
}

@Composable internal fun MemoryEditorDialog(state: MemoryState, actions: MemoryActions) {
    val editor = state.editor ?: return
    val bytes = state.editorTextBytes
    val limit = MemoryLimits.TEXT_UTF8_BYTES
    val overBudget = bytes == null || bytes > limit
    AlertDialog(onDismissRequest = actions.dismissEditor, modifier = Modifier.testTag("memory-editor"),
        title = { Text(stringResource(when (editor) {
            MemoryEditor.Add -> Res.string.memory_add
            is MemoryEditor.Correct -> Res.string.memory_correct
            is MemoryEditor.FromMessage -> Res.string.memory_review_title
        })) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(when (editor) {
                MemoryEditor.Add -> Res.string.memory_add_detail
                is MemoryEditor.Correct -> Res.string.memory_correct_detail
                is MemoryEditor.FromMessage ->
                    if (editor.role == MessageRole.ASSISTANT) Res.string.memory_review_assistant else Res.string.memory_review_user
            }), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(state.editorText, actions.editText, label = { Text(stringResource(Res.string.memory_text)) },
                minLines = 2, maxLines = 6, enabled = !state.writing, isError = state.editorError != null || overBudget,
                supportingText = {
                    Text(if (bytes == null) stringResource(Res.string.memory_bytes_shorten, limit)
                        else stringResource(Res.string.memory_bytes_used, bytes, limit))
                },
                modifier = Modifier.fillMaxWidth().testTag("memory-text"))
            state.editorError?.let { Text(stringResource(it.message()), Modifier.testTag("memory-editor-error").announced(),
                color = MaterialTheme.colorScheme.error) }
            if (editor is MemoryEditor.Correct) state.editorCurrentText?.let {
                Text(stringResource(Res.string.memory_current_version, it), Modifier.testTag("memory-current-version"),
                    style = MaterialTheme.typography.bodyMedium)
            }
        } },
        confirmButton = { TextButton(actions.save, Modifier.testTag("memory-save"), enabled = !state.writing && bytes != null && bytes in 1..limit) {
            Text(stringResource(if (editor is MemoryEditor.Correct) Res.string.memory_save_correction else Res.string.memory_save)) } },
        dismissButton = { TextButton(actions.dismissEditor, enabled = !state.writing) { Text(stringResource(Res.string.cancel)) } })
}

private fun MemoryOrigin.label(): StringResource = when (this) {
    MemoryOrigin.USER_ENTRY -> Res.string.memory_origin_user_entry
    MemoryOrigin.USER_MESSAGE -> Res.string.memory_origin_user_message
    MemoryOrigin.ASSISTANT_MESSAGE -> Res.string.memory_origin_assistant_message
    MemoryOrigin.SOURCE -> Res.string.memory_origin_source
    MemoryOrigin.CORRECTION -> Res.string.memory_origin_correction
}

private fun MemoryError.message(): StringResource = when (this) {
    MemoryError.INVALID_TEXT -> Res.string.memory_error_invalid
    MemoryError.LIMIT -> Res.string.memory_error_limit
    MemoryError.SEARCH_LIMIT -> Res.string.memory_error_search_limit
    MemoryError.QUOTA -> Res.string.memory_error_quota
    MemoryError.MISSING -> Res.string.memory_error_missing
    MemoryError.STALE -> Res.string.memory_error_stale
    MemoryError.LINK_CHANGED -> Res.string.memory_error_link_changed
    MemoryError.CHAT_RESTART -> Res.string.memory_error_restart
    MemoryError.STORAGE -> Res.string.memory_error_storage
    MemoryError.UNAVAILABLE -> Res.string.memory_error_unavailable
    MemoryError.BUSY -> Res.string.memory_error_busy
}

/** Errors appear without moving focus, so screen readers announce them as a polite live region. */
private fun Modifier.announced() = semantics { liveRegion = LiveRegionMode.Polite }
