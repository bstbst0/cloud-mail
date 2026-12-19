@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.cloudmail.app.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.cloudmail.app.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.skia.Image

class UiSmokeTest {
    @Test fun wideSettingsScrollsFromTheRightMarginAndKeepsLargeNavigationLabelsReadable() =
        runDesktopComposeUiTest(width = 2020, height = 740) {
            val vm = MailViewModel(UiPlatform())
            setContent { TestApp(vm) }
            vm.login("https://fixture.example", "reader@example.com", "test-only-password")
            waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
            onNodeWithText("Settings").performClick()
            onNodeWithText("Dynamic color").assertDoesNotExist()
            val slider = onNodeWithContentDescription("Text size").assertIsDisplayed()
            slider.performMouseInput {
                moveTo(Offset(width * .23f, height / 2f))
                press()
                moveTo(center)
                moveTo(Offset(width - 8f, height / 2f))
                release()
            }
            waitUntil(timeoutMillis = 10_000) { vm.state.value.textScale == 1.5f }
            onNodeWithText("Text size · 150%").assertIsDisplayed()
            onAllNodesWithText("reader@example.com").filterToOne(isSelected()).assertExists()
            screenshot("settings-wide-large-font")
            onNodeWithText("Inbox").performClick()
            for (label in listOf("Cloud Mail", "reader@example.com")) {
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals(1, layout.lineCount, label)
                assertFalse(layout.isLineEllipsized(0), label)
                assertFalse(layout.hasVisualOverflow, label)
            }
            onNodeWithText("Settings").performClick()
            val appearance = onNodeWithText("Appearance")
            val top = appearance.fetchSemanticsNode().positionInRoot.y
            onRoot().performMouseInput {
                moveTo(Offset(width - 8f, height / 2f))
                scroll(4f)
            }
            waitForIdle()
            assertTrue(appearance.fetchSemanticsNode().positionInRoot.y < top)
            onNodeWithText("Open source licenses").performScrollTo().assertIsDisplayed()
        }

    @Test fun composerTabsThroughFieldsAndActionsWithoutEditingTheDraft() =
        runDesktopComposeUiTest(width = 1280, height = 900) {
            val vm = MailViewModel(UiPlatform())
            setContent { TestApp(vm) }
            vm.login("https://fixture.example", "reader@example.com", "test-only-password")
            waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
            onNodeWithText("Compose").performClick()
            val subject = onNodeWithText("Subject")
            val attach = onNodeWithContentDescription("Add attachments")
            val body = onNodeWithText("Message")
            subject.performClick().performTextInput("Tab test")
            subject.performKeyInput { pressKey(Key.Tab) }
            attach.assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            body.assertIsFocused().performKeyInput {
                keyDown(Key.ShiftLeft)
                pressKey(Key.Tab)
                keyUp(Key.ShiftLeft)
            }
            attach.assertIsFocused().performKeyInput {
                keyDown(Key.ShiftLeft)
                pressKey(Key.Tab)
                keyUp(Key.ShiftLeft)
            }
            subject.assertIsFocused()
            body.performClick().performTextInput("Body")
            body.performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Discard draft").assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Save & close").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { vm.state.value.composer == null }
            val saved = vm.state.value.drafts.single()
            assertEquals("Tab test", saved.subject)
            assertEquals("Body", saved.text)
        }

    @Test fun resizingAcrossNavigationModesDoesNotOpenOrLeaveAnInvisibleDrawer() =
        runDesktopComposeUiTest(width = 1280, height = 900) {
            val vm = MailViewModel(UiPlatform())
            val windowWidth = mutableStateOf(1280.dp)
            setContent { Box(Modifier.requiredSize(windowWidth.value, 900.dp)) { TestApp(vm) } }
            vm.login("https://fixture.example", "reader@example.com", "test-only-password")
            waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
            onNodeWithText("Welcome to your cloud").performTouchInput { click() }
            waitUntil(timeoutMillis = 10_000) { vm.state.value.selected != null }
            runOnIdle { windowWidth.value = 540.dp }
            onNodeWithText("Settings").assertIsNotDisplayed()
            onNodeWithContentDescription("Back to messages").performTouchInput { click() }
            onNodeWithContentDescription("Open navigation").performTouchInput { click() }
            onNodeWithText("Settings").assertIsDisplayed()
            runOnIdle { windowWidth.value = 1280.dp }
            onNodeWithText("Settings").performTouchInput { click() }
            onNodeWithText("Prefer HTML mail").assertIsDisplayed()
            onRoot().performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.K); keyUp(Key.CtrlLeft) }
            onNodeWithText("Search subject, people and message content").assertIsDisplayed()
            onRoot().performKeyInput { pressKey(Key.Escape) }
            runOnIdle { windowWidth.value = 540.dp }
            onNodeWithText("Settings").assertIsNotDisplayed()
            runOnIdle { windowWidth.value = 1280.dp }
            onNodeWithText("Welcome to your cloud").performTouchInput { click() }
            onNodeWithText("Reply").assertIsDisplayed()
        }

    @Test fun mailboxKeepsTheVisibleRowWhenLargePagesArriveDuringScroll() =
        runDesktopComposeUiTest(width = 420, height = 780) {
            val vm = MailViewModel(UiPlatform())
            fun mailbox(size: Int) = AppState(
                accounts = listOf(Account(1, "reader@example.com")),
                loading = true, syncProcessed = size,
                messages = (size downTo 1).map {
                    Message(it.toLong(), 1, "sender@example.com", "Sender", "Letter $it", "A short message")
                }
            )
            val state = mutableStateOf(mailbox(10))
            setContent {
                DisposableEffect(vm) { onDispose { vm.dispose() } }
                MailWorkspace(state.value, vm)
            }
            fun rowTop(subject: String) = onNodeWithText(subject).assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
            val initialTop = rowTop("Letter 9")
            runOnIdle { state.value = mailbox(100) }
            waitForIdle()
            assertEquals(initialTop, rowTop("Letter 9"))
            screenshot("sync-jump-compact")
            onNodeWithContentDescription("Jump to newest message").assertIsDisplayed().performClick()
            onNodeWithText("Letter 100").assertIsDisplayed()
            onNodeWithContentDescription("Jump to newest message").assertDoesNotExist()
            val afterJump = rowTop("Letter 100")
            runOnIdle { state.value = mailbox(150) }
            waitForIdle()
            assertEquals(afterJump, rowTop("Letter 100"))
            onNodeWithContentDescription("Jump to newest message").assertIsDisplayed().performClick()
            onNodeWithText("Letter 150").assertIsDisplayed()
            onNode(hasScrollToIndexAction()).performScrollToIndex(88)
            val top = rowTop("Letter 61")
            runOnIdle { state.value = mailbox(640) }
            waitForIdle()
            assertEquals(top, rowTop("Letter 61"))
        }

    @Test fun compactComposerExplainsWhyANewerDraftWasKept() = runDesktopComposeUiTest(width = 420, height = 780) {
        val vm = MailViewModel(UiPlatform())
        val draft = Draft("newer", 1, to = "team@example.invalid", subject = "Project update",
            text = "The meeting is now on Thursday.", keptNewerVersion = true)
        val state = AppState(accounts = listOf(Account(1, "reader@example.invalid")),
            composer = draft, drafts = listOf(draft), syncDrafts = true, linkedDrafts = setOf(draft.id))
        setContent {
            DisposableEffect(vm) { onDispose { vm.dispose() } }
            Composer(draft, state, vm) {}
        }
        onNodeWithText("Newer version kept").assertIsDisplayed()
        onNodeWithText("Another device saved changes", substring = true).assertIsDisplayed()
        onNodeWithText(draft.subject).assertIsDisplayed()
        screenshot("newer-draft-compact")
        onNodeWithText("Discard draft").performClick()
        onNodeWithText("Newer edits on another device will be kept.", substring = true).assertIsDisplayed()
        onNodeWithText("Keep editing").performClick()
        onNodeWithText(draft.subject).assertIsDisplayed()
    }

    @Test fun shrinkingAndReorderingTheMailboxKeepASurvivingVisibleMessageInPlace() =
        runDesktopComposeUiTest(width = 420, height = 780) {
            val vm = MailViewModel(UiPlatform())
            val mail = (640L downTo 1L).map { Message(it, 1, subject = "Letter $it", text = "Message preview") }
            val state = mutableStateOf(AppState(accounts = listOf(Account(1, "reader@example.com")), messages = mail))
            setContent {
                DisposableEffect(vm) { onDispose { vm.dispose() } }
                MailWorkspace(state.value, vm)
            }
            fun rowTop() = onNodeWithText("Letter 102").assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
            fun publish(messages: List<Message>) {
                runOnIdle { state.value = state.value.copy(messages = messages) }
                waitForIdle()
            }
            onNode(hasScrollToIndexAction()).performScrollToIndex(537)
            val top = rowTop()
            val remaining = mail.filterNot { it.id in 151L..600L }
            publish(remaining)
            assertEquals(top, rowTop())
            val reordered = remaining.drop(80) + remaining.take(80)
            publish(reordered)
            assertEquals(top, rowTop())
            // The first row disappears as a large range moves above the next surviving row.
            publish(mail.filterNot { it.id == 103L })
            assertEquals(top, rowTop())
        }

    @Test fun compactLoginReadComposeAndSettings() = runDesktopComposeUiTest(width = 420, height = 780) {
        val platform = UiPlatform()
        val vm = MailViewModel(platform)
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        onNodeWithText("Server URL").performTextInput("https://fixture.example")
        onNodeWithText("Account").performTextInput("reader@example.com")
        onNodeWithText("Password").performTextInput("test-only-password")
        screenshot("login-compact")
        onNodeWithText("Sign in").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        onNodeWithText("Welcome to your cloud").assertIsDisplayed()
        onNode(hasText("Inbox") and hasAnySibling(hasText("1 message"))).assertIsDisplayed()
        onNodeWithText("1 message").assertIsDisplayed()
        screenshot("inbox-compact-light")
        onNodeWithText("Welcome to your cloud").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.selected?.read == true && platform.remoteRead }
        onNodeWithText("A safe fixture message for local UI testing.").assertIsDisplayed()
        screenshot("message-detail-compact")
        onNodeWithText("Reply").performClick()
        onNodeWithText("From: reader@example.com").assertIsNotEnabled()
        onNodeWithText("Subject").assertIsDisplayed()
        screenshot("composer-compact")
        onNodeWithText("Save & close").performClick()
        onNodeWithContentDescription("Back to messages").performClick()
        onNodeWithContentDescription("Open navigation").performClick()
        onNodeWithText("Settings").performClick()
        onNodeWithText("Dark").performClick()
        screenshot("settings-compact-dark")
        onNodeWithText("Prefer HTML mail").assertIsDisplayed()
    }

    @Test fun restoredDeliveryShowsConfirmationWithoutSendingAgain() = runDesktopComposeUiTest(width = 420, height = 780) {
        val base = UiPlatform()
        val driver = base.databaseDriver()
        val platform = object : PlatformServices by base { override fun databaseDriver() = driver }
        val server = "https://fixture.example"
        val account = Account(1, "reader@example.com", "Reader")
        platform.putSecret("server", server)
        platform.putSecret("session", MailJson.encodeToString(Session("fixture-session", 1, account.email, Long.MAX_VALUE)))
        val store = MailStore(platform).apply { owner = "$server#1" }
        store.merge(SyncPage(emptyList(), listOf(account), "cursor", false))
        store.saveDraft(Draft("previous", 1, operationId = "previous-send", sendStatus = "pending"))
        val vm = MailViewModel(platform)
        setContent {
            DisposableEffect(vm) { onDispose { vm.dispose(); driver.close() } }
            App(vm)
        }
        waitUntil(timeoutMillis = 10_000) { vm.state.value.confirmedSends == 1 && vm.state.value.drafts.isEmpty() }
        onNodeWithText("Confirmed that your earlier message was sent").assertIsDisplayed()
        onNodeWithText("Welcome to your cloud").assertIsDisplayed()
        screenshot("delivery-confirmed-compact")
        assertEquals(0, base.sendAttempts)
        mainClock.advanceTimeBy(11_000)
        waitUntil(timeoutMillis = 10_000) { vm.state.value.confirmedSends == 0 }
        onNodeWithText("Confirmed that your earlier message was sent").assertDoesNotExist()
    }

    private fun ComposeUiTest.openCompactComposer() {
        // The closed drawer also has a Compose label. Tap the floating button in the mailbox.
        val label = hasText("Compose") and !hasAnyAncestor(hasScrollAction())
        waitUntil(timeoutMillis = 10_000) {
            onAllNodes(label, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        onNode(label, useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }
        waitUntilExactlyOneExists(hasText("To") and hasSetTextAction(), timeoutMillis = 10_000)
    }

    @Test fun checkDeliveryCanSafelyReturnAnUnrecordedSendToEditing() = runDesktopComposeUiTest(width = 420, height = 780) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        openCompactComposer()
        onNodeWithText("To").performTextInput("recipient@example.invalid")
        onNodeWithText("Subject").performTextInput("Saved text")
        onNodeWithText("Send").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer?.sendStatus == "uncertain" }
        waitUntil(timeoutMillis = 10_000) { vm.state.value.offline }
        onNodeWithText("Reconnect").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer?.sendStatus == "missing" }
        onNodeWithText("Retry send").assertIsEnabled()
        onNodeWithText("Discard draft").assertIsNotEnabled()
        onNodeWithText("Return to editing").assertIsDisplayed()
        screenshot("delivery-recovery-compact")
        onNodeWithText("Return to editing").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer?.sendStatus == "failed" }
        onNodeWithText("Send").assertIsEnabled()
        onNodeWithText("Discard draft").assertIsEnabled()
        onNodeWithText("Saved text").performTextReplacement("Revised")
        onNodeWithText("Revised").assertExists()
    }

    @Test fun uncertainDeliveryNeedsConfirmationBeforeCopyOrRemoval() = runDesktopComposeUiTest(width = 420, height = 780) {
        val platform = UiPlatform()
        val vm = MailViewModel(platform)
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        openCompactComposer()
        onNodeWithText("To").performTextInput("recipient@example.invalid")
        onNodeWithText("Subject").performTextInput("Original")
        onNodeWithText("Send").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer?.sendStatus == "uncertain" }
        onNodeWithText("Make a copy").assertDoesNotExist()
        platform.uncertain = true
        waitUntil(timeoutMillis = 10_000) { vm.state.value.offline }
        onNodeWithText("Reconnect").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer?.serverUncertain == true }
        val original = requireNotNull(vm.state.value.composer)
        platform.uncertain = false
        onNodeWithText("Check delivery").performClick()
        waitUntil(timeoutMillis = 10_000) { !vm.state.value.sending && vm.state.value.error != null }
        assertEquals(original, vm.state.value.composer)
        platform.uncertain = true
        onNodeWithText("Check delivery").performClick()
        waitUntil(timeoutMillis = 10_000) { !vm.state.value.sending && vm.state.value.error == null }
        onNodeWithText("Retry send").assertDoesNotExist()
        screenshot("delivery-uncertain-compact")
        onNodeWithText("Make a copy").assertIsDisplayed().performClick()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf(original), vm.state.value.drafts)
        onNodeWithText("Make a copy").performClick()
        onNodeWithText("Create copy").performClick()
        onNodeWithText("Original").performTextReplacement("Corrected")
        onNodeWithText("Save & close").performClick()
        assertEquals(2, vm.state.value.drafts.size)
        vm.openDraft(original)
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer == original }
        onNodeWithText("Remove local draft").performClick()
        onNodeWithText("Remove").performClick()
        assertEquals("Corrected", vm.state.value.drafts.single().subject)
        assertEquals(null, vm.state.value.drafts.single().operationId)
        assertEquals(1, platform.sendAttempts)
    }

    @Test fun failedForwardKeepsSendLockedUntilFilesAreExplicitlyOmitted() = runDesktopComposeUiTest(width = 420, height = 780) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        vm.compose("forward", Message(6, 1, "sender@example.com", subject = "Report",
            attachments = listOf(Attachment(78, "report.pdf", "application/pdf", 20))))
        waitUntil(timeoutMillis = 10_000) { vm.state.value.error != null && !vm.state.value.preparingAttachments }
        onNodeWithText("From: reader@example.com").assertIsNotEnabled()
        onNodeWithText("To").performTextInput("other@example.com")
        onNodeWithText("Send").assertIsNotEnabled()
        onNodeWithText("Retry downloads").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.error != null && !vm.state.value.preparingAttachments }
        onNodeWithText("Send").assertIsNotEnabled()
        screenshot("forward-compact-retry")
        onNodeWithText("Forward without original files").performClick()
        onNodeWithText("Send").assertIsEnabled()
        onNodeWithText("Retry downloads").assertDoesNotExist()
    }

    @Test fun oversizedForwardExplainsTheLimitInsteadOfOfferingAFutileRetry() = runDesktopComposeUiTest(width = 420, height = 780) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        vm.compose("forward", Message(6, 1, subject = "Large report",
            attachments = listOf(Attachment(78, "report.pdf", "application/pdf", 21L * 1024 * 1024))))
        waitUntil(timeoutMillis = 10_000) { vm.state.value.forwardLimitError != null && !vm.state.value.preparingAttachments }
        onNodeWithText("To").performTextInput("other@example.com")
        onNodeWithText("This forward exceeds the 20 MiB attachment limit.").assertIsDisplayed()
        onNodeWithText("Retry downloads").assertDoesNotExist()
        onNodeWithText("Send").assertIsNotEnabled()
        screenshot("forward-size-limit")
        onNodeWithText("Forward without original files").performClick()
        onNodeWithText("Send").assertIsEnabled()
    }

    @Test fun searchSuggestionsAndFiltersAreKeyboardAndPointerAccessible() = runDesktopComposeUiTest(width = 960, height = 720) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(960.dp, 720.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        onNodeWithContentDescription("Search all mail").performClick()
        onNodeWithText("Search subject, people and message content").performTextInput("sen")
        onNodeWithText("From sender@example.com").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.query == "from:sender@example.com" && !vm.state.value.searching }
        onNodeWithText("Welcome to your cloud").assertIsDisplayed()
        onNodeWithText("Unread").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.search?.read == false && !vm.state.value.searching }
        screenshot("search-medium")
        onNodeWithText("from:sender@example.com").performClick().performTextReplacement("is:read")
        onNodeWithText("is:read").performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 10_000) { vm.state.value.search?.read == true && !vm.state.value.searching }
        onNodeWithText("Unread").assertIsNotSelected().performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.search?.read == false && !vm.state.value.searching }
        onNodeWithText("Unread").assertIsSelected()
        onNodeWithText("is:read").assertDoesNotExist()
        onNodeWithContentDescription("Close search").performClick()
        onNodeWithText("Welcome to your cloud").assertIsDisplayed()
    }

    @Test fun expandedInboxAndEmptyState() = runDesktopComposeUiTest(width = 1280, height = 900) {
        val platform = UiPlatform()
        val vm = MailViewModel(platform)
        setContent { Box(Modifier.requiredSize(1280.dp, 900.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        onNodeWithText("Your addresses", ignoreCase = true).assertExists()
        onNodeWithContentDescription("Search all mail").assertIsDisplayed()
        onNodeWithText("A little space to focus").assertExists()
        screenshot("inbox-expanded")
        vm.setFolder("sent")
        onNodeWithText("You're all caught up").assertExists()
        screenshot("empty-expanded")
    }

    @Test fun loadingAndLargeFontsStayReachable() = runDesktopComposeUiTest(width = 320, height = 640) {
        val vm = MailViewModel(UiPlatform())
        setContent {
            DisposableEffect(vm) { onDispose { vm.dispose() } }
            CloudMailTheme("light", 1.5f) {
                Box(Modifier.requiredSize(320.dp, 640.dp)) { LoginScreen(AppState(loading = true), vm) }
            }
        }
        onNodeWithText("Signing in…").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        onNodeWithText("Server URL").performScrollTo().assertIsDisplayed()
        screenshot("login-compact-large-font-loading")
    }

    @Test fun authenticationErrorRemainsRecoverable() = runDesktopComposeUiTest(width = 420, height = 780) {
        val vm = MailViewModel(UiPlatform(loginFailure = true))
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "wrong-test-password")
        waitUntil(timeoutMillis = 10_000) { !vm.state.value.loading }
        onNodeWithText("Sign-in failed. Check your email and password.").performScrollTo().assertIsDisplayed()
        onNodeWithText("Password").assertExists()
        screenshot("login-error")
    }

    @Test fun offlineMailAndRetryUseTheRealViewModel() = runDesktopComposeUiTest(width = 420, height = 780) {
        val platform = UiPlatform()
        val vm = MailViewModel(platform)
        setContent { Box(Modifier.requiredSize(420.dp, 780.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        platform.failNetwork = true
        vm.refresh()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.offline && !vm.state.value.loading }
        onNodeWithText("Offline · Your saved mail is available. Changes will sync when connected.").assertExists()
        onNodeWithText("Welcome to your cloud").assertIsDisplayed()
        screenshot("inbox-offline")
        platform.failNetwork = false
        onAllNodesWithText("Retry").onFirst().performClick()
        waitUntil(timeoutMillis = 10_000) { !vm.state.value.offline && !vm.state.value.loading }
        assertFalse(vm.state.value.offline)
    }

    @Test fun settingsAndComposerSupportLargeType() = runDesktopComposeUiTest(width = 320, height = 640) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(320.dp, 640.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        vm.updateSettings("dark", 1.5f, false)
        onNodeWithContentDescription("Open navigation").performClick()
        onNodeWithText("Settings").performClick()
        onNodeWithText("Sign out").performScrollTo().assertIsDisplayed()
        screenshot("settings-compact-large-font")
        vm.compose()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer != null }
        waitUntilExactlyOneExists(hasText("Message"), timeoutMillis = 10_000)
        onNodeWithText("Message").performScrollTo().assertIsDisplayed()
        onNodeWithText("Save & close").assertIsDisplayed()
        onNodeWithText("Send").assertIsDisplayed()
        screenshot("composer-compact-dark-large-font")
    }

    @Test fun desktopKeyboardActionsWorkWithoutAnInputFocused() = runDesktopComposeUiTest(width = 1280, height = 900) {
        val vm = MailViewModel(UiPlatform())
        setContent { Box(Modifier.requiredSize(1280.dp, 900.dp)) { TestApp(vm) } }
        vm.login("https://fixture.example", "reader@example.com", "test-only-password")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.session != null && !vm.state.value.loading }
        onRoot().performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.K); keyUp(Key.CtrlLeft) }
        onNodeWithText("Search subject, people and message content").assertIsDisplayed()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Search subject, people and message content").assertDoesNotExist()
        onRoot().performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.N); keyUp(Key.CtrlLeft) }
        waitUntilExactlyOneExists(hasText("New message"), timeoutMillis = 10_000)
        onNodeWithText("New message").assertIsDisplayed()
        onNodeWithText("Save & close").performClick()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer == null }
    }

    @Test fun multipleAddressesCollapseByDefaultInNavigationAndSettings() =
        runDesktopComposeUiTest(width = 1280, height = 900) {
            val vm = MailViewModel(UiPlatform())
            val manyAccounts = (1..12).map { Account(it.toLong(), "alias$it@example.com", "Alias $it") }
            val state = mutableStateOf(
                AppState(
                    session = Session("fixture", 1, manyAccounts.first().email, 4_000_000_000),
                    accounts = manyAccounts,
                    messages = listOf(Message(1, 2, "sender@example.com", "Sender", "Multi-account mail", "Hello"))
                )
            )
            setContent {
                DisposableEffect(vm) { onDispose { vm.dispose() } }
                MailWorkspace(state.value, vm)
            }
            onNodeWithText("YOUR ADDRESSES").assertIsDisplayed()
            onNodeWithText("12").assertIsDisplayed()
            onNodeWithText("alias12@example.com").assertDoesNotExist()
            onNodeWithContentDescription("Expand addresses").assertIsDisplayed().performClick()
            onNodeWithText("Filter addresses").assertIsDisplayed().performTextInput("alias12")
            onNodeWithText("alias12@example.com").assertIsDisplayed().performClick()
            onNodeWithContentDescription("Expand addresses").assertIsDisplayed()
            onNodeWithText("Settings").performClick()
            onNodeWithContentDescription("Expand sending addresses").assertIsDisplayed().performClick()
            onNodeWithText("alias12@example.com").performScrollTo().assertIsDisplayed()
        }

    @Test fun detailHeaderExpandsAndKeepsReplyBarFixed() =
        runDesktopComposeUiTest(width = 420, height = 780) {
            val vm = MailViewModel(UiPlatform())
            val message = Message(
                10, 1, "sender@example.com", "Sender Name",
                "A very long subject line to check that the compact reader header stays tidy on mobile screens",
                text = (1..80).joinToString("\n") { "Paragraph line $it for checking scrolling." },
                to = listOf("reader@example.com", "team@example.com"),
                cc = listOf("copy@example.com"),
                receivedAt = "2026-10-13T10:00:00Z"
            )
            val state = AppState(
                session = Session("fixture", 1, "reader@example.com", 4_000_000_000),
                accounts = listOf(Account(1, "reader@example.com")),
                messages = listOf(message),
                selected = message
            )
            setContent {
                DisposableEffect(vm) { onDispose { vm.dispose() } }
                MailWorkspace(state, vm)
            }
            onNodeWithText("Reply").assertIsDisplayed()
            onNodeWithText("Forward").assertIsDisplayed()
            onNodeWithText("Cc: copy@example.com").assertDoesNotExist()
            onNodeWithContentDescription("Show details").assertIsDisplayed().performClick()
            onNodeWithText("Cc: copy@example.com").assertIsDisplayed()
            onNodeWithContentDescription("Hide details").assertIsDisplayed().performClick()
            onNodeWithText("Cc: copy@example.com").assertDoesNotExist()
        }

    private fun ComposeUiTest.screenshot(name: String) {
        val bitmap = onAllNodes(isRoot()).onLast().captureToImage().asSkiaBitmap()
        val encoded = Image.makeFromBitmap(bitmap).encodeToData() ?: error("Screenshot encoding failed")
        File("build/ui-screenshots").apply { mkdirs() }.resolve("$name.png").writeBytes(encoded.bytes)
    }
}

@Composable
private fun TestApp(vm: MailViewModel) {
    DisposableEffect(vm) { onDispose { vm.dispose() } }
    App(vm)
}

/** Deliberately isolated test account; no production mailbox or network is used. */
private class UiPlatform(private val loginFailure: Boolean = false) : PlatformServices {
    @Volatile var uncertain = false
    @Volatile var sendAttempts = 0
    @Volatile var failNetwork = false
    @Volatile var remoteRead = false
    private val values = mutableMapOf<String, String>()
    private val account = Account(1, "reader@example.com", "Reader")
    private val message = Message(1, 1, "sender@example.com", "Sender", "Welcome to your cloud", "A safe fixture message for local UI testing.", to = listOf(account.email), receivedAt = "2026-10-13 10:00:00")
    override val persistentSecureStorage = false
    override fun httpClient() = HttpClient(MockEngine { request ->
        if (failNetwork) throw java.io.IOException("Test-only network failure")
        if (request.url.encodedPath.endsWith("/attachments/78")) return@MockEngine respond("", HttpStatusCode.NotFound)
        if (loginFailure && request.url.encodedPath.endsWith("/login")) return@MockEngine respond("{\"code\":401,\"message\":\"Invalid credentials\",\"data\":null}", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
        val data = when {
            request.url.encodedPath.endsWith("/login") -> MailJson.encodeToString(Session("fixture-session", 1, account.email, 4_000_000_000))
            request.url.encodedPath.endsWith("/sync") -> MailJson.encodeToString(SyncPage(listOf(message.copy(read = remoteRead)), listOf(account), "fixture-cursor", false))
            request.url.encodedPath.endsWith("/messages/1") -> MailJson.encodeToString(message.copy(read = remoteRead))
            request.url.encodedPath.endsWith("/messages") -> MailJson.encodeToString(MessagePage(listOf(message.copy(read = remoteRead))))
            request.url.encodedPath.endsWith("/send") -> {
                sendAttempts++
                throw java.io.IOException("Simulated interrupted send")
            }
            request.url.encodedPath.endsWith("/send/release") -> {
                val body = MailJson.decodeFromString<Map<String, String>>((request.body as io.ktor.http.content.TextContent).text)
                MailJson.encodeToString(SendResult(body.getValue("operationId"), "failed"))
            }
            request.url.encodedPath.endsWith("/send/previous-send") -> MailJson.encodeToString(SendResult("previous-send", "sent"))
            request.url.encodedPath.contains("/send/") -> {
                if (!uncertain) return@MockEngine respond("", HttpStatusCode.NotFound)
                MailJson.encodeToString(SendResult(request.url.encodedPath.substringAfterLast('/'), "uncertain"))
            }
            request.url.encodedPath.endsWith("/actions") -> { remoteRead = true; MailJson.encodeToString(ActionResult("fixture-operation", message.copy(read = remoteRead))) }
            else -> "{}"
        }
        respond("{\"code\":200,\"message\":\"success\",\"data\":$data}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    })
    override fun databaseDriver() = memoryMailDriver()
    override fun secret(key: String) = values[key]
    override fun putSecret(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    override fun encrypt(bytes: ByteArray) = bytes
    override fun decrypt(bytes: ByteArray) = bytes
    override fun randomId() = UUID.randomUUID().toString()
    override suspend fun pickAttachments() = emptyList<OutgoingAttachment>()
    override suspend fun saveAttachment(name: String, mimeType: String, bytes: ByteArray, action: String) = Unit
}
