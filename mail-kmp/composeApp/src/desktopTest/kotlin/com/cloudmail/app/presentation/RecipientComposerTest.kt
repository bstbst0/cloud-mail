@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.cloudmail.app.presentation

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import com.cloudmail.app.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class RecipientComposerTest {
    private val personal = Account(1, "me@example.test")
    private val work = Account(2, "work@example.test")
    private val messages = listOf(
        Message(
            2, 1, "alice@example.test", "Alice Baker",
            to = listOf(personal.email, "alex@example.test"),
            cc = listOf("copy@example.test", "allegra+support@example.test", "alistair@example.test"),
            bcc = listOf("al-hidden@example.test"),
            receivedAt = "2026-01-02T00:00:00Z",
        ),
        Message(1, 2, "alan@example.test", "Alan Woods"),
        Message(3, 1, "allegra+support@example.test", "Allegra Support"),
        Message(4, 1, "alex@example.test", "Alex Daniels"),
        Message(5, 1, "alistair@example.test", "Alistair Chen"),
        Message(6, 1, "ann@example.test", "Ann"),
        Message(7, 1, "joann@example.test", "Joann"),
    )
    private var accounts = listOf(personal, work)
    private var offline = false
    private val engine = testEngine { request ->
        if (offline) return@testEngine respond("""{"code":0,"message":"Fixture offline"}""")
        val data = when (request.url.encodedPath.substringAfterLast('/')) {
            "login" -> MailJson.encodeToString(Session("fixture", 1, personal.email, 4_000_000_000))
            "sync" -> MailJson.encodeToString(SyncPage(messages, accounts, "cursor", false))
            else -> error("Unexpected request")
        }
        respond("""{"code":200,"data":$data}""")
    }

    private fun ComposeUiTest.openComposer(): MailViewModel {
        val vm = MailViewModel(TestPlatform(HttpClient(engine)))
        setContent {
            DisposableEffect(vm) { onDispose { vm.dispose() } }
            App(vm)
        }
        vm.login("https://fixture.example", personal.email, "fixture")
        waitUntil(timeoutMillis = 10_000) { vm.state.value.messages.size == messages.size && !vm.state.value.loading }
        vm.compose()
        waitUntil(timeoutMillis = 10_000) { vm.state.value.composer != null }
        return vm
    }

    private fun suggestion(address: String) = hasText(address) and hasAnyAncestor(isPopup())

    @Test fun offlineTouchCompletionPreservesAllFieldsAndExcludesDuplicates() =
        runDesktopComposeUiTest(width = 420, height = 780) {
            val vm = openComposer()
            offline = true
            vm.refresh()
            waitUntil(timeoutMillis = 10_000) { vm.state.value.offline && !vm.state.value.loading }
            val requests = engine.requestHistory.size
            onNodeWithText("To").performClick().performTextInput("first@example.test; al")
            waitUntilExactlyOneExists(suggestion("alice@example.test"), 5_000)
            onNode(suggestion("al-hidden@example.test")).assertDoesNotExist()
            onNode(suggestion("alan@example.test")).assertDoesNotExist()
            screenshot("recipient-suggestions")
            onNode(suggestion("alice@example.test")).assertIsDisplayed().performTouchInput { click() }
            onNodeWithText("Cc/Bcc").performClick()
            onNodeWithText("Cc").performClick().performTextInput("al")
            onNode(suggestion("alice@example.test")).assertDoesNotExist()
            onNode(suggestion("alex@example.test")).assertIsDisplayed().performTouchInput { click() }
            onNodeWithText("Bcc").performScrollTo().performClick().performTextInput("cop")
            onNode(suggestion("copy@example.test")).assertIsDisplayed().performTouchInput { click() }
            onNodeWithText("Send").assertIsNotEnabled()
            onNodeWithText("Save & close").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.state.value.composer == null }
            val saved = vm.state.value.drafts.single()
            assertEquals("first@example.test; alice@example.test", saved.to)
            assertEquals("alex@example.test", saved.cc)
            assertEquals("copy@example.test", saved.bcc)
            assertEquals(requests, engine.requestHistory.size)
        }

    @Test fun enterNeverReplacesAnAddressWithoutAnExplicitSelection() =
        runDesktopComposeUiTest(width = 960, height = 720) {
            val vm = openComposer()
            val field = onNodeWithText("To")
            field.performClick().performTextInput("ann@example.test")
            val other = suggestion("joann@example.test")
            waitUntilExactlyOneExists(other, 5000)
            onNode(other).assertIsNotSelected()
            field.performKeyInput { pressKey(Key.Enter) }
            onNode(other).assertDoesNotExist()
            assertEquals("ann@example.test", vm.state.value.drafts.single().to)
        }

    @Test fun keyboardSelectionEditsTheCaretTokenAndEscapeDismissesOnlySuggestions() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            val vm = openComposer()
            val field = onNodeWithText("To")
            val text = "first@example.test, al ; last@example.test"
            field.performClick().performTextInput(text)
            field.performTextInputSelection(TextRange(text.indexOf("al") + 2))
            waitUntilExactlyOneExists(suggestion("alice@example.test"), 5_000)
            field.performKeyInput { pressKey(Key.DirectionDown) }
            onNode(suggestion("alice@example.test")).assertIsSelected()
            field.performKeyInput { pressKey(Key.DirectionDown) }
            onNode(suggestion("alex@example.test")).assertIsSelected()
            field.performKeyInput { pressKey(Key.Enter) }
            field.assertIsFocused()
            assertEquals("first@example.test, alex@example.test ; last@example.test", vm.state.value.composer?.to)
            field.performTextInput("; bak")
            onNode(suggestion("alice@example.test")).assertIsDisplayed()
            field.performKeyInput { pressKey(Key.Escape) }
            onNode(suggestion("alice@example.test")).assertDoesNotExist()
            field.assertIsFocused()
            assertEquals("first@example.test, alex@example.test; bak ; last@example.test", vm.state.value.composer?.to)
        }

    @Test fun changingOrRevokingTheFromAccountInvalidatesTheOpenMenu() =
        runDesktopComposeUiTest(width = 420, height = 780) {
            val vm = openComposer()
            val to = onNodeWithText("To")
            to.performClick().performTextInput("al")
            waitUntilExactlyOneExists(suggestion("alice@example.test"), 5_000)
            onNodeWithText("From: ${personal.email}").performClick()
            onNode(hasText(work.email) and hasAnyAncestor(isPopup())).performClick()
            to.performClick()
            waitUntilExactlyOneExists(suggestion("alan@example.test"), 5_000)
            onNode(suggestion("alice@example.test")).assertDoesNotExist()
            assertEquals("al", vm.state.value.composer?.to)
            accounts = listOf(personal)
            vm.refresh()
            waitUntil(timeoutMillis = 10_000) { vm.state.value.accounts == accounts && !vm.state.value.loading }
            onNode(suggestion("alan@example.test")).assertDoesNotExist()
            onNode(suggestion("alice@example.test")).assertDoesNotExist()
        }

    @Test fun largeTypeKeepsTheHighlightedAddressInViewOnNarrowScreens() =
        runDesktopComposeUiTest(width = 320, height = 640) {
            val vm = openComposer()
            vm.updateSettings("dark", 1.5f, false)
            val to = onNodeWithText("To")
            to.performScrollTo().performClick().performTextInput("al")
            waitUntilExactlyOneExists(suggestion("alice@example.test"), 5_000)
            onNode(suggestion("alice@example.test")).assertIsDisplayed()
            to.performKeyInput { pressKey(Key.DirectionUp) }
            val selected = onNode(suggestion("alistair@example.test")).assertIsSelected().assertIsDisplayed()
            val item = selected.fetchSemanticsNode()
            assertEquals(item.size.height.toFloat(), item.boundsInRoot.height, 1f)
            screenshot("recipient-suggestions-dark-large-font")
            to.performKeyInput { pressKey(Key.Enter) }
            to.assertIsFocused()
            assertEquals("alistair@example.test", vm.state.value.composer?.to)
        }

    private fun ComposeUiTest.screenshot(name: String) {
        val bitmap = onAllNodes(isRoot()).onLast().captureToImage().asSkiaBitmap()
        val bytes = Image.makeFromBitmap(bitmap).encodeToData()!!.bytes
        File("build/ui-screenshots").apply { mkdirs() }.resolve("$name.png").writeBytes(bytes)
    }
}
