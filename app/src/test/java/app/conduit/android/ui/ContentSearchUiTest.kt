package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.SessionSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chats search's "In messages" section. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h900dp")
class ContentSearchUiTest {
    @get:Rule val compose = createComposeRule()

    private val connection = FakeConnection()
    private val credentials = InMemoryCredentialStore().apply {
        save(Credentials("http://127.0.0.1:9120", AuthMode.Token("t"), "default"))
    }
    private val opened = mutableListOf<Pair<String, String?>>()
    private val actions = mutableListOf<Pair<SessionSummary, SessionAction>>()
    private lateinit var viewModel: SessionsViewModel

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    private fun chat(id: String, title: String) = SessionSummary(
        id = id, title = title, preview = null, updatedAt = System.currentTimeMillis() / 1000.0,
        profile = "default", archived = false,
    )

    private fun show(search: String, vararg rows: SessionSummary, filter: LocalChatFilter = LocalChatFilter.None) {
        connection.sessionsResult = rows.toList()
        connection.saved = credentials.load()
        viewModel = SessionsViewModel(connection, credentials)
        compose.setContent {
            MaterialTheme {
                val state by viewModel.state.collectAsState()
                val contentSearch by viewModel.contentSearch.collectAsState()
                V2ChatsTab(
                    state = state,
                    stripProfiles = listOf("default"),
                    botsByName = emptyMap(),
                    botStatuses = emptyMap(),
                    needsYouItems = emptyList(),
                    botPictures = emptyMap(),
                    profilePictures = rememberBotPictures({ null }),
                    projects = emptyList(),
                    searchQuery = search,
                    searchExpanded = false,
                    localFilter = filter,
                    needsYouCount = 0,
                    inboxAvailable = false,
                    inboxUnreadCount = 0,
                    collapsedSections = emptySet(),
                    onPickProfile = {},
                    onOpenProfiles = {},
                    onOpenDashboards = {},
                    onSelectFilter = { _, _ -> },
                    onSelectSources = {},
                    onHideSources = {},
                    onToggleSearch = {},
                    onSearchChange = {},
                    onOpenNeedsYou = {},
                    onOpenInbox = {},
                    onOpenGroups = {},
                    onNewChat = {},
                    onPulse = {},
                    onProjects = {},
                    onOpenCapabilities = {},
                    onOpenWorkspace = {},
                    onOpenArtifacts = {},
                    onOpenScheduledJobs = {},
                    onOpenReorderPinned = {},
                    onToggleSection = {},
                    categoryActions = ChatCategoryActions(onToggleFold = {}, onMove = { _, _, _ -> }, onPrompt = {}),
                    onOpenChat = { id, profile -> opened += id to profile },
                    onAction = { session, action -> actions += session to action },
                    onRefresh = {},
                    onClearError = {},
                    offersDesktop = false,
                    onRetireDesktopOffer = {},
                    contentSearch = contentSearch,
                    onSearchContent = viewModel::searchContent,
                )
            }
        }
        settle()
    }

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400)
        // The debounce is a coroutine delay on the main looper.
        org.robolectric.shadows.ShadowLooper.idleMainLooper(400, java.util.concurrent.TimeUnit.MILLISECONDS)
        compose.waitForIdle()
    }

    private fun text(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
    private fun count(text: String, expected: Int) =
        compose.onAllNodesWithText(text, useUnmergedTree = true).assertCountEquals(expected)

    @Test fun `a chat found by its messages shows under In messages and opens`() {
        connection.searchHandler = { _, _ ->
            Json.parseToJsonElement(
                """{"results":[{"session_id":"tip","title":"Bin day","snippet":"put the >>>recycling<<< out"}]}""",
            ).jsonObject
        }
        show("recycling", chat("a", "Groceries"))
        text("In messages").assertExists()
        text("put the recycling out").assertExists()
        count("No matching chats", 0)
        text("Bin day").performClick()
        assertEquals(listOf<Pair<String, String?>>("tip" to "default"), opened)
    }

    private fun answer(vararg ids: String) {
        connection.searchHandler = { _, _ ->
            val rows = ids.joinToString(",") { """{"session_id":"$it","title":"Hit $it","snippet":"about $it"}""" }
            Json.parseToJsonElement("""{"results":[$rows]}""").jsonObject
        }
    }

    @Test fun `under a filter only its chats show under In messages`() {
        answer("unread", "read", "unlisted")
        show(
            "recycling", chat("unread", "Groceries").copy(unread = true), chat("read", "Garden"),
            filter = LocalChatFilter.Unread,
        )
        text("about unread").assertExists()
        count("about read", 0)
        count("about unlisted", 0)
    }

    @Test fun `a profile change runs the search again`() {
        answer("tip")
        show("recycling")
        compose.runOnIdle { viewModel.switchProfile("alpha") }
        settle()
        settle()
        assertEquals(listOf("recycling" to "default", "recycling" to "alpha"), connection.searchCalls)
    }

    @Test fun `a message match's actions get the chat's own title`() {
        answer("a")
        show("recycling", chat("a", ""))
        text("Hit a").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Rename…").performClick()
        assertEquals(listOf("" to SessionAction.Rename), actions.map { it.first.title to it.second })
    }

    @Test fun `an older Hermes keeps the title search and shows no error`() {
        connection.searchHandler = { _, _ -> throw DashboardHttpException(404, "Not Found") }
        show("groc", chat("a", "Groceries"))
        text("Groceries").assertExists()
        count("In messages", 0)
        count("Not Found", 0)
        assertEquals(listOf("groc" to "default"), connection.searchCalls)
    }
}
