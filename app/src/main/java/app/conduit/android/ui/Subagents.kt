package app.conduit.android.ui

import app.conduit.android.data.tr
import app.conduit.android.proto.Subagent
import app.conduit.android.proto.SubagentStatus
import app.conduit.android.proto.SubagentTail
import app.conduit.android.proto.adopting
import app.conduit.android.proto.reconciled
import app.conduit.android.proto.upsert
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One chat's delegate agents (iOS `AppState+DelegateAgents`): the cards its events and Hermes'
 * roster make, and Steer, Stop and live output for them. [chat] is the id to ask Hermes about.
 */
class Subagents(
    private val connection: ConduitConnection,
    private val scope: CoroutineScope,
    private val chat: () -> String?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** What an agent's card says about its last Steer or Stop; [draft] is steer text that didn't get there. */
    data class Card(val working: Boolean = false, val note: String? = null, val failed: Boolean = false, val draft: String = "")

    private val _agents = MutableStateFlow<List<Subagent>>(emptyList())
    val agents: StateFlow<List<Subagent>> = _agents.asStateFlow()
    private val _cards = MutableStateFlow<Map<String, Card>>(emptyMap())
    val cards: StateFlow<Map<String, Card>> = _cards.asStateFlow()

    fun apply(agent: Subagent) = _agents.update { it.upsert(agent) }

    /** Reads the roster. A Hermes without `subagent.list` leaves the cards as they are. */
    suspend fun refresh() {
        val open = chat() ?: return
        val cutoff = now() - ROSTER_GRACE_MS
        // Also the sessions running cards were made under, before a resume moved the chat on.
        val sessions = setOf(open) + _agents.value.filter { it.controllable }.map { it.sessionId }
        for (session in sessions) {
            val roster = attempt { connection.subagents(session) } ?: continue
            val listed = roster.mapTo(HashSet()) { it.id }
            _agents.update { it.adopting(roster, moving = session == chat()).reconciled(session, listed, cutoff) }
        }
    }

    fun steer(id: String, text: String) {
        val words = text.trim()
        if (words.isEmpty()) return
        act(id, draft = words) { agent ->
            when {
                connection.steerSubagent(agent.sessionId, agent.id, words) ->
                    Card(note = tr("Sent. The agent reads it at its next step."))
                refusalEnds(agent) -> finished(agent)
                else -> null
            }
        }
    }

    fun stop(id: String) = act(id, draft = _cards.value[id]?.draft.orEmpty()) { agent ->
        when {
            connection.interruptSubagent(agent.sessionId, agent.id) -> {
                end(agent, SubagentStatus.Interrupted)
                Card()
            }
            refusalEnds(agent) -> finished(agent)
            else -> null
        }
    }

    fun dropDraft(id: String) = _cards.update { cards -> cards[id]?.let { cards + (id to it.copy(draft = "")) } ?: cards }

    /** The end of an agent's live output, or null when it couldn't be read. */
    suspend fun tail(id: String): SubagentTail? {
        val agent = _agents.value.firstOrNull { it.id == id && it.hasGatewayId && it.sessionId.isNotEmpty() } ?: return null
        return attempt { connection.tailSubagent(agent.sessionId, agent.id) }
    }

    /** Runs [action] on a controllable agent; a null answer or a failure says the agent wasn't reached. */
    private fun act(id: String, draft: String, action: suspend (Subagent) -> Card?) {
        val agent = _agents.value.firstOrNull { it.id == id && it.controllable } ?: return
        if (_cards.value[id]?.working == true) return
        _cards.update { it + (id to Card(working = true)) }
        scope.launch {
            val card = attempt { action(agent) } ?: Card(note = tr("Couldn't reach this agent."), failed = true, draft = draft)
            _cards.update { it + (id to card) }
        }
    }

    /**
     * Whether a refused Steer or Stop may end the card. A card from an earlier runtime of the chat
     * ends only when the runtime Hermes has now doesn't list it either.
     */
    private suspend fun refusalEnds(agent: Subagent): Boolean {
        val open = chat()
        if (open == null || open == agent.sessionId) return true
        val roster = attempt { connection.subagents(open) } ?: return false
        if (chat() != open) return false
        _agents.update { it.adopting(roster) }
        return roster.none { it.id == agent.id }
    }

    private fun finished(agent: Subagent): Card {
        end(agent, SubagentStatus.Completed)
        return Card(note = tr("This agent has already finished."), failed = true)
    }

    private fun end(agent: Subagent, status: SubagentStatus) =
        _agents.update { all -> all.map { if (it.id == agent.id && it.status.active) it.ended(status, now()) else it } }

    /** Null on failure. A request Hermes didn't answer in time is a failure, not the caller being cancelled. */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        null
    }

    private companion object {
        /** How long a card may go without news before a roster that omits it ends it. */
        const val ROSTER_GRACE_MS = 30_000L
    }
}
