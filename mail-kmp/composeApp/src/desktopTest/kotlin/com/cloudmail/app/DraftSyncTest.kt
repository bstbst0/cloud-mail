package com.cloudmail.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import java.util.UUID

class DraftSyncTest {
    private val account = Account(1, "sender@example.invalid")
    private val local = Draft("local", 1, to = "first@example.invalid", text = "Original")
    private val index = DraftIndex("epoch", "d2_epoch_0_", emptyList())
    private val remote = "d2_epoch_0_remote"
    private val link = DraftLink(local.id, remote, 1, "epoch", version = 1, dirty = false)

    private fun MailStore.coordinator(client: HttpClient, editing: () -> String? = { null }) =
        DraftSync(this, ApiClient(client, "https://fixture.invalid") { "fixture" }, { UUID.randomUUID().toString() }, editing)

    private fun store(client: HttpClient) = MailStore(TestPlatform(client)).apply {
        owner = "https://fixture.invalid#1"
        merge(SyncPage(emptyList(), listOf(account), "cursor", false))
        saveSettings(Settings(syncDrafts = true))
    }

    private inline fun <reified T> MockRequestHandleScope.ok(value: T) =
        respond("""{"code":200,"data":${MailJson.encodeToString(value)}}""")

    @Test fun onlyTextFieldsAreSerializedAndLocalOnlyCopiesNeverUpload() = runTest {
        val file = OutgoingAttachment("fixture.txt", "text/plain", "Zm9v")
        val files = local.copy(attachments = listOf(file))
        val pending = local.copy(id = "sending", operationId = "operation", sendStatus = "pending")
        val raw = MailJson.encodeToString(pending.copy(attachments = listOf(file)).bodyFor(remote))
        assertEquals(setOf("id", "accountId", "to", "cc", "bcc", "subject", "text", "html", "replyToId"),
            MailJson.parseToJsonElement(raw).jsonObject.keys)
        assertEquals(local, MailJson.decodeFromString<DraftBody>(raw).local(local.id))
        val client = HttpClient(testEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("active", request.url.parameters["view"])
            ok(index)
        })
        client.use {
            val store = store(it)
            val drafts = listOf(files, pending, local.copy(id = "forward", forwardOfId = 11),
                local.copy(id = "conflict", needsReview = true))
            drafts.forEach(store::saveDraft)
            assertFalse(store.coordinator(it).sync())
            assertEquals(drafts.toSet(), store.drafts().toSet())
            assertTrue(store.draftLinks().isEmpty())
        }
    }

    @Test fun activeIndexFetchesChangedBodiesInBoundedBatches() = runTest {
        val refs = (1..29).map { DraftRef("remote-$it", 1) }
        val reads = mutableListOf<String>()
        val client = HttpClient(testEngine { request ->
            if (request.url.parameters["view"] == "active") return@testEngine ok(index.copy(drafts = refs))
            val id = request.url.encodedPath.substringAfterLast('/')
            reads += id
            ok(DraftRecord(id, 1, false, local.bodyFor(id), "create-$id"))
        })
        client.use {
            val store = store(it)
            val sync = store.coordinator(it)
            assertTrue(sync.sync())
            assertEquals(12, reads.size)
            assertTrue(sync.sync())
            assertEquals(24, reads.size)
            assertFalse(sync.sync())
            assertFalse(sync.sync())
            assertEquals(refs.map { ref -> ref.id }, reads)
            assertEquals(29, store.drafts().size)
        }
    }

    @Test fun lostUploadAndClaimResponsesReplayExactPersistedMutations() = runTest {
        val puts = mutableListOf<PutDraft>()
        val deletes = mutableListOf<DeleteDraft>()
        lateinit var store: MailStore
        val client = HttpClient(testEngine { request ->
            when (request.method) {
                HttpMethod.Get -> ok(if (puts.isEmpty() || deletes.isNotEmpty()) index
                    else index.copy(drafts = listOf(DraftRef(puts.first().draft.id, 1))))
                HttpMethod.Put -> {
                    val put = MailJson.decodeFromString<PutDraft>((request.body as TextContent).text)
                    assertEquals(put, store.draftLink(local.id)?.upload)
                    puts += put
                    if (puts.size == 1) return@testEngine respond("", HttpStatusCode.ServiceUnavailable)
                    ok(DraftRecord(put.draft.id, 1, false, put.draft, put.operationId))
                }
                HttpMethod.Delete -> {
                    val delete = MailJson.decodeFromString<DeleteDraft>((request.body as TextContent).text)
                    assertEquals(delete.operationId, store.draftLink(local.id)?.deleteId)
                    assertNull(store.draft(local.id)?.operationId)
                    deletes += delete
                    if (deletes.size == 1) return@testEngine respond("", HttpStatusCode.ServiceUnavailable)
                    ok(DraftRecord(puts.first().draft.id, 2, true, null, delete.operationId))
                }
                else -> error("Unexpected request")
            }
        })
        client.use {
            store = store(it)
            store.saveDraft(local)
            assertEquals(503, assertFailsWith<MailException> { store.coordinator(it).sync() }.code)
            store.coordinator(it).sync()
            assertEquals(2, puts.size)
            assertEquals(puts.first(), puts.last())
            assertEquals(503, assertFailsWith<MailException> { store.coordinator(it).prepareSend(local) }.code)
            assertNull(store.draft(local.id)?.operationId)
            val ready = store.coordinator(it).prepareSend(local)
            assertEquals(2, deletes.size)
            assertEquals(deletes.first(), deletes.last())
            assertNotNull(ready.operationId)
            assertEquals(ready, store.draft(local.id))
            assertNull(store.draftLink(local.id))
        }
    }

    @Test fun discardWithAnUnconfirmedUploadRetainsOnlyIdentityAndRemovesOnlyItsOwnWrite() = runTest {
        for ((status, otherEdit) in listOf(
            HttpStatusCode.ServiceUnavailable to false,
            HttpStatusCode.ServiceUnavailable to true,
            HttpStatusCode.Conflict to true
        )) {
            var visible = false
            var deletes = 0
            lateinit var store: MailStore
            lateinit var put: PutDraft
            val client = HttpClient(testEngine { request ->
                when {
                    request.url.parameters["view"] == "active" -> ok(if (visible)
                        index.copy(drafts = listOf(DraftRef(put.draft.id, 1))) else index)
                    request.method == HttpMethod.Put -> {
                        put = MailJson.decodeFromString<PutDraft>((request.body as TextContent).text)
                        store.discardDraft(local.id)
                        respond("", status)
                    }
                    request.method == HttpMethod.Get -> ok(DraftRecord(put.draft.id, 1, false,
                        if (otherEdit) put.draft.copy(text = "Saved elsewhere") else put.draft,
                        if (otherEdit) "different-operation" else put.operationId))
                    request.method == HttpMethod.Delete -> {
                        deletes++
                        val deletion = MailJson.decodeFromString<DeleteDraft>((request.body as TextContent).text)
                        assertEquals(1L, deletion.version)
                        ok(DraftRecord(put.draft.id, 2, true, null, deletion.operationId))
                    }
                    else -> error("Unexpected request")
                }
            })
            client.use {
                store = store(it)
                store.saveDraft(local)
                val sync = store.coordinator(it)
                if (status == HttpStatusCode.Conflict) sync.sync() else assertFailsWith<MailException> { sync.sync() }
                sync.sync()
                val discarded = assertNotNull(store.draftLink(local.id))
                assertNull(discarded.upload)
                assertEquals(put.operationId, discarded.discardedUploadId)
                assertNull(store.draft(local.id))
                visible = true
                sync.sync()
                assertEquals(if (otherEdit) 0 else 1, deletes)
                assertNull(store.draftLink(local.id))
                assertNull(store.draft(local.id))
                if (otherEdit) {
                    val kept = store.drafts().single()
                    assertEquals("Saved elsewhere", kept.text)
                    assertTrue(kept.keptNewerVersion)
                    assertEquals(put.draft.id, store.draftLink(kept.id)?.remoteId)
                } else {
                    assertTrue(store.draftLinks().isEmpty())
                    assertTrue(store.drafts().isEmpty())
                }
            }
        }
    }

    @Test fun discardPreservesANewerVersionIncludingWhenDeleteRacesAnEdit() = runTest {
        for (race in listOf(false, true)) {
            var version = if (race) 1L else 2L
            var deletes = 0
            val client = HttpClient(testEngine { request ->
                when {
                    request.url.parameters["view"] == "active" -> ok(index.copy(drafts = listOf(DraftRef(remote, version))))
                    request.method == HttpMethod.Get -> ok(DraftRecord(remote, version, false,
                        local.bodyFor(remote).copy(text = "Other device $version"), "newer-version"))
                    request.method == HttpMethod.Delete -> {
                        assertEquals(1L, MailJson.decodeFromString<DeleteDraft>((request.body as TextContent).text).version)
                        deletes++
                        version = 2
                        respond("", HttpStatusCode.Conflict)
                    }
                    else -> error("Unexpected upload")
                }
            })
            client.use {
                val store = store(it)
                store.saveDraft(local)
                store.linkDraft(link)
                store.discardDraft(local.id)
                if (race) assertTrue(store.coordinator(it).sync())
                val sync = store.coordinator(it)
                assertFalse(sync.sync())
                assertNull(store.draft(local.id))
                val kept = store.drafts().single()
                assertEquals("Other device 2", kept.text)
                assertTrue(kept.keptNewerVersion)
                assertEquals(link.copy(localId = kept.id, version = 2), store.draftLinks().single())
                version = 3
                assertFalse(sync.sync())
                assertEquals(kept.copy(text = "Other device 3"), store.drafts().single())
                assertEquals(if (race) 1 else 0, deletes)
            }
        }
    }

    @Test fun expirationRefreshesANewCreationOnceButNeverRecreatesAnUncertainUpload() = runTest {
        val ids = mutableListOf<String>()
        var generation = 0
        val client = HttpClient(testEngine { request ->
            if (request.method == HttpMethod.Get) return@testEngine ok(index.copy(createPrefix = "d2_epoch_${generation}_"))
            val put = MailJson.decodeFromString<PutDraft>((request.body as TextContent).text)
            ids += put.draft.id
            if (generation == 0 || put.draft.id == remote) {
                generation = 2
                return@testEngine respond("", HttpStatusCode.Conflict, headersOf("X-Cloud-Mail-Error", "draft_generation_expired"))
            }
            ok(DraftRecord(put.draft.id, 1, false, put.draft, put.operationId))
        })
        client.use {
            val store = store(it)
            store.saveDraft(local)
            store.coordinator(it).sync()
            assertEquals(2, ids.size)
            assertTrue(ids.first().startsWith("d2_epoch_0_"))
            assertTrue(ids.last().startsWith("d2_epoch_2_"))
            assertEquals(ids.last(), store.draftLink(local.id)?.remoteId)
            store.linkDraft(link.copy(version = 0, dirty = true, upload = PutDraft(local.bodyFor(remote), 0, "attempt-1")))
            store.coordinator(it).sync()
            assertTrue(store.draft(local.id)!!.needsReview)
            assertNull(store.draftLink(local.id))
            assertEquals(3, ids.size)
        }
    }

    @Test fun changedOrMissingRemoteCopiesPreserveOpenAndDirtyWorkButRemoveCleanCopies() = runTest {
        for (open in listOf(true, false)) for (dirty in listOf(true, false)) {
            val client = HttpClient(testEngine { ok(index) })
            client.use {
                val store = store(it)
                store.saveDraft(local)
                store.linkDraft(link.copy(dirty = dirty))
                store.coordinator(it) { local.id.takeIf { open } }.sync()
                assertNull(store.draftLink(local.id))
                if (open || dirty) assertEquals(local.copy(needsReview = true), store.draft(local.id))
                else assertNull(store.draft(local.id))
            }
        }
    }

    @Test fun pausedOrReplacedSessionCannotCompleteAnInFlightDownload() = runTest {
        for (replaced in listOf(true, false)) {
            lateinit var store: MailStore
            val client = HttpClient(testEngine { request ->
                if (request.url.parameters["view"] == "active") return@testEngine ok(index.copy(drafts = listOf(DraftRef(remote, 1))))
                if (replaced) store.owner = "different" else store.saveSettings(Settings(syncDrafts = false))
                ok(DraftRecord(remote, 1, false, local.bodyFor(remote), "saved-1"))
            })
            client.use {
                store = store(it)
                assertFailsWith<CancellationException> { store.coordinator(it).sync() }
                assertTrue(store.drafts().isEmpty())
                assertTrue(store.draftLinks().isEmpty())
            }
        }
    }
}
