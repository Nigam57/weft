package dev.weft.demo

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.weft.demo.ui.BoardApp
import dev.weft.testing.FakeServer
import dev.weft.testing.FakeTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Drives the real board UI with real input events: keys typed into the notes box and a finger
 * dragging a card by its handle. Two clients share an in-process server, so each test also
 * checks that what the UI did arrives on the other device.
 */
@OptIn(ExperimentalTestApi::class)
class BoardUiTest {
    private val welcome = "card-welcome"

    private class Session(val scope: CoroutineScope, val here: DemoClient, val there: DemoClient)

    private fun session(): Session {
        val server = FakeServer()
        val settings = ServerSettings("in-process")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val here = DemoClient.inMemory("Here", settings, transport = FakeTransport(server))
        val there = DemoClient.inMemory("There", settings, transport = FakeTransport(server))
        here.start(scope); there.start(scope)
        return Session(scope, here, there)
    }

    private fun card(client: DemoClient, id: String): Card? = runBlocking { client.repository.cards.first().firstOrNull { it.id == id } }

    private fun ComposeUiTest.show(client: DemoClient) {
        setContent { Box(Modifier.size(1400.dp, 900.dp)) { BoardApp(client, dark = false) } }
        waitUntil(timeoutMillis = 10_000) { card(client, welcome) != null }
        waitForIdle()
    }

    private fun ComposeUiTest.eventually(what: String, check: () -> Boolean) {
        try { waitUntil(timeoutMillis = 15_000) { check() } } catch (e: Throwable) { throw AssertionError("Timed out waiting for: $what", e) }
    }

    @Test
    fun typingInTheNotesBoxSavesEveryKeystrokeAndSyncs() = runComposeUiTest {
        val session = session()
        try {
            show(session.here)
            onNodeWithText("Drag me to another list").performClick()
            val notes = onNodeWithText("Notes (merged as you type)")
            notes.assertTextContains("Notes are collaborative text.")

            // The cursor starts at the beginning of the box; type a sentence one key at a time.
            val typed = "Typed by hand. "
            for (char in typed) notes.performTextInput(char.toString())
            val expected = typed + "Notes are collaborative text."
            eventually("the notes are saved") { card(session.here, welcome)?.notes == expected }
            eventually("the other device shows them") { card(session.there, welcome)?.notes == expected }
            notes.assertTextContains(expected)

            // Fifteen keystrokes became ops as they were typed; in total far fewer than fifteen went up.
            eventually("everything is uploaded") { runBlocking { session.here.store.pendingCount.first() } == 0 }
            val inserted = runBlocking { session.there.store.cursor() }
            assertTrue(inserted in 1..typed.length, "ops on the server: $inserted")

            // The other device edits the end of the same notes while this box is open.
            runBlocking { session.there.repository.setNotes(welcome, "$expected Added elsewhere.") }
            eventually("the open box shows the remote edit") {
                onNodeWithText("Notes (merged as you type)").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text ==
                    "$expected Added elsewhere."
            }
            // And typing carries on from where the cursor was, without undoing the remote edit.
            notes.performTextInput("!")
            eventually("both edits survive") { card(session.there, welcome)?.notes == "Typed by hand. !Notes are collaborative text. Added elsewhere." }
        } finally {
            session.scope.cancel()
        }
    }

    @Test
    fun draggingACardByItsHandleMovesItToAnotherListAndSyncs() = runComposeUiTest {
        val session = session()
        try {
            show(session.here)
            assertEquals("list-todo", card(session.here, welcome)?.listId)
            val target = onNodeWithText("Open the inspector to watch ops merge").fetchSemanticsNode().boundsInRoot
            // The first handle on the board belongs to the first card of the first list.
            val handle = onAllNodesWithContentDescription("Drag to move")[0]
            val from = handle.fetchSemanticsNode().boundsInRoot.center
            // Drop it above the card that is already in "Doing".
            val to = Offset(target.center.x, target.top - 30f)
            handle.performTouchInput {
                down(center)
                val steps = 12
                for (i in 1..steps) moveBy((to - from) / steps.toFloat(), delayMillis = 16)
                up()
            }
            eventually("the card is in the other list") { card(session.here, welcome)?.listId == "list-doing" }
            val doing = runBlocking { session.here.repository.cards.first().filter { it.listId == "list-doing" }.map { it.id } }
            assertEquals(listOf(welcome, "card-inspect"), doing, "dropped above the card that was there")
            eventually("the other device sees the move") { card(session.there, welcome)?.listId == "list-doing" }

        } finally {
            session.scope.cancel()
        }
    }

    @Test
    fun votingThroughTheUiReachesTheOtherDevice() = runComposeUiTest {
        val session = session()
        try {
            show(session.here)
            onAllNodesWithContentDescription("Vote up")[0].performClick()
            onAllNodesWithContentDescription("Vote up")[0].performClick()
            onAllNodesWithContentDescription("Vote down")[0].performClick()
            eventually("votes add up on the other device") { card(session.there, welcome)?.votes == 1L }
        } finally {
            session.scope.cancel()
        }
    }

}
