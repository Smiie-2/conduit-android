package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOnScreenSyncTest {
    private data class RecordedCall(val profile: String, val sessionIds: List<String>, val holdSeconds: Int)

    @Test
    fun releasesEverySupersededHoldWhenOverlayClosesAfterBaseStopped() = runTest {
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<RecordedCall>()
        var blockNext = false
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            if (blockNext) {
                blockNext = false
                gate.await()
            }
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)

        sync.show("default", listOf("base-1"))
        runCurrent()
        assertEquals(listOf(RecordedCall("default", listOf("base-1"), 90)), calls)

        // Hold base-1's release in flight, transition through two overlays, then stop base & overlay.
        blockNext = true
        val overlayOwner = Any()
        sync.showOverlay(overlayOwner, "work", listOf("overlay-1"))
        runCurrent()
        val overlayOwner2 = Any()
        sync.showOverlay(overlayOwner2, "ops", listOf("overlay-2"))
        sync.clear()
        sync.clearOverlay(overlayOwner2)
        runCurrent()

        gate.complete(Unit)
        runCurrent()

        val releases = calls.filter { it.holdSeconds == 0 }.map { it.profile to it.sessionIds }
        assertTrue("Expected base-1 to be released, got $calls", ("default" to listOf("base-1")) in releases)
        assertTrue("Expected overlay-1 to be released, got $calls", ("work" to listOf("overlay-1")) in releases)
        assertTrue("Expected overlay-2 to be released, got $calls", ("ops" to listOf("overlay-2")) in releases)
    }

    @Test
    fun overlayReturningToBaseReleasesOnlyOverlayAndRenewsBase() = runTest {
        val calls = mutableListOf<RecordedCall>()
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)
        val owner = Any()
        sync.show("default", listOf("base-1"))
        sync.showOverlay(owner, "work", listOf("overlay-1"))
        sync.clearOverlay(owner)
        runCurrent()

        assertEquals(emptyList<RecordedCall>(), calls.filter { it.holdSeconds == 0 && it.sessionIds == listOf("base-1") })
        assertTrue(calls.any { it.holdSeconds == 0 && it.sessionIds == listOf("overlay-1") })
        assertTrue(calls.any { it.holdSeconds == 90 && it.sessionIds == listOf("base-1") })
    }

    @Test
    fun resetForDashboardChangeDropsPendingReleases() = runTest {
        val calls = mutableListOf<RecordedCall>()
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)
        sync.show("default", listOf("base-1"))
        sync.clear()
        sync.resetForDashboardChange()
        runCurrent()

        assertTrue("Expected reset to drop queued releases, got $calls", calls.isEmpty())
    }

    private fun recorder(posts: MutableList<String>, holds: MutableList<Int> = mutableListOf(), status: Int? = null) =
        DashboardRequest { method, path, profile, _, body ->
            val obj = body as JsonObject
            if (path == ChatOnScreenSync.CLEAR_PATH) {
                posts += "$method $profile $obj"
                status?.let { throw DashboardHttpException(it, "no route") }
            } else {
                holds += obj["hold_s"]!!.jsonPrimitive.int
            }
            JsonObject(emptyMap())
        }

    @Test
    fun showingAChatReportsItReadOnceAndRenewalsDoNot() = runTest {
        val posts = mutableListOf<String>()
        val holds = mutableListOf<Int>()
        val sync = ChatOnScreenSync(recorder(posts, holds), isSignedIn = { true }, scope = backgroundScope)

        sync.show("work", listOf("live-1", "stored-1"))
        runCurrent()
        advanceTimeBy(65_000)
        sync.show("work", listOf("live-1", "stored-1"))
        runCurrent()

        assertEquals(listOf("""POST work {"session_ids":["live-1","stored-1"],"kind":"completion"}"""), posts)
        assertTrue("Expected renewals, got $holds", holds.size >= 3)
    }

    @Test
    fun aNewChatIsReportedAndNothingStaleGoesOutAfterADashboardChange() = runTest {
        val posts = mutableListOf<String>()
        val sync = ChatOnScreenSync(recorder(posts), isSignedIn = { true }, scope = backgroundScope)
        sync.show("default", listOf("a"))
        runCurrent()
        sync.show("default", listOf("b"))
        runCurrent()
        assertEquals(2, posts.size)
        assertTrue(posts[1].contains("""["b"]"""))

        sync.show("default", listOf("c"))
        sync.resetForDashboardChange()
        runCurrent()
        assertEquals(2, posts.size)
    }

    @Test
    fun anOlderHostsMissingClearRouteIsIgnoredAndTheHoldStillGoesOut() = runTest {
        val posts = mutableListOf<String>()
        val holds = mutableListOf<Int>()
        val sync = ChatOnScreenSync(recorder(posts, holds, status = 404), isSignedIn = { true }, scope = backgroundScope)
        sync.show("default", listOf("a"))
        runCurrent()

        assertEquals(1, posts.size)
        assertEquals(listOf(90), holds)
    }

    @Test
    fun openingARoomReportsTheRoomRead() = runTest {
        val posts = mutableListOf<String>()
        val sync = ChatOnScreenSync(recorder(posts), isSignedIn = { true }, scope = backgroundScope)
        sync.reportRoomRead("work", "room-7")
        runCurrent()

        assertEquals(listOf("""POST work {"kind":"completion","room":"room-7"}"""), posts)
    }
}
