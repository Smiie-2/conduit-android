package app.conduit.android.ui

import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.Resumed
import app.conduit.android.net.AuthMode
import app.conduit.android.net.RpcError
import app.conduit.android.proto.StreamEvent
import app.conduit.android.proto.Subagent
import app.conduit.android.proto.SubagentLine
import app.conduit.android.proto.SubagentStatus.Completed
import app.conduit.android.proto.SubagentStatus.Interrupted
import app.conduit.android.proto.SubagentStatus.Queued
import app.conduit.android.proto.SubagentStatus.Running
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A chat's delegate agents through its view model. */
@OptIn(ExperimentalCoroutinesApi::class)
class SubagentsViewModelTest {

    private val live = "live-s1"
    private val conn = FakeConnection()

    @Before fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        HeldSends.clear()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun running(id: String = "a1", session: String = live) = Subagent(id, goal = "Audit", sessionId = session)
    private val ChatViewModel.agents get() = subagents.agents.value
    private fun ChatViewModel.card(id: String = "a1") = subagents.cards.value[id] ?: Subagents.Card()

    private fun TestScope.emit(agent: Subagent, session: String = agent.sessionId) {
        assertTrue(conn.events.tryEmit(StreamEvent.SubagentUpdate(session, agent.copy(sessionId = session))))
        advanceUntilIdle()
    }

    private fun TestScope.openChat(stored: String = "s1") = ChatViewModel.forStored(conn, stored).also { advanceUntilIdle() }

    @Test
    fun `only this chat's agents appear, and another chat starts with none`() = runTest {
        val vm = openChat()
        emit(running("theirs", "another"))
        emit(running("nobody", ""))
        assertTrue(vm.agents.isEmpty())
        emit(running())
        assertEquals(listOf("a1"), vm.agents.map { it.id })
        assertTrue(openChat("s2").agents.isEmpty())
    }

    @Test
    fun `resume and reconnect read the roster, and an older Hermes keeps the cards`() = runTest {
        conn.subagentList = { listOf(running(session = it)) }
        val vm = openChat()
        assertEquals(listOf(live), conn.subagentLists)
        assertEquals(listOf("a1"), vm.agents.map { it.id })

        conn.subagentList = { throw RpcError(-32601, "unknown method: subagent.list", null) }
        conn.reconnected.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf("a1"), vm.agents.map { it.id })
    }

    @Test
    fun `steer reaches a running agent Hermes named, and no other`() = runTest {
        val vm = openChat()
        emit(running())
        emit(running("slot").copy(hasGatewayId = false))
        emit(running("done").copy(status = Completed))
        for (id in listOf("slot", "done", "unknown")) {
            vm.subagents.steer(id, "go")
            vm.subagents.stop(id)
        }
        vm.subagents.steer("a1", "   ")
        advanceUntilIdle()
        assertTrue(conn.subagentSteers.isEmpty() && conn.subagentStops.isEmpty())

        vm.subagents.steer("a1", " look at tests ")
        advanceUntilIdle()
        assertEquals(listOf(Triple(live, "a1", "look at tests")), conn.subagentSteers)
        assertEquals("Sent. The agent reads it at its next step.", vm.card().note)
        assertFalse(vm.card().failed)
    }

    @Test
    fun `a rejected steer ends the card`() = runTest {
        val vm = openChat()
        emit(running())
        conn.subagentSteer = { false }
        vm.subagents.steer("a1", "go")
        advanceUntilIdle()
        assertEquals(Completed, vm.agents.single().status)
        assertEquals("This agent has already finished.", vm.card().note)
    }

    @Test
    fun `after the live id changed, a refused steer keeps a card the roster still lists`() = runTest {
        val vm = openChat()
        emit(running())
        // The chat resumes under a new live id, and the roster read on resume fails.
        conn.subagentList = { error("busy") }
        conn.resumeHandler = { stored, _ -> Resumed(ChatIds(live = "live-2", stored = stored), emptyList(), false) }
        conn.reconnected.emit(Unit)
        advanceUntilIdle()
        conn.subagentSteer = { false }
        conn.subagentList = { listOf(running(session = it)) }
        vm.subagents.steer("a1", "go")
        advanceUntilIdle()
        assertEquals(Running, vm.agents.single().status)
        assertEquals("the next try goes to the live runtime", "live-2", vm.agents.single().sessionId)
        assertEquals("Couldn't reach this agent.", vm.card().note)
        assertEquals("go", vm.card().draft)
    }

    @Test
    fun `stop shows Interrupted at once, and a late complete does not override it`() = runTest {
        val vm = openChat()
        emit(running())
        vm.subagents.stop("a1")
        advanceUntilIdle()
        assertEquals(listOf(live to "a1"), conn.subagentStops)
        assertEquals(Interrupted, vm.agents.single().status)
        emit(running().copy(status = Completed))
        assertEquals(Interrupted, vm.agents.single().status)
    }

    @Test
    fun `an agent Hermes no longer has is finished, and a failure keeps the card and the text`() = runTest {
        val vm = openChat()
        emit(running())
        conn.subagentSteer = { throw RpcError(-32601, "unknown method", null) }
        conn.subagentStop = { throw RpcError(4001, "session not found", null) }
        vm.subagents.steer("a1", "go")
        advanceUntilIdle()
        assertEquals(Subagents.Card(note = "Couldn't reach this agent.", failed = true, draft = "go"), vm.card())
        vm.subagents.stop("a1")
        advanceUntilIdle()
        assertEquals(Running, vm.agents.single().status)

        conn.subagentStop = { false }
        vm.subagents.stop("a1")
        advanceUntilIdle()
        assertEquals(Completed, vm.agents.single().status)
        assertEquals("This agent has already finished.", vm.card().note)
    }

    @Test
    fun `a refused Stop or Steer keeps an agent the roster still lists`() = runTest {
        val vm = openChat()
        emit(running())
        conn.subagentList = { listOf(running(session = it)) }
        conn.subagentStop = { false }
        conn.subagentSteer = { false }
        vm.subagents.stop("a1")
        advanceUntilIdle()
        assertEquals(Running, vm.agents.single().status)
        assertEquals("Couldn't reach this agent.", vm.card().note)
        vm.subagents.steer("a1", "go")
        advanceUntilIdle()
        assertEquals(Running, vm.agents.single().status)
        assertEquals("go", vm.card().draft)
    }

    @Test
    fun `a missed start becomes Running from the roster`() = runTest {
        val vm = openChat()
        emit(running().copy(status = Queued))
        conn.subagentList = { listOf(running(session = it)) }
        vm.subagents.refresh()
        assertEquals(Running, vm.agents.single().status)
    }

    @Test
    fun `a card from two runtimes back ends once the roster omits it`() = runTest {
        // An id two resumes old reaches no runtime; only the chat's own answers.
        conn.subagentList = { if (it == "live-c") emptyList() else error("dead runtime") }
        val controls = Subagents(conn, this, { "live-c" }, { 31_000 })
        controls.apply(running(session = "live-a"))
        controls.refresh()
        assertEquals(Completed, controls.agents.value.single().status)
    }

    @Test
    fun `an unlisted card stays through 29 s without news and ends after 31`() = runTest {
        var clock = 29_000L
        val controls = Subagents(conn, this, { live }, { clock })
        controls.apply(running())
        controls.refresh()
        assertEquals(Running, controls.agents.value.single().status)
        clock = 31_000
        controls.refresh()
        assertEquals(Completed, controls.agents.value.single().status)
    }

    @Test
    fun `nothing is asked of another dashboard the app switched to`() = runTest {
        conn.saved = Credentials("https://one.example", AuthMode.Token("a"))
        val vm = openChat()
        emit(running())
        conn.subagentLists.clear()
        conn.saved = Credentials("https://two.example", AuthMode.Token("b"))
        vm.subagents.refresh()
        vm.subagents.steer("a1", "go")
        vm.subagents.stop("a1")
        assertEquals(null, vm.subagents.tail("a1"))
        advanceUntilIdle()
        assertEquals(emptyList<String>(), conn.subagentLists)
        assertTrue(conn.subagentSteers.isEmpty() && conn.subagentStops.isEmpty() && conn.subagentTails.isEmpty())
    }

    @Test
    fun `the chat is not busy once its turn ends, while its agents still run`() = runTest {
        val vm = openChat()
        conn.events.emit(StreamEvent.MessageStart(live))
        emit(running())
        conn.events.emit(StreamEvent.MessageComplete(live, "done", "complete"))
        advanceUntilIdle()
        assertFalse(vm.state.value.busy)
        assertEquals(Running, vm.agents.single().status)
    }

    @Test
    fun `live output asks only for an agent Hermes named`() = runTest {
        val vm = openChat()
        emit(running().copy(lines = listOf(SubagentLine("x"))))
        emit(running("slot").copy(hasGatewayId = false))
        assertEquals(null, vm.subagents.tail("slot"))
        assertEquals("", vm.subagents.tail("a1")?.text)
        assertEquals(listOf(live to "a1"), conn.subagentTails)
    }
}
