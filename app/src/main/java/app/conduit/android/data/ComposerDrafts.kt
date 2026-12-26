package app.conduit.android.data

import app.conduit.android.location.SharingStorage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What one composer holds unsent. [chatIds] are the ids its chat has gone by, so compaction can't strand it. */
@Serializable
data class ComposerDraft(
    val text: String = "",
    val quoteAuthor: String? = null,
    val quoteText: String? = null,
    val files: List<Attachment> = emptyList(),
    val chatIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = text.isBlank() && quoteText == null && files.isEmpty()

    fun sameAs(other: ComposerDraft): Boolean = copy(chatIds = emptySet()) == other.copy(chatIds = emptySet())

    /**
     * Both kept, this one first: iOS puts a failed send back above newer typing. An [older] text
     * that this one begins with is a copy of it, unless it was typed after this one was sent.
     */
    fun above(older: ComposerDraft, typedSince: Boolean = false) = ComposerDraft(
        text = if (text == older.text || (!typedSince && text.startsWith(older.text))) text
        else listOf(text, older.text).filter { it.isNotBlank() }.joinToString("\n"),
        quoteAuthor = if (quoteText != null) quoteAuthor else older.quoteAuthor,
        quoteText = quoteText ?: older.quoteText,
        files = (files + older.files).distinctBy { it.id },
        chatIds = chatIds + older.chatIds,
    )

    /** The files Android hasn't deleted since. */
    fun filesOnDisk(): List<Attachment> = files.filter { AttachmentStaging.fileOf(it)?.isFile == true }
}

/**
 * Unsent composer drafts, encrypted on this phone (iOS `ComposerDraftStore`): 12 per
 * dashboard, the least recently written dropped. Words being sent are kept beside the
 * drafts until Hermes accepts them or the outbox holds them; any still there when the
 * app starts again go back into their draft. Changes are written on [io], newest state
 * only. [open] runs on first use; if the keystore refuses, drafts are simply not kept.
 */
class ComposerDrafts(
    @OptIn(ExperimentalCoroutinesApi::class)
    io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val open: () -> SharingStorage,
) {
    @Serializable
    private data class Sending(val dashboardId: String, val key: String, val draft: ComposerDraft)

    @Serializable
    private data class Saved(
        /** Dashboard id to chat key to draft, oldest write first. */
        val drafts: Map<String, Map<String, ComposerDraft>> = emptyMap(),
        val sending: Map<String, Sending> = emptyMap(),
    )

    private class State(
        val drafts: MutableMap<String, LinkedHashMap<String, ComposerDraft>>,
        val sending: MutableMap<String, Sending>,
    )

    private val storage by lazy { runCatching(open).getOrNull() }
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val writing = Any()
    private var unwritten = false

    /** How often each dashboard was forgotten, so a screen from before a sign-out writes nothing. */
    private val forgotten = mutableMapOf<String, Int>()

    /** Drafts dropped for room: a screen still holding one must not take that as cleared. */
    private val evicted = mutableSetOf<Pair<String, String>>()

    private val state: State by lazy {
        val saved = storage?.get(KEY)?.let { runCatching { json.decodeFromString<Saved>(it) }.getOrNull() } ?: Saved()
        val drafts = saved.drafts.mapValuesTo(mutableMapOf()) { LinkedHashMap(it.value) }
        // Nothing is being sent in a process that just started.
        saved.sending.values.forEach { (dashboardId, key, draft) ->
            val mine = drafts.getOrPut(dashboardId) { LinkedHashMap() }
            mine[key] = draft.above(mine[key] ?: ComposerDraft())
        }
        State(drafts, mutableMapOf())
    }

    fun forDashboard(dashboardId: String) = Dashboard(dashboardId)

    /** One dashboard's drafts, as long as it isn't signed out or removed. */
    inner class Dashboard(private val dashboardId: String) {
        private val born = synchronized(this@ComposerDrafts) { forgotten[dashboardId] }

        val live: Boolean get() = synchronized(this@ComposerDrafts) { forgotten[dashboardId] == born }

        /** The draft under [key], without the files Android has since deleted. */
        fun get(key: String): ComposerDraft? = entry(key)?.let { it.copy(files = it.filesOnDisk()) }

        /** The draft under [key] as written. */
        fun entry(key: String): ComposerDraft? = synchronized(this@ComposerDrafts) {
            if (live) state.drafts[dashboardId]?.get(key) else null
        }

        fun wasEvicted(key: String): Boolean = synchronized(this@ComposerDrafts) { dashboardId to key in evicted }

        /** Writes [draft] under [key]; an empty one removes it. */
        fun put(key: String, draft: ComposerDraft): Unit = synchronized(this@ComposerDrafts) {
            if (!live) return
            evicted -= dashboardId to key
            val drafts = state.drafts.getOrPut(dashboardId) { LinkedHashMap() }
            if (drafts[key] == draft || (draft.isEmpty && key !in drafts)) return
            drafts.remove(key)
            if (!draft.isEmpty) drafts[key] = draft
            while (drafts.size > LIMIT) drafts.keys.first().let { drafts.remove(it); evicted += dashboardId to it }
            changed()
        }

        /** Gathers under [key] what [profile]'s chat left under any of [ids] (compaction changes a chat's id). */
        fun claim(profile: String?, key: String, ids: Set<String>): Unit = synchronized(this@ComposerDrafts) {
            val prefix = chatKey(profile, "")
            val older = state.drafts[dashboardId].orEmpty().filter { (other, draft) ->
                other != key && other.startsWith(prefix) && draft.chatIds.any { it in ids }
            }
            if (older.isEmpty() || !live) return
            val merged = older.values.fold(entry(key) ?: ComposerDraft()) { newer, draft -> newer.above(draft) }
            older.keys.forEach { put(it, ComposerDraft()) }
            put(key, merged.copy(chatIds = merged.chatIds + ids))
        }

        /** [draft] is being sent from [key]; end it with [settle] or [putBack]. */
        fun submit(key: String, draft: ComposerDraft): String? = synchronized(this@ComposerDrafts) {
            if (!live || draft.isEmpty) return null
            val id = UUID.randomUUID().toString()
            state.sending[id] = Sending(dashboardId, key, draft)
            changed()
            id
        }

        /** Hermes accepted the words, or the outbox holds them. */
        fun settle(id: String): Unit = synchronized(this@ComposerDrafts) {
            if (state.sending.remove(id) != null) changed()
        }

        /** The send didn't happen: its words go back into the draft, above what was typed since. */
        fun putBack(id: String): Unit = synchronized(this@ComposerDrafts) {
            val sent = state.sending.remove(id) ?: return
            put(sent.key, sent.draft.above(entry(sent.key) ?: ComposerDraft(), typedSince = true))
            changed()
        }
    }

    /** Sign out, Remove Dashboard or another account: its drafts and their staged files go. */
    fun forgetDashboard(dashboardId: String) {
        synchronized(this) {
            forgotten[dashboardId] = (forgotten[dashboardId] ?: 0) + 1
            val gone = state.drafts.remove(dashboardId)?.values.orEmpty() +
                state.sending.values.filter { it.dashboardId == dashboardId }.map { it.draft }
            gone.flatMap { it.files }.forEach { AttachmentStaging.fileOf(it)?.delete() }
            state.sending.values.removeAll { it.dashboardId == dashboardId }
            unwritten = true
        }
        flush()
    }

    /** A failed send retried away from its chat: the same words must not stay ready to send again. */
    fun dropRetried(dashboardId: String?, profile: String?, chatId: String, text: String, quote: String?) {
        synchronized(this) {
            val dashboard = forDashboard(dashboardId ?: return)
            val key = chatKey(profile, chatId)
            val draft = dashboard.entry(key) ?: return
            if (draft.text != text || draft.quoteText != quote) return
            dashboard.put(key, draft.copy(text = "", quoteAuthor = null, quoteText = null))
        }
        // The receiver's process can go as soon as it returns.
        flush()
    }

    /** The staged files drafts still need, for the launch sweep to spare. */
    @Synchronized
    fun attachmentFiles(): Set<File> =
        (state.drafts.values.flatMap { it.values } + state.sending.values.map { it.draft })
            .flatMap { it.filesOnDisk() }
            .mapNotNullTo(mutableSetOf()) { AttachmentStaging.fileOf(it)?.absoluteFile }

    /** Callers hold the lock. */
    private fun changed() {
        if (unwritten) return
        unwritten = true
        scope.launch { flush() }
    }

    /** Writes now what still waits: on the way to the background, and at sign-out. */
    fun flush() {
        synchronized(writing) {
            val saved = synchronized(this) {
                if (!unwritten) return
                unwritten = false
                Saved(state.drafts.mapValues { LinkedHashMap(it.value) }, LinkedHashMap(state.sending))
            }
            runCatching { storage?.putSync(KEY, json.encodeToString(saved)) }
        }
    }

    companion object {
        private const val KEY = "drafts"
        private const val LIMIT = 12

        /** The chat id all New Chats of a profile share. */
        const val NEW_CHAT = "new-conversation"

        fun chatKey(profile: String?, chatId: String) = normalizeProfileScope(profile) + "|" + chatId
    }
}
