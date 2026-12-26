package app.conduit.android.data

import app.conduit.android.location.SharingStorage
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What one composer holds unsent. [chatIds] are the ids its chat has gone by, so compaction can't strand it. */
@Serializable
data class ComposerDraft(
    val text: String = "",
    val quoteAuthor: String? = null,
    val quoteText: String? = null,
    val files: List<DraftFile> = emptyList(),
    val chatIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = text.isBlank() && quoteText == null && files.isEmpty()

    fun sameAs(other: ComposerDraft): Boolean = copy(chatIds = emptySet()) == other.copy(chatIds = emptySet())

    /** Both kept, this one first: iOS puts a failed send back above newer typing. */
    fun above(older: ComposerDraft) = ComposerDraft(
        text = listOf(text, older.text).filter { it.isNotBlank() }.distinct().joinToString("\n"),
        quoteAuthor = if (quoteText != null) quoteAuthor else older.quoteAuthor,
        quoteText = quoteText ?: older.quoteText,
        files = (files + older.files).distinctBy { it.id },
    )
}

@Serializable
data class DraftFile(
    val id: String,
    val name: String,
    val uri: String,
    val mimeType: String,
    val kind: AttachmentKind,
    val byteCount: Long? = null,
    val preview: String? = null,
) {
    constructor(a: Attachment) : this(a.id, a.name, a.uri, a.mimeType, a.kind, a.byteCount, a.preview)

    fun attachment() = Attachment(id, name, uri, mimeType, kind, byteCount, preview)

    val file: File? get() = AttachmentStaging.fileOf(attachment())
}

/**
 * Unsent composer drafts, encrypted on this phone (iOS `ComposerDraftStore`): 12 per
 * dashboard, the least recently written dropped. [open] runs on first use; if the
 * keystore refuses, drafts are simply not kept.
 */
class ComposerDrafts(private val open: () -> SharingStorage) {
    private val storage by lazy { runCatching(open).getOrNull() }

    /** How often each dashboard was forgotten, so a screen from before a sign-out writes nothing. */
    private val forgotten = mutableMapOf<String, Int>()

    /** Dashboard id to chat key to draft, oldest write first. */
    private val all: MutableMap<String, LinkedHashMap<String, ComposerDraft>> by lazy {
        val saved = storage?.get(KEY)?.let { runCatching { Json.decodeFromString<Map<String, Map<String, ComposerDraft>>>(it) }.getOrNull() }
        saved.orEmpty().mapValuesTo(mutableMapOf()) { LinkedHashMap(it.value) }
    }

    fun forDashboard(dashboardId: String) = Dashboard(dashboardId)

    /** One dashboard's drafts, as long as it isn't signed out or removed. */
    inner class Dashboard(private val dashboardId: String) {
        private val born = synchronized(this@ComposerDrafts) { forgotten[dashboardId] }

        val live: Boolean get() = synchronized(this@ComposerDrafts) { forgotten[dashboardId] == born }

        /** The draft under [key], without the files Android has since deleted. */
        fun get(key: String): ComposerDraft? = synchronized(this@ComposerDrafts) {
            if (!live) return null
            all[dashboardId]?.get(key)?.let { draft -> draft.copy(files = draft.files.filter { it.file?.isFile == true }) }
        }

        /** Writes [draft] under [key]; an empty one removes it. */
        fun put(key: String, draft: ComposerDraft): Unit = synchronized(this@ComposerDrafts) {
            if (!live) return
            val drafts = all.getOrPut(dashboardId) { LinkedHashMap() }
            if (drafts[key] == draft || (draft.isEmpty && key !in drafts)) return
            drafts.remove(key)
            if (!draft.isEmpty) drafts[key] = draft
            while (drafts.size > LIMIT) drafts.remove(drafts.keys.first())
            write()
        }

        /** Gathers under [key] what [profile]'s chat left under any of [ids] (compaction changes a chat's id). */
        fun claim(profile: String?, key: String, ids: Set<String>): Unit = synchronized(this@ComposerDrafts) {
            val scope = chatKey(profile, "")
            val older = all[dashboardId].orEmpty().filter { (other, draft) ->
                other != key && other.startsWith(scope) && draft.chatIds.any { it in ids }
            }
            if (older.isEmpty() || !live) return
            val merged = older.values.fold(get(key) ?: ComposerDraft()) { newer, draft -> newer.above(draft) }
            older.keys.forEach { put(it, ComposerDraft()) }
            put(key, merged.copy(chatIds = ids))
        }
    }

    /** Sign out, Remove Dashboard or another account: its drafts and their staged files go. */
    @Synchronized
    fun forgetDashboard(dashboardId: String) {
        forgotten[dashboardId] = (forgotten[dashboardId] ?: 0) + 1
        all.remove(dashboardId)?.values?.forEach { draft -> draft.files.forEach { it.file?.delete() } }
        write()
    }

    /** A failed send retried away from its chat: the same words must not stay ready to send again. */
    @Synchronized
    fun dropRetried(dashboardId: String?, profile: String?, chatId: String, text: String, quote: String?) {
        val dashboard = forDashboard(dashboardId ?: return)
        val key = chatKey(profile, chatId)
        val draft = dashboard.get(key) ?: return
        if (draft.text == text && draft.quoteText == quote) dashboard.put(key, draft.copy(text = "", quoteAuthor = null, quoteText = null))
    }

    /** The staged files drafts still need, for the launch sweep to spare. */
    @Synchronized
    fun attachmentFiles(): Set<File> =
        all.values.flatMap { it.values }.flatMap { it.files }.mapNotNullTo(mutableSetOf()) { it.file?.takeIf(File::isFile)?.absoluteFile }

    private fun write() {
        runCatching { storage?.put(KEY, Json.encodeToString<Map<String, Map<String, ComposerDraft>>>(all)) }
    }

    companion object {
        private const val KEY = "drafts"
        private const val LIMIT = 12

        /** The chat id all New Chats of a profile share. */
        const val NEW_CHAT = "new-conversation"

        fun chatKey(profile: String?, chatId: String) = normalizeProfileScope(profile) + "|" + chatId
    }
}
