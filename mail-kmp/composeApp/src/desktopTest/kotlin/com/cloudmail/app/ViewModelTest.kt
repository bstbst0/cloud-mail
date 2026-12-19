@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.cloudmail.app
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.first
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class ViewModelTest {
    private val viewModels = mutableListOf<MailViewModel>()
    private fun newViewModel(platform: PlatformServices) = MailViewModel(object : PlatformServices by platform {
        override val cacheDispatcher = Dispatchers.Main
    }).also { viewModels += it }
    @BeforeTest fun prepareMain() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @AfterTest fun restoreMain() { viewModels.forEach { it.dispose() }; viewModels.clear(); Dispatchers.resetMain() }
    @Test fun fullFirstBatchCanBeReadWhileTheNextPageIsStillLoading() = runTest {
        val finish = CompletableDeferred<Unit>()
        val account = Account(1, "reader@example.invalid")
        val client = HttpClient(testEngine { request ->
            val data = if (request.url.encodedPath.endsWith("/login")) {
                MailJson.encodeToString(Session("fixture", 1, account.email, 4_000_000_000))
            } else {
                assertEquals("5", request.url.parameters["limit"])
                assertEquals("90", request.url.parameters["batch"])
                val offset = request.url.parameters["cursor"]?.toInt() ?: 0
                val end = when (offset) {
                    0, 5 -> offset + 5
                    10 -> 100
                    100 -> { finish.await(); 101 }
                    else -> error("Unexpected cursor")
                }
                val rows = (offset + 1..end).map { Message(it.toLong(), 1, text = "Synthetic message $it") }
                MailJson.encodeToString(SyncPage(rows, listOf(account), end.toString(), end < 101, offset == 0))
            }
            respond("""{"code":200,"data":$data}""")
        })
        val vm = newViewModel(TestPlatform(client))
        try {
            vm.login("https://cloud.test", account.email, "fixture")
            runCurrent()
            assertTrue(vm.state.value.loading)
            assertEquals(100, vm.state.value.messages.size)
            assertEquals(100L, vm.state.value.messages.first().id)
            finish.complete(Unit)
            runCurrent()
            assertFalse(vm.state.value.loading)
            assertEquals(101, vm.state.value.messages.size)
        } finally {
            vm.dispose()
        }
    }

    @Test fun newMessagesUseTheSelectedAddressAndKeepOtherDraftsSeparate() = runTest {
        val accounts = listOf(Account(1, "home@example.com"), Account(2, "work@example.com"))
        val picked = CompletableDeferred<List<OutgoingAttachment>>()
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") ->
                    MailJson.encodeToString(Session("synthetic", 1, accounts.first().email, 4_000_000_000))
                request.url.encodedPath.endsWith("sync") ->
                    MailJson.encodeToString(SyncPage(emptyList(), accounts, "cursor", false))
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(object : PlatformServices by TestPlatform(client) {
            override suspend fun pickAttachments() = picked.await()
        })
        vm.login("https://cloud.test", accounts.first().email, "fixture")
        runCurrent()
        vm.setDefaultAccount(1)
        vm.compose()
        val first = assertNotNull(vm.state.value.composer).copy(to = "friend@example.com", text = "Private note")
        vm.updateDraft(first)
        vm.addAttachment()
        runCurrent()
        vm.closeComposer()
        vm.setAccount(2)
        vm.compose()
        val second = assertNotNull(vm.state.value.composer)
        assertNotEquals(first.id, second.id)
        assertEquals(2L, second.accountId)
        assertEquals("", second.text)
        assertEquals("", second.to)
        picked.complete(listOf(OutgoingAttachment("home.txt", "text/plain", "YQ==")))
        runCurrent()
        assertTrue(vm.state.value.composer!!.attachments.isEmpty())
        vm.closeComposer()
        assertEquals(listOf(first), vm.state.value.drafts)
        vm.setAccount(null)
        vm.openDraft(first)
        assertEquals(first, vm.state.value.composer)
        vm.discardDraft()
        assertTrue(vm.state.value.drafts.isEmpty())
        vm.logout()
    }

    @Test fun replyAllKeepsDirectRecipientsUniqueAndNeverCopiesBlindRecipients() {
        val state = AppState(accounts = listOf(Account(1, "me@example.com"), Account(2, "second@example.com")))
        val message = Message(1, 2, fromAddress = "author@example.com", subject = "Re: Notes",
            to = listOf("Me@example.com", "other@example.com"),
            cc = listOf("second@example.com", "OTHER@example.com", "Author@example.com"),
            bcc = listOf("hidden@example.com"))
        val reply = assertNotNull(newDraft("draft", state, "replyAll", message))
        assertEquals("author@example.com", reply.to)
        assertEquals("other@example.com", reply.cc)
        assertEquals("", reply.bcc)
        assertEquals(2L, reply.accountId)
        assertEquals("Re: Notes", reply.subject)
        val sent = message.copy(folder = "sent", to = listOf("other@example.com", "Other@example.com"))
        val followUp = assertNotNull(newDraft("draft", state, "replyAll", sent))
        assertEquals("other@example.com", followUp.to)
        assertEquals("Author@example.com", followUp.cc)
        assertNull(newDraft("draft", state, "reply", message.copy(accountId = 9)))
        val sentToSelf = sent.copy(to = listOf("ME@example.com", "other@example.com"), subject = "回覆：Notes")
        val replyToSent = assertNotNull(newDraft("draft", state, "reply", sentToSelf))
        assertEquals("other@example.com", replyToSent.to)
        assertEquals(sentToSelf.subject, replyToSent.subject)
        val forwarded = assertNotNull(newDraft("draft", state, "forward", sent.copy(subject = "Fwd: Notes")))
        assertEquals("Fwd: Notes", forwarded.subject)
        assertTrue(forwarded.text.contains("Forwarded message"))
        assertFalse(forwarded.text.contains("On ,"))
        assertTrue(forwarded.bcc.isBlank())
    }

    @Test fun revokingTheSelectedAddressClearsItsStateAndKeepsNewComposeUsable() = runTest {
        var accounts = listOf(Account(1, "home@example.com"), Account(2, "work@example.com"))
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("synthetic", 1, accounts.first().email, 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(listOf(Message(11, 1)), accounts, "cursor", false))
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", accounts.first().email, "fixture")
        vm.setAccount(2)
        vm.setDefaultAccount(2)
        vm.compose()
        vm.updateDraft(assertNotNull(vm.state.value.composer).copy(text = "work"))
        accounts = accounts.take(1)
        vm.refresh()
        runCurrent()
        val state = vm.state.value
        assertNull(state.selectedAccountId)
        assertNull(state.defaultAccountId)
        assertNull(state.composer)
        assertTrue(state.drafts.isEmpty())
        assertEquals(listOf(11L), state.messages.map { it.id })
        vm.compose("reply", Message(22, 2))
        assertNull(vm.state.value.composer)
        assertNotNull(vm.state.value.error)
        vm.compose()
        assertEquals(1L, assertNotNull(vm.state.value.composer).accountId)
        vm.logout()
    }

    @Test fun discardingWhileReadingTheOldDraftSnapshotCannotRestoreIt() = runTest {
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("synthetic", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val base = TestPlatform(client)
        var duringRead: (() -> Unit)? = null
        val vm = newViewModel(object : PlatformServices by base {
            override fun decrypt(bytes: ByteArray): ByteArray {
                val plain = base.decrypt(bytes)
                if ("discard-me" in plain.decodeToString()) duringRead?.invoke()
                return plain
            }
        })
        vm.login("https://cloud.test", "me@example.com", "fixture")
        vm.compose()
        val old = assertNotNull(vm.state.value.composer).copy(text = "discard-me")
        vm.updateDraft(old)
        duringRead = {
            duringRead = null
            vm.discardDraft()
        }
        vm.setFolder("inbox")
        runCurrent()
        assertNull(duringRead)
        assertTrue(vm.state.value.drafts.isEmpty())
        vm.openDraft(old)
        assertNull(vm.state.value.composer)
        vm.logout()
    }

    @Test fun forwardWaitsForOriginalFilesAndResumesAfterCloseWithoutChangingSender() = runTest {
        val gate = CompletableDeferred<Unit>()
        val accounts = listOf(Account(1, "me@example.com"), Account(2, "work@example.com"))
        val sends = mutableListOf<SendRequest>()
        val client = HttpClient(testEngine { request ->
            val path = request.url.encodedPath
            if (path.endsWith("attachments/70")) {
                gate.await()
                return@testEngine respond(byteArrayOf(1, 2, 3), HttpStatusCode.OK)
            }
            val data = when {
                path.endsWith("login") -> MailJson.encodeToString(Session("synthetic", 1, accounts.first().email, 4_000_000_000))
                path.endsWith("sync") -> MailJson.encodeToString(SyncPage(emptyList(), accounts, "cursor", false))
                path.endsWith("send") -> {
                    val body = (request.body as io.ktor.http.content.TextContent).text
                    sends += MailJson.decodeFromString<SendRequest>(body)
                    MailJson.encodeToString(SendResult(sends.last().operationId, "sent"))
                }
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", accounts.first().email, "fixture")
        val original = Message(7, 1, subject = "Report", attachments = listOf(Attachment(70, "report.pdf", "application/pdf", 3)))
        vm.compose("forward", original)
        val draft = assertNotNull(vm.state.value.composer).copy(to = "recipient@example.com")
        vm.updateDraft(draft)
        vm.updateDraft(draft.copy(accountId = 2))
        assertEquals(1L, vm.state.value.composer?.accountId)
        assertTrue(vm.state.value.preparingAttachments)
        vm.send()
        assertTrue(sends.isEmpty())
        vm.closeComposer()
        assertFalse(vm.state.value.preparingAttachments)
        vm.openDraft(draft)
        vm.send()
        assertTrue(sends.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.preparingAttachments)
        vm.send()
        runCurrent()
        val sent = sends.single()
        assertEquals(listOf("recipient@example.com"), sent.to)
        assertEquals("AQID", sent.attachments.single().contentBase64)
        assertNull(sent.replyToId)
        vm.logout()
    }

    @Test fun repeatedRefreshesCoalesceInsteadOfQueuingMailboxDownloads() = runTest {
        val release = CompletableDeferred<Unit>()
        var syncs = 0
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("synthetic", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> {
                    syncs++
                    if (syncs == 1) release.await()
                    MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))
                }
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", "me@example.com", "password"); runCurrent()
        repeat(50) { vm.refresh() }
        assertEquals(1, syncs)
        release.complete(Unit); runCurrent()
        assertEquals(2, syncs)
        assertFalse(vm.state.value.loading)
        vm.logout(); runCurrent()
    }
    @Test fun loginSyncReadDraftReplySendAndLogout() = runTest {
        var remote=Message(1,1,fromAddress="sender@example.com",subject="Hello",text="Message body",to=listOf("me@example.com"))
        var sends=0
        val client=HttpClient(testEngine { request ->
            val data=when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("raw",1,"me@example.com",4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(listOf(remote),listOf(Account(1,"me@example.com")),"cursor",false))
                request.url.encodedPath.endsWith("actions") -> { remote=remote.copy(read=true); MailJson.encodeToString(ActionResult("id",remote)) }
                request.url.encodedPath.endsWith("messages/1") -> MailJson.encodeToString(remote)
                request.url.encodedPath.endsWith("send") -> { sends++; val send=MailJson.decodeFromString<SendRequest>((request.body as io.ktor.http.content.TextContent).text); assertEquals(1L,send.replyToId); assertEquals(listOf("sender@example.com"),send.to); MailJson.encodeToString(SendResult(send.operationId,"sent",2)) }
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> error("Unexpected route")
            }
            respond("{\"code\":200,\"data\":$data}",HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        })
        val platform=TestPlatform(client); val vm=newViewModel(platform)
        vm.login("https://cloud.test","me@example.com","temporary-password"); runCurrent()
        assertNotNull(vm.state.value.session); assertEquals(1,vm.state.value.accounts.size); assertFalse(vm.state.value.loading)
        vm.select(vm.state.value.messages.single()); runCurrent(); assertTrue(vm.state.value.selected!!.read)
        vm.compose("reply",vm.state.value.selected); assertEquals("sender@example.com",vm.state.value.composer!!.to)
        vm.updateDraft(vm.state.value.composer!!.copy(text="Reply")); vm.send(); runCurrent(); assertEquals(1,sends); assertNull(vm.state.value.composer)
        vm.logout(); runCurrent(); assertNull(vm.state.value.session); assertTrue(vm.state.value.messages.isEmpty()); assertNull(platform.secret("session"))
    }
    @Test fun revokedSenderFailureCannotUnlockOrOverwriteAnotherSend() = runTest {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var accounts = listOf(Account(1, "one@example.test"), Account(2, "two@example.test"))
        val sent = mutableListOf<SendRequest>()
        val client = HttpClient(testEngine { request ->
            val data = when (request.url.encodedPath.substringAfterLast('/')) {
                "login" -> MailJson.encodeToString(Session("fixture", 1, accounts.first().email, Long.MAX_VALUE))
                "sync" -> MailJson.encodeToString(SyncPage(emptyList(), accounts, "cursor", false))
                "send" -> {
                    val message = MailJson.decodeFromString<SendRequest>((request.body as io.ktor.http.content.TextContent).text)
                    sent += message
                    if (message.accountId == 2L) {
                        first.await()
                        return@testEngine respond("", HttpStatusCode.Forbidden)
                    }
                    second.await()
                    MailJson.encodeToString(SendResult(message.operationId, "sent"))
                }
                else -> "null"
            }
            respond("""{"code":200,"data":$data}""")
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", accounts.first().email, "fixture")
        fun startSend() {
            vm.compose()
            vm.updateDraft(assertNotNull(vm.state.value.composer).copy(to = "reader@example.invalid"))
            vm.send()
            runCurrent()
            assertTrue(vm.state.value.sending)
        }
        vm.setAccount(2)
        startSend()
        accounts = accounts.take(1)
        vm.refresh()
        runCurrent()
        assertNull(vm.state.value.composer)
        startSend()
        first.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.sending)
        assertNull(vm.state.value.error)
        vm.closeComposer()
        assertEquals(sent.last().operationId, vm.state.value.composer?.operationId)
        assertEquals(listOf(2L, 1L), sent.map { it.accountId })
        second.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.sending)
        assertTrue(vm.state.value.drafts.isEmpty())
        assertNull(vm.state.value.composer)
        vm.logout()
    }

    @Test fun oldReplyDraftRestoresOriginalSenderOnOpenBeforeAnySend() = runTest {
        val accounts = listOf(Account(1, "one@example.test"), Account(2, "two@example.test"))
        val page = SyncPage(listOf(Message(7, 1, "sender@example.invalid")), accounts, "current", false)
        val client = HttpClient(testEngine { request ->
            val data = when (request.url.encodedPath.substringAfterLast('/')) {
                "login" -> MailJson.encodeToString(Session("fixture", 1, accounts.first().email, Long.MAX_VALUE))
                "sync" -> MailJson.encodeToString(page)
                else -> "null"
            }
            respond("""{"code":200,"data":$data}""")
        })
        val base = TestPlatform(client)
        val driver = base.databaseDriver()
        val platform = object : PlatformServices by base { override fun databaseDriver() = driver }
        val old = Draft("old-reply", 2, text = "Unsent reply", replyToId = 7)
        val store = MailStore(platform).apply { owner = "https://cloud.test#1" }
        store.merge(page)
        store.saveDraft(old)
        val vm = newViewModel(platform)
        vm.login("https://cloud.test", accounts.first().email, "fixture")
        vm.openDraft(old)
        val restored = old.copy(accountId = 1)
        assertEquals(restored, vm.state.value.composer)
        assertEquals(restored, store.draft(old.id))
        assertTrue(vm.state.value.error.orEmpty().contains("Reply address restored"))
        vm.logout()
        driver.close()
    }

    @Test fun missingSendRequiresExplicitRecoveryAndSurvivesReopening() = runTest {
        val sent = mutableListOf<SendRequest>()
        var releaseStatus = "pending"
        var releaseError: HttpStatusCode? = null
        var lookupError = HttpStatusCode.NotFound
        val client = HttpClient(testEngine { request ->
            val data = when (val path = request.url.encodedPath.substringAfterLast('/')) {
                "login" -> MailJson.encodeToString(Session("raw", 1, "me@example.com", Long.MAX_VALUE))
                "sync" -> MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))
                "send" -> {
                    sent += MailJson.decodeFromString<SendRequest>((request.body as io.ktor.http.content.TextContent).text)
                    return@testEngine respond("", HttpStatusCode.ServiceUnavailable)
                }
                "release" -> {
                    val body = MailJson.decodeFromString<Map<String, String>>((request.body as io.ktor.http.content.TextContent).text)
                    assertEquals(mapOf("operationId" to sent.first().operationId), body)
                    releaseError?.let { return@testEngine respond("", it) }
                    MailJson.encodeToString(SendResult(sent.first().operationId, releaseStatus))
                }
                else -> {
                    assertEquals(sent.first().operationId, path)
                    return@testEngine respond("", lookupError)
                }
            }
            respond("""{"code":200,"data":$data}""")
        })
        val vm = newViewModel(TestPlatform(client))
        try {
            vm.login("https://cloud.test", "me@example.com", "fixture")
            vm.compose()
            val draft = assertNotNull(vm.state.value.composer).copy(to = "a@example.com", text = "Only once")
            vm.updateDraft(draft)
            vm.send()
            vm.retryMissingSend()
            vm.releaseMissingSend()
            assertEquals(1, sent.size)
            vm.checkSendStatus()
            assertEquals("missing", vm.state.value.composer?.sendStatus)
            val locked = vm.state.value.composer
            lookupError = HttpStatusCode.InternalServerError
            vm.checkSendStatus()
            assertEquals(locked, vm.state.value.composer)
            assertFalse(vm.state.value.sending)
            lookupError = HttpStatusCode.NotFound
            for (status in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.NotFound)) {
                releaseError = status
                vm.releaseMissingSend()
                assertEquals(locked, vm.state.value.composer)
                assertFalse(vm.state.value.sending)
            }
            assertTrue(vm.state.value.error.orEmpty().contains("server update"))
            releaseError = null
            vm.discardDraft()
            vm.updateDraft(draft.copy(text = "different content"))
            assertEquals("Only once", vm.state.value.composer?.text)
            vm.closeComposer()
            vm.openDraft(vm.state.value.drafts.single())
            assertEquals(sent.single().operationId, vm.state.value.composer?.operationId)
            vm.retryMissingSend()
            assertEquals(2, sent.size)
            assertEquals(sent.first(), sent.last())
            assertEquals("uncertain", vm.state.value.composer?.sendStatus)
            vm.checkSendStatus()
            vm.releaseMissingSend()
            assertEquals("pending", vm.state.value.composer?.sendStatus)
            assertEquals(sent.first().operationId, vm.state.value.composer?.operationId)
            releaseStatus = "failed"
            vm.checkSendStatus()
            vm.releaseMissingSend()
            assertNull(vm.state.value.composer?.operationId)
            vm.updateDraft(draft.copy(text = "corrected"))
            assertEquals("corrected", vm.state.value.composer?.text)
            vm.discardDraft()
            assertTrue(vm.state.value.drafts.isEmpty())
            assertEquals(2, sent.size)
        } finally {
            vm.dispose()
        }
    }

    @Test fun restartAfterClaimChecksOnlyExistingIdsAndPreservesUnrecordedContent() = runTest {
        val account = Account(1, "reader@example.invalid")
        val page = SyncPage(emptyList(), listOf(account), "cursor", false)
        val statuses = listOf("missing", "sent", "pending", "failed", "uncertain", "unrelated")
        val checks = mutableListOf<String>()
        val client = HttpClient(testEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            val path = request.url.encodedPath.substringAfterLast('/')
            val data = if (path == "sync") MailJson.encodeToString(page) else {
                checks += path
                val status = path.removePrefix("operation-")
                if (status == "missing") return@testEngine respond("", HttpStatusCode.NotFound)
                val result = if (status == "unrelated") SendResult("someone-else", "sent") else SendResult(path, status)
                MailJson.encodeToString(result)
            }
            respond("""{"code":200,"data":$data}""")
        })
        val base = TestPlatform(client)
        base.databaseDriver().use { driver ->
            val platform = object : PlatformServices by base { override fun databaseDriver() = driver }
            platform.putSecret("server", "https://cloud.test")
            platform.putSecret("session", MailJson.encodeToString(Session("fixture", 1, account.email, Long.MAX_VALUE)))
            val store = MailStore(platform).apply { owner = "https://cloud.test#1" }
            store.merge(page)
            val original = Draft("missing", 1, to = "recipient@example.invalid", text = "Kept after claim",
                operationId = "operation-missing", sendStatus = "pending")
            statuses.forEach { store.saveDraft(original.copy(id = it, operationId = "operation-$it")) }
            val vm = newViewModel(platform)
            try {
                runCurrent()
                assertEquals(statuses.map { "operation-$it" }.sorted(), checks.sorted())
                assertNull(store.draft("sent"))
                assertEquals(1, vm.state.value.confirmedSends)
                vm.dismissDeliveryConfirmation()
                assertEquals(0, vm.state.value.confirmedSends)
                assertEquals(original.copy(sendStatus = "missing"), store.draft("missing"))
                assertEquals("pending", store.draft("pending")?.sendStatus)
                assertEquals("operation-unrelated", store.draft("unrelated")?.operationId)
                assertNull(store.draft("failed")?.operationId)
                assertEquals("failed", store.draft("failed")?.sendStatus)
                assertEquals("uncertain", store.draft("uncertain")?.sendStatus)
                assertEquals(store.drafts().toSet(), vm.state.value.drafts.toSet())
                vm.refresh()
                runCurrent()
                assertEquals(statuses.size, checks.size)
            } finally {
                vm.dispose()
            }
        }
    }

    @Test fun refreshResumesInterruptedDeliveryChecksWithoutRecheckingEarlierDraftsOrSending() = runTest {
        for (failure in listOf(0, 429, 503)) {
            val account = Account(1, "reader@example.invalid")
            val page = SyncPage(emptyList(), listOf(account), "cursor", false)
            val checks = mutableListOf<String>()
            var interrupted = true
            val client = HttpClient(testEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                val path = request.url.encodedPath.substringAfterLast('/')
                val data = if (path == "sync") MailJson.encodeToString(page) else {
                    checks += path
                    if (path == "operation-2" && interrupted) {
                        if (failure == 0) throw java.io.IOException("Offline")
                        return@testEngine respond("", HttpStatusCode.fromValue(failure))
                    }
                    MailJson.encodeToString(SendResult(path, if (path == "operation-1") "pending" else "sent"))
                }
                respond("""{"code":200,"data":$data}""")
            })
            val base = TestPlatform(client)
            base.databaseDriver().use { driver ->
                val platform = object : PlatformServices by base { override fun databaseDriver() = driver }
                platform.putSecret("server", "https://cloud.test")
                platform.putSecret("session", MailJson.encodeToString(Session("fixture", 1, account.email, Long.MAX_VALUE)))
                val store = MailStore(platform).apply { owner = "https://cloud.test#1" }
                store.merge(page)
                for (id in 1..3) store.saveDraft(Draft("draft-$id", 1, operationId = "operation-$id", sendStatus = "pending"))
                val vm = newViewModel(platform)
                try {
                    runCurrent()
                    vm.refresh()
                    advanceTimeBy(2_000)
                    runCurrent()
                    val firstPass = listOf("operation-1", "operation-2", "operation-2", "operation-2")
                    assertEquals(firstPass, checks)
                    assertEquals(3, store.drafts().size)
                    interrupted = false
                    vm.refresh()
                    runCurrent()
                    vm.refresh()
                    runCurrent()
                    assertEquals(firstPass + listOf("operation-2", "operation-3"), checks)
                    assertEquals("operation-1", store.drafts().single().operationId)
                    assertEquals(2, vm.state.value.confirmedSends)
                } finally {
                    vm.dispose()
                }
            }
        }
    }

    @Test fun uncertainSendStaysLockedAndQueriesStatusRatherThanResending() = runTest {
        var posts=0; var gets=0
        val client=HttpClient(testEngine { request ->
            val data=when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("raw",1,"me@example.com",4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(emptyList(),listOf(Account(1,"me@example.com")),"cursor",false))
                request.method==HttpMethod.Post -> { posts++; throw java.io.IOException("lost response") }
                request.url.encodedPath.contains("/send/") -> {
                    gets++
                    val id = request.url.encodedPath.substringAfterLast('/')
                    MailJson.encodeToString(if (gets == 1) SendResult("unrelated", "sent") else SendResult(id, "pending"))
                }
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> error("Unexpected")
            }
            respond("{\"code\":200,\"data\":$data}",HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        })
        val vm=newViewModel(TestPlatform(client)); vm.login("https://cloud.test","me@example.com","password");runCurrent()
        vm.compose();vm.updateDraft(vm.state.value.composer!!.copy(to="a@example.com")); vm.send(); runCurrent()
        assertEquals("uncertain",vm.state.value.composer!!.sendStatus); assertEquals(1,posts)
        vm.send(); runCurrent(); assertEquals(1,posts);assertEquals(1,gets)
        assertEquals("uncertain", vm.state.value.composer?.sendStatus)
        assertTrue(vm.state.value.error.orEmpty().contains("another operation"))
        vm.checkSendStatus()
        runCurrent()
        assertEquals(1, posts)
        assertEquals(2, gets)
        assertEquals("pending", vm.state.value.composer?.sendStatus)
        vm.logout();runCurrent()
    }
    @Test fun slowOldLogoutCannotEraseANewerLogin() = runTest {
        val logoutStarted = CompletableDeferred<Unit>(); val finishLogout = CompletableDeferred<Unit>()
        var loginCount = 0
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> { loginCount++; MailJson.encodeToString(Session("token-$loginCount", loginCount.toLong(), "user$loginCount@example.com", 4_000_000_000)) }
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(listOf(Message(loginCount.toLong(), 1, text = "mail-$loginCount")), listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("logout") -> { if (request.headers[HttpHeaders.Authorization] == "token-1") { logoutStarted.complete(Unit); finishLogout.await() }; "null" }
                else -> error("Unexpected route")
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val platform = TestPlatform(client); val vm = newViewModel(platform)
        vm.login("https://cloud.test", "old@example.com", "password"); runCurrent()
        vm.logout(); runCurrent(); logoutStarted.await()
        assertNull(vm.state.value.session)
        vm.login("https://cloud.test", "new@example.com", "password"); runCurrent()
        assertEquals(2L, vm.state.value.session!!.userId)
        finishLogout.complete(Unit); runCurrent()
        assertEquals("token-2", vm.state.value.session!!.token)
        assertEquals("mail-2", vm.state.value.messages.single().text)
        assertEquals("token-2", MailJson.decodeFromString<Session>(platform.secret("session")!!).token)
        vm.logout(); runCurrent()
    }
    @Test fun expiredStoredSessionIsRemovedBeforeAnyNetworkOrCachePublication() {
        val platform = TestPlatform(HttpClient(testEngine { error("Expired session must not perform requests") }))
        platform.putSecret("server", "https://cloud.test")
        platform.putSecret("session", MailJson.encodeToString(Session("expired", 1, "me@example.com", 1)))
        val vm = newViewModel(platform)
        assertNull(vm.state.value.session); assertTrue(vm.state.value.messages.isEmpty())
        assertNull(platform.secret("session"))
    }

    @Test fun searchIncludesSentMailAndLoadsEachPageOnlyWhenRequested() = runTest {
        val calls = mutableListOf<String?>()
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("messages") -> {
                    val params = request.url.parameters
                    assertNull(params["folder"])
                    assertEquals("A&B", params["subject"])
                    assertEquals("me+alias", params["from"])
                    assertEquals("1", params["accountId"])
                    calls += params["next"]
                    val sent = Message(8, 1, subject = "A&B", fromAddress = "me+alias@example.com",
                        folder = "sent", text = "x".repeat(1_000), html = "<p>full body</p>")
                    val page = if (calls.size == 1) MessagePage(listOf(sent, sent.copy(id = 9, accountId = 2)), "8")
                        else MessagePage(listOf(sent.copy(id = 7, folder = "inbox")))
                    MailJson.encodeToString(page)
                }
                else -> "null"
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", "me@example.com", "fixture")
        runCurrent()
        vm.setAccount(1)
        vm.search("from:me+alias subject:A&B")
        advanceTimeBy(301)
        runCurrent()
        assertEquals(1, calls.size)
        assertEquals("8", vm.state.value.nextSearchPage)
        val first = vm.state.value.messages.single()
        assertEquals("sent", first.folder)
        assertEquals(512, first.text.length)
        assertTrue(first.html.isEmpty())
        vm.moreSearchResults()
        runCurrent()
        assertEquals(listOf(null, "8"), calls)
        assertEquals(listOf(8L, 7L), vm.state.value.messages.map { it.id })
        assertNull(vm.state.value.nextSearchPage)
        vm.search("after:2024-02-30")
        assertNotNull(vm.state.value.searchProblem)
        assertFalse(vm.state.value.searching)
        vm.logout()
    }

    @Test fun offlineSearchAppliesAllRequestedFiltersToTheCache() = runTest {
        val attachment = Attachment(1, "file.txt")
        val messages = listOf(
            Message(1, 1, subject = "needle", receivedAt = "2026-01-10", attachments = listOf(attachment)),
            Message(2, 1, subject = "needle", read = true, receivedAt = "2026-01-10", attachments = listOf(attachment)),
            Message(3, 1, subject = "needle", receivedAt = "2026-01-10"),
            Message(4, 1, subject = "needle", receivedAt = "2025-01-10", attachments = listOf(attachment)))
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(messages, listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> throw java.io.IOException("offline search")
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client)); vm.login("https://cloud.test", "me@example.com", "password"); runCurrent()
        vm.search("needle", read = false, hasAttachment = true, after = "2026-01-01", before = "2026-02-01")
        advanceTimeBy(2000); runCurrent()
        assertEquals(listOf(1L), vm.state.value.messages.map { it.id }); assertTrue(vm.state.value.offline)
        vm.logout(); runCurrent()
    }
    @Test fun temporaryServerFailureShowsSavedMailButPermissionErrorsDoNot() = runTest {
        val account = Account(1, "reader@example.test")
        var status = HttpStatusCode.ServiceUnavailable
        var attempts = 0
        val client = HttpClient(testEngine { request ->
            val response = when (request.url.encodedPath.substringAfterLast('/')) {
                "login" -> MailJson.encodeToString(Session("fixture", 1, account.email, Long.MAX_VALUE))
                "sync" -> MailJson.encodeToString(SyncPage(listOf(Message(9, 1, subject = "Saved")), listOf(account), "cursor", false))
                "messages" -> {
                    attempts++
                    return@testEngine respond("", status)
                }
                else -> "null"
            }
            respond("""{"code":200,"data":$response}""")
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", account.email, "fixture")
        vm.search("Saved")
        advanceTimeBy(2500)
        assertEquals(3, attempts)
        assertEquals(listOf(9L), vm.state.value.messages.map { it.id })
        assertTrue(vm.state.value.error.orEmpty().contains("saved mail"))
        assertFalse(vm.state.value.offline)
        status = HttpStatusCode.TooManyRequests
        vm.search("Saved")
        advanceTimeBy(2500)
        assertEquals(6, attempts)
        assertEquals(listOf(9L), vm.state.value.messages.map { it.id })
        assertTrue(vm.state.value.error.orEmpty().contains("saved mail"))
        status = HttpStatusCode.Forbidden
        vm.search("Saved")
        advanceTimeBy(500)
        assertTrue(vm.state.value.messages.isEmpty())
        assertTrue(vm.state.value.error.orEmpty().contains("permission"))
        vm.logout()
    }

    @Test fun accountRevocationWhileAnOfflineSearchIsDecryptingCannotRepublishOldMail() {
        val pause = AtomicBoolean(false)
        val revoke = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val home = Account(1, "home@example.test")
        val work = Account(2, "work@example.test")
        val message = Message(77, 2, subject = "Work receipt", read = true)
        val client = HttpClient(testEngine { request ->
            if (request.url.encodedPath.endsWith("/messages")) return@testEngine respond("""{"code":0}""")
            val page = if (revoke.get()) SyncPage(emptyList(), listOf(home), "revoked", false)
                else SyncPage(listOf(message), listOf(home, work), "both", false)
            respond("""{"code":200,"data":${MailJson.encodeToString(page)}}""")
        })
        val platform = TestPlatform(client).apply {
            putSecret("server", "https://cloud.test")
            putSecret("session", MailJson.encodeToString(Session("fixture", 1, home.email, Long.MAX_VALUE)))
        }
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            val vm = MailViewModel(object : PlatformServices by platform {
                override val cacheDispatcher = Dispatchers.Default
                override fun decrypt(bytes: ByteArray): ByteArray {
                    val value = platform.decrypt(bytes)
                    if (message.subject in value.decodeToString() && pause.compareAndSet(true, false)) {
                        reading.countDown()
                        check(resume.await(15, TimeUnit.SECONDS))
                    }
                    return value
                }
            })
            try {
                runBlocking {
                    withTimeout(10_000) { vm.state.first { it.messages.size == 1 && !it.loading } }
                    pause.set(true)
                    withContext(main) { vm.search("receipt") }
                    assertTrue(reading.await(5, TimeUnit.SECONDS))
                    revoke.set(true)
                    withContext(main) { vm.refresh() }
                    withTimeout(10_000) { vm.state.first { it.accounts == listOf(home) && !it.loading } }
                    resume.countDown()
                    val result = withTimeout(10_000) { vm.state.first { !it.searching } }
                    assertTrue(result.messages.isEmpty())
                    assertEquals(listOf(home), result.accounts)
                    vm.select(message)
                    assertNull(vm.state.value.selected)
                }
            } finally {
                resume.countDown()
                vm.dispose()
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun openingSearchResultPreservesResultsAndAccountRevocationRemovesThem() = runTest {
        var revoked = false
        val found = Message(1, 1, subject = "match", read = true)
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(if (revoked) emptyList() else listOf(found, Message(2, 1, subject = "other")), if (revoked) emptyList() else listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("messages") -> "{\"messages\":[${MailJson.encodeToString(found)}],\"next\":null}"
                request.url.encodedPath.endsWith("messages/1") -> MailJson.encodeToString(found.copy(text = "full detail"))
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> error("Unexpected route")
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client)); vm.login("https://cloud.test", "me@example.com", "password"); runCurrent()
        vm.search("match"); advanceTimeBy(301); runCurrent()
        assertEquals(listOf(1L), vm.state.value.messages.map { it.id })
        vm.select(vm.state.value.messages.single()); runCurrent()
        assertEquals(listOf(1L), vm.state.value.messages.map { it.id })
        assertEquals("full detail", vm.state.value.selected!!.text)
        revoked = true; vm.refresh(); runCurrent()
        assertTrue(vm.state.value.messages.isEmpty()); assertNull(vm.state.value.selected)
        vm.logout(); runCurrent()
    }

    @Test fun invalidCredentialsExplainTheLoginFailureWithoutExpiredSessionWording() = runTest {
        val vm = newViewModel(TestPlatform(HttpClient(testEngine { respond("denied", HttpStatusCode.Unauthorized) })))
        vm.login("https://cloud.test", "me@example.com", "wrong"); runCurrent()
        assertNull(vm.state.value.session)
        assertEquals("Sign-in failed. Check your email and password.", vm.state.value.error)
        assertFalse(vm.state.value.loading)
    }
    @Test fun repeatedPickerSelectionsAcceptTenAttachmentsAndRejectTheEleventh() = runTest {
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> error("Unexpected route")
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val picks = mutableListOf(List(5) { OutgoingAttachment("first-$it.txt", "text/plain", "YQ==") }, List(5) { OutgoingAttachment("second-$it.txt", "text/plain", "YQ==") }, listOf(OutgoingAttachment("eleventh.txt", "text/plain", "YQ==")))
        val vm = newViewModel(TestPlatform(client) { picks.removeAt(0) })
        vm.login("https://cloud.test", "me@example.com", "password"); runCurrent(); vm.compose()
        vm.addAttachment(); runCurrent(); assertEquals(5, vm.state.value.composer!!.attachments.size)
        vm.addAttachment(); runCurrent(); assertEquals(10, vm.state.value.composer!!.attachments.size)
        vm.addAttachment(); runCurrent(); assertEquals(10, vm.state.value.composer!!.attachments.size)
        assertEquals("A message can contain at most 10 attachments.", vm.state.value.error)
        vm.logout(); runCurrent()
    }

    @Test fun deferredSearchShowsProgressAndEmptyQueryCancelsWithoutStaleResults() = runTest {
        var started = CompletableDeferred<Unit>(); var release = CompletableDeferred<Unit>()
        val client = HttpClient(testEngine { request ->
            val data = when {
                request.url.encodedPath.endsWith("login") -> MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))
                request.url.encodedPath.endsWith("sync") -> MailJson.encodeToString(SyncPage(listOf(Message(1, 1, text = "cached inbox")), listOf(Account(1, "me@example.com")), "cursor", false))
                request.url.encodedPath.endsWith("messages") -> { val gate = release; started.complete(Unit); gate.await(); "{\"messages\":[],\"next\":null}" }
                request.url.encodedPath.endsWith("logout") -> "null"
                else -> error("Unexpected route")
            }
            respond("{\"code\":200,\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client)); vm.login("https://cloud.test", "me@example.com", "password"); runCurrent()
        vm.search("missing"); assertTrue(vm.state.value.searching); assertFalse(vm.state.value.loading)
        advanceTimeBy(301); runCurrent(); started.await(); assertTrue(vm.state.value.searching)
        release.complete(Unit); runCurrent(); assertFalse(vm.state.value.searching); assertTrue(vm.state.value.messages.isEmpty())
        started = CompletableDeferred(); release = CompletableDeferred()
        vm.search("another"); advanceTimeBy(301); runCurrent(); started.await(); assertTrue(vm.state.value.searching)
        vm.search(""); assertFalse(vm.state.value.searching); assertEquals(listOf(1L), vm.state.value.messages.map { it.id })
        release.complete(Unit); runCurrent(); assertFalse(vm.state.value.searching); assertEquals(listOf(1L), vm.state.value.messages.map { it.id })
        vm.logout(); runCurrent()
    }

    @Test fun pushTokenRegistersOnceRetriesAfter404AndIgnoresUnsupportedServerError() = runTest {
        var pushCalls = 0
        var failWith404 = true
        val client = HttpClient(testEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("push/fcm") -> {
                    pushCalls++
                    if (failWith404) return@testEngine respond("""{"code":404,"message":"Not found"}""", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
                    respond("""{"code":200,"message":"success","data":{"registered":true}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                path.endsWith("login") -> respond("""{"code":200,"data":${MailJson.encodeToString(Session("token", 1, "me@example.com", 4_000_000_000))}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                path.endsWith("sync") -> respond("""{"code":200,"data":${MailJson.encodeToString(SyncPage(emptyList(), listOf(Account(1, "me@example.com")), "cursor", false))}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                path.endsWith("logout") -> respond("""{"code":200,"data":null}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> error("Unexpected route: $path")
            }
        })
        val pushPlatform = object : PlatformServices by TestPlatform(client) {
            override val supportsPushNotifications = true
            override suspend fun pushToken() = "fcm-device-token-test-abcdefghijklmnopqrstuvwxyz012345"
        }
        val vm = newViewModel(pushPlatform)
        vm.login("https://cloud.test", "me@example.com", "password"); runCurrent()
        assertNull(vm.state.value.error)
        assertTrue(pushCalls >= 1)
        assertTrue(vm.state.value.pushEnabled)
        failWith404 = false
        val beforeRetry = pushCalls
        vm.refresh(); runCurrent()
        assertEquals(beforeRetry + 1, pushCalls)
        vm.refresh(); runCurrent()
        assertEquals(beforeRetry + 1, pushCalls)
        vm.logout(); runCurrent()
    }

    @Test fun openNotificationMessageSwitchesFolderAndAccountScopeToShowTarget() = runTest {
        val accounts = listOf(Account(1, "one@example.com"), Account(2, "two@example.com"))
        val target = Message(99, 2, "sender@example.com", "Sender", "Arrived mail", "Body", folder = "inbox", read = false)
        val client = HttpClient(testEngine { request ->
            val path = request.url.encodedPath
            val data = when {
                path.endsWith("login") -> MailJson.encodeToString(Session("token", 1, accounts.first().email, 4_000_000_000))
                path.endsWith("sync") -> MailJson.encodeToString(SyncPage(listOf(target), accounts, "cursor", false))
                path.endsWith("messages/99") -> MailJson.encodeToString(target.copy(read = true))
                path.endsWith("actions") -> MailJson.encodeToString(ActionResult("op", target.copy(read = true)))
                path.endsWith("logout") -> "null"
                else -> error("Unexpected route: $path")
            }
            respond("""{"code":200,"data":$data}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vm = newViewModel(TestPlatform(client))
        vm.login("https://cloud.test", accounts.first().email, "password"); runCurrent()
        assertEquals(1, vm.state.value.inboxUnreadCount)
        vm.setFolder("sent")
        vm.setAccount(1)
        runCurrent()
        assertTrue(vm.openNotificationMessage(99))
        runCurrent()
        assertEquals("inbox", vm.state.value.folder)
        assertNull(vm.state.value.selectedAccountId)
        assertEquals(99L, vm.state.value.selected?.id)
        assertFalse(vm.openNotificationMessage(999))
        vm.logout(); runCurrent()
    }

}
