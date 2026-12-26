package app.conduit.android.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import app.conduit.android.data.HostMaintenance
import app.conduit.android.data.HostRequest
import app.conduit.android.net.SocketState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings > Connection's Restart Gateway button and Hermes section. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class HostMaintenanceUiTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val posted = mutableListOf<String>()
    private var checks = 0
    private var open by mutableStateOf(true)

    @After fun tearDown() = scope.cancel()

    private fun show(check: String = """{"current_version":"1.0","behind":0,"update_available":false,"can_apply":true}""") {
        val request = HostRequest { method, path, _, _ ->
            if (method == "POST") posted += path
            if (path.endsWith("/check")) checks++
            Json.parseToJsonElement(
                when {
                    path.endsWith("/check") -> check
                    method == "POST" -> """{"ok":true,"action_id":"A"}"""
                    else -> """{"running":true,"lines":[],"gateway_running":true}"""
                },
            ).jsonObject
        }
        val maintenance = HostMaintenance(scope, { request })
        compose.setContent {
            ConduitTheme {
                if (open) {
                    ConnectionSettingsScreen(
                        "https://hermes.example", SocketState.Open, onReconnect = {}, onSignOut = {}, onBack = {},
                        maintenance = maintenance,
                    )
                }
            }
        }
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    private fun tap(text: String) {
        scrollTo(text)
        compose.onNodeWithText(text).performClick()
    }

    private fun tapInDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog())).performClick()

    @Test
    fun `restart asks first and Cancel sends nothing`() {
        show()
        tap("Restart Gateway")
        compose.onNodeWithText("Restart the gateway?").assertExists()
        assertEquals(emptyList<String>(), posted)
        tapInDialog("Cancel")
        assertEquals(emptyList<String>(), posted)

        tap("Restart Gateway")
        tapInDialog("Restart Gateway")
        assertEquals(listOf("/api/gateway/restart"), posted)
        scrollTo("Stopping the gateway…")
    }

    @Test
    fun `an available update is offered, asks first and names a rollback`() {
        show(
            """{"current_version":"1.0","behind":1,"update_available":true,"can_apply":true,"source_version":"1.1",
               "rollback_to":"0.9","commits":[{"sha":"a","summary":"Fix a"}]}""",
        )
        scrollTo("Hermes 1.1 is available")
        scrollTo("• Fix a")
        tap("Update Hermes")
        compose.onNodeWithText("This host is newer than the 0.9 release", substring = true).assertExists()
        tapInDialog("Cancel")
        assertEquals(emptyList<String>(), posted)

        tap("Update Hermes")
        tapInDialog("Update Hermes")
        assertEquals(listOf("/api/hermes/update"), posted)
        scrollTo("Updating Hermes…")
    }

    @Test
    fun `the version is still shown when the page is reopened during an update`() {
        show("""{"current_version":"1.0","behind":1,"update_available":true,"can_apply":true}""")
        tap("Update Hermes")
        tapInDialog("Update Hermes")

        open = false
        compose.waitForIdle()
        open = true

        scrollTo("Version")
        compose.onNodeWithText("1.0").assertExists()
    }

    @Test
    fun `scrolling the Hermes card away and back doesn't check again`() {
        show()
        scrollTo("Hermes is up to date")
        scrollTo("Extra headers")
        scrollTo("Restart Gateway")
        scrollTo("Hermes is up to date")
        assertEquals(1, checks)
    }

    @Test
    fun `no Update button when Hermes is current`() {
        show()
        scrollTo("Hermes is up to date")
        scrollTo("Check for Updates")
        compose.onAllNodesWithText("Update Hermes").assertCountEquals(0)
    }

    @Test
    fun `a container note offers Copy and no Check for Updates`() {
        show("""{"install_method":"docker","current_version":"1.0","behind":null,"update_available":false,"can_apply":false}""")
        scrollTo("Updates are managed by the container")
        scrollTo("Copy")
        compose.onAllNodesWithText("Check for Updates").assertCountEquals(0)
        compose.onAllNodesWithText("Update Hermes").assertCountEquals(0)
    }
}
