package app.conduit.android.proto

import app.conduit.android.proto.SubagentStatus.Completed
import app.conduit.android.proto.SubagentStatus.Failed
import app.conduit.android.proto.SubagentStatus.Interrupted
import app.conduit.android.proto.SubagentStatus.Queued
import app.conduit.android.proto.SubagentStatus.Running
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `subagent.*` events and `subagent.list` rows as delegate agent cards (iOS `DelegateAgentActivity`). */
class SubagentTest {

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun agent(type: String, payload: String, session: String = "s1"): Subagent =
        (Parse.event(json("""{"type":"subagent.$type","session_id":"$session","payload":$payload}""")) as StreamEvent.SubagentUpdate).agent

    private fun cards(vararg updates: Subagent) = updates.fold(emptyList<Subagent>()) { all, next -> all.upsert(next) }

    @Test
    fun `a spawn, its progress and its end make one card`() {
        val card = cards(
            agent("spawn_requested", """{"subagent_id":"a1","goal":"Audit","task_index":0,"task_count":1,"model":"opus"}"""),
            agent("start", """{"subagent_id":"a1","goal":"Audit","task_index":0}"""),
            agent("tool", """{"subagent_id":"a1","goal":"","tool_name":"terminal","text":"ls"}"""),
            agent("thinking", """{"subagent_id":"a1","goal":""}"""),
            agent("progress", """{"subagent_id":"a1","goal":"","text":"halfway"}"""),
        ).single()
        assertEquals("a1", card.id)
        assertEquals("Audit", card.goal)
        assertEquals("opus", card.model)
        assertEquals(Running, card.status)
        assertEquals("terminal", card.tool)
        assertEquals("s1", card.sessionId)
        assertTrue(card.hasGatewayId)
        assertEquals(listOf(SubagentLine("ls", tool = true), SubagentLine("halfway")), card.lines)

        val done = card.merged(agent("complete", """{"subagent_id":"a1","goal":"","status":"completed","summary":"All fine","duration_seconds":12.4}"""))
        assertEquals(Completed, done.status)
        assertEquals("All fine", done.summary)
        assertNull("a finished agent is in no tool", done.tool)
        assertEquals(12L, done.elapsed(Long.MAX_VALUE))
    }

    @Test
    fun `failed, error and timeout all read as failed, and interrupted as itself`() {
        for (status in listOf("failed", "error", "timeout")) {
            val card = agent("complete", """{"subagent_id":"a1","goal":"g","status":"$status","text":"boom"}""")
            assertEquals(status, Failed, card.status)
            assertTrue(card.lines.single().error)
        }
        assertEquals(Interrupted, agent("complete", """{"subagent_id":"a1","goal":"g","status":"interrupted"}""").status)
        assertEquals("an end with no status", Completed, agent("complete", """{"subagent_id":"a1","goal":"g"}""").status)
        assertEquals(Queued, agent("spawn_requested", """{"subagent_id":"a1","goal":"g"}""").status)
    }

    @Test
    fun `without a subagent id the card gets a key of its own and is not Hermes'`() {
        fun key(payload: String) = agent("progress", payload).also { assertFalse(payload, it.hasGatewayId) }.id
        assertEquals("x", key("""{"id":"x","goal":"g"}"""))
        assertEquals("y", key("""{"agent_id":"y","goal":"g"}"""))
        assertEquals("s1/d7#2", key("""{"delegation_id":"d7","task_index":2,"goal":"g"}"""))
        assertEquals("s1/#1:Audit", key("""{"subagent_id":"","task_index":1,"goal":"Audit"}"""))
    }

    @Test
    fun `the first end wins, a late queued is ignored and twenty lines stay`() {
        val running = agent("start", """{"subagent_id":"a1","goal":"g"}""")
        val queued = agent("spawn_requested", """{"subagent_id":"a1","goal":""}""")
        assertEquals(Running, running.merged(queued).status)

        val failed = running.merged(agent("complete", """{"subagent_id":"a1","goal":"","status":"failed"}"""))
        assertEquals(Failed, failed.merged(agent("progress", """{"subagent_id":"a1","goal":""}""")).status)
        assertEquals(Failed, failed.merged(agent("complete", """{"subagent_id":"a1","goal":"","status":"completed"}""")).status)

        val many = (1..25).fold(running) { card, n -> card.merged(agent("progress", """{"subagent_id":"a1","goal":"","text":"$n"}""")) }
        assertEquals((6..25).map { "$it" }, many.lines.map { it.text })
    }

    @Test
    fun `roster rows add missing cards and move known ones to the live session`() {
        val roster = subagentRoster(
            json("""{"subagents":[
                {"subagent_id":"a1","goal":"Audit","status":"running","last_tool":"grep","model":"","started_at":100.0},
                {"subagent_id":"a2","goal":"Docs","status":"pending"}],"delegations":[]}"""),
            "s2",
        )
        assertEquals(listOf(Running, Queued), roster.map { it.status })
        assertEquals("grep", roster[0].tool)
        assertNull(roster[0].model)
        assertEquals(100_000L, roster[0].startedAt)
        assertTrue(roster.all { it.hasGatewayId && it.sessionId == "s2" })

        val known = agent("start", """{"subagent_id":"a1","goal":"Audit"}""")
        val adopted = listOf(known).adopting(roster)
        assertEquals(listOf("a1" to "s2", "a2" to "s2"), adopted.map { it.id to it.sessionId })
        assertEquals("Hermes' own start outranks the event's", 100_000L, adopted[0].startedAt)
        assertEquals("an old runtime's answer moves nothing", "s1", listOf(known).adopting(roster, moving = false)[0].sessionId)
    }

    @Test
    fun `a roster row without an id voids the whole list`() {
        val result = json("""{"subagents":[{"subagent_id":"a1"},{"goal":"who?"}]}""")
        assertThrows(IllegalStateException::class.java) { subagentRoster(result, "s1") }
        assertThrows(IllegalStateException::class.java) { subagentRoster(json("{}"), "s1") }
    }

    @Test
    fun `a running card leaves thirty seconds after its last news once unlisted`() {
        val running = Subagent("a1", sessionId = "s1", updatedAt = 1_000, startedAt = 500)
        fun end(card: Subagent, listed: Set<String> = emptySet(), cutoff: Long = 2_000) =
            listOf(card).reconciled("s1", listed, cutoff).single()

        val ended = end(running)
        assertEquals(Completed, ended.status)
        assertNull("how long it ran isn't known", ended.elapsed(9_000))
        assertEquals("recent news", running, end(running, cutoff = 900))
        assertEquals("still listed", running, end(running, listed = setOf("a1")))
        for (kept in listOf(running.copy(status = Queued), running.copy(hasGatewayId = false), running.copy(sessionId = "other"))) {
            assertEquals(kept, end(kept))
        }
    }

    @Test
    fun `elapsed time ticks while running and stays once ended`() {
        val running = Subagent("a1", startedAt = 1_000)
        assertEquals(4L, running.elapsed(5_000))
        assertEquals("a start by Hermes' clock never reads negative", 0L, running.elapsed(0))
        assertNull(running.copy(startedAt = null).elapsed(5_000))
        val ended = running.merged(Subagent("a1", status = Completed, updatedAt = 8_000))
        assertEquals(7L, ended.elapsed(99_000))
    }
}
