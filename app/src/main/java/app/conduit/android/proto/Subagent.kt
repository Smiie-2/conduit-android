package app.conduit.android.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

enum class SubagentStatus {
    Queued, Running, Completed, Failed, Interrupted;

    val active get() = this == Queued || this == Running
}

data class SubagentLine(val text: String, val tool: Boolean = false, val error: Boolean = false)

/** One delegate agent's card (iOS `DelegateAgentActivity`). Times are epoch milliseconds. */
data class Subagent(
    val id: String,
    val goal: String = "",
    val model: String? = null,
    val status: SubagentStatus = SubagentStatus.Running,
    val tool: String? = null,
    val summary: String? = null,
    val lines: List<SubagentLine> = emptyList(),
    /** The live session this agent was last reported on. */
    val sessionId: String = "",
    /** True when [id] is Hermes' own `subagent_id`: only such an agent can be steered, stopped or tailed. */
    val hasGatewayId: Boolean = true,
    val updatedAt: Long = 0,
    val startedAt: Long? = null,
    /** How long it ran, in seconds, once it ended; null when nobody knows. */
    val duration: Double? = null,
) {
    val controllable get() = status == SubagentStatus.Running && hasGatewayId && sessionId.isNotEmpty()

    /** Seconds it has run at [now], or ran; null when that isn't known. */
    fun elapsed(now: Long): Long? =
        duration?.let { it.coerceAtLeast(0.0).toLong() }
            ?: startedAt?.takeIf { status.active }?.let { (now - it).coerceAtLeast(0) / 1000 }

    fun ended(status: SubagentStatus, at: Long): Subagent = copy(
        status = status,
        tool = null,
        updatedAt = at,
        duration = duration ?: startedAt?.let { (at - it).coerceAtLeast(0) / 1000.0 },
    )

    /** A later event for the same agent: blank fields keep what was said, and the first end is the end. */
    fun merged(update: Subagent): Subagent {
        val next = when {
            !status.active -> status
            status == SubagentStatus.Running && update.status == SubagentStatus.Queued -> status
            else -> update.status
        }
        val started = startedAt ?: update.startedAt
        return update.copy(
            goal = update.goal.ifEmpty { goal },
            model = update.model ?: model,
            status = next,
            tool = if (next.active) update.tool ?: tool else null,
            summary = update.summary ?: summary,
            lines = (lines + update.lines).takeLast(20),
            sessionId = update.sessionId.ifEmpty { sessionId },
            hasGatewayId = hasGatewayId || update.hasGatewayId,
            startedAt = started,
            duration = when {
                !status.active -> duration ?: update.duration
                next.active -> update.duration
                else -> update.duration ?: started?.let { (update.updatedAt - it).coerceAtLeast(0) / 1000.0 }
            },
        )
    }

    companion object {
        /** A `subagent.*` event's card. Without a `subagent_id` it gets a key of its own and no controls. */
        fun fromEvent(type: String, payload: JsonObject, sessionId: String, now: Long = System.currentTimeMillis()): Subagent {
            val goal = payload.nonEmpty("goal").orEmpty()
            val index = payload.scalar("task_index")?.intOrNull ?: 0
            val gatewayId = payload.nonEmpty("subagent_id")
            val named = payload.nonEmpty("status")?.lowercase()
            val status = namedStatus(named) ?: when {
                type.endsWith(".complete") -> SubagentStatus.Completed
                named == null && type.endsWith(".spawn_requested") -> SubagentStatus.Queued
                else -> SubagentStatus.Running
            }
            val text = payload.nonEmpty("text") ?: payload.nonEmpty("summary")
            return Subagent(
                id = gatewayId ?: payload.nonEmpty("id") ?: payload.nonEmpty("agent_id")
                    ?: payload.nonEmpty("delegation_id")?.let { "$sessionId/$it#$index" }
                    ?: "$sessionId/#$index:$goal",
                goal = goal,
                model = payload.nonEmpty("model"),
                status = status,
                tool = payload.nonEmpty("tool_name"),
                summary = payload.nonEmpty("summary"),
                lines = listOfNotNull(
                    text?.let { SubagentLine(it, tool = type.endsWith(".tool"), error = status == SubagentStatus.Failed) },
                ),
                sessionId = sessionId,
                hasGatewayId = gatewayId != null,
                updatedAt = now,
                startedAt = now.takeIf { status == SubagentStatus.Running },
                duration = payload.scalar("duration_seconds")?.doubleOrNull?.takeIf { !status.active && it >= 0 },
            )
        }
    }
}

fun List<Subagent>.upsert(update: Subagent): List<Subagent> =
    if (none { it.id == update.id }) this + update else map { if (it.id == update.id) it.merged(update) else it }

/** Gives each [roster] agent without a card one, and moves the known ones to the roster's session. */
fun List<Subagent>.adopting(roster: List<Subagent>): List<Subagent> {
    val rows = roster.associateBy { it.id }
    return map { card ->
        val row = rows[card.id] ?: return@map card
        // Hermes' own start outranks the first event this phone happened to see.
        val earlier = row.startedAt?.takeIf { card.status.active && it < (card.startedAt ?: Long.MAX_VALUE) }
        // A queued card the roster has running missed its start.
        val missed = card.status == SubagentStatus.Queued && row.status == SubagentStatus.Running
        card.copy(
            status = if (missed) row.status else card.status,
            startedAt = earlier ?: card.startedAt,
            sessionId = row.sessionId,
        )
    } + roster.filter { row -> none { it.id == row.id } }
}

/** Finishes the running cards that are no longer listed and had no news since [cutoff]. */
fun List<Subagent>.reconciled(liveIds: Set<String>, cutoff: Long): List<Subagent> = map {
    if (it.controllable && it.updatedAt < cutoff && it.id !in liveIds) {
        // It ended unseen, so how long it ran isn't known.
        it.ended(SubagentStatus.Completed, cutoff).copy(duration = null)
    } else {
        it
    }
}

/** `subagent.list` rows as cards. A row without an id could be any agent, so then none is trusted. */
fun subagentRoster(result: JsonElement, sessionId: String, now: Long = System.currentTimeMillis()): List<Subagent> {
    val rows = (result as? JsonObject)?.get("subagents") as? JsonArray ?: error("subagent.list sent no list")
    return rows.map { element ->
        val row = element as? JsonObject
        val id = row?.nonEmpty("subagent_id") ?: error("subagent.list sent a row without an id")
        val status = when (val named = row.nonEmpty("status")?.lowercase()) {
            "pending" -> SubagentStatus.Queued
            "cancelled", "canceled", "stopped" -> SubagentStatus.Interrupted
            else -> namedStatus(named) ?: SubagentStatus.Running
        }
        Subagent(
            id = id,
            goal = row.nonEmpty("goal").orEmpty(),
            model = row.nonEmpty("model"),
            status = status,
            tool = row.nonEmpty("last_tool"),
            sessionId = sessionId,
            updatedAt = now,
            startedAt = row.scalar("started_at")?.doubleOrNull?.takeIf { status.active && it > 0 }?.let { (it * 1000).toLong() },
        )
    }.distinctBy { it.id }
}

/** The end of one agent's live output (`subagent.tail`). */
data class SubagentTail(val available: Boolean, val text: String, val truncated: Boolean = false) {
    companion object {
        fun from(result: JsonElement): SubagentTail {
            val reply = result as? JsonObject ?: error("subagent.tail sent no object")
            return SubagentTail(
                available = reply.scalar("available")?.booleanOrNull == true,
                text = reply.nonEmpty("text").orEmpty(),
                truncated = reply.scalar("truncated")?.booleanOrNull == true,
            )
        }
    }
}

private fun namedStatus(named: String?): SubagentStatus? = when (named) {
    "error", "timeout" -> SubagentStatus.Failed
    else -> SubagentStatus.entries.firstOrNull { it.name.lowercase() == named }
}

private fun JsonObject.scalar(key: String) = this[key] as? JsonPrimitive

/** A non-empty value, else null. */
private fun JsonObject.nonEmpty(key: String) = scalar(key)?.contentOrNull?.takeIf { it.isNotEmpty() }
