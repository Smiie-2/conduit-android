package app.conduit.android.net

import app.conduit.android.net.FakePortal.Companion.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Cases from iOS `HermesCloudTests`, plus the browser sign-in's loopback rules. */
class HermesCloudTest {
    private val portal = FakePortal()
    private val cloud by lazy { portal.cloud() }

    @After fun tearDown() = portal.server.shutdown()

    private fun signIn() = runBlocking { cloud.finishSignIn("code", "verifier", REDIRECT) }

    private inline fun <reified E : HermesCloudError> refused(noinline block: suspend () -> Unit): E =
        assertThrows(E::class.java) { runBlocking { block() } }

    private fun field(body: String, name: String) =
        Json.parseToJsonElement(body).jsonObject[name]?.jsonPrimitive?.content

    @Test
    fun `agent addresses are https without query or credentials`() {
        assertEquals("https://a.agents.test", HermesCloud.agentAddress("https://a.agents.test/?x=1#y"))
        assertEquals("https://a.agents.test/base", HermesCloud.agentAddress("https://a.agents.test/base/"))
        assertEquals("http://127.0.0.1:9119", HermesCloud.agentAddress("http://127.0.0.1:9119"))
        assertNull(HermesCloud.agentAddress("http://a.agents.test"))
        assertNull(HermesCloud.agentAddress("https://user:pass@a.agents.test"))
        assertNull(HermesCloud.agentAddress("ftp://a.agents.test"))
    }

    @Test
    fun `the authorize page asks for Hermes Desktop's client and the agent scopes`() {
        val url = HermesCloud().authorizeUrl("challenge", REDIRECT, "st")
        assertTrue(url, url.startsWith("https://portal.nousresearch.com/oauth/authorize?"))
        assertTrue(url, "scope=agents%3Aread%20agents%3Aconnect" in url)
        val query = url.toHttpUrl()
        assertEquals("code", query.queryParameter("response_type"))
        assertEquals("hermes-desktop", query.queryParameter("client_id"))
        assertEquals(REDIRECT, query.queryParameter("redirect_uri"))
        assertEquals("st", query.queryParameter("state"))
        assertEquals("challenge", query.queryParameter("code_challenge"))
        assertEquals("S256", query.queryParameter("code_challenge_method"))
    }

    @Test
    fun `the list names the team, and only a listed address is an agent's`() {
        portal.agents = """[{"id":"agent-1","name":"Furina","status":"RUNNING","dashboardUrl":"https://furina.agents.test/?x=1"},
            {"id":"agent-2","status":"STOPPED","isSleeping":true,"dashboardUrl":"https://asleep.agents.test"},
            {"id":"agent-3","status":"provisioning"},
            {"id":"agent-4","status":"ERROR","dashboardUrl":"http://plain.agents.test"}]"""
        val listing = signIn()

        assertEquals("Team Teyvat", listing.team)
        assertEquals(listOf("Furina", "agent-2", "agent-3", "agent-4"), listing.agents.map { it.name })
        assertEquals("https://furina.agents.test", listing.agents[0].url)
        assertEquals(
            listOf(
                null, "Asleep, wakes when you open it", "This agent has no dashboard to open yet.",
                "This agent has no dashboard to open yet.",
            ),
            listing.agents.map { it.stateText },
        )
        assertTrue(cloud.signedIn.value)
        runBlocking {
            assertEquals("agent-1", cloud.agentListed("https://furina.agents.test"))
            assertNull(cloud.agentListed("https://elsewhere.agents.test"))
        }
    }

    @Test
    fun `a grant is minted by exchange, only for the agent listed at that address`() {
        signIn()
        val grant = runBlocking { cloud.agentGrant("agent-1", FURINA) }

        assertEquals("agent-bearer", grant.accessToken)
        assertEquals("", grant.refreshToken)
        assertEquals("agent-1", grant.cloudAgent)
        assertEquals("agent-1", grant.userId)
        assertEquals("hermes-cloud-agent", grant.provider)
        assertEquals(portal.clock / 1000 + 900, grant.expiresAt)
        val body = portal.tokenRequests().last()
        assertEquals("urn:ietf:params:oauth:grant-type:token-exchange", field(body, "grant_type"))
        assertEquals("portal-access", field(body, "subject_token"))
        assertEquals("urn:ietf:params:oauth:token-type:access_token", field(body, "subject_token_type"))
        assertEquals("agent:agent-1", field(body, "audience"))
        assertEquals("hermes-desktop", field(body, "client_id"))

        val sent = portal.tokenRequests().size
        refused<HermesCloudError.NotListed> { cloud.agentGrant("agent-2", FURINA) }
        refused<HermesCloudError.NotListed> { cloud.agentGrant("agent-1", "https://elsewhere.agents.test") }
        assertEquals("no exchange for another address", sent, portal.tokenRequests().size)
    }

    @Test
    fun `a stale listing is read again before a grant`() {
        signIn()
        portal.clock += 6 * 60_000
        portal.agents = "[]"
        portal.requests.clear()

        refused<HermesCloudError.NotListed> { cloud.agentGrant("agent-1", FURINA) }

        assertEquals(listOf("/api/agents"), portal.requests.map { it.first })
    }

    @Test
    fun `a rotated refresh token is kept, and a refused one ends the sign-in`() {
        signIn()
        portal.clock += 880_000
        portal.tokenAnswers += json("""{"access_token":"new-access","refresh_token":"new-refresh","expires_in":900}""")
        var sent = ""
        portal.whileOut = { if (it.path == "/api/agents") sent = it.getHeader("Authorization").orEmpty() }
        runBlocking { portal.cloud().listAgents() }

        assertEquals("portal-refresh", field(portal.tokenRequests().last(), "refresh_token"))
        assertEquals("Bearer new-access", sent)
        assertTrue("new-refresh" in portal.storage.read().orEmpty())

        val later = portal.cloud()
        portal.clock += 880_000
        portal.tokenAnswers += json("""{"error":"invalid_grant"}""", 400)
        refused<HermesCloudError.SignInEnded> { later.listAgents() }
        assertFalse(later.signedIn.value)
        assertFalse("new-refresh" in portal.storage.read().orEmpty())
    }

    @Test
    fun `the portal's wait holds without asking again, clamped and never shortened`() {
        signIn()
        portal.tokenAnswers += json("""{"error":"slow_down"}""", 429).setHeader("Retry-After", "999999999999")
        assertEquals(900, refused<HermesCloudError.Wait> { cloud.agentGrant("agent-1", FURINA) }.seconds)

        portal.requests.clear()
        portal.clock += 100_000
        assertEquals(800, refused<HermesCloudError.Wait> { cloud.agentGrant("agent-1", FURINA) }.seconds)
        assertTrue(portal.requests.isEmpty())
    }

    @Test
    fun `a list or a grant landing after sign-out is discarded`() {
        signIn()
        portal.whileOut = { cloud.signOut() }
        refused<HermesCloudError.Cancelled> { cloud.listAgents() }
        assertFalse(cloud.signedIn.value)
        assertFalse("portal-access" in portal.storage.read().orEmpty())

        portal.whileOut = {}
        signIn()
        portal.whileOut = { cloud.signOut() }
        refused<HermesCloudError.Cancelled> { cloud.agentGrant("agent-1", FURINA) }
        assertFalse(cloud.signedIn.value)
        runBlocking { assertNull(cloud.agentListed(FURINA)) }
    }

    @Test
    fun `a sign-in answered after sign-out keeps nothing`() {
        portal.whileOut = { cloud.signOut() }
        assertThrows(HermesCloudError.Cancelled::class.java) { signIn() }
        assertFalse(cloud.signedIn.value)
        assertFalse("portal-refresh" in portal.storage.read().orEmpty())
    }

    @Test
    fun `a redirecting portal takes no token anywhere else`() {
        signIn()
        val elsewhere = MockWebServer().apply { enqueue(MockResponse()); start() }
        portal.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url("/").toString())
        }
        assertEquals(307, refused<HermesCloudError.Http> { cloud.listAgents() }.status)
        assertEquals(0, elsewhere.requestCount)
        elsewhere.shutdown()
    }

    @Test
    fun `an answer with no list in it forgets no address`() {
        signIn()
        portal.listAnswers += json("{}")
        refused<HermesCloudError.Unreadable> { cloud.listAgents() }
        assertEquals("agent-1", runBlocking { cloud.agentListed(FURINA) })
    }

    // --- the portal's token: renewed once, by one caller ---

    private val newTokens = json("""{"access_token":"new-access","refresh_token":"new-refresh","expires_in":900}""")

    private fun unauthorized() = MockResponse().setResponseCode(401)

    private fun grantTypes() = portal.tokenRequests().map { field(it, "grant_type")!!.substringAfterLast(':') }

    @Test
    fun `a refused exchange renews the portal token and asks once more`() {
        signIn()
        portal.requests.clear()
        portal.tokenAnswers += listOf(json("""{"error":"invalid_grant"}""", 400), newTokens)

        assertEquals("agent-bearer", runBlocking { cloud.agentGrant("agent-1", FURINA) }.accessToken)

        assertEquals(listOf("token-exchange", "refresh_token", "token-exchange"), grantTypes())
        assertEquals("new-access", field(portal.tokenRequests().last(), "subject_token"))
    }

    @Test
    fun `a second refused exchange means the agent is out of reach`() {
        signIn()
        portal.requests.clear()
        portal.tokenAnswers += listOf(
            json("""{"error":"invalid_grant"}""", 400), newTokens, json("""{"error":"invalid_grant"}""", 400),
        )

        refused<HermesCloudError.AccessLost> { cloud.agentGrant("agent-1", FURINA) }

        assertEquals(listOf("token-exchange", "refresh_token", "token-exchange"), grantTypes())
        assertTrue(cloud.signedIn.value)
    }

    @Test
    fun `a list refused once is asked again with a renewed token`() {
        signIn()
        portal.requests.clear()
        portal.listAnswers += unauthorized()
        portal.tokenAnswers += newTokens

        assertEquals(1, runBlocking { cloud.listAgents() }.agents.size)

        assertEquals(listOf("/api/agents", "/api/oauth/token", "/api/agents"), portal.requests.map { it.first })
    }

    @Test
    fun `a list refused with a renewed token ends the sign-in`() {
        signIn()
        portal.requests.clear()
        portal.listAnswers += listOf(unauthorized(), unauthorized())
        portal.tokenAnswers += newTokens

        refused<HermesCloudError.SignInEnded> { cloud.listAgents() }

        assertEquals(listOf("/api/agents", "/api/oauth/token", "/api/agents"), portal.requests.map { it.first })
        assertFalse(cloud.signedIn.value)
        assertFalse("new-refresh" in portal.storage.read().orEmpty())
    }

    @Test
    fun `two callers spend the rotating refresh token once`() {
        signIn()
        portal.requests.clear()
        portal.clock += 880_000
        portal.tokenAnswers += newTokens
        portal.whileOut = { if (it.path == "/api/oauth/token") Thread.sleep(500) }

        runBlocking {
            val first = async(Dispatchers.IO) { cloud.listAgents() }
            val second = async(Dispatchers.IO) { cloud.listAgents() }
            first.await()
            second.await()
        }

        assertEquals(listOf("refresh_token"), grantTypes())
    }

    @Test
    fun `a caller that leaves mid-refresh doesn't lose the rotated token`() {
        signIn()
        portal.clock += 880_000
        portal.tokenAnswers += newTokens
        val out = CountDownLatch(1)
        val answer = CountDownLatch(1)
        portal.whileOut = {
            if (it.path == "/api/oauth/token") {
                out.countDown()
                answer.await(5, TimeUnit.SECONDS)
            }
        }

        runBlocking {
            val caller = launch(Dispatchers.IO) { cloud.listAgents() }
            assertTrue(out.await(5, TimeUnit.SECONDS))
            caller.cancel()
            answer.countDown()
            caller.join()
        }

        assertTrue("new-refresh" in portal.storage.read().orEmpty())
    }

    @Test
    fun `tokens are never printed`() {
        val printed = ByteArrayOutputStream()
        val (out, err) = System.out to System.err
        System.setOut(PrintStream(printed))
        System.setErr(PrintStream(printed))
        val said = mutableListOf<String>()
        try {
            signIn()
            val grant = runBlocking { cloud.agentGrant("agent-1", FURINA) }
            said += grant.toString()
            portal.tokenAnswers += json("""{"error":"portal-access portal-refresh"}""", 500)
            said += refused<HermesCloudError.Http> { cloud.agentGrant("agent-1", FURINA) }.stackTraceToString()
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        val all = said.joinToString() + printed
        for (secret in listOf("agent-bearer", "portal-access", "portal-refresh")) assertFalse(secret, secret in all)
    }

    // --- the browser sign-in ---

    /** The browser following the portal's redirect to the loopback listener. */
    private fun get(url: String): Int =
        OkHttpClient().newCall(Request.Builder().url(url).build()).execute().use { it.code }

    private fun reachable(host: String, port: Int) = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 500) }
        true
    } catch (e: IOException) {
        false
    }

    private fun redirectOf(authorizeUrl: String) =
        authorizeUrl.toHttpUrl().queryParameter("redirect_uri")!!.toHttpUrl()

    @Test
    fun `the code is taken only with this sign-in's state, and redeemed with its PKCE verifier`() = runBlocking {
        val opened = CompletableDeferred<String>()
        val result = async(Dispatchers.IO) { cloud.signInWithBrowser({ opened.complete(it) }, timeoutMs = 10_000) }
        val authorize = withTimeout(5_000) { opened.await() }
        val redirect = redirectOf(authorize)
        val state = authorize.toHttpUrl().queryParameter("state")!!
        assertEquals("127.0.0.1", redirect.host)
        assertEquals("/callback", redirect.encodedPath)
        assertTrue(reachable("127.0.0.1", redirect.port))
        // Bound to 127.0.0.1 alone: other addresses of the phone, loopback ones too, are refused.
        assertFalse(reachable("127.0.0.2", redirect.port))
        assertFalse(reachable("::1", redirect.port))

        assertEquals(400, get("$redirect?code=forged&state=wrong"))
        assertEquals(400, get("$redirect?code=forged"))
        assertTrue("a forged callback redeems nothing", portal.requests.isEmpty())

        assertEquals(200, get("$redirect?code=real&state=$state"))
        assertEquals(1, result.await()?.agents?.size)

        val body = portal.tokenRequests().single()
        assertEquals("authorization_code", field(body, "grant_type"))
        assertEquals("real", field(body, "code"))
        assertEquals(redirect.toString(), field(body, "redirect_uri"))
        assertEquals(
            authorize.toHttpUrl().queryParameter("code_challenge"),
            NativeOAuthFlow.pkceChallenge(field(body, "code_verifier")!!),
        )
        assertFalse("closed after success", reachable("127.0.0.1", redirect.port))
    }

    @Test
    fun `cancelling closes the loopback server`() = runBlocking {
        val opened = CompletableDeferred<String>()
        val job = launch(Dispatchers.IO) { cloud.signInWithBrowser({ opened.complete(it) }, timeoutMs = 10_000) }
        val port = redirectOf(withTimeout(5_000) { opened.await() }).port
        assertTrue(reachable("127.0.0.1", port))

        job.cancelAndJoin()

        assertFalse(reachable("127.0.0.1", port))
    }

    @Test
    fun `a timeout closes the loopback server`() = runBlocking {
        var port = 0
        val listing = cloud.signInWithBrowser({ port = redirectOf(it).port }, timeoutMs = 200)

        assertNull(listing)
        assertTrue(port > 0)
        assertFalse(reachable("127.0.0.1", port))
    }

    private companion object {
        const val REDIRECT = "http://127.0.0.1:5000/callback"
        const val FURINA = "https://furina.agents.test"
    }
}
