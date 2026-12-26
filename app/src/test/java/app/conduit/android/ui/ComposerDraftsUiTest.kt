package app.conduit.android.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ComposerDrafts
import app.conduit.android.data.GroupsApi
import app.conduit.android.location.SharingStorage
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h1200dp")
class ComposerDraftsUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val prefs = memoryPrefs()
    private val drafts = ComposerDrafts(kotlinx.coroutines.Dispatchers.Unconfined) { SharingStorage("drafts", prefs, null) }
    private var shown by mutableStateOf(true)

    private val connection = object : ConduitConnection by FakeConnection() {
        override fun groupsApi() = GroupsApi { method, _ ->
            val room = """{"room_id":"r1","name":"Bills","updated_at":2.0,"members":[{"member_id":"a","profile":"a","display_name":"A"}]}"""
            Json.parseToJsonElement(
                when (method) {
                    "groups.capabilities" -> """{"protocol_version":2,"driver":true,"methods":["groups.list","groups.create","groups.state","groups.send","groups.log","groups.disband"]}"""
                    "groups.list" -> """{"rooms":[$room]}"""
                    "groups.state" -> """{"room":$room}"""
                    else -> """{"events":[],"latest_seq":0,"has_more":false}"""
                },
            )
        }
    }

    private fun openRoom() {
        val saved = drafts.forDashboard("dash-a")
        composeRule.setContent {
            if (shown) GroupChatsScreen(connection, onBack = {}, initialRoomId = "r1", drafts = saved)
        }
        composeRule.waitForIdle()
    }

    private fun leaveAndReturn() {
        shown = false
        composeRule.waitForIdle()
        shown = true
        composeRule.waitForIdle()
    }

    @Test
    fun roomWordsSurviveLeavingTheRoom() {
        openRoom()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("for the room")
        leaveAndReturn()
        composeRule.onNodeWithText("for the room").assertExists()
    }

    @Test
    fun aRoomStillOpenAtSignOutWritesNothing() {
        openRoom()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("secret")
        assertEquals("secret", drafts.forDashboard("dash-a").get("room|r1")?.text)
        drafts.forgetDashboard("dash-a")
        composeRule.onNode(hasSetTextAction()).performTextReplacement("secret, more")
        composeRule.waitForIdle()
        assertEquals(null, drafts.forDashboard("dash-a").get("room|r1"))
    }

    @Test
    fun theLaunchSweepKeepsADraftedFileOlderThanThreeDays() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val old = System.currentTimeMillis() - 4L * 24 * 60 * 60 * 1000
        val (kept, stale) = listOf("kept", "stale").map { name ->
            File(AttachmentStaging.directory(app), name).apply { writeText("x"); setLastModified(old) }
        }
        AttachmentStaging.sweepStaleFiles(app, keeping = setOf(kept.absoluteFile))
        assertEquals(listOf(true, false), listOf(kept.exists(), stale.exists()))
    }
}
