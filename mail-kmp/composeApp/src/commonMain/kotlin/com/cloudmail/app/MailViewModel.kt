package com.cloudmail.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

class MailViewModel(private val platform: PlatformServices = createPlatformServices()) : ViewModel() {
    private val store = MailStore(platform)
    private val _state = MutableStateFlow(AppState(secureStorage = platform.persistentSecureStorage))
    val state: StateFlow<AppState> = _state.asStateFlow()
    private val httpClient = platform.httpClient()
    private var sessionJob = SupervisorJob(viewModelScope.coroutineContext[Job])
    private var sessionScope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
    private var api: ApiClient? = null
    private val repository = MailRepository(store, { sessionJob.isActive && _state.value.session != null }) { api ?: error("Sign in first") }
    private var loginJob: Job? = null
    private var authenticationGeneration = 0L
    private var closed = false
    private var searchJob: Job? = null
    private var searchGeneration = 0L
    private var syncJob: Job? = null
    private var refreshJob: Job? = null
    private var refreshRequested = false
    private var cacheJob: Job? = null
    private val publicationLock = Mutex()
    private var forwardJob: Job? = null
    private lateinit var draftSync: DraftSync
    private var draftSyncJob: Job? = null
    private var draftTimer: Job? = null
    private var draftSyncRequested = false
    private var registeredPushToken: String? = null
    private var pushRegistrationJob: Job? = null
    // Capture IDs once on a restored session. A refresh during an active check must not start a second one.
    private var restoredSends: List<String>? = emptyList()
    init {
        val server = platform.secret("server") ?: platform.defaultServerUrl
        val session = platform.secret("session")?.let { runCatching { MailJson.decodeFromString<Session>(it) }.getOrNull() }
        val validServer = runCatching { ApiClient.validatedServer(server, platform.allowLocalHttp) }.isSuccess
        if (session != null && validServer && !sessionExpired(session)) {
            attach(server, session)
            restoredSends = null
            publishCache()
            refreshAutomatically()
        } else {
            if (session != null) {
                val owner = "$server#${session.userId}"
                platform.putSecret("session", null)
                val generation = authenticationGeneration
                viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { repository.clearOwnerIf(owner) { generation == authenticationGeneration || store.owner != owner } } }
            }
            _state.update { it.copy(serverUrl = server) }
        }
    }
    private fun attach(server: String, session: Session) {
        store.owner = "$server#${session.userId}"
        _state.update { it.copy(serverUrl = server, session = session) }
        val client = ApiClient(httpClient, server) { session.token }
        api = client
        draftSync = DraftSync(store, client, platform::randomId) { _state.value.composer?.id }
        draftSyncRequested = false
        startPolling()
        refreshPushRegistration()
    }
    private fun startPolling() {
        syncJob?.cancel()
        if (platform.usesSystemScheduler) return
        syncJob = sessionScope.launch { while (isActive) { delay(if (_state.value.offline) 30_000L else _state.value.syncMinutes.coerceAtLeast(15) * 60_000L); refresh() } }
    }
    fun onBackgroundSyncFinished() {
        if (_state.value.session != null) publishCache()
    }

    fun refreshNotificationStatus() {
        val status = platform.notificationStatus()
        _state.update { it.copy(notificationStatus = status) }
    }

    fun openSyncSettings() = platform.openSyncSettings()

    fun refreshAutomatically() {
        if (api != null && !state.value.loading && platform.automaticSyncEnabled()) refreshMailbox(automatic = true)
    }

    fun openNotificationSettings() = platform.openNotificationSettings()

    private fun publishCache() {
        cacheJob?.cancel()
        cacheJob = sessionScope.launch {
            try { publishCacheNow() } catch (error: Throwable) { report(error) }
        }
    }
    private suspend fun publishCacheNow() = publicationLock.withLock {
        withContext(platform.cacheDispatcher) { publishMailbox() }
    }
    private suspend fun publishMailbox() {
        val generation = store.generation
        val snapshot = _state.value
        if (snapshot.session == null) return
        val settings = store.settings()
        platform.configureSync(settings.syncMinutes)
        val notificationStatus = platform.notificationStatus()
        val cached = store.mailbox()
        val selected = _state.value.selected?.let { store.message(it.id) }
        val accounts = store.accounts()
        val allowed = accounts.map { it.id }.toSet()
        val address = snapshot.selectedAccountId?.takeIf { it in allowed }
        val removed = address != snapshot.selectedAccountId
        val messages = cached.values.filter {
            !it.deleted && it.accountId in allowed &&
                (address == null || it.accountId == address) && it.inFolder(snapshot.folder)
        }.sortedWith(compareByDescending<Message> { it.receivedAt }.thenByDescending { it.id })
        val inboxUnreadCount = cached.values.count {
            !it.deleted && it.accountId in allowed && it.folder == "inbox" && !it.read
        }
        val drafts = store.drafts().filter { it.accountId in allowed }
        val links = store.draftLinks().filter { it.accountId in allowed }
        val linkedIds = links.map { it.localId }.toSet()
        val syncedIds = links.filter { !it.dirty && it.deleteId == null }.map { it.localId }.toSet()
        currentCoroutineContext().ensureActive()
        if (store.generation != generation || _state.value.session == null) return
        _state.update { old ->
            if (old.folder != snapshot.folder || old.selectedAccountId != snapshot.selectedAccountId ||
                old.search != snapshot.search || old.session == null) return@update old
            val results = old.search?.takeUnless { removed }?.let { search ->
                old.messages.mapNotNull { cached[it.id] }.filter { it.accountId in allowed && search.matchesFields(it) }
            }
            val detail = old.selected?.takeIf { it.accountId in allowed && cached[it.id]?.deleted == false }
            val freshDrafts = old.drafts === snapshot.drafts
            val composer = old.composer?.takeIf { it.accountId in allowed }?.let { active ->
                val review = drafts.firstOrNull { it.id == active.id && it.needsReview }
                if (freshDrafts && review != null) active.copy(needsReview = true, missingReply = review.missingReply)
                else active
            }
            old.copy(
                // A save or discard publishes a new list while this cache read can still be in flight.
                drafts = if (freshDrafts) drafts else old.drafts.filter { it.accountId in allowed },
                linkedDrafts = if (freshDrafts) linkedIds else old.linkedDrafts,
                syncedDrafts = if (freshDrafts) syncedIds else old.syncedDrafts,
                syncDrafts = if (old.syncDrafts == snapshot.syncDrafts) settings.syncDrafts else old.syncDrafts,
                error = if (old.composer != null && composer == null)
                    "This sender address is no longer available. Its local drafts were removed." else old.error,
                composer = composer, sending = old.sending && composer != null,
                preparingAttachments = old.preparingAttachments && composer != null,
                selectedAccountId = address,
                query = if (removed) "" else old.query,
                search = old.search?.takeUnless { removed },
                searching = old.searching && !removed,
                searchProblem = old.searchProblem?.takeUnless { removed },
                nextSearchPage = old.nextSearchPage?.takeUnless { removed },
                accounts = accounts, messages = results ?: messages,
                selected = detail?.let { current -> selected?.takeIf { it.id == current.id && !it.deleted } ?: current },
                theme = settings.theme, textScale = settings.textScale, remoteImages = settings.remoteImages,
                defaultAccountId = settings.defaultAccountId?.takeIf { it in allowed }, gestureRead = settings.gestureRead,
                gestureDelete = settings.gestureDelete, syncMinutes = settings.syncMinutes,
                dynamicColor = settings.dynamicColor, preferHtml = settings.preferHtml,
                inboxUnreadCount = inboxUnreadCount, pushEnabled = platform.supportsPushNotifications,
                notificationStatus = notificationStatus
            )
        }
    }
    private suspend fun report(error: Throwable, preserveBusy: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (error is CancellationException) throw error
        val unauthorized = error is MailException && error.code == 401
        _state.update { it.copy(error = error.message ?: "Something went wrong. Try again.",
            offline = error is MailException && error.code == 0, loading = if (preserveBusy) it.loading else false) }
        if (unauthorized && _state.value.session == null) {
            _state.update { it.copy(error = "Sign-in failed. Check your email and password.") }
            return
        }
        if (unauthorized) {
            clearLocalSession("Session expired. Sign in again.")
        }
    }
    fun login(server: String, email: String, password: String) {
        if (_state.value.loading) return
        _state.update { it.copy(loading = true, error = null) }
        val generation = ++authenticationGeneration
        loginJob?.cancel()
        loginJob = viewModelScope.launch {
            try {
                sessionJob.cancelAndJoin(); sessionJob = SupervisorJob(viewModelScope.coroutineContext[Job]); sessionScope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
                val validated = ApiClient.validatedServer(server, platform.allowLocalHttp)
                val session = ApiClient(httpClient, validated) { null }.login(email.trim(), password)
                currentCoroutineContext().ensureActive()
                if (generation != authenticationGeneration) return@launch
                platform.putSecret("server", validated); platform.putSecret("session", MailJson.encodeToString(session))
                attach(validated, session); publishCache(); refresh()
            } catch (error: Throwable) { report(error) }
        }
    }
    fun refresh() = refreshMailbox(automatic = false)
    private fun refreshMailbox(automatic: Boolean) {
        if (api == null) return
        if (refreshJob?.isActive == true) { refreshRequested = true; return }
        refreshJob = sessionScope.launch {
            var silent = automatic && _state.value.messages.isNotEmpty()
            do {
                refreshRequested = false
                if (!silent) _state.update { it.copy(loading = true, error = null, syncProcessed = 0) }
                try {
                    val initial = withContext(platform.cacheDispatcher) { store.cursor() == null }
                    var published = 0
                    var lastPublication = TimeSource.Monotonic.markNow()
                    val session = _state.value.session ?: return@launch
                    repository.sync(onArrivals = { platform.notifyForSession(session, it) }) { count ->
                        val firstPages = count in 1..10 || (published < 100 && count >= 100)
                        if (count > published && (firstPages || lastPublication.elapsedNow().inWholeMilliseconds >= 1_500)) {
                            _state.update { it.copy(syncProcessed = count) }
                            if (initial || count > 10) publishCacheNow()
                            published = count
                            lastPublication = TimeSource.Monotonic.markNow()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    // A quiet poll with no new rows need not decrypt the open HTML
                    // message, reload drafts or sort thousands of unchanged previews.
                    val unchanged = silent && withContext(platform.cacheDispatcher) {
                        store.previewsCurrent() && store.accounts() == _state.value.accounts
                    }
                    if (!unchanged) publishCacheNow()
                    _state.update { it.copy(loading = false, offline = false, error = if (it.offline) null else it.error) }
                    if (registeredPushToken == null) refreshPushRegistration()
                    resumeDeliveryChecks()
                    syncDraftsNow()
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    try { publishCacheNow() } catch (cacheError: Throwable) {
                        if (cacheError is CancellationException) throw cacheError
                    }
                    report(error)
                }
                silent = false
            } while (refreshRequested && isActive)
        }
    }
    fun refreshPushRegistration(force: Boolean = false) {
        if (!platform.supportsPushNotifications) return
        val client = api ?: return
        val session = _state.value.session ?: return
        if (pushRegistrationJob?.isActive == true && !force) return
        if (force) {
            pushRegistrationJob?.cancel()
            registeredPushToken = null
            _state.update { it.copy(pushRegistered = false) }
        }
        val generation = authenticationGeneration
        pushRegistrationJob = sessionScope.launch {
            try {
                val token = platform.pushToken()?.takeIf { it.isNotBlank() } ?: return@launch
                currentCoroutineContext().ensureActive()
                if (generation != authenticationGeneration || _state.value.session?.userId != session.userId) return@launch
                if (!force && token == registeredPushToken) return@launch
                client.registerPushToken(token)
                currentCoroutineContext().ensureActive()
                if (generation == authenticationGeneration && _state.value.session?.userId == session.userId) {
                    registeredPushToken = token
                    _state.update { it.copy(pushRegistered = true) }
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (error is MailException && error.code == 401) {
                    report(error, preserveBusy = true)
                }
            }
        }
    }
    fun openNotificationMessage(messageId: Long): Boolean {
        val current = _state.value
        if (current.session == null) return false
        val cached = runCatching { store.message(messageId) }.getOrNull() ?: return false
        if (cached.deleted || current.accounts.none { it.id == cached.accountId }) return false
        val needFolder = current.folder != cached.folder && !(current.folder == "star" && cached.starred)
        val needAccount = current.selectedAccountId != null && current.selectedAccountId != cached.accountId
        if (needFolder || needAccount || current.search != null) {
            searchGeneration++
            searchJob?.cancel()
            _state.update {
                it.copy(
                    folder = if (needFolder) cached.folder else it.folder,
                    selectedAccountId = if (needAccount) null else it.selectedAccountId,
                    search = null,
                    query = "",
                    searching = false,
                    nextSearchPage = null,
                    searchProblem = null
                )
            }
            publishCache()
        }
        select(cached)
        return true
    }
    fun clearError() { _state.update { it.copy(error = null) } }

    fun setDraftSync(enabled: Boolean) {
        if (_state.value.session == null) return
        store.saveSettings(store.settings().copy(syncDrafts = enabled))
        draftTimer?.cancel()
        draftSyncJob?.cancel()
        _state.update { it.copy(syncDrafts = enabled, syncingDrafts = false, draftSyncError = null) }
        if (enabled) syncDraftsNow()
    }

    private fun scheduleDraftSync(waitMs: Long = 2_500) {
        if (!_state.value.syncDrafts) return
        draftTimer?.cancel()
        draftTimer = sessionScope.launch {
            delay(waitMs)
            syncDraftsNow()
        }
    }

    fun syncDraftsNow() {
        if (!_state.value.syncDrafts || _state.value.session == null) return
        if (draftSyncJob?.isActive == true) {
            draftSyncRequested = true
            return
        }
        draftSyncRequested = false
        draftSyncJob = sessionScope.launch {
            _state.update { it.copy(syncingDrafts = true, draftSyncError = null) }
            try {
                val more = draftSync.sync()
                publishCacheNow()
                if (more) scheduleDraftSync(15_000)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                currentCoroutineContext().ensureActive()
                if (error is MailException && error.code == 401) {
                    report(error, preserveBusy = true)
                    return@launch
                }
                val message = when ((error as? MailException)?.code) {
                    400 -> "Some draft text cannot be saved on this server."
                    403 -> "This account cannot sync drafts."
                    404 -> "Draft sync is unavailable for this server or address."
                    413 -> "Draft storage is full or a draft exceeds 256 KiB."
                    429 -> "Draft sync is busy. It will retry shortly."
                    else -> "Couldn’t sync drafts. Your edits are saved on this device."
                }
                _state.update { it.copy(draftSyncError = message) }
                if (error is MailException && error.transient) scheduleDraftSync(60_000)
                publishCacheNow()
            } finally {
                if (isActive) {
                    _state.update { it.copy(syncingDrafts = false) }
                    if (draftSyncRequested) scheduleDraftSync()
                }
            }
        }
    }
    private fun changeMailbox(folder: String, accountId: Long?) {
        searchGeneration++
        searchJob?.cancel()
        _state.update {
            it.copy(folder = folder, selectedAccountId = accountId, selected = null, query = "",
                search = null, searching = false, nextSearchPage = null, searchProblem = null, messages = emptyList())
        }
        publishCache()
    }

    fun setFolder(folder: String) = changeMailbox(folder, _state.value.selectedAccountId)
    fun selectFolder(folder: String) = setFolder(folder)
    fun setAccount(id: Long?) = changeMailbox(_state.value.folder, id)

    fun search(query: String, read: Boolean? = null, hasAttachment: Boolean? = null,
               after: String? = null, before: String? = null) {
        val filters = parseMailSearch(query, _state.value.selectedAccountId, read, hasAttachment, after, before)
        val active = query.isNotBlank() || read != null || hasAttachment != null || after != null || before != null
        searchJob?.cancel()
        searchGeneration++
        val problem = filters.validationError()
        _state.update {
            it.copy(query = query, searching = active && problem == null, search = filters.takeIf { active },
                searchProblem = problem, nextSearchPage = null, selected = null, messages = emptyList(), error = null)
        }
        if (!active) publishCache()
        else if (problem == null) loadSearchPage(filters, null)
    }

    fun moreSearchResults() {
        val state = _state.value
        if (state.searching) return
        val filters = state.search ?: return
        val cursor = state.nextSearchPage ?: return
        _state.update { it.copy(searching = true) }
        loadSearchPage(filters, cursor)
    }

    private fun loadSearchPage(filters: MailSearch, cursor: String?) {
        val generation = searchGeneration
        searchJob = sessionScope.launch {
            if (cursor == null) delay(300)
            try {
                val page = repository.searchPage(filters, cursor)
                currentCoroutineContext().ensureActive()
                _state.update {
                    if (generation != searchGeneration || it.search != filters) return@update it
                    val existing = if (cursor == null) emptyList() else it.messages
                    val allowed = it.accounts.map { account -> account.id }.toSet()
                    it.copy(messages = (existing + page.messages).filter { message -> message.accountId in allowed }
                        .distinctBy { message -> message.id },
                        nextSearchPage = page.next, offline = false)
                }
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (error is MailException && error.transient) {
                    try {
                        val local = withContext(platform.cacheDispatcher) {
                            val accounts = store.accounts().map { it.id }.toSet()
                            store.summaries(filters).filter { it.accountId in accounts }.sortedByDescending { it.id }
                        }
                        currentCoroutineContext().ensureActive()
                        _state.update { state ->
                            if (generation != searchGeneration || state.search != filters) return@update state
                            // A sync may revoke an address while the old cache rows are being decrypted.
                            val allowed = state.accounts.map { it.id }.toSet()
                            state.copy(messages = local.filter { it.accountId in allowed }, nextSearchPage = null,
                                offline = error.code == 0,
                                error = if (error.code == 0) null else "Search is temporarily unavailable. Showing saved mail.")
                        }
                    } catch (failure: Throwable) {
                        report(failure, preserveBusy = true)
                    }
                } else report(error, preserveBusy = true)
            } finally {
                if (generation == searchGeneration) _state.update { it.copy(searching = false) }
            }
        }
    }
    fun select(message: Message?) {
        _state.update { state ->
            if (message == null || state.accounts.any { it.id == message.accountId }) state.copy(selected = message) else state
        }
        if (message == null) return
        if (_state.value.selected?.id != message.id) return
        if (!message.read) markRead(message, true)
        sessionScope.launch { try {
            withContext(platform.cacheDispatcher) { store.message(message.id) }?.let { cached ->
                _state.update { state ->
                    if (state.selected?.id == message.id && state.accounts.any { it.id == cached.accountId } && !cached.deleted)
                        state.copy(selected = cached) else state
                }
            }
            repository.detail(message.id); currentCoroutineContext().ensureActive(); publishCache() } catch (error: Throwable) { report(error) } }
    }
    private fun mutate(message: Message, kind: String, value: Boolean) { sessionScope.launch {
        try { withContext(platform.cacheDispatcher) { repository.action(message, kind, value, platform.randomId()) }; publishCacheNow(); refresh() }
        catch (error: Throwable) { report(error) }
    } }
    fun markRead(message: Message, value: Boolean) = mutate(message, "read", value)
    fun star(message: Message, value: Boolean) = mutate(message, "star", value)
    fun delete(message: Message) = mutate(message, "delete", true)
    fun undoDelete(message: Message) = mutate(message.copy(deleted = true), "delete", false)
    fun compose(mode: String = "new", message: Message? = null) {
        if (_state.value.composer != null || _state.value.sending) return
        sessionScope.launch {
            try {
                val full = message?.let { withContext(platform.cacheDispatcher) { store.message(it.id) } }
                currentCoroutineContext().ensureActive()
                composeResolved(mode, full ?: message)
            } catch (error: Throwable) { report(error) }
        }
    }
    private fun composeResolved(mode: String, message: Message?) {
        if (_state.value.composer != null || _state.value.sending) return
        val draft = newDraft(platform.randomId(), _state.value, mode, message)
        if (draft == null) {
            _state.update { it.copy(error = "This message or sender address is no longer available.") }
            return
        }
        _state.update { it.copy(composer = draft, sendStatus = null, forwardLimitError = null, error = null) }
        if (mode != "new") updateDraft(draft)
        if (draft.pendingForwardAttachments.isNotEmpty()) prepareForwardAttachments()
    }

    fun prepareForwardAttachments() {
        val state = _state.value
        val draft = state.composer ?: return
        val files = draft.pendingForwardAttachments
        if (state.preparingAttachments || state.sending || draft.operationId != null || files.isEmpty()) return
        _state.update { it.copy(preparingAttachments = true, error = null, forwardLimitError = null) }
        forwardJob = sessionScope.launch {
            try {
                require(files.size + draft.attachments.size <= 10) { "This forward exceeds the 10-file limit." }
                require(files.all { it.size in 0..MAX_ATTACHMENT_BYTES } &&
                    files.sumOf { it.size } <= MAX_ATTACHMENT_BYTES) { "This forward exceeds the 20 MiB attachment limit." }
                val forwarded = withContext(platform.cacheDispatcher) {
                    val prepared = mutableListOf<OutgoingAttachment>()
                    for (attachment in files) {
                        val bytes = repository.attachment(attachment.id)
                        prepared += OutgoingAttachment(attachment.name, attachment.mimeType, encodeAttachment(bytes))
                        validateAttachments(prepared)
                    }
                    prepared
                }
                currentCoroutineContext().ensureActive()
                val current = _state.value.composer?.takeIf { it.id == draft.id } ?: return@launch
                val combined = current.attachments + forwarded
                validateAttachments(combined)
                persistDraft(current.copy(attachments = combined, pendingForwardAttachments = emptyList()))
                _state.update { it.copy(offline = false) }
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (_state.value.composer?.id != draft.id) return@launch
                when {
                    error is IllegalArgumentException -> _state.update { it.copy(forwardLimitError = error.message) }
                    error is MailException && error.code == 413 ->
                        _state.update { it.copy(forwardLimitError = "This forward exceeds the 20 MiB attachment limit.") }
                    else -> report(error, preserveBusy = true)
                }
            } finally {
                if (isActive && _state.value.composer?.id == draft.id) {
                    _state.update { it.copy(preparingAttachments = false) }
                }
            }
        }
    }

    fun omitForwardAttachments() {
        val state = _state.value
        val draft = state.composer ?: return
        if (state.sending || draft.operationId != null || draft.pendingForwardAttachments.isEmpty()) return
        forwardJob?.cancel()
        _state.update { it.copy(preparingAttachments = false, forwardLimitError = null, error = null) }
        persistDraft(draft.copy(pendingForwardAttachments = emptyList()))
    }

    fun updateDraft(draft: Draft) {
        val current = _state.value
        val active = current.composer ?: return
        if (current.session == null || active.id != draft.id ||
            current.accounts.none { it.id == draft.accountId } || current.sending ||
            active.operationId != null || draft.operationId != null ||
            active.needsReview != draft.needsReview || active.replyToId != draft.replyToId || active.forwardOfId != draft.forwardOfId ||
            active.pendingForwardAttachments != draft.pendingForwardAttachments ||
            (active.fixedSender && active.accountId != draft.accountId)) return
        try { validateAttachments(draft.attachments) }
        catch (error: IllegalArgumentException) { _state.update { it.copy(error = error.message) }; return }
        persistDraft(draft.copy(keptNewerVersion = false))
    }
    fun openDraft(draft: Draft) {
        val state = _state.value
        if (state.sending || state.composer != null || state.drafts.none { it.id == draft.id }) return
        sessionScope.launch {
            try {
                val (saved, original) = withContext(platform.cacheDispatcher) {
                    val stored = store.draft(draft.id) ?: return@withContext null
                    stored to stored.replyToId?.let { store.message(it) }
                } ?: return@launch
                currentCoroutineContext().ensureActive()
                val current = _state.value
                if (current.sending || current.composer != null || saved !in current.drafts ||
                    current.accounts.none { it.id == saved.accountId } ||
                    (current.selectedAccountId != null && current.selectedAccountId != saved.accountId)) return@launch
                // Earlier clients allowed changing the sender on a reply. Correct only unsent drafts.
                val repairSender = saved.operationId == null && original != null && !original.deleted &&
                    original.accountId != saved.accountId && current.accounts.any { it.id == original.accountId }
                if (repairSender) {
                    persistDraft(saved.copy(accountId = original.accountId))
                    _state.update { it.copy(error = "Reply address restored to the original mailbox. Review it before sending.") }
                } else {
                    _state.update { it.copy(composer = saved, sendStatus = saved.sendStatus, error = null, forwardLimitError = null) }
                }
                if (saved.pendingForwardAttachments.isNotEmpty()) prepareForwardAttachments()
            } catch (error: Throwable) { report(error, preserveBusy = true) }
        }
    }
    fun closeComposer() {
        if (_state.value.sending) return
        forwardJob?.cancel()
        _state.update { it.copy(composer = null, sendStatus = null, preparingAttachments = false) }
    }
    fun keepDraftCopy() {
        val state = _state.value
        val draft = state.composer ?: return
        if (state.sending || !draft.needsReview || draft.operationId != null) return
        persistDraft(draft.copy(needsReview = false, missingReply = false,
            replyToId = draft.replyToId.takeUnless { draft.missingReply }))
    }
    fun discardDraft() {
        val draft = _state.value.composer ?: return
        if (_state.value.sending || draft.operationId != null) return
        forwardJob?.cancel()
        store.discardDraft(draft.id)
        _state.update { state -> state.copy(composer = null, sendStatus = null, preparingAttachments = false,
            drafts = state.drafts.filterNot { it.id == draft.id }) }
        scheduleDraftSync()
    }
    fun send() {
        val original = _state.value.composer ?: return
        if (_state.value.sending || _state.value.preparingAttachments || original.pendingForwardAttachments.isNotEmpty()) return
        if (original.operationId != null) { checkSendStatus(); return }
        if (original.needsReview || _state.value.offline) return
        if (!_state.value.syncDrafts && store.draftLink(original.id) != null) {
            _state.update { it.copy(error = "Resume draft sync in Settings to check the latest version before sending.") }
            return
        }
        if (original.to.isBlank()) { _state.update { it.copy(error = "Add at least one recipient.") }; return }
        try { validateAttachments(original.attachments) } catch (error: IllegalArgumentException) { _state.update { it.copy(error = error.message) }; return }
        _state.update { it.copy(sending = true, error = null) }
        sessionScope.launch {
            val draft = try {
                if (_state.value.syncDrafts) draftSync.prepareSend(original)
                else original.copy(operationId = platform.randomId(), sendStatus = "pending")
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (_state.value.composer?.id == original.id) {
                    _state.update { it.copy(sending = false) }
                    publishCacheNow()
                    report(error, preserveBusy = true)
                    syncDraftsNow()
                } else if (error is MailException && error.code == 401) report(error)
                return@launch
            }
            if (_state.value.composer?.id != original.id) return@launch
            persistDraft(draft, sending = true)
            try { val result = repository.send(draft); currentCoroutineContext().ensureActive(); handleSendResult(draft, result) }
            catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException) throw error
                if (!isCurrentSend(draft)) {
                    if (error is MailException && error.code == 401) report(error)
                    return@launch
                }
                val definitive = error is MailException && error.code in listOf(400, 403, 404, 413, 422)
                val saved = if (definitive) draft.copy(operationId = null, sendStatus = "failed") else draft.copy(sendStatus = "uncertain")
                persistDraft(saved)
                report(error, preserveBusy = true)
            }
        }
    }
    fun checkSendStatus() = recoverSend(SendRecovery.Check)
    fun retryMissingSend() = recoverSend(SendRecovery.Retry)
    fun releaseMissingSend() = recoverSend(SendRecovery.Release)

    private enum class SendRecovery { Check, Retry, Release }

    private fun resumeDeliveryChecks() {
        val pending = restoredSends ?: _state.value.drafts.mapNotNull { it.operationId }
        restoredSends = emptyList()
        if (pending.isEmpty()) return
        sessionScope.launch {
            try {
                reconcileSends(pending)
            } catch (error: Exception) {
                report(error, preserveBusy = true)
            }
        }
    }

    fun dismissDeliveryConfirmation() {
        _state.update { it.copy(confirmedSends = 0) }
    }

    private suspend fun reconcileSends(restored: List<String>) {
        for ((position, id) in restored.withIndex()) {
            if (position > 0 && position % 12 == 0) delay(15_000)
            val draft = _state.value.drafts.firstOrNull { it.operationId == id } ?: continue
            if (draft.id == _state.value.composer?.id) continue
            val updated = try {
                deliveryUpdate(draft, repository.sendStatus(id))
            } catch (error: MailException) {
                currentCoroutineContext().ensureActive()
                when {
                    error.code == 404 -> if (draft.serverUncertain) continue else draft.copy(sendStatus = "missing")
                    error.code == 401 -> throw error
                    error.transient -> {
                        restoredSends = restored.drop(position)
                        throw error
                    }
                    else -> continue
                }
            }
            if (updated == draft) continue
            currentCoroutineContext().ensureActive()
            val changed = withContext(store.dispatcher) {
                store.draftTransaction {
                    if (draft.id == _state.value.composer?.id || store.draft(draft.id) != draft) return@draftTransaction false
                    if (updated == null) store.deleteDraft(draft.id) else store.writeDraft(updated)
                    true
                }
            }
            if (!changed) continue
            if (updated == null) _state.update { it.copy(confirmedSends = it.confirmedSends + 1) }
            publishCacheNow()
        }
    }

    private fun recoverSend(action: SendRecovery) {
        val state = _state.value
        val draft = state.composer ?: return
        val id = draft.operationId ?: return
        if (state.sending || (action != SendRecovery.Check && (state.offline || draft.sendStatus != "missing"))) return
        if (action == SendRecovery.Retry) persistDraft(draft.copy(sendStatus = "pending"), sending = true)
        _state.update { it.copy(sending = true, error = null) }
        sessionScope.launch {
            try {
                val result = when (action) {
                    SendRecovery.Check -> repository.sendStatus(id)
                    SendRecovery.Retry -> repository.send(draft)
                    SendRecovery.Release -> repository.releaseSend(id)
                }
                currentCoroutineContext().ensureActive()
                handleSendResult(draft, result)
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!isCurrentSend(draft)) {
                    if (error is MailException && error.code == 401) report(error)
                    return@launch
                }
                // A missing lookup can race an in-flight POST. Keep the ID and
                // content locked until the server confirms a terminal result.
                if (action == SendRecovery.Check && error is MailException && error.code == 404 && !draft.serverUncertain) {
                    persistDraft(draft.copy(sendStatus = "missing"))
                    _state.update { it.copy(offline = false) }
                    return@launch
                }
                if (action == SendRecovery.Retry) persistDraft(draft.copy(sendStatus = "uncertain"))
                else _state.update { it.copy(sending = false) }
                if (action == SendRecovery.Release && error is MailException && error.code == 404) {
                    _state.update { it.copy(error = "Returning to editing requires a server update. Check delivery again before retrying.") }
                } else report(error, preserveBusy = true)
            }
        }
    }
    private fun isCurrentSend(draft: Draft): Boolean {
        val current = _state.value.composer ?: return false
        return current.id == draft.id && current.operationId == draft.operationId
    }
    private fun persistDraft(draft: Draft, sending: Boolean = false) {
        store.saveDraft(draft)
        _state.update { state ->
            state.copy(composer = draft, sending = sending, sendStatus = draft.sendStatus,
                syncedDrafts = state.syncedDrafts - draft.id,
                drafts = listOf(draft) + state.drafts.filterNot { it.id == draft.id })
        }
        if (draft.operationId == null && !draft.needsReview) scheduleDraftSync()
    }
    private fun deliveryUpdate(draft: Draft, result: SendResult): Draft? {
        if (result.operationId != draft.operationId) {
            throw MailException(502, "The delivery response belongs to another operation. Check delivery again.", transient = false)
        }
        return when (result.status) {
            "sent" -> null
            "failed" -> draft.copy(operationId = null, sendStatus = "failed", serverUncertain = false)
            "pending", "uncertain" -> draft.copy(sendStatus = result.status, serverUncertain = result.status == "uncertain")
            else -> throw MailException(502, "Unknown delivery status. Check delivery again.", transient = false)
        }
    }
    private fun handleSendResult(draft: Draft, result: SendResult) {
        if (!isCurrentSend(draft)) return
        val updated = deliveryUpdate(draft, result)
        _state.update { it.copy(offline = false) }
        if (updated == null) {
            store.deleteDraft(draft.id)
            _state.update { state -> state.copy(composer = null, sending = false, sendStatus = "sent",
                drafts = state.drafts.filterNot { it.id == draft.id }) }
            refresh()
        } else {
            persistDraft(updated)
            _state.update { it.copy(error = null) }
        }
    }

    fun reviewUncertainSend(operationId: String, makeCopy: Boolean) {
        val state = _state.value
        val draft = state.composer ?: return
        if (state.sending || !draft.serverUncertain || draft.sendStatus != "uncertain" ||
            draft.operationId != operationId) return
        if (makeCopy) {
            persistDraft(draft.copy(id = platform.randomId(), operationId = null, sendStatus = null, serverUncertain = false))
        } else {
            store.deleteDraft(draft.id)
            _state.update { it.copy(composer = null, sendStatus = null, drafts = it.drafts - draft) }
        }
    }
    fun addAttachment() {
        val id = _state.value.composer?.id ?: return
        sessionScope.launch {
            try {
                val picked = platform.pickAttachments()
                currentCoroutineContext().ensureActive()
                val draft = _state.value.composer?.takeIf { it.id == id } ?: return@launch
                if (picked.isNotEmpty()) updateDraft(draft.copy(attachments = draft.attachments + picked))
            } catch (error: Throwable) { report(error) }
        }
    }
    fun removeAttachmentAt(index: Int) { _state.value.composer?.let { draft -> updateDraft(draft.copy(attachments = draft.attachments.filterIndexed { i, _ -> i != index })) } }
    fun removeAttachment(name: String) { _state.value.composer?.let { updateDraft(it.copy(attachments = it.attachments.filterNot { attachment -> attachment.name == name })) } }
    private fun attachment(attachment: Attachment, action: String) {
        if (_state.value.attachmentId != null) return
        _state.update { it.copy(attachmentId = attachment.id, attachmentProgress = null) }
        sessionScope.launch {
            try {
                val bytes = repository.attachment(attachment.id) { progress -> if (sessionJob.isActive) _state.update { it.copy(attachmentProgress = progress) } }
                currentCoroutineContext().ensureActive()
                platform.saveAttachment(attachment.name, attachment.mimeType, bytes, action)
            }
            catch (error: Throwable) { report(error) }
            finally { if (currentCoroutineContext().isActive) _state.update { it.copy(attachmentId = null, attachmentProgress = null) } }
        }
    }
    fun downloadAttachment(attachment: Attachment) = attachment(attachment, "download")
    fun openAttachment(attachment: Attachment) = attachment(attachment, "open")
    fun shareAttachment(attachment: Attachment) = attachment(attachment, "share")
    private fun settings(settings: Settings) { store.saveSettings(settings); publishCache() }
    fun updateSettings(theme: String, textScale: Float, remoteImages: Boolean, dynamicColor: Boolean = _state.value.dynamicColor) = settings(store.settings().copy(theme = theme, textScale = textScale.coerceIn(0.8f, 1.5f), remoteImages = remoteImages, dynamicColor = dynamicColor))
    fun updateReadingSettings(preferHtml: Boolean) = settings(store.settings().copy(preferHtml = preferHtml))
    fun setDefaultAccount(id: Long?) = settings(store.settings().copy(defaultAccountId = id))
    fun updateSyncSettings(syncMinutes: Int) { val minutes = syncMinutes.coerceIn(15, 1440); settings(store.settings().copy(syncMinutes = minutes)); platform.configureSync(minutes); startPolling() }
    fun updateGestureSettings(read: String, delete: String) = settings(store.settings().copy(gestureRead = read, gestureDelete = delete))
    private fun clearLocalSession(error: String? = null): Long {
        val owner = store.owner
        val generation = ++authenticationGeneration
        // Invalidate background credentials before waiting for in-flight cache work.
        platform.putSecret("session", null)
        loginJob?.cancel(); pushRegistrationJob?.cancel(); sessionJob.cancel(); searchJob?.cancel(); syncJob?.cancel(); refreshJob?.cancel(); cacheJob?.cancel(); searchGeneration++
        registeredPushToken = null
        // Keep the old partition fixed until cancelled background SQL completes.
        // The next login joins that session job before changing the owner.
        store.invalidate(); api = null
        restoredSends = emptyList()
        _state.value = AppState(serverUrl = platform.secret("server") ?: platform.defaultServerUrl, secureStorage = platform.persistentSecureStorage, error = error)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { repository.clearOwnerIf(owner) { generation == authenticationGeneration || store.owner != owner } }
        }
        return generation
    }
    fun logout() {
        val client = api
        val generation = clearLocalSession()
        viewModelScope.launch {
            try { client?.logout() }
            catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (generation == authenticationGeneration) _state.update { it.copy(error = "Local data cleared. Server session revocation failed; it expires automatically.") }
            }
        }
    }
    /** Hosts without a ViewModelStore must release this model when their UI closes. */
    fun dispose() {
        if (closed) return
        closed = true
        store.invalidate()
        loginJob?.cancel(); sessionJob.cancel(); viewModelScope.cancel(); httpClient.close()
    }
    override fun onCleared() { dispose(); super.onCleared() }
}
@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private fun encodeAttachment(bytes: ByteArray): String = kotlin.io.encoding.Base64.Default.encode(bytes)

@OptIn(kotlin.time.ExperimentalTime::class)
private fun sessionExpired(session: Session): Boolean = session.expiresAt <= kotlin.time.Clock.System.now().epochSeconds

private const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

private fun validateAttachments(attachments: List<OutgoingAttachment>) {
    require(attachments.size <= 10) { "A message can contain at most 10 attachments." }
    // Match the Worker's base64 budget, including the final padded block of each file.
    require(attachments.sumOf { it.contentBase64.length * 3L / 4 } <= MAX_ATTACHMENT_BYTES) { "Attachments exceed the 20 MiB limit." }
}
