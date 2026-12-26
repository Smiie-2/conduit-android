package app.conduit.android.ui

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ComposerAction
import app.conduit.android.proto.Subagent
import app.conduit.android.proto.SubagentLine
import app.conduit.android.proto.SubagentStatus
import app.conduit.android.proto.SubagentTail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
// 320 dp wide: at 360 or more, Material's dialog with a text field never goes idle under Robolectric.
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp")
class SubagentSheetUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val conn = FakeConnection()
    private val controls = Subagents(conn, CoroutineScope(Dispatchers.Main), { "s1" })
    private var open by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var visible by mutableStateOf(true)

    @Before @After fun resetStrings() { AppStrings.resolver = null }

    private fun running(id: String = "a1") = Subagent(id, goal = "Audit the tests", sessionId = "s1")

    private fun show(vararg agents: Subagent, sheet: Boolean = true) {
        agents.forEach(controls::apply)
        open = sheet
        composeRule.setContent { ConduitTheme { SubagentDock(controls, busy, visible, open, { open = it }) } }
    }

    private fun node(text: String) = composeRule.onNodeWithText(text)
    private fun tap(text: String) = node(text).performClick()
    private fun openMenu() = composeRule.onNodeWithContentDescription("Agent actions").performClick()

    @Test
    fun `the waiting line shows once the turn ended and opens the sheet`() {
        conn.subagentList = { listOf(running()) }
        busy = true
        show(running(), sheet = false)
        node("Waiting for 1 background agents").assertDoesNotExist()
        busy = false
        node("Will resume when that work finishes").assertExists()
        tap("Waiting for 1 background agents")
        node("Delegate agents").assertExists()
        node("1 working now").assertExists()
        node("Audit the tests").assertExists()
    }

    @Test
    fun `an empty sheet says so`() {
        show()
        node("No delegate agents").assertExists()
        node("Latest delegation activity").assertExists()
    }

    @Test
    fun `only a running agent Hermes named has actions`() {
        show(
            running("q").copy(status = SubagentStatus.Queued, goal = "queued one"),
            running("f").copy(status = SubagentStatus.Completed),
            running("slot").copy(hasGatewayId = false),
        )
        node("queued one").assertExists()
        composeRule.onNodeWithContentDescription("Agent actions").assertDoesNotExist()
    }

    @Test
    fun `steer can't send a blank and keeps what failed`() {
        conn.subagentList = { listOf(running()) }
        conn.subagentSteer = { error("offline") }
        show(running())
        openMenu()
        tap("Steer…")
        node("The agent reads this at its next step.").assertExists()
        node("Send").assertIsNotEnabled()
        composeRule.onNode(hasSetTextAction()).performTextInput("look at tests")
        tap("Send")
        node("Couldn't reach this agent.").assertExists()
        openMenu()
        tap("Steer…")
        composeRule.onNode(hasSetTextAction()).assertTextContains("look at tests")
    }

    @Test
    fun `typed steer text survives the agent ending`() {
        conn.subagentList = { listOf(running()) }
        show(running())
        openMenu()
        tap("Steer…")
        composeRule.onNode(hasSetTextAction()).performTextInput("look at tests")
        composeRule.runOnUiThread { controls.apply(running().copy(status = SubagentStatus.Completed)) }
        composeRule.onNode(hasSetTextAction()).assertTextContains("look at tests")
        tap("Send")
        node("This agent has already finished.").assertExists()
        assertTrue(conn.subagentSteers.isEmpty())
    }

    @Test
    fun `system Back leaves live output, not the sheet`() {
        conn.subagentList = { listOf(running()) }
        conn.subagentOutput = { SubagentTail(true, "compiling") }
        show(running())
        openMenu()
        tap("Live output")
        // Also waits for the view to be there: runOnUiThread alone would press Back on the list.
        node("compiling").assertExists()
        composeRule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        node("compiling").assertDoesNotExist()
        node("Delegate agents").assertExists()
    }

    @Test
    fun `the composer's count button shows at rest and while typing, and opens`() {
        var text by mutableStateOf("")
        var count by mutableStateOf(0)
        var opened = 0
        composeRule.setContent {
            ConduitTheme {
                Composer(
                    text = text, placeholder = "Message", replyReference = null, action = ComposerAction.Send,
                    onTextChange = {}, onSend = {}, onStop = {}, onSubmitMode = {}, onRemoveReply = {},
                    agentCount = count, onOpenAgents = { opened++ },
                )
            }
        }
        val button = composeRule.onNodeWithContentDescription("Delegate agents, 2 active")
        button.assertDoesNotExist()
        count = 2
        button.performClick()
        text = "a draft"
        button.performClick()
        assertEquals(2, opened)
    }

    @Test
    fun `stop asks first`() {
        conn.subagentList = { listOf(running()) }
        show(running())
        openMenu()
        tap("Stop agent")
        node("Stop this agent?").assertExists()
        node("The agent stops where it is. The chat carries on without its result.").assertExists()
        assertTrue(conn.subagentStops.isEmpty())
        tap("Cancel")
        assertTrue(conn.subagentStops.isEmpty())
        openMenu()
        tap("Stop agent")
        tap("Stop agent")
        composeRule.waitForIdle()
        assertEquals(listOf("s1" to "a1"), conn.subagentStops)
    }

    @Test
    fun `live output shows the tail as text`() {
        conn.subagentList = { listOf(running()) }
        conn.subagentOutput = { SubagentTail(true, "compiling", truncated = true) }
        show(running())
        openMenu()
        tap("Live output")
        node("compiling").assertExists()
        node("Showing the latest output only.").assertExists()
        tap("Done")
        node("compiling").assertDoesNotExist()
    }

    @Test
    fun `live output says when there is none yet or it couldn't be read`() {
        conn.subagentList = { listOf(running()) }
        show(running())
        openMenu()
        tap("Live output")
        node("No output yet").assertExists()
        conn.subagentOutput = { error("offline") }
        composeRule.mainClock.advanceTimeBy(2_100)
        node("Couldn't load output").assertExists()
        node("Hermes didn't send this agent's output.").assertExists()
    }

    @Test
    fun `an empty tail shows the card's lines`() {
        conn.subagentList = { listOf(running()) }
        show(running().copy(lines = listOf(SubagentLine("read three files"))))
        openMenu()
        tap("Live output")
        node("Hermes didn't send this agent's full output, so this is its recent activity.").assertExists()
    }

    @Test
    fun `the roster is read every 15 s only while on screen and busy or waiting`() {
        composeRule.mainClock.autoAdvance = false
        visible = false
        busy = true
        show(sheet = false)
        fun after(ms: Long): Int {
            composeRule.mainClock.advanceTimeBy(ms)
            composeRule.waitForIdle()
            return conn.subagentLists.size
        }
        // With the clock paused, a change made here reaches the composition only once it is published.
        fun change(state: () -> Unit) = composeRule.runOnUiThread { state(); Snapshot.sendApplyNotifications() }
        assertEquals("off screen", 0, after(40_000))
        change { visible = true }
        assertEquals(1, after(100))
        assertEquals(2, after(15_000))
        change { busy = false }
        assertEquals("the turn edge", 3, after(100))
        assertEquals("idle, nothing to wait for", 3, after(40_000))
    }
}
