@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.cloudmail.app.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cloudmail.app.*

@Composable
internal fun Composer(draft: Draft, state: AppState, vm: MailViewModel, onEditing: (Boolean) -> Unit) {
    var showRecipients by remember(draft.id) { mutableStateOf(draft.cc.isNotBlank() || draft.bcc.isNotBlank()) }
    var fromMenu by remember { mutableStateOf(false) }
    var editor by remember(draft.id) { mutableStateOf(TextFieldValue(draft.text)) }
    var rich by remember(draft.id) { mutableStateOf(RichText.restore(draft.text, draft.html)) }
    var discard by remember { mutableStateOf(false) }
    val editable = !state.sending && draft.operationId == null
    val contacts = if (editable && !fromMenu && !discard) rememberRecipientContacts(state, draft.accountId) else emptyList()
    val pendingFiles = draft.pendingForwardAttachments.isNotEmpty()
    val paused = !state.syncDrafts && draft.id in state.linkedDrafts && draft.operationId == null
    val canSend = !state.sending && !pendingFiles && !state.preparingAttachments &&
        (draft.operationId != null || (!state.offline && !draft.needsReview && !paused &&
            draft.to.isNotBlank() && draft.accountId > 0))
    DisposableEffect(Unit) { onDispose { onEditing(false) } }
    fun saveRich(next: RichText) { rich = next; vm.updateDraft(draft.copy(text = next.text, html = next.html())) }
    Dialog(onDismissRequest = { if (!state.sending) vm.closeComposer() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !state.sending, dismissOnClickOutside = !state.sending)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val phone = maxWidth < 720.dp
            Surface(if (phone) Modifier.fillMaxSize() else Modifier.widthIn(max = 840.dp).fillMaxWidth().heightIn(max = 960.dp).padding(12.dp),
                shape = if (phone) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.large,
                tonalElevation = if (phone) 0.dp else 4.dp) {
                val focus = LocalFocusManager.current
                Column(Modifier.imePadding().onPreviewKeyEvent { event ->
                    // Multiline text fields otherwise insert a literal tab before focus can move.
                    if (event.type != KeyEventType.KeyDown || event.key != Key.Tab ||
                        event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
                    ) return@onPreviewKeyEvent false
                    focus.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                }) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val compact = maxWidth < 360.dp * LocalDensity.current.fontScale || (draft.operationId != null && maxWidth < 480.dp)
                        val sendAction: @Composable () -> Unit = {
                            Button(onClick = { if (draft.operationId != null) vm.checkSendStatus() else vm.send() }, enabled = canSend) {
                                if (state.sending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Icon(if (draft.operationId != null) Icons.Default.Refresh else Icons.AutoMirrored.Filled.Send, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(when {
                                    state.sending -> "Please wait…"
                                    draft.operationId == null -> "Send"
                                    state.offline -> "Reconnect"
                                    else -> "Check delivery"
                                })
                            }
                        }
                        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { vm.closeComposer() }, enabled = !state.sending) { Icon(Icons.Default.Close, "Close and save draft") }
                                Column(Modifier.weight(1f)) {
                                    val title = when {
                                        draft.replyToId != null -> "Reply"
                                        draft.forwardOfId != null -> "Forward"
                                        else -> "New message"
                                    }
                                    Text(title, style = MaterialTheme.typography.titleLarge)
                                    Text(if (state.preparingAttachments) "Preparing attachments…" else draft.saveLabel(state),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (!compact) sendAction()
                            }
                            if (compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { sendAction() }
                        }
                    }
                    if (state.sending || state.preparingAttachments) LinearProgressIndicator(Modifier.fillMaxWidth())
                    HorizontalDivider()
                    Column(Modifier.weight(1f, fill = phone).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (draft.operationId != null || draft.sendStatus == "failed") {
                            DeliveryStatus(draft, state, vm)
                        }
                        if (draft.keptNewerVersion && !draft.needsReview && draft.operationId == null) {
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer) {
                                Text("Another device saved changes. You discarded the older version of this draft.",
                                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
                            }
                        }
                        if (draft.needsReview) {
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("Review this copy", style = MaterialTheme.typography.titleSmall)
                                    Text(if (draft.missingReply)
                                        "The original message is unavailable. Keep the text and recipients in a new message without the reply link."
                                    else "The original changed, was deleted or may have been sent elsewhere. Check Sent before keeping a new draft.",
                                        style = MaterialTheme.typography.bodyMedium)
                                    TextButton(onClick = vm::keepDraftCopy) {
                                        Text(if (draft.missingReply) "Keep as new message" else "Keep as new draft")
                                    }
                                }
                            }
                        } else if (paused) {
                            Text("Resume draft sync in Settings before sending this shared draft.", style = MaterialTheme.typography.bodyMedium)
                        } else if (state.syncDrafts && !draft.localFilesOrForward) {
                            state.draftSyncError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        }
                        Box {
                            TextButton(
                                onClick = { fromMenu = true },
                                enabled = editable && !draft.fixedSender,
                                colors = ButtonDefaults.outlinedButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (draft.fixedSender) {
                                    Icon(Icons.Default.Lock, "Original sender address", Modifier.size(16.dp))
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text("From: ${state.accounts.firstOrNull { it.id == draft.accountId }?.email ?: "Choose an address"}", Modifier.weight(1f))
                                if (editable && !draft.fixedSender) Icon(Icons.Default.ExpandMore, null)
                            }
                            DropdownMenu(expanded = fromMenu, onDismissRequest = { fromMenu = false }) {
                                state.accounts.forEach { account -> DropdownMenuItem(text = { Text(account.email) }, onClick = { vm.updateDraft(draft.copy(accountId = account.id)); fromMenu = false }) }
                            }
                        }
                        if (pendingFiles) {
                            val count = draft.pendingForwardAttachments.size
                            Text(
                                if (state.forwardLimitError != null) state.forwardLimitError
                                else if (state.preparingAttachments) "Downloading original attachments ($count)"
                                else if (count == 1) "Couldn’t download the original attachment"
                                else "Couldn’t download all $count attachments",
                                color = if (state.preparingAttachments) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            FlowRow {
                                if (!state.preparingAttachments && state.forwardLimitError == null) {
                                    TextButton(onClick = vm::prepareForwardAttachments) { Text("Retry downloads") }
                                }
                                TextButton(onClick = vm::omitForwardAttachments) { Text("Forward without original files") }
                            }
                        }
                        RecipientField(
                            "To", draft.to, draft, contacts, editable, onEditing,
                            supportingText = if (phone) null else "Separate recipients with commas or semicolons",
                            trailingIcon = { TextButton(onClick = { showRecipients = !showRecipients }) { Text("Cc/Bcc") } },
                        ) { vm.updateDraft(draft.copy(to = it)) }
                        if (showRecipients) {
                            RecipientField("Cc", draft.cc, draft, contacts, editable, onEditing) {
                                vm.updateDraft(draft.copy(cc = it))
                            }
                            RecipientField(
                                "Bcc", draft.bcc, draft, contacts, editable, onEditing,
                                supportingText = "Hidden from other recipients",
                            ) { vm.updateDraft(draft.copy(bcc = it)) }
                        }
                        TextField(
                            colors = composeFieldColors(),
                            value = draft.subject,
                            onValueChange = { vm.updateDraft(draft.copy(subject = it)) },
                            modifier = Modifier.fillMaxWidth().onFocusChanged { onEditing(it.isFocused) },
                            label = { Text("Subject") },
                            singleLine = true,
                            readOnly = !editable
                        )
                        if (editable) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                listOf(Triple("b", "Bold selected text", Icons.Default.FormatBold), Triple("i", "Italic selected text", Icons.Default.FormatItalic), Triple("u", "Underline selected text", Icons.Default.FormatUnderlined)).forEach { (tag, label, icon) ->
                                    IconButton(onClick = { saveRich(rich.toggle(editor.selection.min, editor.selection.max, tag)) }, enabled = editable && !editor.selection.collapsed) { Icon(icon, label) }
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = vm::addAttachment, enabled = editable && !pendingFiles) { Icon(Icons.Default.AttachFile, "Add attachments") }
                            }
                        }
                        TextField(
                            editor.copy(annotatedString = rich.annotated()),
                            { next ->
                                editor = next
                                if (next.text != rich.text) saveRich(rich.edit(next.text))
                            },
                            Modifier.fillMaxWidth().heightIn(min = 220.dp).onFocusChanged { onEditing(it.isFocused) },
                            colors = composeFieldColors(body = true),
                            label = { Text("Message") },
                            readOnly = !editable,
                            supportingText = if (editable && !phone) { { Text("Select text to apply bold, italic or underline.") } } else null
                        )
                        draft.attachments.forEachIndexed { index, attachment ->
                            OutlinedCard(Modifier.fillMaxWidth()) { Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.AttachFile, null, Modifier.size(20.dp)); Column(Modifier.weight(1f).padding(10.dp)) { Text(attachment.name, style = MaterialTheme.typography.bodyMedium); Text(formatSize(attachment.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }; IconButton(onClick = { vm.removeAttachmentAt(index) }, enabled = editable) { Icon(Icons.Default.Close, "Remove ${attachment.name}") }
                            } }
                        }
                        if (draft.operationId == null) {
                            state.error?.takeUnless { pendingFiles }?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            if (state.offline) Text("You're offline. Your draft is saved on this device.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { discard = true }, enabled = editable,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) { Text("Discard draft") }
                        TextButton(onClick = vm::closeComposer, enabled = !state.sending) { Text("Save & close") }
                    }
                }
            }
        }
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text("Discard this draft?") },
        text = {
            Text(if (draft.id in state.linkedDrafts || (state.syncDrafts && !draft.needsReview && !draft.localFilesOrForward))
                "The next sync will remove this draft from your devices. Newer edits on another device will be kept."
            else "The saved message and its attachments will be removed from this device.")
        },
        confirmButton = { TextButton(onClick = { discard = false; vm.discardDraft() }) { Text("Discard", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } }
    )
}

internal fun Draft.saveLabel(state: AppState) = when {
    needsReview -> "Local copy · Review needed"
    serverUncertain -> "Delivery unconfirmed"
    sendStatus == "missing" -> "Delivery needs attention"
    operationId != null -> "Delivery pending"
    keptNewerVersion -> "Newer version kept"
    !state.syncDrafts && id in state.linkedDrafts -> "Draft sync paused"
    localFilesOrForward || !state.syncDrafts -> "Saved on this device"
    id in state.syncedDrafts -> "Draft synced"
    state.syncingDrafts -> "Syncing draft…"
    state.drafts.none { it.id == id } -> "Drafts sync automatically"
    else -> "Saved here · Sync pending"
}

@Composable
private fun DeliveryStatus(draft: Draft, state: AppState, vm: MailViewModel) {
    if (state.sending) return
    val missing = draft.sendStatus == "missing"
    val message = when (draft.sendStatus) {
        "missing" -> "The server has no record of this send. Retry the same message or stop the original request to edit your draft."
        "failed" -> "Message unsent. You can edit or discard this draft."
        "pending" -> "Delivery is pending. Check again in a moment."
        else -> "Delivery is unconfirmed. Check delivery before sending another copy."
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium)
            if (draft.operationId != null && state.offline) {
                Text("You’re offline. Reconnect to check delivery. This won’t resend the message.",
                    style = MaterialTheme.typography.bodySmall)
            } else if (draft.operationId != null) state.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (draft.serverUncertain && draft.operationId != null) {
                UncertainDeliveryActions(draft.operationId, vm)
            } else if (missing) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = vm::retryMissingSend, enabled = !state.offline) { Text("Retry send") }
                    TextButton(onClick = vm::releaseMissingSend, enabled = !state.offline) { Text("Return to editing") }
                }
            }
        }
    }
}

@Composable
private fun UncertainDeliveryActions(operationId: String, vm: MailViewModel) {
    var confirmCopy by remember(operationId) { mutableStateOf<Boolean?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { confirmCopy = true }) { Text("Make a copy") }
        TextButton(onClick = { confirmCopy = false }) { Text("Remove local draft") }
    }
    val copy = confirmCopy ?: return
    AlertDialog(
        onDismissRequest = { confirmCopy = null },
        title = { Text(if (copy) "Create an editable copy?" else "Remove this local draft?") },
        text = {
            Text(if (copy) "The original may have arrived. Check Sent or ask the recipient before sending a copy. You can still check delivery on the original draft."
            else "The original may still arrive. Removing this draft and its attachments ends delivery checks on this device.")
        },
        confirmButton = {
            TextButton(onClick = {
                confirmCopy = null
                vm.reviewUncertainSend(operationId, makeCopy = copy)
            }) { Text(if (copy) "Create copy" else "Remove") }
        },
        dismissButton = { TextButton(onClick = { confirmCopy = null }) { Text("Cancel") } }
    )
}

@Composable
internal fun composeFieldColors(body: Boolean = false) = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surface,
    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
    unfocusedIndicatorColor = if (body) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
    focusedIndicatorColor = if (body) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.primary
)
