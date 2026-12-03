package dev.edgecompanion.ui.sources.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.edgecompanion.core.sources.data.ImportStatus
import dev.edgecompanion.core.sources.model.*
import dev.edgecompanion.core.sources.storage.ImportFailure
import dev.edgecompanion.core.sources.storage.ImportStage
import dev.edgecompanion.ui.designsystem.components.ToolButton
import dev.edgecompanion.ui.resources.*
import dev.edgecompanion.ui.sources.viewmodel.SourcesViewModel
import org.jetbrains.compose.resources.stringResource

@Composable fun SourcesRoute(model: SourcesViewModel, onImport: () -> Unit, modifier: Modifier = Modifier) {
    val state by model.state.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<Long?>(null) }
    Column(modifier.fillMaxWidth().testTag("sources-library")) {
        if (state.selected == null) {
            OutlinedTextField(state.query, model::query, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                label = { Text(stringResource(Res.string.source_search)) }, singleLine = true,
                trailingIcon = { ToolButton(Icons.Outlined.Search, stringResource(Res.string.source_search), { model.refresh() }) })
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                ToolButton(Icons.AutoMirrored.Outlined.NoteAdd, stringResource(Res.string.source_add_text), { model.edit() }, !state.writing)
                ToolButton(Icons.Outlined.UploadFile, stringResource(if (model.pdfAvailable) Res.string.source_import_file
                    else Res.string.source_import_utf8), onImport, !state.writing && state.pdfImport?.stage?.terminal != false)
                Spacer(Modifier.weight(1f))
                ToolButton(Icons.Outlined.Refresh, stringResource(Res.string.source_refresh), { model.refresh() }, !state.loading)
            }
        } else {
            Row(Modifier.fillMaxWidth()) {
                ToolButton(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(Res.string.sources), model::closeDetail)
                Text(state.selected!!.title, Modifier.weight(1f).padding(top = 12.dp), maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                ToolButton(Icons.Outlined.Edit, stringResource(Res.string.source_rename), { model.edit(state.selected) }, !state.writing)
                ToolButton(Icons.Outlined.Delete, stringResource(Res.string.source_delete), { deleting = state.selected!!.id }, !state.writing)
            }
            Text(stringResource(Res.string.source_revision, state.selected!!.revisionId), Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.labelMedium)
            state.detail?.document?.takeIf { state.detail?.sourceId == state.selected?.id }?.let { document ->
                Text(stringResource(Res.string.pdf_document_info, document.pageCount), Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.labelMedium)
                if (document.noTextPages.isNotEmpty()) Text(stringResource(Res.string.pdf_no_text_pages,
                    document.noTextPages.joinToString(", ")), Modifier.padding(horizontal = 16.dp).testTag("pdf-no-text-pages"),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PdfDegradedSearchWarning(document.degradedSearchPages)
            }
        }
        if (state.loading || state.writing) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { SourceFailure(it, Modifier.padding(16.dp)) }
        state.importError?.let { SourceFailure(it, Modifier.padding(16.dp).testTag("source-import-error")) }
        if (state.selected == null) state.pdfImport?.let { PdfImportPanel(it, state.pdfRetryAvailable, model) }
        if (state.selected == null) {
            LazyColumn(Modifier.weight(1f)) {
                if (!state.loading && state.page.items.isEmpty()) item {
                    Text(stringResource(if (state.query.isBlank()) Res.string.no_sources else Res.string.source_no_results), Modifier.padding(16.dp))
                }
                items(state.page.items, key = { it.id }) { source ->
                    ListItem(modifier = Modifier.clickable(enabled = !state.loading) { model.inspect(source) },
                        leadingContent = { Icon(Icons.Outlined.Description, null) },
                        headlineContent = { Text(source.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(stringResource(if (source.kind == SourceKind.PDF) Res.string.source_kind_pdf_ready
                            else Res.string.source_keyword_ready)) })
                    HorizontalDivider()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToolButton(Icons.Outlined.ChevronLeft, stringResource(Res.string.source_previous), model::previous, state.canGoBack && !state.loading)
                ToolButton(Icons.Outlined.ChevronRight, stringResource(Res.string.source_next), model::next, state.page.next != null && !state.loading)
            }
        } else {
            LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                val pages = state.detail?.pages.orEmpty()
                val items = state.text.items
                items(items.size, key = { items[it].id }) { index ->
                    val part = items[index]
                    val page = pages[part.id]
                    if (page != null && (index == 0 || pages[items[index - 1].id] != page))
                        Text(stringResource(Res.string.pdf_page_label, page),
                            Modifier.padding(top = 8.dp).testTag("pdf-page-label").semantics { heading() },
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer { Text(part.text, Modifier.padding(vertical = 8.dp)) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToolButton(Icons.Outlined.FirstPage, stringResource(Res.string.source_first_page), { model.firstText() }, !state.loading)
                ToolButton(Icons.Outlined.ChevronRight, stringResource(Res.string.source_next), model::nextText, state.text.next != null && !state.loading)
            }
        }
    }
    if (state.editorOpen) AlertDialog(onDismissRequest = model::dismissEditor,
        title = { Text(stringResource(if (state.renameId == null) Res.string.source_add_text else Res.string.source_rename)) },
        text = { Column {
            OutlinedTextField(state.editTitle, model::editTitle, label = { Text(stringResource(Res.string.source_title)) },
                singleLine = true, enabled = !state.writing, modifier = Modifier.testTag("source-title"))
            if (state.renameId == null) OutlinedTextField(state.editText, model::editText,
                label = { Text(stringResource(Res.string.source_text)) }, minLines = 3, maxLines = 8,
                enabled = !state.writing, modifier = Modifier.testTag("source-body"))
            state.error?.let { Text(stringResource(if (it == SourceError.LIMIT) Res.string.source_limit else Res.string.source_save_error),
                color = MaterialTheme.colorScheme.error) }
            state.importError?.let { SourceFailure(it) }
        } },
        confirmButton = { TextButton(model::save, enabled = !state.writing && state.editTitle.isNotBlank() &&
            (state.renameId != null || state.editText.isNotBlank())) { Text(stringResource(Res.string.source_save)) } },
        dismissButton = { TextButton(model::dismissEditor, enabled = !state.writing) { Text(stringResource(Res.string.cancel)) } })
    deleting?.let { id -> AlertDialog(onDismissRequest = { deleting = null },
        title = { Text(stringResource(Res.string.source_delete_title)) },
        text = { Text(stringResource(Res.string.source_delete_context)) },
        confirmButton = { TextButton({ deleting = null; model.delete(id) }) { Text(stringResource(Res.string.source_delete)) } },
        dismissButton = { TextButton({ deleting = null }) { Text(stringResource(Res.string.cancel)) } }) }
}

@Composable private fun SourceFailure(error: SourceError, modifier: Modifier = Modifier) {
    Text(stringResource(when (error) {
        SourceError.INVALID_TEXT -> Res.string.source_invalid
        SourceError.LIMIT -> Res.string.source_limit
        SourceError.QUOTA -> Res.string.source_quota
        SourceError.MISSING -> Res.string.source_missing
        SourceError.BUSY -> Res.string.source_import_busy
        SourceError.UNAVAILABLE, SourceError.STORAGE -> Res.string.source_storage
    }), modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}

@Composable private fun PdfImportPanel(status: ImportStatus, retry: Boolean, model: SourcesViewModel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("pdf-import")) {
        Text(status.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        val failure = status.failure
        val message = when (status.stage) {
            ImportStage.IMPORTING -> stringResource(Res.string.pdf_importing)
            ImportStage.EXTRACTING -> stringResource(Res.string.pdf_extracting)
            ImportStage.CHUNKING -> stringResource(Res.string.pdf_indexing)
            ImportStage.KEYWORD_READY -> stringResource(
                if (status.degradedSearchPages.isEmpty()) Res.string.pdf_ready else Res.string.pdf_ready_degraded)
            ImportStage.CANCELLED -> stringResource(Res.string.pdf_cancelled)
            ImportStage.FAILED -> stringResource(pdfFailureText(failure ?: ImportFailure.STORAGE))
        }
        val statusModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        val failed = status.stage == ImportStage.FAILED
        Text(message, modifier = statusModifier.testTag(if (failed) "pdf-import-error" else "pdf-import-status"),
            color = if (failed) MaterialTheme.colorScheme.error else Color.Unspecified)
        if (!status.stage.terminal) {
            val pages = status.pageCount
            val counter = when (status.stage) {
                ImportStage.IMPORTING -> stringResource(Res.string.pdf_copy_progress, (status.bytesRead / 1024).toString())
                ImportStage.EXTRACTING -> pages?.let { stringResource(Res.string.pdf_extract_progress, status.pagesDone, it) }
                else -> null
            }
            // R4-F5: counters change on every read or page, so they stay outside the polite live region. They are
            // still readable on focus; only stage changes, completion and failures are announced.
            counter?.let {
                Text(it, Modifier.testTag("pdf-import-counter"), style = MaterialTheme.typography.labelMedium)
            }
            if (status.stage == ImportStage.EXTRACTING && pages != null && pages > 0)
                LinearProgressIndicator(progress = { status.pagesDone.toFloat() / pages }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            else LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
        }
        Row {
            if (!status.stage.terminal) TextButton(model::cancelPdfImport) { Text(stringResource(Res.string.pdf_cancel)) }
            else {
                if (retry) TextButton(model::retryPdfImport) { Text(stringResource(Res.string.pdf_retry)) }
                TextButton(model::dismissPdfImport) { Text(stringResource(Res.string.pdf_dismiss)) }
            }
        }
    }
}

@Composable internal fun PdfDegradedSearchWarning(pages: List<Int>) {
    if (pages.isEmpty()) return
    Text(stringResource(Res.string.pdf_degraded_search_pages, pages.joinToString(", ")),
        Modifier.padding(horizontal = 16.dp).testTag("pdf-degraded-search-pages"),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun pdfFailureText(failure: ImportFailure) = when (failure) {
    ImportFailure.TOO_LARGE -> Res.string.pdf_error_too_large
    ImportFailure.SIZE_MISMATCH -> Res.string.pdf_error_size_mismatch
    ImportFailure.EMPTY -> Res.string.pdf_error_empty
    ImportFailure.UNSUPPORTED_TYPE -> Res.string.pdf_error_unsupported_type
    ImportFailure.UNSUPPORTED_VERSION -> Res.string.pdf_error_unsupported_version
    ImportFailure.PASSWORD_PROTECTED -> Res.string.pdf_error_password
    ImportFailure.MALFORMED -> Res.string.pdf_error_malformed
    ImportFailure.TOO_MANY_PAGES -> Res.string.pdf_error_too_many_pages
    ImportFailure.TEXT_LIMIT -> Res.string.pdf_error_text_limit
    ImportFailure.INDEX_CAPACITY -> Res.string.pdf_error_index_capacity
    ImportFailure.NO_TEXT_LAYER -> Res.string.pdf_error_no_text
    ImportFailure.QUOTA -> Res.string.pdf_error_quota
    ImportFailure.INTEGRITY -> Res.string.pdf_error_integrity
    ImportFailure.STORAGE -> Res.string.pdf_error_storage
    ImportFailure.PROVIDER -> Res.string.pdf_error_provider
    ImportFailure.TIMEOUT -> Res.string.pdf_error_timeout
    ImportFailure.BUSY -> Res.string.pdf_error_busy
    ImportFailure.INTERRUPTED -> Res.string.pdf_error_interrupted
}
