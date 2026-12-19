@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.cloudmail.app.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudmail.app.AppState
import com.cloudmail.app.Draft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberRecipientContacts(state: AppState, accountId: Long): List<RecipientContact> {
    // Give each mailbox snapshot its own empty state immediately. A late result can never
    // appear under a different sender, even while the new index is being prepared.
    val contacts = remember(
        state.serverUrl, state.session, state.accounts, accountId,
        state.selectedAccountId, state.folder, state.search, state.searching, state.messages,
    ) { mutableStateOf(emptyList<RecipientContact>()) }
    LaunchedEffect(contacts) {
        contacts.value = withContext(Dispatchers.Default) { visibleRecipientContacts(state, accountId) }
    }
    return contacts.value
}

@Composable
internal fun RecipientField(
    label: String,
    text: String,
    draft: Draft,
    contacts: List<RecipientContact>,
    enabled: Boolean,
    onEditing: (Boolean) -> Unit,
    supportingText: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    onChange: (String) -> Unit,
) {
    var editor by remember(draft.id) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = editor.copy(text = text)
    var focused by remember { mutableStateOf(false) }
    var dismissed by remember(draft.id, draft.accountId) { mutableStateOf(false) }
    val token = if (enabled && focused && !dismissed) recipientToken(value) else null
    val matches = remember(contacts, token, draft.to, draft.cc, draft.bcc) {
        if (token == null) emptyList() else recipientSuggestions(contacts, draft, token.query)
    }
    var highlighted by remember(matches, token) { mutableIntStateOf(-1) }
    val expanded = matches.isNotEmpty()
    fun choose(contact: RecipientContact) {
        val next = token?.complete(value.text, contact.address) ?: return
        dismissed = true
        editor = next
        onChange(next.text)
    }

    ExposedDropdownMenuBox(expanded, onExpandedChange = { dismissed = !it }) {
        androidx.compose.material3.TextField(
            colors = composeFieldColors(),
            value = value,
            onValueChange = { next ->
                editor = next
                dismissed = false
                if (next.text != text) onChange(next.text)
            },
            modifier = Modifier.fillMaxWidth()
                .onFocusChanged {
                    focused = it.isFocused
                    onEditing(focused)
                    if (focused) dismissed = false
                }
                .onPreviewKeyEvent { event ->
                    if (!expanded || event.type != KeyEventType.KeyDown || value.composition != null ||
                        event.isShiftPressed || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
                    ) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> highlighted = (highlighted + 1) % matches.size
                        Key.DirectionUp -> highlighted = if (highlighted <= 0) matches.lastIndex else highlighted - 1
                        Key.Enter, Key.NumPadEnter -> {
                            val selected = matches.getOrNull(highlighted)
                            if (selected == null) dismissed = true else choose(selected)
                        }
                        Key.Escape -> dismissed = true
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                // Anchor for placement only. The default menu keyboard handler steals
                // focus on arrow key-up, preventing further editing in the field.
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = false),
            readOnly = !enabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
            label = { Text(label) },
            supportingText = supportingText?.takeIf { enabled }?.let { { Text(it) } },
            trailingIcon = trailingIcon,
        )
        if (expanded) {
            ExposedDropdownMenu(expanded = true, onDismissRequest = { dismissed = true }) {
                matches.forEachIndexed { index, contact ->
                    val active = index == highlighted
                    val requester = remember { BringIntoViewRequester() }
                    LaunchedEffect(active) {
                        if (active) requester.bringIntoView()
                    }
                    DropdownMenuItem(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .bringIntoViewRequester(requester)
                            .semantics { selected = active }
                            .then(if (active) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier),
                        text = {
                            Column(Modifier.padding(vertical = 8.dp)) {
                                if (contact.name.isNotEmpty()) {
                                    Text(contact.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(contact.address, style = MaterialTheme.typography.bodyMedium)
                            }
                        },
                        onClick = { choose(contact) },
                    )
                }
            }
        }
    }
}
