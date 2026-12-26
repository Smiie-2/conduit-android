package app.conduit.android.net

import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.RegistryStorage
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

data class HermesCloudAgent(
    val id: String,
    val name: String,
    /** The portal's word for its state (RUNNING, STOPPED, …). */
    val status: String,
    /** Its dashboard address, or null while it has none to open. */
    val url: String?,
    /** Asleep, and woken by opening it. */
    val sleeping: Boolean,
) {
    /** The agent's state in words, or null when it's running. */
    val stateText: String?
        get() = when {
            url == null -> tr("This agent has no dashboard to open yet.")
            sleeping -> tr("Asleep, wakes when you open it")
            else -> when (status.uppercase()) {
                "", "RUNNING", "READY", "ACTIVE" -> null
                "ERROR", "FAILED" -> tr("Not working")
                else -> status.lowercase().replaceFirstChar { it.uppercase() }
            }
        }
}

/** [team] is named only when the account isn't a personal one. */
data class HermesCloudListing(val team: String?, val agents: List<HermesCloudAgent>)

sealed class HermesCloudError : Exception() {
    /** There is no portal sign-in (any more). */
    object SignInEnded : HermesCloudError()
    object AccessLost : HermesCloudError()
    object NotListed : HermesCloudError()
    object InsecureAddress : HermesCloudError()
    data class Wait(val seconds: Int) : HermesCloudError()
    object Unreachable : HermesCloudError()
    data class Http(val status: Int) : HermesCloudError()
    object Unreadable : HermesCloudError()

    /** A sign-in or sign-out happened while the request was out: its answer is nobody's. */
    object Cancelled : HermesCloudError()

    /** Whether the agent's grant is gone. A wait or a failed request keeps it for the next try. */
    val endsSignIn: Boolean
        get() = this == SignInEnded || this == AccessLost || this == NotListed || this == InsecureAddress

    override val message: String
        get() = when (this) {
            SignInEnded -> tr("Your Hermes Cloud sign-in has ended. Sign in to Hermes Cloud again.")
            AccessLost -> tr("Your Hermes Cloud account can no longer reach this agent.")
            NotListed -> tr("Hermes Cloud no longer lists this agent at this address. Sign in to it again from Hermes Cloud.")
            InsecureAddress -> tr("Hermes Cloud dashboards are reached over HTTPS.")
            is Wait -> trf("Hermes Cloud asked Conduit to wait %s s before connecting again.", seconds.toString())
            Unreachable -> tr("Couldn’t reach Hermes Cloud. Check your connection and try again.")
            is Http -> trf("Hermes Cloud couldn’t answer (HTTP %s). Try again in a moment.", status.toString())
            Unreadable -> tr("Hermes Cloud sent an answer Conduit can’t read.")
            Cancelled -> tr("Sign-in was cancelled.")
        }
}

/**
 * Hermes Cloud (iOS `HermesCloudPortal`): one sign-in to the Nous portal, then
 * the agents it hosts for that account. Conduit signs in as the portal's public
 * client for Hermes Desktop (RFC 8252 loopback + PKCE), so the consent page
 * names Hermes Desktop. The portal's list is the only authority for which
 * address is which agent. An agent's dashboard gets a bearer the portal mints
 * for that agent (token exchange, RFC 8693); portal tokens go to [portal] only.
 * Nothing here is logged.
 */
class HermesCloud(
    openStorage: () -> RegistryStorage = { InMemoryRegistryStorage() },
    val portal: String = DEFAULT_PORTAL,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class Tokens(val accessToken: String, val refreshToken: String, val expiresAt: Long) {
        override fun toString() = "Tokens(<redacted>)"
    }

    /** What is kept between launches: the portal sign-in and the agent at each address it last listed. */
    @Serializable
    private data class State(
        val portal: String,
        val tokens: Tokens? = null,
        val bindings: Map<String, String> = emptyMap(),
        val listedAt: Long = 0,
    )

    /** The portal's refusal as it was read. */
    private class Refused(val status: Int, val code: String?, val retryAfter: Int) : Exception() {
        val limited get() = status == 429 || code == "slow_down"
    }

    private val storage by lazy(openStorage)
    private val json = Json { ignoreUnknownKeys = true }

    // Its own client: no redirect carries a token elsewhere, and the dashboard's extra headers stay out.
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private var current: State? = null

    /** Bumped on every sign-in and sign-out, so an answer that lands after one is dropped. */
    @Volatile private var epoch = 0

    /** No token request goes before this: the portal asked to wait. */
    private var notBefore = 0L

    /** The portal rotates its refresh token, so one refresh goes at a time. */
    private val refreshing = Mutex()

    private val state: State
        get() = synchronized(lock) {
            current ?: (
                storage.read()?.let { runCatching { json.decodeFromString<State>(it) }.getOrNull() }
                    // A sign-in kept for another portal isn't this one's.
                    ?.takeIf { it.portal == portal }
                    ?: State(portal)
                ).also { current = it }
        }

    // Under [lock] too: a second monitor here could deadlock against a write.
    private val signedInState by lazy(lock) { MutableStateFlow(state.tokens != null) }
    val signedIn: StateFlow<Boolean> get() = signedInState.asStateFlow()

    private fun write(next: State) {
        current = next
        storage.write(json.encodeToString(State.serializer(), next))
        signedInState.value = next.tokens != null
    }

    /** Writes [change] unless a sign-in or sign-out came after [sent]. */
    private fun commit(sent: Int, change: State.() -> State) = synchronized(lock) {
        if (sent != epoch) throw HermesCloudError.Cancelled
        write(state.change())
    }

    fun authorizeUrl(challenge: String, redirectUri: String, state: String): String =
        "$portal/oauth/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", CLIENT_ID)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("scope", SCOPE)
            .build()
            .toString()

    /**
     * The portal's browser sign-in: a loopback listener, the authorize page
     * [open] shows, then the code's redemption. [onCode] says the browser came
     * back. Null when nothing came within [timeoutMs]; the listener closes
     * however this ends.
     */
    suspend fun signInWithBrowser(
        open: (String) -> Unit,
        onCode: () -> Unit = {},
        timeoutMs: Long = 5 * 60_000L,
    ): HermesCloudListing? {
        val pkce = NativeOAuthFlow.generatePkce()
        val expected = NativeOAuthFlow.randomState()
        val server = LoopbackCallbackServer(expected)
        try {
            val redirect = NativeOAuthFlow.redirectUri(server.start())
            open(authorizeUrl(pkce.challenge, redirect, expected))
            val code = withTimeoutOrNull(timeoutMs) { server.awaitCode() } ?: return null
            onCode()
            return finishSignIn(code, pkce.verifier, redirect)
        } finally {
            server.stop()
        }
    }

    /** Redeems the browser's code, keeps the sign-in, then lists the agents. */
    suspend fun finishSignIn(code: String, verifier: String, redirectUri: String): HermesCloudListing {
        val sent = synchronized(lock) { ++epoch }
        waitOutLimit()
        val tokens = try {
            tokensOf(
                ask(
                    sent,
                    tokenRequest(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "code_verifier" to verifier,
                        "redirect_uri" to redirectUri,
                    ),
                ),
            )
        } catch (e: Refused) {
            throw failed(e)
        }
        // Another team's sign-in lists other agents: what the last one listed is forgotten.
        commit(sent) { State(portal, tokens) }
        return listAgents()
    }

    /** Forgets the portal sign-in here. Dashboards already connected keep their grants until those run out. */
    fun signOut() = synchronized(lock) {
        epoch++
        write(State(portal))
    }

    /** `GET /api/agents`: the account's agents, whose addresses replace every one kept before. */
    suspend fun listAgents(): HermesCloudListing {
        val sent = epoch
        val body = withPortalToken(
            sent,
            stale = { it.status == 401 },
            refused = { e, token -> if (e.status == 401) endSignIn(token, sent) else failed(e) },
        ) { token ->
            ask(sent, Request.Builder().url("$portal/api/agents").header("Authorization", "Bearer $token"))
        }
        val at = now()
        val bindings = mutableMapOf<String, String>()
        // An answer with no list in it is not an empty one, which would forget every address.
        val rows = body["agents"] as? JsonArray ?: throw HermesCloudError.Unreadable
        val agents = rows.mapNotNull { row ->
            val agent = row as? JsonObject ?: return@mapNotNull null
            val id = agent.text("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val url = agent.text("dashboardUrl")?.let(::agentAddress)
            if (url != null) bindings[url] = id
            HermesCloudAgent(
                id = id,
                name = agent.text("name")?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                status = agent.text("status").orEmpty(),
                url = url,
                sleeping = agent.flag("isSleeping"),
            )
        }
        commit(sent) { if (tokens == null) this else copy(bindings = bindings, listedAt = at) }
        val org = body["org"] as? JsonObject
        val team = org?.text("name")?.trim()?.takeIf { it.isNotEmpty() && !org.flag("isPersonal") }
        return HermesCloudListing(team, agents)
    }

    /** The agent the portal lists at [address], asked again once the last list is a few minutes old. */
    private suspend fun boundAgent(address: String): String? {
        state.bindings[address]?.takeIf { now() - state.listedAt <= BINDING_MAX_AGE_MS }?.let { return it }
        if (state.tokens == null) return null
        listAgents()
        return state.bindings[address]
    }

    /** Whether the last list, however old, names [url] as an agent's. Asks nobody. */
    fun hasListed(url: String): Boolean =
        state.tokens != null && agentAddress(url)?.let { it in state.bindings } == true

    /** For a typed address: any failure says no, and the dashboard's own sign-in goes on. */
    suspend fun agentListed(url: String): String? {
        if (!signedIn.value) return null
        return try {
            agentAddress(url)?.let { boundAgent(it) }
        } catch (e: HermesCloudError) {
            null
        }
    }

    /**
     * A grant for [agent]'s dashboard at [url], minted only while the portal
     * lists that agent at that address. `invalid_grant` may be a portal token
     * that just ran out, so it gets one renewed token first.
     */
    suspend fun agentGrant(agent: String, url: String): AuthMode.Bearer {
        val address = agentAddress(url) ?: throw HermesCloudError.InsecureAddress
        waitOutLimit()
        val sent = epoch
        if (boundAgent(address) != agent) throw HermesCloudError.NotListed
        val body = withPortalToken(
            sent,
            stale = { !it.limited && it.code != "invalid_target" && (it.code == "invalid_grant" || it.status == 401) },
            refused = { e, subject ->
                when {
                    e.limited -> failed(e)
                    e.code == "invalid_target" || e.code == "invalid_grant" || e.status == 403 -> HermesCloudError.AccessLost
                    e.status == 401 -> endSignIn(subject, sent)
                    else -> failed(e)
                }
            },
        ) { subject ->
            waitOutLimit()
            ask(
                sent,
                tokenRequest(
                    "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                    "subject_token" to subject,
                    "subject_token_type" to "urn:ietf:params:oauth:token-type:access_token",
                    "audience" to "agent:$agent",
                ),
            )
        }
        val token = body.bearer()
        return AuthMode.Bearer(token, "", expiresAt(body, token), AGENT_PROVIDER, agent, agent)
    }

    /**
     * Makes [call] with the portal's access token, and once more with a renewed
     * one when the refusal is one a [stale] token explains.
     */
    private suspend fun <T> withPortalToken(
        sent: Int,
        stale: (Refused) -> Boolean,
        refused: (Refused, String) -> HermesCloudError,
        call: suspend (String) -> T,
    ): T {
        var token = accessToken() ?: throw ended(sent)
        try {
            stillSignedIn(sent)
            return try {
                call(token)
            } catch (e: Refused) {
                if (!stale(e)) throw e
                val next = accessToken(rejected = token) ?: throw ended(sent)
                if (next == token) throw e
                token = next
                stillSignedIn(sent)
                call(token)
            }
        } catch (e: Refused) {
            throw refused(e, token)
        }
    }

    /**
     * The portal's access token, renewed when near its end or when [rejected]
     * is the one the portal just refused; null once there is no sign-in.
     */
    private suspend fun accessToken(rejected: String? = null): String? = refreshing.withLock {
        val tokens = state.tokens ?: return null
        val usable = if (rejected != null) tokens.accessToken != rejected else tokens.expiresAt > now() / 1000 + 60
        if (usable) return tokens.accessToken
        waitOutLimit()
        val sent = epoch
        // A caller that leaves mustn't lose the rotated token the portal is about to send.
        withContext(NonCancellable) {
            try {
                val next = tokensOf(
                    ask(sent, tokenRequest("grant_type" to "refresh_token", "refresh_token" to tokens.refreshToken)),
                )
                commit(sent) { copy(tokens = next) }
                next.accessToken
            } catch (e: Refused) {
                val over = e.status == 401 ||
                    (e.status == 400 && (e.code == "invalid_grant" || e.code == "unauthorized_client"))
                if (!over) throw failed(e)
                commit(sent) { copy(tokens = null) }
                null
            }
        }
    }

    private fun stillSignedIn(sent: Int) {
        if (sent != epoch) throw HermesCloudError.Cancelled
    }

    private fun ended(sent: Int): HermesCloudError =
        if (sent == epoch) HermesCloudError.SignInEnded else HermesCloudError.Cancelled

    /** The portal refused a token it had just renewed: the sign-in and its addresses are over. */
    private fun endSignIn(refused: String, sent: Int): HermesCloudError = synchronized(lock) {
        val kept = state.tokens?.accessToken
        // A newer sign-in, or a renewal by another request, stands.
        if (sent != epoch || (kept != null && kept != refused)) return HermesCloudError.Cancelled
        epoch++
        write(State(portal))
        HermesCloudError.SignInEnded
    }

    private fun waitLeft(): Int = ceil((notBefore - now()) / 1000.0).toInt()

    private fun waitOutLimit() {
        val left = waitLeft()
        if (left > 0) throw HermesCloudError.Wait(left)
    }

    private fun failed(e: Refused): HermesCloudError {
        if (!e.limited) return HermesCloudError.Http(e.status)
        // A shorter answer never cuts a longer wait already asked for.
        notBefore = maxOf(notBefore, now() + e.retryAfter * 1000L)
        return HermesCloudError.Wait(maxOf(waitLeft(), 1))
    }

    private fun tokenRequest(vararg fields: Pair<String, String>): Request.Builder {
        val body = JsonObject((fields.toList() + ("client_id" to CLIENT_ID)).associate { it.first to JsonPrimitive(it.second) })
        return Request.Builder().url("$portal/api/oauth/token")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
    }

    /** One request sent under sign-in [sent]; whatever lands after a sign-out or sign-in is dropped. */
    private suspend fun ask(sent: Int, request: Request.Builder): JsonObject = try {
        send(request.header("Accept", "application/json").build())
    } catch (e: IOException) {
        throw HermesCloudError.Unreachable
    } finally {
        stillSignedIn(sent)
    }

    private suspend fun send(request: Request): JsonObject = withContext(Dispatchers.IO) {
        val call = client.newCall(request)
        withCancellableCall(call) {
            call.execute().use { response ->
                val source = response.body?.source() ?: throw HermesCloudError.Unreadable
                if (source.request(MAX_RESPONSE_BYTES + 1)) throw HermesCloudError.Unreadable
                val body = runCatching { Json.parseToJsonElement(source.readUtf8()) as? JsonObject }.getOrNull()
                if (!response.isSuccessful) {
                    val header = response.header("Retry-After")?.trim()
                    val seconds = header?.toDoubleOrNull()?.takeIf { it >= 0 }
                        ?: response.headers.getDate("Retry-After")?.let { (it.time - now()) / 1000.0 }
                        ?: 60.0
                    throw Refused(response.code, body?.text("error"), ceil(seconds).coerceIn(1.0, 900.0).toInt())
                }
                body ?: throw HermesCloudError.Unreadable
            }
        }
    }

    private fun tokensOf(body: JsonObject): Tokens {
        val access = body.bearer()
        val refresh = body.text("refresh_token")?.takeIf { it.isNotBlank() } ?: throw HermesCloudError.Unreadable
        return Tokens(access, refresh, expiresAt(body, access))
    }

    /** `expires_in`, else the JWT's `exp`, else five minutes. */
    private fun expiresAt(body: JsonObject, token: String): Long {
        val nowSeconds = now() / 1000
        val expiresIn = (body["expires_in"] as? JsonPrimitive)?.doubleOrNull
        if (expiresIn != null && expiresIn > 0) return nowSeconds + expiresIn.toLong()
        val exp = runCatching {
            val claims = String(Base64.getUrlDecoder().decode(token.split(".").also { require(it.size == 3) }[1]))
            ((Json.parseToJsonElement(claims) as JsonObject)["exp"] as JsonPrimitive).doubleOrNull?.toLong()
        }.getOrNull()
        return exp?.takeIf { it > 0 } ?: (nowSeconds + 300)
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.flag(name: String): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull == true

    /** The access token, taken only when it is visible ASCII. */
    private fun JsonObject.bearer(): String =
        text("access_token")?.takeIf { token -> token.isNotEmpty() && token.all { it in '!'..'~' } }
            ?: throw HermesCloudError.Unreadable

    companion object {
        const val DEFAULT_PORTAL = "https://portal.nousresearch.com"

        // Hermes Desktop's public client: Nous has not given Conduit one of its own.
        private const val CLIENT_ID = "hermes-desktop"
        private const val SCOPE = "agents:read agents:connect"
        private const val AGENT_PROVIDER = "hermes-cloud-agent"
        private const val BINDING_MAX_AGE_MS = 5 * 60_000L
        private const val MAX_RESPONSE_BYTES = 256 * 1024L

        /** The app's sign-in; in memory until `ConduitApp` opens the encrypted one. */
        @Volatile var shared = HermesCloud()

        /**
         * The form a dashboard address is compared in: https only (plain http on
         * loopback), no credentials, query or fragment.
         */
        fun agentAddress(url: String): String? {
            val parsed = url.trim().toHttpUrlOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            if (!parsed.isHttps && !DashboardUrl.isLoopbackHost(parsed.host)) return null
            return DashboardUrl.normalize(parsed.toString())
        }
    }
}
