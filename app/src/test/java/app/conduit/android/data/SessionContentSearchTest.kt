package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.ConnectionAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Full-text chat search, after iOS `SessionContentSearchTests`. */
class SessionContentSearchTest {

    private fun query(raw: String) = SessionContentSearch.searchableQuery(raw)

    private fun hits(body: String, query: String = "bin") =
        SessionContentSearch.hits(Json.parseToJsonElement(body).jsonObject, query)

    private fun results(vararg rows: String) = """{"results":[${rows.joinToString(",")}]}"""

    private fun chat(id: String, title: String = "Chat $id", root: String? = null, lineage: List<String> = emptyList()) =
        SessionSummary(
            id = id, title = title, preview = null, updatedAt = 1.0, profile = "default", archived = false,
            lineageRootId = root, lineageIds = lineage,
        )

    @Test fun `only searchable words are sent`() {
        assertNull(query(" a "))
        assertNull(query("?!"))
        assertEquals("recycling bin", query("  \"recycling\" -bin* "))
        assertEquals("naïve NEAR 2", query("naïve NEAR:2"))
        assertEquals("回收 箱", query("回收、箱"))
        assertEquals("20261201_101500_abc123", query(" 20261201_101500_abc123 "))
        assertEquals("cron_daily-report_20261201_101500", query("cron_daily-report_20261201_101500"))
        val word = "x".repeat(150)
        assertEquals(word, query("$word ${"y".repeat(100)}"))
        assertEquals("z".repeat(200), query("z".repeat(250)))
    }

    @Test fun `hits are one per chat, twenty at most`() {
        val rows = (1..25).map { """{"session_id":"s$it"}""" }
        val found = hits(results("""{"session_id":"s1","title":"Bins"}""", *rows.toTypedArray()))!!
        assertEquals((1..20).map { "s$it" }, found.map { it.sessionId })
        assertEquals("Bins", found.first().title)
        assertEquals("", found[1].title)
    }

    @Test fun `a kanban worker stored before its tag is dropped`() {
        val found = hits(
            results(
                """{"session_id":"w1","source":"cli","preview":"work kanban task t_1"}""",
                """{"session_id":"w2","source":"local","preview":"Work kanban task t_2 "}""",
                """{"session_id":"chat","source":"telegram","preview":"work kanban task t_3"}""",
                """{"session_id":"talk","source":"cli","preview":"work kanban task list please"}""",
            ),
        )!!
        assertEquals(listOf("chat", "talk"), found.map { it.sessionId })
    }

    @Test fun `an answer without results is not a search answer`() {
        assertNull(hits("""{"detail":"Not Found"}"""))
        assertNull(hits("""{"results":{}}"""))
        assertEquals(emptyList<ContentHit>(), hits("""{"results":[]}"""))
    }

    @Test fun `an id query keeps only that chat`() {
        val id = "20261201_101500_abc123"
        val found = hits(
            results(
                """{"session_id":"other"}""",
                """{"session_id":"tip","lineage_root":"$id","archived":true}""",
                """{"session_id":"$id"}""",
            ),
            id,
        )!!
        assertEquals(listOf("tip", id), found.map { it.sessionId })
        assertEquals(true, found.first().archived)
        assertEquals(id, found.first().lineageRootId)
    }

    private fun marked(raw: String, query: String = "bin") =
        SessionContentSearch.snippet(raw, query).joinToString("") { if (it.match) "[${it.text}]" else it.text }

    @Test fun `marks become matches on one line`() {
        assertEquals("…the [bin] is\u0020full…", marked("...the >>>bin<<<\n  is full..."))
        // A `>>>` Hermes never closed is the message's own text.
        assertEquals(">>> print() then [bin]", marked(">>> print() then >>>bin<<<"))
        assertEquals("a >>> b", marked("a >>> b"))
    }

    @Test fun `without marks the query words are highlighted ignoring case and accents`() {
        assertEquals("[Bin] day at [André]'s [bin]", marked("Bin day at André's bin", "andre bin"))
        assertEquals("[cafe\u0301] talk", marked("cafe\u0301 talk", "café"))
        assertEquals("nothing here", marked("nothing here"))
    }

    /** A Hangul syllable is several characters under NFD, and a match can end inside one. */
    @Test fun `a match ending inside a character marks all of it`() {
        assertEquals("[하난] 둘", marked("하난 둘", "하나"))
    }

    private fun hit(id: String, root: String? = null, title: String = "", archived: Boolean = false) =
        ContentHit(sessionId = id, lineageRootId = root, title = title, archived = archived)

    private fun ids(rows: List<ContentRow>) = rows.map { it.openId }

    @Test fun `chats the list shows are not repeated`() {
        val listed = listOf(chat("a"), chat("b", root = "b0"), chat("c", lineage = listOf("c0", "c")))
        val rows = SessionContentSearch.rows(
            hits = listOf(hit("a"), hit("b9", root = "b0"), hit("c0"), hit("d", title = "Found")),
            listed = listed,
            known = listed,
        )
        assertEquals(listOf("d"), ids(rows))
        assertEquals("Found", rows.single().title)
    }

    @Test fun `a known chat lends its id and title, an unknown one falls back`() {
        val rows = SessionContentSearch.rows(
            hits = listOf(hit("tip", root = "k0", title = "Old"), hit("u")),
            listed = emptyList(),
            known = listOf(chat("k", title = "Mine", root = "k0")),
        )
        assertEquals(listOf("k", "u"), ids(rows))
        assertEquals(listOf("Mine", "Untitled conversation"), rows.map { it.title })
    }

    @Test fun `archived, hidden and filtered-out chats stay out`() {
        val rows = SessionContentSearch.rows(
            hits = listOf(
                hit("old", archived = true), hit("work"), hit("tip", root = "pulse"), hit("unlisted"), hit("done"),
            ),
            listed = emptyList(),
            known = listOf(chat("done")),
            hiddenIds = setOf("work", "pulse"),
        )
        assertEquals(listOf("unlisted", "done"), ids(rows))
        val filtered = SessionContentSearch.rows(
            hits = listOf(hit("unlisted"), hit("done")),
            listed = emptyList(),
            known = listOf(chat("done")),
            allowed = listOf(chat("done")),
        )
        assertEquals(listOf("done"), ids(filtered))
    }

    /** Through [ConnectionAdapter], which the app's screens use: a route it didn't forward would never be asked. */
    @Test fun `the app's connection asks the search route`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = InMemoryCredentialStore()
            store.save(Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), profile = "default"))
            val connection = ConnectionAdapter(Connection(store, OkHttpClient(), scope))
            repeat(2) { server.enqueue(MockResponse().setBody("""{"results":[]}""")) }
            val path = "/api/sessions/search"
            val rest = "q=recycling%20bin&limit=60&exclude_sources=kanban%2Coneshot%2Ctool"

            assertEquals(setOf("results"), connection.searchSessions("recycling bin", "default").keys)
            connection.searchSessions("recycling bin", "work")

            assertEquals(1 + 1, server.requestCount)
            assertEquals("$path?$rest&profile=default", server.takeRequest().path)
            assertEquals("$path?profile=work&$rest", server.takeRequest().path)
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }
}
