package app.conduit.android

import android.os.Looper
import app.conduit.android.data.Credentials
import app.conduit.android.net.AuthMode
import java.security.Security
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * [ConduitApp] saves a side agent's answer with no chat on screen. It has its
 * own copy of the app's objects, as in [ChatCategoriesSignInTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ConduitApp::class, instrumentedPackages = ["app.conduit.android.sidesavetest"])
class SideAgentSaveTest {
    private val app get() = RuntimeEnvironment.getApplication() as ConduitApp

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path.orEmpty().startsWith("/api/ws")) MockResponse().withWebSocketUpgrade(Host())
                else MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}""")
        }
        start()
    }

    private class Host : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready"}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+|\"[^\"]*\")").find(text)?.groupValues?.get(1) ?: return
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{"task_id":"t1"}}""")
            if ("prompt.btw" in text) {
                webSocket.send(
                    """{"jsonrpc":"2.0","method":"event","params":{"type":"btw.complete","session_id":"live1","payload":{"task_id":"t1","text":"because"}}}""",
                )
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    @After fun tearDown() {
        app.connection.signOut()
        app.appScope.cancel()
        runCatching { server.shutdown() }
    }

    private fun waitUntil(done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!done() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    @Test fun `an answer is saved for its chat with no chat on screen`() {
        val url = server.url("/").toString().trimEnd('/')
        var started: Result<Unit>? = null
        CoroutineScope(Dispatchers.Main).launch {
            started = runCatching {
                app.connection.signIn(Credentials(url, AuthMode.Token("t")))
                app.connection.startSideAgent("live1", btw = true, text = "why?")
            }
        }
        waitUntil { started != null }
        started!!.getOrThrow()

        fun saved() = app.chatCache.localNotes.load(url).map { it.id to it.content }
        waitUntil { saved().isNotEmpty() }
        assertEquals(listOf("slash-side-t1" to "[btw]\nbecause"), saved())
    }

    companion object {
        @JvmStatic @BeforeClass fun addKeystore() {
            Security.addProvider(FakeKeystore())
        }

        @JvmStatic @AfterClass fun removeKeystore() {
            Security.removeProvider("AndroidKeyStore")
        }
    }
}
