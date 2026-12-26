package app.conduit.android.data

import app.conduit.android.proto.SessionSummary
import java.text.Normalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** A piece of a search snippet; [match] marks words the search matched. */
data class SnippetRun(val text: String, val match: Boolean)

/** One conversation Hermes' full-text search found; [sessionId] is its live tip and opens it. */
data class ContentHit(
    val sessionId: String,
    val lineageRootId: String? = null,
    val title: String = "",
    val snippet: List<SnippetRun> = emptyList(),
    val archived: Boolean = false,
)

/** A hit as the Chats list shows it, with the chat it belongs to when the app knows one. */
data class ContentRow(val hit: ContentHit, val session: SessionSummary?) {
    val openId: String get() = session?.id ?: hit.sessionId
    val title: String
        get() = session?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: hit.title.trim().ifEmpty { tr("Untitled conversation") }
}

/**
 * Chats search inside messages, over `GET /api/sessions/search` (iOS
 * `SessionContentSearch.swift`): what is sent, and what the answer lists.
 */
object SessionContentSearch {
    const val PATH = "/api/sessions/search"
    private const val SHOWN = 20
    /** More than are shown, since legacy kanban workers are dropped from the answer. */
    const val REQUESTED = SHOWN * 3
    private const val MAX_QUERY = 200

    /** Hermes' session id shapes: a whole id is searched as typed. */
    private val SESSION_ID = Regex(
        "(?:[0-9]{8}_[0-9]{6}_[a-f0-9]{6,32}|cron_[A-Za-z0-9_.-]+_[0-9]{8}_[0-9]{6}|bg_(?:[0-9]{6}_)?[a-f0-9]{6}|" +
            "(?:room|run)_[a-f0-9]{32}|api_[0-9]{9,}_[a-f0-9]{8}|api-[a-f0-9]{16}|[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})",
    )
    private val NOT_WORDS = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    /** A `>>>` Hermes closed before the next one; any other is the message's own text. */
    private val MARK = Regex(">>>((?:(?!>>>).)*?)<<<")

    /** What to ask Hermes for [raw], or null while there is too little. Punctuation is search syntax there. */
    fun searchableQuery(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length < 2) return null
        if (SESSION_ID.matches(trimmed)) return trimmed
        var query = ""
        for (word in trimmed.split(NOT_WORDS).filter { it.isNotEmpty() }) {
            val next = if (query.isEmpty()) word else "$query $word"
            if (next.length > MAX_QUERY) {
                if (query.isEmpty()) query = word.take(MAX_QUERY)
                break
            }
            query = next
        }
        return query.ifEmpty { null }
    }

    /** [raw] on one line, with its `>>>…<<<` marks as matches, or [query]'s words when it has none. */
    fun snippet(raw: String, query: String): List<SnippetRun> {
        var line = raw.split(Regex("[\\s\\u00A0]+")).filter { it.isNotEmpty() }.joinToString(" ")
        if (line.startsWith("...")) line = "…" + line.drop(3)
        if (line.endsWith("...")) line = line.dropLast(3) + "…"
        val marks = MARK.findAll(line).filter { it.groupValues[1].isNotEmpty() }.toList()
        if (marks.isEmpty()) return highlighted(line, query)
        val runs = mutableListOf<SnippetRun>()
        var end = 0
        fun plain(to: Int) = runs.add(SnippetRun(line.substring(end, to).replace("<<<", ""), false))
        for (mark in marks) {
            plain(mark.range.first)
            runs.add(SnippetRun(mark.groupValues[1], true))
            end = mark.range.last + 1
        }
        plain(line.length)
        return runs.filter { it.text.isNotEmpty() }
    }

    /** [line] with each word of [query] marked, ignoring case and accents. */
    private fun highlighted(line: String, query: String): List<SnippetRun> {
        // The line without accents, and where each of its characters came from.
        val folded = StringBuilder()
        val from = mutableListOf<Int>()
        line.forEachIndexed { i, c ->
            fold(c.toString()).forEach { folded.append(it); from.add(i) }
        }
        val match = BooleanArray(line.length)
        for (word in query.split(' ').map(::fold).filter { it.isNotEmpty() }) {
            var at = folded.indexOf(word)
            while (at >= 0) {
                val after = at + word.length
                // A match can end inside a character that folds to several (Hangul).
                val end = maxOf(from[after - 1] + 1, from.getOrNull(after) ?: line.length)
                for (i in from[at] until end) match[i] = true
                at = folded.indexOf(word, after)
            }
        }
        val runs = mutableListOf<SnippetRun>()
        var start = 0
        for (i in 1..line.length) {
            if (i == line.length || match[i] != match[start]) {
                runs.add(SnippetRun(line.substring(start, i), match[start]))
                start = i
            }
        }
        return runs
    }

    private fun fold(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
        .filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
        .lowercase()

    /** The answer's conversations in Hermes' order; null when it isn't a search answer at all. */
    fun hits(response: JsonObject, query: String): List<ContentHit>? {
        val rows = response["results"] as? JsonArray ?: return null
        val exact = SESSION_ID.matches(query)
        return rows.mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val id = text("session_id") ?: text("id") ?: return@mapNotNull null
            val root = text("lineage_root")
            if (exact && id != query && root != query) return@mapNotNull null
            if (isLegacyKanbanWorker(text("source"), text("preview"))) return@mapNotNull null
            ContentHit(
                sessionId = id,
                lineageRootId = root,
                title = text("title").orEmpty(),
                snippet = snippet(text("snippet").orEmpty(), query),
                archived = (row["archived"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }.distinctBy { it.sessionId }.take(SHOWN)
    }

    /** A kanban worker Hermes stored before it tagged them (iOS `isLegacyKanbanWorker`). */
    private fun isLegacyKanbanWorker(source: String?, preview: String?): Boolean =
        source?.lowercase() in setOf("cli", "local") &&
            preview?.lowercase()?.matches(Regex("work kanban task \\S+")) == true

    /**
     * The hits to list under the chats on screen ([listed]): not one of those,
     * not one the list hides, and under a filter only one of [allowed].
     */
    fun rows(
        hits: List<ContentHit>,
        listed: List<SessionSummary>,
        known: List<SessionSummary>,
        allowed: List<SessionSummary>? = null,
        hiddenIds: Set<String> = emptySet(),
    ): List<ContentRow> {
        // The screen calls this on every redraw, mostly with no search.
        if (hits.isEmpty()) return emptyList()
        val byId = HashMap<String, SessionSummary>()
        known.forEach { session -> session.pinIds.forEach { byId.putIfAbsent(it, session) } }
        val listedIds = listed.flatMapTo(HashSet()) { it.pinIds }
        val allowedIds = allowed?.flatMapTo(HashSet()) { it.pinIds }
        return hits.mapNotNull { hit ->
            val ids = listOfNotNull(hit.sessionId, hit.lineageRootId)
            if (ids.any { it in listedIds || it in hiddenIds }) return@mapNotNull null
            if (allowedIds != null && ids.none { it in allowedIds }) return@mapNotNull null
            val session = ids.firstNotNullOfOrNull(byId::get)
            if (session == null && hit.archived) null else ContentRow(hit, session)
        }.distinctBy { it.openId }
    }
}
