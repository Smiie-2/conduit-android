package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cases from iOS `GatewayRestartTests` and `HermesUpdateTests`. */
class HostMaintenanceTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun status(running: Boolean = true, state: String = "running", pid: Int = 1) =
        """{"gateway_running":$running,"gateway_state":"$state","gateway_pid":$pid}"""

    private fun action(running: Boolean, exit: Int? = null, vararg lines: String) =
        """{"running":$running,"exit_code":$exit,"lines":[${lines.joinToString { "\"$it\"" }}]}"""

    private fun missing(): Nothing = throw DashboardHttpException(404, "Not Found")

    private class Run<T>(val outcome: T, val steps: List<T>, val seconds: Long)

    /** A restart against a scripted dashboard, on a clock only its waits move. */
    private fun restart(
        before: String = status(),
        post: () -> String = { """{"ok":true}""" },
        action: (Int) -> String = { action(running = true) },
        gateway: (Int) -> String = { status() },
    ): Run<GatewayRestartState> = runBlocking {
        var time = 0L
        var posted = false
        var actionPolls = 0
        var statusPolls = 0
        val steps = mutableListOf<GatewayRestartState>()
        val request = HostRequest { _, path, _, _ ->
            json(
                when (path) {
                    "/api/gateway/restart" -> post().also { posted = true }
                    "/api/status" -> if (posted) gateway(statusPolls++) else before
                    else -> action(actionPolls++)
                },
            )
        }
        val outcome = runGatewayRestart(request, { time }, { time += it }) { steps += it }
        Run(outcome, steps, time / 1_000)
    }

    @Test
    fun `a restart runs until the gateway is back`() {
        val run = restart(
            action = { action(true, null, "=== gateway-restart started ===", "Stopping", "") },
            gateway = {
                when (it) {
                    0 -> status(state = "draining")
                    1 -> status(running = false, state = "stopped")
                    else -> """{"gateway_running":true,"gateway_state":"running","gateway_pid":2,"gateway_shared_with":["work","default","work"]}"""
                }
            },
        )
        assertEquals(GatewayRestartState.Restarted(listOf("default", "work")), run.outcome)
        assertEquals(
            listOf(
                GatewayRestartState.Requesting,
                GatewayRestartState.Restarting(GatewayStage.Stopping, null),
                GatewayRestartState.Restarting(GatewayStage.Draining, "Stopping"),
                GatewayRestartState.Restarting(GatewayStage.Starting, "Stopping"),
            ),
            run.steps,
        )
    }

    @Test
    fun `a restart command that exits non-zero fails with its last log line`() {
        val run = restart(action = { action(false, 1, "no service manager", "=== done ===") })
        assertEquals(GatewayRestartState.Failed("no service manager"), run.outcome)
    }

    @Test
    fun `a finished restart command with a serving gateway is back`() {
        assertEquals(GatewayRestartState.Restarted(emptyList()), restart(action = { action(false, 0) }).outcome)
    }

    /** Stricter than iOS: the restart command exits as soon as it has handed the restart off. */
    @Test
    fun `a clean exit alone is no restart while the same process still serves`() {
        assertEquals(30, restart(action = { action(false, 0) }).seconds)
        assertEquals(3, restart(action = { action(false, 0) }, gateway = { status(pid = if (it < 1) 1 else 2) }).seconds)
    }

    @Test
    fun `a draining gateway is never back and the watch ends unknown after 600 s`() {
        val run = restart(gateway = { status(state = "draining", pid = 2) })
        assertEquals(GatewayRestartState.NotBackYet, run.outcome)
        assertEquals(600, run.seconds)
    }

    @Test
    fun `a new process is back at once and the same one only after 30 s`() {
        assertEquals(1, restart(gateway = { status(pid = 2) }).seconds)
        val same = restart()
        assertEquals(GatewayRestartState.Restarted(emptyList()), same.outcome)
        assertEquals(30, same.seconds)
    }

    @Test
    fun `a gateway that stays down ends 90 s after the restart command finished`() {
        val down = restart(action = { action(false, 0) }, gateway = { status(running = false, state = "stopped") })
        assertEquals(GatewayRestartState.NotBackYet, down.outcome)
        assertEquals(91, down.seconds)
        val broken = restart(action = { action(false, 0) }, gateway = { status(running = false, state = "startup_failed") })
        assertEquals(GatewayRestartState.FailedToStart, broken.outcome)
    }

    @Test
    fun `a dashboard without the route can't restart, and one without the action log is watched by status`() {
        assertEquals(GatewayRestartState.Unsupported, restart(post = { missing() }).outcome)
        var reads = 0
        val run = restart(action = { reads++; missing() }, gateway = { status(pid = if (it < 2) 1 else 2) })
        assertEquals(GatewayRestartState.Restarted(emptyList()), run.outcome)
        assertEquals(1, reads)
    }

    @Test
    fun `an answer that isn't the restart route's is not watched`() {
        assertTrue(restart(post = { "{}" }).outcome is GatewayRestartState.Failed)
    }

    @Test
    fun `a check reads versions and commits, and names installs updated elsewhere`() = runBlocking {
        suspend fun check(body: String) =
            (checkHermesUpdate({ _, _, _, _ -> json(body) }, force = false) as HermesUpdateState.Checked).check

        val git = check(
            """{"install_method":"git","current_version":"1.0.0","behind":2,"update_available":true,"can_apply":true,
               "source_version":"1.1.0","rollback_to":"1.0.4","message":" ","commits":[{"sha":"a","summary":"Fix a"}]}""",
        )
        assertEquals("1.0.0", git.currentVersion)
        assertEquals("1.1.0", git.sourceVersion)
        assertEquals("1.0.4", git.rollbackTo)
        assertEquals(null, git.message)
        assertEquals(listOf("Fix a"), git.commits)
        assertTrue(git.canUpdateHere)
        assertEquals(null, git.updatedElsewhere)

        fun elsewhere(method: String, command: String = "") =
            """{"install_method":"$method","current_version":"1","behind":null,"update_available":false,"can_apply":false,"update_command":"$command"}"""
        assertEquals(
            UpdatedElsewhere.Container("docker compose pull && docker compose up -d", example = true),
            check(elsewhere("docker")).updatedElsewhere,
        )
        assertEquals(
            UpdatedElsewhere.Container("docker pull x", example = false),
            check(elsewhere("managed-runtime", "docker pull x")).updatedElsewhere,
        )
        assertEquals(UpdatedElsewhere.Build, check(elsewhere("desktop-app")).updatedElsewhere)
    }

    private fun update(
        post: String = """{"ok":true,"name":"hermes-update","action_id":"A"}""",
        poll: (Int) -> String,
    ): Run<HermesUpdateState> = runBlocking {
        var time = 0L
        var polls = 0
        val steps = mutableListOf<HermesUpdateState>()
        val request = HostRequest { _, path, _, _ ->
            json(
                when (path) {
                    "/api/hermes/update" -> post
                    "/api/hermes/update/check" -> """{"current_version":"2.0","update_available":false}"""
                    else -> poll(polls++)
                },
            )
        }
        val outcome = runHermesUpdate(request, { time }, { time += it }) { steps += it }
        Run(outcome, steps, time / 1_000)
    }

    /** A password sign-in, as the dashboard drops, comes back and refuses the session it gave before. */
    @Test
    fun `an update follows through the dropped dashboard to the new version`() {
        val server = MockWebServer()
        var polls = 0
        var logins = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/auth/providers" -> MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}""")
                    path == "/auth/password-login" -> MockResponse().addHeader("Set-Cookie", "session=${++logins}; Path=/").setBody("""{"ok":true}""")
                    path == "/api/hermes/update" -> MockResponse().setBody("""{"ok":true,"name":"hermes-update","action_id":"A"}""")
                    path.startsWith("/api/hermes/update/check") -> MockResponse().setBody("""{"current_version":"2.0","update_available":false}""")
                    else -> when (++polls) {
                        1 -> MockResponse().setBody(action(running = true, exit = null, "Pulling"))
                        2 -> MockResponse().setResponseCode(502)
                        3 -> MockResponse().setResponseCode(401)
                        else -> MockResponse().setBody(action(false, null, "=== hermes-update completed A ==="))
                    }
                }
            }
        }
        server.start()
        try {
            val http = DashboardHttp(server.url("/").toString(), AuthMode.Password("u", "p"), OkHttpClient())
            val steps = mutableListOf<HermesUpdateState>()
            val outcome = runBlocking {
                runHermesUpdate(
                    { method, path, query, _ -> http.json(method, path, query, sendOnce = method == "POST") },
                    { 0L }, {},
                ) { steps += it }
            }
            assertEquals(HermesUpdateState.Updated("2.0"), outcome)
            assertTrue(HermesUpdateState.Updating(HermesUpdateStep.Restarting, "Pulling") in steps)
            assertEquals(2, logins)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `an update Hermes can't run says how to on the host`() {
        val run = update(post = """{"ok":false,"message":"Managed install.","update_command":"nix upgrade"}""") { "{}" }
        assertEquals(HermesUpdateState.Manual("Managed install.", "nix upgrade"), run.outcome)
    }

    @Test
    fun `another update's receipt doesn't settle this one`() {
        val run = update {
            """{"running":false,"exit_code":null,"lines":[],"receipt":{"outcome":"success","action_id":"older"}}"""
        }
        assertEquals(HermesUpdateState.NotBackYet, run.outcome)
    }

    @Test
    fun `this update's receipt or exit code settles it either way`() {
        fun receipt(outcome: String) =
            """{"running":false,"lines":["last line"],"receipt":{"outcome":"$outcome","action_id":"A"}}"""
        assertEquals(HermesUpdateState.Updated("2.0"), update { receipt("partial") }.outcome)
        assertEquals(HermesUpdateState.Failed("last line"), update { receipt("failed") }.outcome)
        assertEquals(HermesUpdateState.Failed("boom"), update { action(false, 2, "boom") }.outcome)
    }

    @Test
    fun `an update still running after 360 s, or a dashboard that stays gone, ends unknown`() {
        val running = update { action(running = true) }
        assertEquals(HermesUpdateState.NotBackYet, running.outcome)
        assertEquals(360, running.seconds)
        val gone = update { throw DashboardHttpException(0, "") }
        assertEquals(HermesUpdateState.NotBackYet, gone.outcome)
        assertEquals(360, gone.seconds)
    }

    @Test
    fun `a partial update says what the user still has to do`() {
        val run = update {
            """{"running":false,"exit_code":1,"lines":[],"receipt":{"outcome":"partial","action_id":"A",
               "user_action":{"step":"stash","reason":"Your changes are stashed."}}}"""
        }
        assertEquals(HermesUpdateState.Updated("2.0", "Your changes are stashed."), run.outcome)
    }

    @Test
    fun `an unreadable answer to Update Hermes is not followed`() {
        assertEquals(HermesUpdateState.Failed(null), update(post = "{}") { action(running = true) }.outcome)
    }

    @Test
    fun `dropped polls can't stretch the watch past 600 s`() {
        // Gives up on its own at poll 1000, so a watch with no end fails here instead of hanging.
        val run = update {
            when {
                it >= 1_000 -> action(false, 0)
                it % 100 == 99 -> throw DashboardHttpException(0, "")
                else -> action(running = true)
            }
        }
        assertEquals(HermesUpdateState.NotBackYet, run.outcome)
        assertEquals(600, run.seconds)
    }

    @Test
    fun `a dashboard without the update routes can't update from here`() = runBlocking {
        val request = HostRequest { _, _, _, _ -> missing() }
        assertEquals(HermesUpdateState.Unsupported, checkHermesUpdate(request, force = true))
        assertEquals(HermesUpdateState.Unsupported, runHermesUpdate(request, { 0L }, {}) {})
    }
}
