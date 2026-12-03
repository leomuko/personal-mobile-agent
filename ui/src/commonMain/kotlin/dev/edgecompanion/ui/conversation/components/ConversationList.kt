package dev.edgecompanion.ui.conversation.components

import dev.edgecompanion.core.attachments.model.Attachment

import dev.edgecompanion.ui.designsystem.components.Mascot
import dev.edgecompanion.ui.conversation.presentation.stringResource
import dev.edgecompanion.ui.conversation.presentation.ConsultedRead
import dev.edgecompanion.ui.conversation.presentation.messageResource
import dev.edgecompanion.ui.conversation.presentation.offersSourcesRetry
import dev.edgecompanion.ui.conversation.presentation.sourceScopeLabel

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.edgecompanion.core.conversation.model.*
import dev.edgecompanion.core.inference.ModelError
import dev.edgecompanion.core.sources.model.SourceSpan
import androidx.compose.material.icons.Icons
import androidx.compose.ui.platform.testTag
import dev.edgecompanion.ui.resources.*
import kotlinx.coroutines.flow.Flow
import org.jetbrains.compose.resources.stringResource

@Composable internal fun Conversation(state: ConversationState, list: LazyListState, modifier: Modifier,
    onPreview: (Attachment) -> Unit, thumbnail: @Composable (Attachment, Modifier) -> Unit,
    onRetryAssistant: (Long) -> Unit,
    observeConsulted: (List<ConsultedPassage>) -> Flow<ConsultedRead>,
    onOpenPassage: (SourceSpan) -> Unit,
    onRemember: ((Message) -> Unit)? = null,
) {
    var lastMessageCount by rememberSaveable { mutableStateOf(0) }
    val latestAttempts = remember(state.attempts) { state.attempts.associateBy { it.userId } }
    LaunchedEffect(state.messages.size) {
        if (state.messages.size > lastMessageCount) list.animateScrollToItem(state.messages.lastIndex)
        lastMessageCount = state.messages.size
    }
    LaunchedEffect(state.assistant.id) {
        if (state.assistant.active && (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= state.messages.lastIndex)
            list.animateScrollToItem(state.messages.size)
    }
    Column(modifier.fillMaxWidth()) {
        if (!state.assistant.enabled) Text(stringResource(Res.string.model_missing), Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer).padding(12.dp),
            color = MaterialTheme.colorScheme.onTertiaryContainer, style = MaterialTheme.typography.labelMedium)
        val relevantAttachments = state.attachments.any {
            it.messageId == null || (state.assistant.active && it.messageId == state.assistant.userId)
        }
        if (state.assistant.enabled && relevantAttachments)
            Text(stringResource(Res.string.assistant_attachments),
                Modifier.testTag("attachment-guidance").padding(horizontal = 16.dp), style = MaterialTheme.typography.labelSmall)
        state.assistant.error?.let { Text(stringResource(it.chatLabel()), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        if (state.assistant.saveFailed) Text(stringResource(Res.string.assistant_save_failed), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        state.error?.let { Text(stringResource(it.stringResource()), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        if (state.messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Mascot(Modifier.size(112.dp))
                    Text(stringResource(if (state.ready) Res.string.empty_prompt else Res.string.storage_opening),
                        Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
        } else LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(state.messages, key = { it.id }) { message ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start) {
                    AttachmentStrip(state.attachments.filter { it.messageId == message.id }, onPreview = onPreview, thumbnail = thumbnail)
                    if (message.text.isNotEmpty()) MessageBubble(message,
                        onRemember?.takeIf { state.ready && message.text.isNotBlank() })
                    Text(stringResource(Res.string.saved_locally), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    message.sourceScopeLabel?.let { label ->
                        Text(stringResource(label), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (message.role == MessageRole.ASSISTANT)
                        ConsultedPassages(latestAttempts[message.turnId]?.consulted.orEmpty(), observeConsulted, onOpenPassage)
                    val attempt = latestAttempts[message.id]
                    if (message.role == MessageRole.USER && attempt != null && attempt.status in setOf(TurnStatus.CANCELLED, TurnStatus.FAILED, TurnStatus.INTERRUPTED)) {
                        Text(stringResource(if (attempt.status == TurnStatus.CANCELLED) Res.string.assistant_cancelled else Res.string.assistant_interrupted),
                            style = MaterialTheme.typography.labelSmall)
                        if (state.assistant.enabled && message.id > state.messageFence) TextButton(onClick = { onRetryAssistant(message.id) }, enabled = !state.assistant.active) {
                            Icon(Icons.Outlined.Refresh, null); Text(stringResource(Res.string.assistant_retry))
                        }
                    }
                }
                if (message.role == MessageRole.USER) latestAttempts[message.id]?.sourcesResult?.let { reason ->
                    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                            Mascot(Modifier.size(32.dp))
                            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).testTag("sources-no-answer")) {
                                Text(stringResource(reason.messageResource), Modifier.padding(14.dp),
                                    style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                        if (state.offersSourcesRetry(message.id, reason)) {
                            TextButton(onClick = { onRetryAssistant(message.id) }, enabled = !state.assistant.active) {
                                Icon(Icons.Outlined.Refresh, null)
                                Text(stringResource(Res.string.assistant_retry))
                            }
                        }
                    }
                }
            }
            if (state.assistant.active) item(key = "active-assistant") {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(0.9f).testTag("assistant-stream")) {
                    Column(Modifier.padding(14.dp)) {
                        if (state.assistant.text.isEmpty()) Text(stringResource(Res.string.assistant_preparing))
                        else Text(state.assistant.text)
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

/**
 * One chat message. P2-07 (user decision 2026-12-02): "Remember this" lives in the message's long-press menu, not a
 * per-message icon; it only opens the review dialog. TalkBack users reach it without a long-press through a custom
 * accessibility action on the message itself, and the long-click action opens the same menu.
 */
@Composable private fun MessageBubble(message: Message, onRemember: ((Message) -> Unit)?) {
    var menuOpen by remember(message.id) { mutableStateOf(false) }
    val rememberLabel = stringResource(Res.string.memory_remember_message)
    val actionsLabel = stringResource(Res.string.memory_message_actions)
    val actions = if (onRemember == null) Modifier else Modifier
        .pointerInput(message.id) { detectTapGestures(onLongPress = { menuOpen = true }) }
        .semantics(mergeDescendants = true) {
            onLongClick(actionsLabel) { menuOpen = true; true }
            customActions = listOf(CustomAccessibilityAction(rememberLabel) { onRemember(message); true })
        }
    Box {
        Surface(color = if (message.role == MessageRole.USER) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            contentColor = if (message.role == MessageRole.USER) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth(0.9f).testTag("message-${message.role.name}-${message.id}").then(actions)) {
            Text(message.text, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyLarge)
        }
        if (onRemember != null) DropdownMenu(menuOpen, { menuOpen = false }, Modifier.testTag("message-menu-${message.id}")) {
            DropdownMenuItem(text = { Text(rememberLabel) }, onClick = { menuOpen = false; onRemember(message) },
                modifier = Modifier.testTag("remember-${message.id}"))
        }
    }
}

private fun ModelError.chatLabel() = when (this) {
    ModelError.NOT_INSTALLED -> Res.string.model_asset_missing
    ModelError.BUSY -> Res.string.model_busy
    ModelError.LOW_MEMORY -> Res.string.model_memory_error
    ModelError.THERMAL -> Res.string.model_thermal_error
    ModelError.CONTEXT_LIMIT -> Res.string.model_context_error
    ModelError.RESTART_REQUIRED, ModelError.CANCEL_TIMEOUT, ModelError.RELEASE_FAILED -> Res.string.model_restart_error
    ModelError.RESOURCE_UNKNOWN -> Res.string.model_resource_error
    ModelError.UNSUPPORTED_DEVICE -> Res.string.model_device_error
    else -> Res.string.model_generation_error
}
