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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

    /** Only the count: every agent event changes the list, and would recompose the composer. */
    val activeCount: Flow<Int> = _agents.map { agents -> agents.count { it.status.active } }.distinctUntilChanged()
    private val _cards = MutableStateFlow<Map<String, Card>>(emptyMap())
    val cards: StateFlow<Map<String, Card>> = _cards.asStateFlow()

    fun apply(agent: Subagent) = _agents.update { it.upsert(agent) }

    /** Reads the roster. A Hermes without `subagent.list` leaves the cards as they are. */
    suspend fun refresh() {
        val open = chat() ?: return
        val cutoff = now() - ROSTER_GRACE_MS
        val roster = attempt { connection.subagents(open) } ?: return
        if (chat() != open) return
        val listed = roster.mapTo(HashSet()) { it.id }
        _agents.update { it.adopting(roster).reconciled(listed, cutoff) }
    }

    fun steer(id: String, text: String) {
        val words = text.trim()
        if (words.isEmpty()) return
        // The agent can end while its new direction is being typed.
        if (_agents.value.any { it.id == id && !it.status.active }) {
            _cards.update { it + (id to alreadyFinished()) }
            return
        }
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
        if (chat() == null) return null
        return attempt { connection.tailSubagent(agent.sessionId, agent.id) }
    }

    /** Runs [action] on a controllable agent; a null answer or a failure says the agent wasn't reached. */
    private fun act(id: String, draft: String, action: suspend (Subagent) -> Card?) {
        val agent = _agents.value.firstOrNull { it.id == id && it.controllable } ?: return
        if (_cards.value[id]?.working == true) return
        _cards.update { it + (id to Card(working = true)) }
        scope.launch {
            val card = attempt { if (chat() == null) null else action(agent) }
                ?: Card(note = tr("Couldn't reach this agent."), failed = true, draft = draft)
            _cards.update { it + (id to card) }
        }
    }

    /**
     * Whether a refused Steer or Stop may end the card. The roster lists more than those reach (a
     * rebuilt parent's children), so only an unlisted agent ends. With no roster to ask, the refusal
     * counts for the runtime the card was reported on, and not for a later one.
     */
    private suspend fun refusalEnds(agent: Subagent): Boolean {
        val open = chat() ?: return false
        val roster = attempt { connection.subagents(open) } ?: return open == agent.sessionId
        if (chat() != open) return false
        _agents.update { it.adopting(roster) }
        return roster.none { it.id == agent.id }
    }

    private fun finished(agent: Subagent): Card {
        end(agent, SubagentStatus.Completed)
        return alreadyFinished()
    }

    private fun alreadyFinished() = Card(note = tr("This agent has already finished."), failed = true)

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
