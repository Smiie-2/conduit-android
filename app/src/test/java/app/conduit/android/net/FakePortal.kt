package app.conduit.android.net

import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.RegistryStorage
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** A Nous portal on MockWebServer; the real one is never contacted. */
class FakePortal(val storage: RegistryStorage = InMemoryRegistryStorage()) {
    val server = MockWebServer()
    val requests = CopyOnWriteArrayList<Pair<String, String>>()
    var agents = """[{"id":"agent-1","name":"Furina","status":"RUNNING","dashboardUrl":"https://furina.agents.test/?x=1"}]"""
    var clock = 1_800_000_000_000L

    /** Answers the next token requests before the default does. */
    val tokenAnswers = mutableListOf<MockResponse>()

    /** Answers the next agent lists before the default does. */
    val listAnswers = mutableListOf<MockResponse>()

    /** Runs while a request is out, before it is answered. */
    var whileOut: (RecordedRequest) -> Unit = {}

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                requests += path to body
                whileOut(request)
                return when {
                    path == "/api/agents" && listAnswers.isNotEmpty() -> listAnswers.removeAt(0)
                    path == "/api/agents" -> json("""{"org":{"name":"Team Teyvat","isPersonal":false},"agents":$agents}""")
                    path != "/api/oauth/token" -> MockResponse().setResponseCode(404)
                    tokenAnswers.isNotEmpty() -> tokenAnswers.removeAt(0)
                    "token-exchange" in body -> json("""{"access_token":"agent-bearer","expires_in":900}""")
                    else -> json("""{"access_token":"portal-access","refresh_token":"portal-refresh","expires_in":900}""")
                }
            }
        }
        server.start()
    }

    val url: String get() = server.url("/").toString().trimEnd('/')

    fun cloud() = HermesCloud({ storage }, url) { clock }

    fun tokenRequests() = requests.filter { it.first == "/api/oauth/token" }.map { it.second }

    companion object {
        fun json(body: String, code: Int = 200): MockResponse = MockResponse().setResponseCode(code).setBody(body)
    }
}
