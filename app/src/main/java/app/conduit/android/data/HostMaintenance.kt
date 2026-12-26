package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.coroutines.coroutineContext

/*
 * Restart Gateway and Update Hermes from Settings > Connection (iOS
 * `GatewayRestart.swift`, `HermesUpdate.swift` and their `AppState`
 * extensions), over the dashboard's own routes.
 */

/** One request to the dashboard a restart or update started on. */
fun interface HostRequest {
    suspend fun send(method: String, path: String, query: List<Pair<String, String>>, timeoutMs: Long): JsonObject
}

private const val POLL_MS = 1_500L
private const val REQUEST_TIMEOUT_MS = 30_000L

/** The check probes the checkout's git remotes first, which can take most of a minute. */
private const val CHECK_TIMEOUT_MS = 90_000L

/** After this long a serving gateway is back even if the restart command still runs. */
private const val RUNNING_CHILD_GRACE_MS = 30_000L

/** How long a gateway has to come back once the restart command is done. */
private const val COME_BACK_WINDOW_MS = 90_000L

/** When a restart stops being watched however it is going. */
private const val RESTART_WATCH_MS = 600_000L

private const val UPDATE_LIMIT_MS = 360_000L
private const val UPDATE_COME_BACK_MS = 240_000L

enum class GatewayStage { Draining, Stopping, Starting }

sealed interface GatewayRestartState {
    data object Idle : GatewayRestartState
    data object Requesting : GatewayRestartState

    /** [detail] is the newest line of Hermes' restart log. */
    data class Restarting(val stage: GatewayStage, val detail: String?) : GatewayRestartState

    /** [sharedProfiles] names every profile a shared gateway serves, when there are two or more. */
    data class Restarted(val sharedProfiles: List<String>) : GatewayRestartState
    data class Failed(val detail: String?) : GatewayRestartState
    data object FailedToStart : GatewayRestartState
    data object NotBackYet : GatewayRestartState
    data object Unsupported : GatewayRestartState

    val inProgress: Boolean get() = this is Requesting || this is Restarting
}

/** Why an install's updates don't come through the dashboard. */
sealed interface UpdatedElsewhere {
    /** [example] when Hermes named no command and the note offers Compose's. */
    data class Container(val command: String, val example: Boolean) : UpdatedElsewhere
    data object Build : UpdatedElsewhere
}

/** `GET /api/hermes/update/check`. */
data class HermesUpdateCheck(
    val installMethod: String,
    val currentVersion: String,
    /** Commits behind: 0 is current, null when the check couldn't run. */
    val behind: Int?,
    val updateAvailable: Boolean,
    val canApply: Boolean,
    val updateCommand: String?,
    val message: String?,
    val sourceVersion: String?,
    /** Set when updating moves a newer build back to a release. */
    val rollbackTo: String?,
    val commits: List<String>,
) {
    val canUpdateHere: Boolean get() = updateAvailable && canApply

    val updatedElsewhere: UpdatedElsewhere?
        get() = when {
            updateAvailable -> null
            installMethod == "docker" || installMethod == "managed-runtime" -> UpdatedElsewhere.Container(
                updateCommand ?: "docker compose pull && docker compose up -d",
                example = updateCommand == null,
            )
            installMethod == "desktop-app" -> UpdatedElsewhere.Build
            else -> null
        }

    companion object {
        fun parse(json: JsonObject): HermesUpdateCheck? {
            if ("update_available" !in json && "current_version" !in json) return null
            return HermesUpdateCheck(
                installMethod = json.text("install_method") ?: "unknown",
                currentVersion = json.text("current_version").orEmpty(),
                behind = json.int("behind"),
                updateAvailable = json.bool("update_available") == true,
                canApply = json.bool("can_apply") == true,
                updateCommand = json.text("update_command"),
                message = json.text("message"),
                sourceVersion = json.text("source_version"),
                rollbackTo = json.text("rollback_to"),
                commits = (json["commits"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.text("summary") },
            )
        }
    }
}

enum class HermesUpdateStep { Starting, Updating, Restarting }

sealed interface HermesUpdateState {
    data object Idle : HermesUpdateState
    data object Checking : HermesUpdateState
    data class Checked(val check: HermesUpdateCheck) : HermesUpdateState
    data class Updating(val step: HermesUpdateStep, val detail: String?) : HermesUpdateState

    /** [version] is null when the check after the update couldn't say. */
    data class Updated(val version: String?, val detail: String? = null) : HermesUpdateState
    data class Failed(val detail: String?) : HermesUpdateState
    data class CheckFailed(val detail: String?) : HermesUpdateState

    /** This install updates another way. */
    data class Manual(val message: String, val command: String?) : HermesUpdateState
    data object NotBackYet : HermesUpdateState
    data object Unsupported : HermesUpdateState

    val inProgress: Boolean get() = this is Checking || this is Updating
}

private fun JsonObject.primitive(key: String) = this[key] as? JsonPrimitive
private fun JsonObject.text(key: String) = primitive(key)?.contentOrNull?.trim()?.ifEmpty { null }
private fun JsonObject.bool(key: String) = primitive(key)?.booleanOrNull
private fun JsonObject.int(key: String) = primitive(key)?.intOrNull

private fun JsonObject.lines(): List<String> =
    (this["lines"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

/** The newest log line worth showing: not blank, and not one of the dashboard's `===` banners. */
private fun JsonObject.latestLine(): String? = lines().map { it.trim() }
    .lastOrNull { it.isNotEmpty() && !it.startsWith("===") }
    ?.let { if (it.length > 240) it.take(240) + "…" else it }

/** A dashboard without the route predates the action. */
private fun unsupported(error: Exception) = (error as? DashboardHttpException)?.status in setOf(404, 405, 501)

private suspend fun HostRequest.get(path: String, vararg query: Pair<String, String>, timeoutMs: Long = REQUEST_TIMEOUT_MS) =
    send("GET", path, query.toList(), timeoutMs)

/** The answer, or null for a poll that got none. */
private suspend fun HostRequest.poll(path: String, vararg query: Pair<String, String>): JsonObject? = try {
    get(path, *query)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** The gateway fields of `/api/status`. */
private class Gateway(val running: Boolean, val state: String?, val pid: Int?, val sharedProfiles: List<String>) {
    /** A degraded gateway (some channels offline) is serving. */
    val serving: Boolean get() = running && state !in setOf("starting", "stopped", "startup_failed", "draining")

    companion object {
        fun parse(json: JsonObject): Gateway? {
            val running = json.bool("gateway_running") ?: return null
            val names = (json["gateway_shared_with"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null } }
                .distinct()
                .sortedWith(compareBy<String> { it != "default" }.then(String.CASE_INSENSITIVE_ORDER))
            return Gateway(running, json.text("gateway_state")?.lowercase(), json.int("gateway_pid"), names.takeIf { it.size > 1 }.orEmpty())
        }
    }
}

/** Asks for the restart, then watches until the gateway is back, it fails, or the watch gives up. */
suspend fun runGatewayRestart(
    request: HostRequest,
    now: () -> Long,
    delayMs: suspend (Long) -> Unit,
    progress: (GatewayRestartState) -> Unit,
): GatewayRestartState {
    progress(GatewayRestartState.Requesting)
    val before = request.poll("/api/status")?.let(Gateway::parse)
    try {
        val answer = request.send("POST", "/api/gateway/restart", emptyList(), REQUEST_TIMEOUT_MS)
        // An answer that couldn't be read is empty: nothing says a restart started.
        if (answer.bool("ok") != true) return GatewayRestartState.Failed(answer.text("message"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return if (unsupported(e)) GatewayRestartState.Unsupported else GatewayRestartState.Failed(dashboardErrorMessage(e))
    }

    val started = now()
    var hasActionLog = true
    var latestLine: String? = null
    var sawDown = before?.running == false
    var childFinishedAt: Long? = null
    progress(GatewayRestartState.Restarting(GatewayStage.Stopping, null))
    while (true) {
        delayMs(POLL_MS)
        val action = if (!hasActionLog) null else try {
            request.get("/api/actions/gateway-restart/status", "lines" to "20")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Without the log, /api/status alone is watched; any other failure is a missed poll.
            if ((e as? DashboardHttpException)?.status == 404) hasActionLog = false
            null
        }
        val gateway = request.poll("/api/status")?.let(Gateway::parse)
        val elapsed = now() - started
        latestLine = action?.latestLine() ?: latestLine

        val exitCode = action?.takeIf { it.bool("running") == false }?.int("exit_code")
        if (exitCode != null) {
            if (exitCode != 0) return GatewayRestartState.Failed(action.latestLine())
            if (childFinishedAt == null) childFinishedAt = elapsed
        }
        if (gateway?.running == false) sawDown = true
        val newProcess = before?.pid != null && gateway?.pid != null && before.pid != gateway.pid
        // Unlike iOS, a clean exit alone isn't enough while the same process serves: it may
        // only have handed the restart off.
        val oldProcess = before?.pid != null && before.pid == gateway?.pid
        val finished = childFinishedAt != null && !oldProcess
        if (gateway?.serving == true && (finished || sawDown || newProcess || elapsed >= RUNNING_CHILD_GRACE_MS)) {
            return GatewayRestartState.Restarted(gateway.sharedProfiles)
        }
        if (elapsed >= RESTART_WATCH_MS || childFinishedAt?.let { elapsed - it >= COME_BACK_WINDOW_MS } == true) {
            return if (gateway?.state == "startup_failed") GatewayRestartState.FailedToStart else GatewayRestartState.NotBackYet
        }
        val stage = when {
            sawDown || childFinishedAt != null -> GatewayStage.Starting
            gateway?.state == "draining" -> GatewayStage.Draining
            else -> GatewayStage.Stopping
        }
        progress(GatewayRestartState.Restarting(stage, latestLine))
    }
}

/** [force] asks Hermes to look again rather than answer from its cache. */
suspend fun checkHermesUpdate(request: HostRequest, force: Boolean): HermesUpdateState = try {
    val query = if (force) arrayOf("force" to "true") else emptyArray()
    HermesUpdateCheck.parse(request.get("/api/hermes/update/check", *query, timeoutMs = CHECK_TIMEOUT_MS))
        ?.let { HermesUpdateState.Checked(it) } ?: HermesUpdateState.CheckFailed(null)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    if (unsupported(e)) HermesUpdateState.Unsupported else HermesUpdateState.CheckFailed(dashboardErrorMessage(e))
}

/** Runs `hermes update` on the host and follows it through the restart that ends it. */
suspend fun runHermesUpdate(
    request: HostRequest,
    now: () -> Long,
    delayMs: suspend (Long) -> Unit,
    progress: (HermesUpdateState) -> Unit,
): HermesUpdateState {
    progress(HermesUpdateState.Updating(HermesUpdateStep.Starting, null))
    val answer = try {
        request.send("POST", "/api/hermes/update", emptyList(), REQUEST_TIMEOUT_MS)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return if (unsupported(e)) HermesUpdateState.Unsupported else HermesUpdateState.Failed(dashboardErrorMessage(e))
    }
    when (answer.bool("ok")) {
        true -> {}
        false -> return HermesUpdateState.Manual(
            answer.text("message") ?: tr("Hermes can't update itself here."),
            answer.text("update_command"),
        )
        // An answer that couldn't be read is empty: nothing says an update started.
        null -> return HermesUpdateState.Failed(null)
    }
    val actionId = answer.text("action_id")
    val started = now()
    var deadline = started + UPDATE_LIMIT_MS
    var restarting = false
    var latestLine: String? = null
    progress(HermesUpdateState.Updating(HermesUpdateStep.Updating, null))
    while (true) {
        delayMs(POLL_MS)
        val status = request.poll("/api/actions/hermes-update/status", "lines" to "40")
        latestLine = status?.latestLine() ?: latestLine
        val running = status?.bool("running") == true
        if (status != null && !running) {
            // Only this action's receipt: an older update's must not settle this one.
            val receipt = (status["receipt"] as? JsonObject)
                ?.takeIf { actionId != null && it.text("action_id") == actionId }
            val outcome = receipt?.text("outcome")
            val exitCode = status.int("exit_code")
            val succeeded = when {
                actionId != null && "=== hermes-update completed $actionId ===" in status.lines() -> true
                outcome == "success" || outcome == "partial" -> true
                outcome == "failed" -> false
                else -> exitCode?.let { it == 0 }
            }
            if (succeeded == false) return HermesUpdateState.Failed(latestLine)
            if (succeeded == true) {
                val check = checkHermesUpdate(request, force = true) as? HermesUpdateState.Checked
                // A partial update leaves the user something to do; Hermes says what.
                val owed = (receipt?.get("user_action") as? JsonObject)?.text("reason")
                return HermesUpdateState.Updated(check?.check?.currentVersion?.ifEmpty { null }, owed)
            }
        }
        // No answer, or a restarted dashboard that has forgotten the action: it gets time to come back.
        if (running) {
            restarting = false
        } else if (!restarting) {
            restarting = true
            // Capped, so a hung update with a poll dropped now and then is not watched for ever.
            deadline = maxOf(deadline, minOf(now() + UPDATE_COME_BACK_MS, started + UPDATE_LIMIT_MS + UPDATE_COME_BACK_MS))
        }
        if (now() >= deadline) return HermesUpdateState.NotBackYet
        val step = if (restarting) HermesUpdateStep.Restarting else HermesUpdateStep.Updating
        progress(HermesUpdateState.Updating(step, latestLine))
    }
}

/**
 * A connection's restart and update: what Settings shows, and the jobs that
 * follow them. [bind] gives requests to the dashboard signed in to at the tap,
 * and [reset] drops everything when that dashboard goes. [onBack] runs after
 * a success, to reconnect a chat socket that dropped meanwhile.
 */
class HostMaintenance(
    private val scope: CoroutineScope,
    private val bind: () -> HostRequest?,
    private val onBack: () -> Unit = {},
) {
    private val restarts = MutableStateFlow<GatewayRestartState>(GatewayRestartState.Idle)
    private val updates = MutableStateFlow<HermesUpdateState>(HermesUpdateState.Idle)
    private val checks = MutableStateFlow<HermesUpdateCheck?>(null)
    val restart: StateFlow<GatewayRestartState> = restarts
    val update: StateFlow<HermesUpdateState> = updates

    /** The last check's answer, which outlives the page and stays shown while an update runs. */
    val lastCheck: StateFlow<HermesUpdateCheck?> = checks
    private var restartJob: Job? = null
    private var updateJob: Job? = null

    private fun now() = System.nanoTime() / 1_000_000

    @Synchronized
    fun restartGateway() {
        if (restarts.value.inProgress || updates.value is HermesUpdateState.Updating) return
        restartJob = follow<GatewayRestartState>(
            GatewayRestartState.Requesting,
            { restarts.value = it },
            { it is GatewayRestartState.Restarted },
        ) { request, show -> runGatewayRestart(request, ::now, { delay(it) }, show) } ?: return
    }

    @Synchronized
    fun checkUpdate(force: Boolean) = followUpdate(HermesUpdateState.Checking) { request, _ -> checkHermesUpdate(request, force) }

    /** Opening the page checks again, which Hermes answers from its cache; an update's outcome stays. */
    @Synchronized
    fun checkOnOpen() {
        val state = updates.value
        if (state is HermesUpdateState.Idle || state is HermesUpdateState.Checked || state is HermesUpdateState.CheckFailed) {
            checkUpdate(force = false)
        }
    }

    @Synchronized
    fun updateHermes() = followUpdate(HermesUpdateState.Updating(HermesUpdateStep.Starting, null)) { request, show ->
        runHermesUpdate(request, ::now, { delay(it) }, show)
    }

    private fun followUpdate(
        first: HermesUpdateState,
        run: suspend (HostRequest, (HermesUpdateState) -> Unit) -> HermesUpdateState,
    ) {
        if (updates.value.inProgress || restarts.value.inProgress) return
        updateJob = follow(first, ::showUpdate, { it is HermesUpdateState.Updated }, run) ?: return
    }

    private fun showUpdate(state: HermesUpdateState) {
        if (state is HermesUpdateState.Checked) checks.value = state.check
        if (state is HermesUpdateState.Updated) checks.value = state.version?.let { checks.value?.copy(currentVersion = it) }
        updates.value = state
    }

    private fun <T> follow(
        first: T,
        set: (T) -> Unit,
        back: (T) -> Boolean,
        run: suspend (HostRequest, (T) -> Unit) -> T,
    ): Job? {
        val request = bind() ?: return null
        set(first)
        return scope.launch {
            val job = coroutineContext
            fun show(state: T) = synchronized(this@HostMaintenance) {
                job.ensureActive()
                set(state)
            }
            val outcome = run(request, ::show)
            show(outcome)
            if (back(outcome)) onBack()
        }
    }

    @Synchronized
    fun dismissRestart() {
        if (!restarts.value.inProgress) restarts.value = GatewayRestartState.Idle
    }

    /** Stops following both and forgets them. */
    @Synchronized
    fun reset() {
        restartJob?.cancel()
        updateJob?.cancel()
        restarts.value = GatewayRestartState.Idle
        updates.value = HermesUpdateState.Idle
        checks.value = null
    }
}
