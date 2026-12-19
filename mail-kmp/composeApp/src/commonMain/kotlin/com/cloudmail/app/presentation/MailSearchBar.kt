package com.cloudmail.app.presentation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.cloudmail.app.AppState
import com.cloudmail.app.MailViewModel
import com.cloudmail.app.parseMailSearch
import com.cloudmail.app.withoutSearchFilter

@Stable
internal class SearchInput(initialQuery: String = "") {
    var query by mutableStateOf(initialQuery)
    var unread by mutableStateOf(false)
    var attachments by mutableStateOf(false)
    var dates by mutableStateOf(false)
    var after by mutableStateOf("")
    var before by mutableStateOf("")

    fun submit(vm: MailViewModel) {
        val typed = parseMailSearch(query, null)
        if (typed.read != null) unread = false
        if (typed.hasAttachment != null) attachments = false
        vm.search(query, read = false.takeIf { unread }, hasAttachment = true.takeIf { attachments },
            after = after.trim().takeIf { dates && it.isNotBlank() },
            before = before.trim().takeIf { dates && it.isNotBlank() })
    }
}

@Composable
internal fun MailSearchBar(state: AppState, input: SearchInput, onClose: () -> Unit, onSearch: () -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val typed = remember(input.query) { parseMailSearch(input.query, null) }
    val unread = typed.read?.not() ?: input.unread
    val attachments = typed.hasAttachment ?: input.attachments
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun submit() {
        keyboard?.hide()
        onSearch()
    }
    val senders = remember(input.query, state.messages) {
        val prefix = input.query.trim().removePrefix("from:")
        if (prefix.length < 2 || input.query == state.query) emptyList()
        else state.messages.asSequence().take(150)
            .filter { it.fromAddress.contains(prefix, true) || it.fromName.contains(prefix, true) }
            .map { it.fromAddress }.filter { it.length <= 200 && '@' in it && it.none(Char::isWhitespace) }
            .distinctBy { it.lowercase() }.take(3).toList()
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        OutlinedTextField(
            input.query, { input.query = it },
            Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Enter) { submit(); true } else false
            },
            placeholder = { Text("Search subject, people and message content", maxLines = 1) },
            leadingIcon = { IconButton(onClick = ::submit) { Icon(Icons.Default.Search, "Search") } },
            trailingIcon = { IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close search") } },
            singleLine = true,
            isError = state.searchProblem != null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() })
        )
        state.searchProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            senders.forEach { sender ->
                AssistChip(onClick = { input.query = "from:$sender"; submit() }, label = { Text("From $sender") })
            }
            FilterChip(selected = unread, onClick = {
                input.query = withoutSearchFilter(input.query, "is", setOf("read", "unread"))
                input.unread = !unread
                submit()
            }, label = { Text("Unread") })
            FilterChip(selected = attachments, onClick = {
                input.query = withoutSearchFilter(input.query, "has", setOf("attachment"))
                input.attachments = !attachments
                submit()
            }, label = { Text("Has attachments") })
            FilterChip(selected = input.dates, onClick = {
                input.dates = !input.dates
                if (!input.dates) submit()
            }, label = { Text("Date range") })
            if (input.query.isBlank()) {
                listOf("is:starred", "in:sent", "in:inbox").forEach { operator ->
                    AssistChip(onClick = { input.query = operator; submit() }, label = { Text(operator) })
                }
            }
        }
        if (input.dates) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input.after, { input.after = it }, Modifier.weight(1f),
                label = { Text("After") }, placeholder = { Text("YYYY-MM-DD") }, singleLine = true)
            OutlinedTextField(input.before, { input.before = it }, Modifier.weight(1f),
                label = { Text("Before") }, placeholder = { Text("YYYY-MM-DD") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { submit() }))
            TextButton(onClick = ::submit) { Text("Apply") }
        }
    }
}
