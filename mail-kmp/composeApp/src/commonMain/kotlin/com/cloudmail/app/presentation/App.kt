@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.cloudmail.app.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.ReplyAll
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudmail.app.*
import kotlinx.coroutines.launch

@Composable
fun App(viewModel: MailViewModel) {
    val state by viewModel.state.collectAsState()
    CloudMailTheme(state.theme, state.textScale, state.dynamicColor) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (state.session == null) LoginScreen(state, viewModel)
            else MailWorkspace(state, viewModel)
        }
    }
}

@Composable
internal fun LoginScreen(state: AppState, vm: MailViewModel) {
    var server by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val canLogin = !state.loading && server.isNotBlank() && email.isNotBlank() && password.isNotBlank()
    Box(Modifier.fillMaxSize().imePadding().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(Icons.Default.Cloud, "Cloud Mail", Modifier.padding(20.dp).size(36.dp), tint = MaterialTheme.colorScheme.primary)
            }
            Text("Your mail. Your cloud.", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text("Sign in to your existing Cloud Mail server. Your addresses and messages stay together across devices.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(server, { server = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Server URL") }, placeholder = { Text("https://mail.example.com") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), enabled = !state.loading)
            OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("Account") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next), enabled = !state.loading)
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (canLogin) vm.login(server, email, password) }), enabled = !state.loading)
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            Button(onClick = { vm.login(server, email, password); password = "" }, enabled = canLogin, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                if (state.loading) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Signing in…") } else Text("Sign in")
            }
            Text("A secure HTTPS connection is required. Passwords are never saved on this device.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun MailWorkspace(state: AppState, vm: MailViewModel) {
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    LaunchedEffect(state.sendStatus) { if (state.sendStatus == "sent") snackbars.showSnackbar("Message sent") }
    LaunchedEffect(state.confirmedSends, state.composer == null) {
        val count = state.confirmedSends
        if (count > 0 && state.composer == null) {
            val message = if (count == 1) "Confirmed that your earlier message was sent"
                else "Confirmed that $count earlier messages were sent"
            snackbars.showSnackbar(message, duration = SnackbarDuration.Long)
            vm.dismissDeliveryConfirmation()
        }
    }
    val workspaceFocus = remember { FocusRequester() }
    val mailboxList = key(state.folder, state.selectedAccountId, state.search) { rememberLazyListState() }
    var showSearch by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var showDrafts by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Message?>(null) }
    var searchInput by remember { mutableStateOf(SearchInput(state.query)) }
    var editing by remember { mutableStateOf(false) }
    fun resetSearch() {
        showSearch = false
        searchInput = SearchInput()
    }
    fun closeSearch() {
        resetSearch()
        vm.search("")
    }
    fun openSearch() {
        settings = false
        showDrafts = false
        vm.select(null)
        showSearch = true
    }
    fun confirmDelete(message: Message) { pendingDelete = message }
    fun search() = searchInput.submit(vm)
    val keyboard = Modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) false
        else when {
            (event.isCtrlPressed || event.isMetaPressed) && event.key == Key.K && state.composer == null -> { openSearch(); true }
            (event.isCtrlPressed || event.isMetaPressed) && event.key == Key.N && state.accounts.isNotEmpty() -> { vm.compose(); true }
            event.key == Key.Escape -> { when { state.composer != null -> vm.closeComposer(); settings -> settings = false; state.selected != null -> vm.select(null); showSearch -> closeSearch() }; true }
            !editing && state.composer == null && !showSearch && !settings && event.key == Key.R && state.selected != null -> { vm.compose("reply", state.selected); true }
            !editing && state.composer == null && !showSearch && !settings && event.key == Key.Delete && state.selected != null -> { confirmDelete(state.selected); true }
            else -> false
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().then(keyboard).focusRequester(workspaceFocus).focusable()) {
        val scale = (state.textScale * LocalDensity.current.fontScale).coerceIn(1f, 1.6f)
        val navigationWidth = if (maxWidth < 720.dp) (maxWidth * .88f).coerceAtMost(360.dp) else MailSpace.navigation * scale
        val expanded = maxWidth >= 1100.dp
        val split = maxWidth >= 720.dp
        val listWidth = if (expanded) {
            ((maxWidth - navigationWidth) * 0.32f).coerceIn(MailSpace.list, 540.dp)
        } else 320.dp
        // An empty modal drawer has coincident open/closed anchors and can intercept input.
        val drawer = if (expanded) null else rememberDrawerState(DrawerValue.Closed)
        fun closeDrawer() {
            if (drawer != null) scope.launch { drawer.close() }
        }
        LaunchedEffect(showSearch, expanded) { if (!showSearch) workspaceFocus.requestFocus() }
        val navigation: @Composable () -> Unit = {
            NavigationPanel(state, showDrafts, settings, Modifier.width(navigationWidth),
                onFolder = {
                    resetSearch()
                    vm.setFolder(it)
                    settings = false
                    showDrafts = false
                    closeDrawer()
                },
                onAccount = {
                    vm.setAccount(it)
                    if (showSearch) search()
                    closeDrawer()
                },
                onCompose = { vm.compose(); closeDrawer() },
                onSettings = {
                    if (showSearch) closeSearch()
                    vm.select(null)
                    settings = true
                    showDrafts = false
                    closeDrawer()
                },
                onDrafts = {
                    if (showSearch) closeSearch()
                    showDrafts = true
                    settings = false
                    vm.select(null)
                    closeDrawer()
                }
            )
        }
        val content: @Composable () -> Unit = {
            Scaffold(snackbarHost = { SnackbarHost(snackbars) }, topBar = {
                if (drawer != null && !split && state.selected != null && !settings && !showDrafts) {
                    MessageToolbar(state.selected, vm, ::confirmDelete, onBack = { vm.select(null) })
                } else if (drawer != null && !split && !settings && !showDrafts && !showSearch) {
                    MobileMailboxHeader(state, mailboxList, onMenu = { scope.launch { drawer.open() } },
                        onSearch = ::openSearch, onAddress = vm::setAccount, onRefresh = vm::refresh)
                } else if (drawer != null) TopAppBar(
                    title = {
                        Column {
                            Text(when {
                                settings -> "Settings"
                                showDrafts -> "Drafts"
                                showSearch -> "Search mail"
                                else -> folderTitle(state.folder)
                            }, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (!showDrafts && !settings && (split || state.selected == null)) {
                                Text(messageCount(state), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    },
                    navigationIcon = { IconButton(onClick = { if (!split && state.selected != null) vm.select(null) else scope.launch { drawer.open() } }) { Icon(if (!split && state.selected != null) Icons.AutoMirrored.Filled.ArrowBack else Icons.Default.Menu, if (!split && state.selected != null) "Back to messages" else "Open navigation") } },
                    actions = {
                        if (!settings && !showDrafts && !showSearch && (split || state.selected == null)) {
                            JumpToNewest(mailboxList)
                        }
                        if (!showSearch) IconButton(onClick = ::openSearch) { Icon(Icons.Default.Search, "Search all mail") }
                        IconButton(onClick = vm::refresh, enabled = !state.loading) { Icon(Icons.Default.Refresh, "Refresh messages") }
                    },
                )
            }, bottomBar = {
                if (!split && !settings && !showSearch && state.selected == null) {
                    MobileFolders(state, showDrafts) { target ->
                        if (target == "drafts") showDrafts = true
                        else {
                            if (!showDrafts && state.folder == target) mailboxList.requestScrollToItem(0)
                            else vm.setFolder(target)
                            showDrafts = false
                        }
                    }
                }
            }, floatingActionButton = {
                if (!settings && state.accounts.isNotEmpty() && state.composer == null && state.selected == null && !expanded) ExtendedFloatingActionButton(
                    onClick = { vm.compose() },
                    expanded = !mailboxList.canScrollBackward || showDrafts,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(18.dp),
                    icon = { Icon(Icons.Default.Edit, "Compose mail") }, text = { Text("Compose") }
                )
            }) { padding ->
                Row(Modifier.fillMaxSize().padding(padding)) {
                    if (expanded) {
                        Surface(Modifier.fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLow) { navigation() }
                        VerticalDivider()
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (state.offline) StatusBanner("Offline · Your saved mail is available. Changes will sync when connected.", false, vm::refresh)
                        state.error?.let { StatusBanner(it, true, { if (showSearch) search() else vm.refresh() }, vm::clearError) }
                        Box(Modifier.fillMaxWidth().height(4.dp)) {
                            if (state.loading || state.searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        if (state.loading && state.messages.isEmpty() && state.selected == null && !settings && !showDrafts) {
                            Text(if (state.syncProcessed > 0) "Syncing mail · ${state.syncProcessed} updates saved" else "Checking for mail…",
                                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
                        }
                        if (showSearch && (split || state.selected == null)) {
                            MailSearchBar(state, searchInput, ::closeSearch, ::search)
                        }
                        when {
                            settings -> SettingsScreen(state, vm)
                            showDrafts -> DraftList(state, vm)
                            split -> Row(Modifier.weight(1f)) {
                                Column(Modifier.width(listWidth).fillMaxHeight()) {
                                    if (expanded) ListHeader(state, vm, mailboxList, onSearch = if (!showSearch) ::openSearch else null)
                                    MessageList(state, vm, mailboxList, ::confirmDelete)
                                }
                                VerticalDivider()
                                Box(Modifier.weight(1f).fillMaxHeight()) { state.selected?.let { MessageDetail(it, state, vm, ::confirmDelete) } ?: EmptyPane("A little space to focus", "Choose a message to read it here.", Icons.Default.MarkEmailRead) }
                            }
                            state.selected != null -> MessageDetail(state.selected, state, vm, ::confirmDelete, embeddedToolbar = false)
                            else -> MessageList(state, vm, mailboxList, ::confirmDelete)
                        }
                    }
                }
            }
        }
        if (drawer == null) content()
        else ModalNavigationDrawer(
            drawerState = drawer,
            drawerContent = { ModalDrawerSheet { navigation() } },
            content = content
        )
    }
    pendingDelete?.let { message ->
        AlertDialog(onDismissRequest = { pendingDelete = null }, title = { Text("Delete this message?") }, text = { Text(message.subject.ifBlank { "(No subject)" }) }, confirmButton = { TextButton(onClick = {
            pendingDelete = null
            vm.delete(message)
            scope.launch { if (snackbars.showSnackbar("Message deleted", "Undo", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) vm.undoDelete(message) }
        }) { Text("Delete", color = MaterialTheme.colorScheme.error) } }, dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Keep message") } })
    }
    state.composer?.let { Composer(it, state, vm, onEditing = { editing = it }) }
}

@Composable
private fun NavigationPanel(state: AppState, showDrafts: Boolean, showSettings: Boolean, modifier: Modifier, onFolder: (String) -> Unit, onAccount: (Long?) -> Unit, onCompose: () -> Unit, onSettings: () -> Unit, onDrafts: () -> Unit) {
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.padding(12.dp, 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Cloud, null, tint = MaterialTheme.colorScheme.primary)
            Text("Cloud Mail", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        FilledTonalButton(onCompose, Modifier.fillMaxWidth().padding(bottom = 16.dp).heightIn(min = 48.dp), enabled = state.accounts.isNotEmpty()) { Icon(Icons.Default.Edit, null); Spacer(Modifier.width(10.dp)); Text("Compose") }
        listOf(Triple("inbox", "Inbox", Icons.Default.Inbox), Triple("sent", "Sent", Icons.AutoMirrored.Filled.Send), Triple("star", "Starred", Icons.Default.Star)).forEach { (folder, label, icon) ->
            val unreadBadge = if (folder == "inbox" && state.inboxUnreadCount > 0) state.inboxUnreadCount else 0
            NavigationDrawerItem(
                label = { Text(label) },
                selected = state.folder == folder && !showDrafts && !showSettings,
                onClick = { onFolder(folder) },
                icon = { Icon(icon, null) },
                badge = { if (unreadBadge > 0) Text(if (unreadBadge > 99) "99+" else unreadBadge.toString()) },
                modifier = Modifier.heightIn(min = 48.dp)
            )
        }
        val draftCount = state.visibleDrafts().size
        NavigationDrawerItem(label = { Text("Drafts") }, selected = showDrafts, onClick = onDrafts, icon = { Icon(Icons.Default.Drafts, null) }, badge = { if (draftCount > 0) Text(draftCount.toString()) })
        if (state.accounts.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("YOUR ADDRESSES", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.accounts.size > 1) {
                    Text(state.accounts.size.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (state.accounts.size == 1) {
                val single = state.accounts.first()
                TextButton(onClick = { onAccount(single.id) }, modifier = Modifier.fillMaxWidth()) {
                    Text(single.email, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                        style = MaterialTheme.typography.bodySmall)
                    if (state.selectedAccountId == single.id) Icon(Icons.Default.Check, "Selected", Modifier.size(16.dp))
                }
            } else {
                var expanded by rememberSaveable(state.session?.userId) { mutableStateOf(false) }
                var addressFilter by remember(expanded) { mutableStateOf("") }
                val selected = state.accounts.firstOrNull { it.id == state.selectedAccountId }
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(selected?.email ?: "All addresses", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                        style = MaterialTheme.typography.bodySmall)
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        if (expanded) "Collapse addresses" else "Expand addresses", Modifier.size(20.dp))
                }
                if (expanded) {
                    fun choose(id: Long?) { expanded = false; onAccount(id) }
                    val query = addressFilter.trim()
                    val filtered = remember(state.accounts, query) {
                        if (query.isEmpty()) state.accounts
                        else state.accounts.filter { it.email.contains(query, ignoreCase = true) || it.name.contains(query, ignoreCase = true) }
                    }
                    if (state.accounts.size > 6) {
                        OutlinedTextField(
                            value = addressFilter,
                            onValueChange = { addressFilter = it },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            placeholder = { Text("Filter addresses", style = MaterialTheme.typography.bodySmall) },
                            singleLine = true
                        )
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                        if (query.isEmpty()) {
                            item(key = "all") {
                                TextButton(onClick = { choose(null) }, modifier = Modifier.fillMaxWidth()) {
                                    Text("All addresses", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    if (selected == null) Icon(Icons.Default.Check, "Selected", Modifier.size(18.dp))
                                }
                            }
                        }
                        items(filtered, key = { it.id }) { account ->
                            TextButton(onClick = { choose(account.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(account.email, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                                    style = MaterialTheme.typography.bodySmall)
                                if (selected?.id == account.id) Icon(Icons.Default.Check, "Selected", Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
        NavigationDrawerItem(label = { Text("Settings") }, selected = showSettings, onClick = onSettings, icon = { Icon(Icons.Default.Settings, null) })
    }
}

private fun AppState.visibleDrafts() =
    if (selectedAccountId == null) drafts else drafts.filter { it.accountId == selectedAccountId }

@Composable
private fun DraftList(state: AppState, vm: MailViewModel) {
    val drafts = state.visibleDrafts()
    state.draftSyncError?.let { StatusBanner(it, true, vm::syncDraftsNow) }
    if (state.syncingDrafts) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (drafts.isEmpty()) {
        if (!state.syncingDrafts && state.draftSyncError == null) EmptyPane("No saved drafts", "Start a message to save it here.", Icons.Default.Edit)
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(drafts, key = { it.id }) { draft ->
            OutlinedCard(onClick = { vm.openDraft(draft) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(draft.subject.ifBlank { "(No subject)" }, style = MaterialTheme.typography.titleMedium)
                    if (state.accounts.size > 1) {
                        state.accounts.find { it.id == draft.accountId }?.let {
                            Text("From: ${it.email}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("To: ${draft.to.ifBlank { "No recipients yet" }}", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(draft.text.take(180), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (draft.operationId != null) Text("Delivery status: ${draft.sendStatus ?: "pending"} · Open to check", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    else Text(draft.saveLabel(state), style = MaterialTheme.typography.labelMedium,
                        color = if (draft.needsReview) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (draft.attachments.isNotEmpty()) Text("${draft.attachments.size} attachments", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

internal fun folderTitle(folder: String) = when(folder) { "sent" -> "Sent"; "star" -> "Starred"; else -> "Inbox" }

private fun messageCount(state: AppState): String {
    val count = state.messages.size
    val more = if (state.nextSearchPage != null) "+" else ""
    return "$count$more " + if (count == 1 && more.isEmpty()) "message" else "messages"
}

@Composable
private fun JumpToNewest(list: LazyListState) {
    if (list.canScrollBackward) {
        IconButton(onClick = { list.requestScrollToItem(0) }) {
            Icon(Icons.Default.VerticalAlignTop, "Jump to newest message")
        }
    }
}

@Composable
private fun ListHeader(state: AppState, vm: MailViewModel, list: LazyListState, onSearch: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (state.search != null) "Search results" else folderTitle(state.folder),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(messageCount(state), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        onSearch?.let {
            JumpToNewest(list)
            IconButton(onClick = it) { Icon(Icons.Default.Search, "Search all mail") }
        }
        IconButton(onClick = vm::refresh, enabled = !state.loading) { Icon(Icons.Default.Refresh, "Sync now") }
    }
}

@Composable
private fun MessageList(state: AppState, vm: MailViewModel, list: LazyListState, onDelete: (Message) -> Unit) {
    if (state.search != null) {
        MessageRows(state, vm, list, onDelete)
        return
    }
    var pulled by remember(list) { mutableStateOf(false) }
    var wasLoading by remember(list) { mutableStateOf(state.loading) }
    LaunchedEffect(state.loading) {
        if (pulled && wasLoading && !state.loading) {
            pulled = false
            if (state.messages.isNotEmpty()) list.animateScrollToItem(0)
        } else if (!state.loading) {
            pulled = false
        }
        wasLoading = state.loading
    }
    PullToRefreshBox(
        isRefreshing = pulled && state.loading,
        onRefresh = {
            if (!state.loading) {
                pulled = true
                vm.refresh()
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { MessageRows(state, vm, list, onDelete) }
}

@Composable
private fun MessageRows(state: AppState, vm: MailViewModel, list: LazyListState, onDelete: (Message) -> Unit) {
    val haptics = LocalHapticFeedback.current
    // A batch can move the current key beyond LazyColumn's nearby-key lookup range.
    SideEffect {
        val layout = list.layoutInfo
        if (state.search == null && state.messages.isNotEmpty()) {
            // Follow new mail only at the resting top. Keep stable anchors during
            // initial replay, active scrolling and split-pane reading.
            val first = layout.visibleItemsInfo.firstOrNull()
            if (!state.loading && state.selected == null && !list.isScrollInProgress &&
                !list.canScrollBackward && first != null && first.key != state.messages.first().id) {
                list.requestScrollToItem(0)
                return@SideEffect
            }
            // Keep the first surviving row at its old pixel offset, including after removals.
            for (item in layout.visibleItemsInfo) {
                if (state.messages.getOrNull(item.index)?.id == item.key) break
                val next = state.messages.indexOfFirst { it.id == item.key }
                if (next >= 0) {
                    list.requestScrollToItem(next, -item.offset)
                    break
                }
            }
        }
    }
    val showRecipientAccount = state.accounts.size > 1 && state.selectedAccountId == null
    val accountById = remember(state.accounts) { state.accounts.associateBy { it.id } }
    if (state.messages.isEmpty() && state.nextSearchPage == null) {
        Box(Modifier.fillMaxSize()) {
            when {
                state.loading || state.searching -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.searchProblem != null -> Unit
                state.search != null -> EmptyPane("No matching messages", "Try another keyword or remove a filter.", Icons.Default.Search)
                else -> EmptyPane("You're all caught up", "No messages in this view.", Icons.Default.Inbox, vm::refresh)
            }
        }
    } else LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 96.dp)) {
        items(state.messages, key = { it.id }) { message ->
            var contextMenu by remember(message.id) { mutableStateOf(false) }
            val dismiss = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
                when (value) {
                    SwipeToDismissBoxValue.StartToEnd -> { haptics.performHapticFeedback(HapticFeedbackType.LongPress); if (state.gestureRead == "star") vm.star(message, !message.starred) else vm.markRead(message, !message.read); false }
                    SwipeToDismissBoxValue.EndToStart -> { haptics.performHapticFeedback(HapticFeedbackType.LongPress); if (state.gestureDelete == "star") vm.star(message, !message.starred) else onDelete(message); false }
                    else -> false
                }
            })
            Box(Modifier.pointerInput(message.id) { awaitPointerEventScope { while (true) { val event = awaitPointerEvent(); if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) { contextMenu = true; event.changes.forEach { it.consume() } } } } }) {
            SwipeToDismissBox(state = dismiss, backgroundContent = {
                val direction = dismiss.dismissDirection
                val deleting = direction == SwipeToDismissBoxValue.EndToStart && state.gestureDelete != "star"
                val swipeBg = when {
                    deleting -> MaterialTheme.colorScheme.errorContainer
                    direction == SwipeToDismissBoxValue.StartToEnd && state.gestureRead != "star" -> MaterialTheme.colorScheme.primaryContainer
                    direction != SwipeToDismissBoxValue.Settled -> MaterialTheme.colorScheme.tertiaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                }
                val swipeFg = when {
                    deleting -> MaterialTheme.colorScheme.onErrorContainer
                    direction == SwipeToDismissBoxValue.StartToEnd && state.gestureRead != "star" -> MaterialTheme.colorScheme.onPrimaryContainer
                    direction != SwipeToDismissBoxValue.Settled -> MaterialTheme.colorScheme.onTertiaryContainer
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    Modifier.fillMaxSize().background(swipeBg).padding(horizontal = 24.dp),
                    horizontalArrangement = when (direction) {
                        SwipeToDismissBoxValue.EndToStart -> Arrangement.End
                        SwipeToDismissBoxValue.StartToEnd -> Arrangement.Start
                        else -> Arrangement.SpaceBetween
                    },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (direction != SwipeToDismissBoxValue.EndToStart) {
                        Icon(if (state.gestureRead == "star") Icons.Default.Star else Icons.Default.MarkEmailRead, "Read action", tint = swipeFg)
                    }
                    if (direction != SwipeToDismissBoxValue.StartToEnd) {
                        Icon(if (state.gestureDelete == "star") Icons.Default.Star else Icons.Default.Delete, "Delete action", tint = swipeFg)
                    }
                }
            }, enableDismissFromStartToEnd = state.gestureRead != "none", enableDismissFromEndToStart = state.gestureDelete != "none") {
                MessageRow(
                    message,
                    selected = state.selected?.id == message.id,
                    accountLabel = if (showRecipientAccount) accountById[message.accountId]?.email else null,
                    onClick = { vm.select(message) },
                    onStar = { vm.star(message, !message.starred) }
                )
            }
            DropdownMenu(expanded = contextMenu, onDismissRequest = { contextMenu = false }) {
                DropdownMenuItem(text = { Text("Open message") }, onClick = { contextMenu = false; vm.select(message) })
                DropdownMenuItem(text = { Text(if (message.read) "Mark unread" else "Mark read") }, onClick = { contextMenu = false; vm.markRead(message, !message.read) })
                DropdownMenuItem(text = { Text(if (message.starred) "Remove star" else "Star") }, onClick = { contextMenu = false; vm.star(message, !message.starred) })
                DropdownMenuItem(text = { Text("Reply") }, onClick = { contextMenu = false; vm.compose("reply", message) })
                DropdownMenuItem(text = { Text("Delete") }, onClick = { contextMenu = false; onDelete(message) })
            }
            }

        }
        if (state.nextSearchPage != null) item {
            TextButton(vm::moreSearchResults, Modifier.fillMaxWidth(), enabled = !state.searching) {
                Text("Load more results")
            }
        }
    }
}

@Composable
private fun MessageRow(message: Message, selected: Boolean, accountLabel: String? = null, onClick: () -> Unit, onStar: () -> Unit) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    val person = if (message.folder == "sent") message.to.joinToString(", ").ifBlank { "No recipients" } else message.fromName.ifBlank { message.fromAddress }
    val avatarSeed = if (message.folder == "sent") person else message.fromAddress.ifBlank { person }
    val (avatarBg, avatarFg) = senderAvatarColors(avatarSeed, isDark)
    val dateLabel = remember(message.receivedAt) { formatMailListDate(message.receivedAt) }
    Surface(onClick = onClick, color = bg, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "${if (!message.read) "Unread, " else ""}$person, ${message.subject}, ${message.receivedAt}" }) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.padding(top = 2.dp).size(42.dp).background(avatarBg, CircleShape), contentAlignment = Alignment.Center) {
                Text(person.take(1).uppercase(), style = MaterialTheme.typography.titleLarge, color = avatarFg)
            }
            Column(Modifier.weight(1f)) {
                Row(Modifier.padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(person, Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge, fontWeight = if (message.read) FontWeight.Normal else FontWeight.Bold)
                    Text(dateLabel, style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (message.read) FontWeight.Normal else FontWeight.Bold,
                        color = if (message.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(message.subject.ifBlank { "(No subject)" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, fontWeight = if (message.read) FontWeight.Normal else FontWeight.SemiBold)
                        val preview = remember(message.text) { message.text.take(512).replace(Regex("""\s+"""), " ").trim() }
                        if (preview.isNotEmpty()) Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onStar) {
                        Icon(if (message.starred) Icons.Default.Star else Icons.Default.StarBorder,
                            if (message.starred) "Remove star" else "Star message",
                            tint = if (message.starred) (if (isDark) Color(0xFFFFD36A) else Color(0xFFAC6800))
                                else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
                    }
                }
                if (!accountLabel.isNullOrBlank() || message.attachments.isNotEmpty()) {
                    Row(Modifier.padding(end = 12.dp, top = 3.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (message.attachments.isNotEmpty()) {
                            Surface(Modifier.weight(1f, fill = false), shape = CircleShape,
                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val file = message.attachments.first()
                                    val image = file.mimeType.startsWith("image/")
                                    val pdf = file.mimeType == "application/pdf"
                                    Icon(when { image -> Icons.Default.Image; pdf -> Icons.Default.PictureAsPdf; else -> Icons.Default.AttachFile },
                                        null, Modifier.size(16.dp), tint = if (image || pdf) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(4.dp))
                                    Text(message.attachments.first().name, Modifier.weight(1f, fill = false), maxLines = 1,
                                        overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelMedium)
                                    if (message.attachments.size > 1) Text(" +${message.attachments.size - 1}", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        if (!accountLabel.isNullOrBlank()) Text(accountLabel, Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (message.folder == "sent") Text(deliveryLabel(message.status), style = MaterialTheme.typography.labelSmall,
                    color = if (message.status in listOf(3, 4, 8)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun EmptyPane(title: String, description: String, icon: androidx.compose.ui.graphics.vector.ImageVector, retry: (() -> Unit)? = null) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 340.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            retry?.let { TextButton(it) { Text("Refresh") } }
        }
    }
}

@Composable
internal fun StatusBanner(text: String, error: Boolean, retry: () -> Unit, dismiss: (() -> Unit)? = null) {
    Surface(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(retry) { Text("Retry") }
            dismiss?.let { IconButton(it) { Icon(Icons.Default.Close, "Dismiss error", Modifier.size(18.dp)) } }
        }
    }
}

@Composable
private fun MobileMailboxHeader(
    state: AppState, list: LazyListState, onMenu: () -> Unit, onSearch: () -> Unit,
    onAddress: (Long?) -> Unit, onRefresh: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var choosing by remember { mutableStateOf(false) }
    val selected = state.accounts.firstOrNull { it.id == state.selectedAccountId }
    val identity = selected?.email ?: state.session?.email.orEmpty()
    Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp)) {
        Surface(Modifier.fillMaxWidth().padding(top = 10.dp), shape = CircleShape, color = colors.surfaceContainer) {
            Row(Modifier.heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onMenu) { Icon(Icons.Default.Menu, "Open navigation") }
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = onSearch)
                    .semantics { contentDescription = "Search all mail" }, contentAlignment = Alignment.CenterStart) {
                    Text("Search in mail", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                }
                IconButton(onClick = { choosing = true }, modifier = Modifier.semantics { contentDescription = "Switch address" }) {
                    Box(Modifier.size(34.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                        Text(identity.firstOrNull()?.uppercase() ?: "C", color = colors.onPrimary, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(folderTitle(state.folder), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(selected?.email ?: messageCount(state), Modifier.weight(1f).padding(start = 10.dp),
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            JumpToNewest(list)
            IconButton(onClick = onRefresh, enabled = !state.loading) { Icon(Icons.Default.Refresh, "Refresh messages", Modifier.size(21.dp)) }
        }
    }
    if (choosing) ModalBottomSheet(onDismissRequest = { choosing = false }) {
        var query by remember { mutableStateOf("") }
        Text("Switch address", Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.titleLarge)
        if (state.accounts.size > 6) OutlinedTextField(query, { query = it },
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), singleLine = true,
            label = { Text("Find an address") }, leadingIcon = { Icon(Icons.Default.Search, null) })
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp).imePadding(), contentPadding = PaddingValues(12.dp)) {
            item {
                NavigationDrawerItem(label = { Text("All addresses") }, selected = selected == null,
                    icon = { Icon(Icons.Default.AllInbox, null) }, onClick = { choosing = false; onAddress(null) })
            }
            items(state.accounts.filter { it.email.contains(query.trim(), true) || it.name.contains(query.trim(), true) }, key = { it.id }) { account ->
                NavigationDrawerItem(label = { Text(account.email, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
                    selected = selected == account, icon = { Icon(Icons.Default.AlternateEmail, null) },
                    onClick = { choosing = false; onAddress(account.id) })
            }
        }
    }
}

@Composable
private fun MobileFolders(state: AppState, drafts: Boolean, select: (String) -> Unit) {
    val current = if (drafts) "drafts" else state.folder
    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.navigationBarsPadding().height(64.dp), windowInsets = WindowInsets(0)) {
        listOf(
            Triple("inbox", "Inbox", Icons.Default.Inbox),
            Triple("star", "Starred", Icons.Default.StarBorder),
            Triple("sent", "Sent", Icons.AutoMirrored.Filled.Send),
            Triple("drafts", "Drafts", Icons.Default.Drafts)
        ).forEach { (folder, label, icon) ->
            NavigationBarItem(selected = current == folder, onClick = { select(folder) },
                colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
                icon = {
                    BadgedBox(badge = {
                        if (folder == "inbox" && state.inboxUnreadCount > 0) {
                            Badge { Text(if (state.inboxUnreadCount > 99) "99+" else state.inboxUnreadCount.toString()) }
                        }
                    }) {
                        Icon(if (folder == "star" && current == folder) Icons.Default.Star else icon, "Go to $label")
                    }
                })
        }
    }
}
