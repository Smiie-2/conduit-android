package app.conduit.android.ui

import android.content.SharedPreferences
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.ChatIds
import app.conduit.android.data.ComposerDraft
import app.conduit.android.data.ComposerDrafts
import app.conduit.android.data.DraftFile
import app.conduit.android.data.OutboxStatus
import app.conduit.android.data.Resumed
import app.conduit.android.location.SharingStorage
import app.conduit.android.proto.SessionSummary
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Unsent composer drafts (iOS `ComposerDraftStore`). */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerDraftsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val prefs = memoryPrefs()
    private val drafts = ComposerDrafts { SharingStorage("drafts", prefs, null) }
    private val conn = FakeConnection()
    private lateinit var dir: File

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        dir = Files.createTempDirectory("composer-drafts").toFile()
        HeldSends.useStorage(null); HeldSends.clear()
    }

    @After fun tearDown() {
        HeldSends.useStorage(null); HeldSends.clear()
        dir.deleteRecursively(); Dispatchers.resetMain()
    }

    private fun TestScope.chat(stored: String = "chat-1", profile: String? = null, dashboard: String = "dash-a") =
        ChatViewModel.forStored(conn, stored, profile = profile, ioDispatcher = dispatcher, dashboardIdProvider = { dashboard }, drafts = drafts)
            .also { advanceUntilIdle() }

    private fun TestScope.newChat() =
        ChatViewModel.forNew(conn, dashboardIdProvider = { "dash-a" }, drafts = drafts).also { advanceUntilIdle() }

    private fun TestScope.type(vm: ChatViewModel, text: String) {
        vm.onComposerChange(text)
        advanceUntilIdle()
    }

    private fun file(name: String = "notes.txt"): Attachment {
        val file = File(dir, name).apply { writeText("x") }
        return Attachment(name, name, file.toURI().toString(), "text/plain", AttachmentKind.Document, 1)
    }

    private fun ChatViewModel.words() = composer.value to replyReference.value?.text

    @Test fun `text, quote and file come back for the same chat only`() = runTest(dispatcher) {
        val attached = file()
        chat().apply {
            onComposerChange("half a thought")
            replyTo("quoted line")
            addAttachment(attached)
        }
        advanceUntilIdle()

        val again = chat()
        assertEquals("half a thought" to "quoted line", again.words())
        assertEquals(listOf(attached), again.attachments.value)
        for (other in listOf(chat("chat-2"), chat(profile = "work"), chat(dashboard = "dash-b"))) {
            assertEquals("" to null, other.words())
            assertEquals(emptyList<Attachment>(), other.attachments.value)
        }
    }

    @Test fun `send clears the draft and a refused send keeps it`() = runTest(dispatcher) {
        val vm = chat()
        type(vm, "goes out")
        assertEquals("goes out", chat().composer.value)
        vm.send("goes out")
        advanceUntilIdle()
        assertEquals("", chat().composer.value)

        conn.sendHandler = { _, _, _, _ -> throw IllegalStateException("refused") }
        val second = chat()
        type(second, "stays")
        second.send("stays")
        advanceUntilIdle()
        assertEquals("stays", chat().composer.value)
    }

    @Test fun `a New Chat draft returns in the next New Chat and is gone after the first send`() = runTest(dispatcher) {
        conn.createSessionResult = ChatIds(live = "live-new", stored = "new-1")
        type(newChat(), "for later")
        val vm = newChat()
        assertEquals("for later", vm.composer.value)
        vm.send("for later")
        advanceUntilIdle()
        assertEquals("", newChat().composer.value)
        assertEquals("", chat("new-1").composer.value)
    }

    @Test fun `a refused first send keeps the New Chat draft in the next New Chat`() = runTest(dispatcher) {
        conn.createSessionResult = ChatIds(live = "live-new", stored = "new-1")
        conn.sendHandler = { _, _, _, _ -> throw IllegalStateException("refused") }
        val vm = newChat()
        type(vm, "first words")
        vm.send("first words")
        advanceUntilIdle()
        assertEquals("first words", newChat().composer.value)
    }

    @Test fun `Retry of a restored failed send cannot send the same words twice`() = runTest(dispatcher) {
        val attached = file()
        type(chat().apply { replyTo("quoted line"); addAttachment(attached) }, "draft reply")
        HeldSends.add("chat-1", failed())
        val vm = chat()
        assertEquals("draft reply" to "quoted line", vm.words())
        assertEquals(listOf(attached), vm.attachments.value)
        vm.retryFailedOutbox("failed-1")
        advanceUntilIdle()
        assertEquals("" to null, vm.words())
        assertEquals("" to null, chat().words())
        assertEquals(listOf("live-chat-1" to "rendered body"), conn.sendCalls)
    }

    @Test fun `Retry from the notification drops the same words from the draft`() = runTest(dispatcher) {
        type(chat().apply { replyTo("quoted line") }, "draft reply")
        assertEquals("draft reply", chat().composer.value)
        drafts.dropRetried("dash-a", null, "chat-1", "draft reply", "quoted line")
        assertEquals("" to null, chat().words())

        type(chat(), "something newer")
        drafts.dropRetried("dash-a", null, "chat-1", "draft reply", null)
        assertEquals("something newer", chat().composer.value)
    }

    @Test fun `sign-out drops that dashboard only and an open screen cannot write it back`() = runTest(dispatcher) {
        val open = chat()
        type(open, "secret")
        type(chat(dashboard = "dash-b"), "other host")
        drafts.forgetDashboard("dash-a")
        type(open, "secret, still typing")
        open.setOnScreen(true)
        advanceUntilIdle()
        assertEquals("", chat().composer.value)
        assertEquals("other host", chat(dashboard = "dash-b").composer.value)
    }

    @Test fun `a screen on the back stack shows newer text instead of overwriting it`() = runTest(dispatcher) {
        val under = chat()
        type(under, "old")
        under.setOnScreen(false)
        val over = chat()
        type(over, "newer")
        conn.reconnected.emit(Unit)
        advanceUntilIdle()
        assertEquals("newer", chat().composer.value)
        under.setOnScreen(true)
        advanceUntilIdle()
        assertEquals("newer", under.composer.value)

        over.send("newer")
        advanceUntilIdle()
        under.setOnScreen(true)
        advanceUntilIdle()
        assertEquals("", under.composer.value)
    }

    @Test fun `a send refused under another screen comes back above the newer text`() = runTest(dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        conn.sendHandler = { _, _, _, _ -> gate.await(); throw IllegalStateException("refused") }
        val under = chat()
        type(under, "failed words")
        under.send("failed words")
        under.setOnScreen(false)
        advanceUntilIdle()
        type(chat(), "newer words")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("failed words\nnewer words", chat().composer.value)
    }

    @Test fun `a chat compacted while closed keeps its draft under its new id`() = runTest(dispatcher) {
        conn.sessionsResult = listOf(row("seg-1", root = "root"))
        type(chat("seg-1"), "before compaction")
        conn.sessionsResult = listOf(row("seg-2", root = "root"))
        val vm = chat("seg-2")
        assertEquals("before compaction", vm.composer.value)
        type(vm, "")
        assertEquals("", chat("seg-2").composer.value)
        assertEquals("", chat("seg-1").composer.value)
    }

    @Test fun `a resume that answers with a new id takes the draft along`() = runTest(dispatcher) {
        type(chat("seg-1"), "carried")
        conn.resumeResult = Resumed(ChatIds(live = "live", stored = "seg-2"), emptyList(), false)
        assertEquals("carried", chat("seg-1").composer.value)
        conn.resumeResult = null
        assertEquals("carried", chat("seg-2").composer.value)
    }

    @Test fun `the thirteenth draft evicts the oldest and a missing file is left out`() {
        val store = drafts.forDashboard("dash-a")
        val kept = file("kept.txt")
        val gone = file("gone.txt")
        fun staged(a: Attachment) = DraftFile(a.id, a.name, a.uri, a.mimeType, a.kind)
        for (i in 1..12) store.put("chat-$i", ComposerDraft(text = "draft $i"))
        store.put("chat-1", ComposerDraft(text = "draft 1 again", files = listOf(staged(kept), staged(gone))))
        store.put("chat-13", ComposerDraft(text = "draft 13"))
        File(dir, "gone.txt").delete()
        assertNull(store.get("chat-2"))
        assertEquals(listOf("kept.txt"), store.get("chat-1")?.files?.map { it.name })
        assertEquals(setOf(File(dir, "kept.txt").absoluteFile), drafts.attachmentFiles())
    }

    private fun row(id: String, root: String) =
        SessionSummary(id = id, title = "Chat", preview = null, updatedAt = null, profile = null, archived = false, lineageRootId = root)

    private fun failed() = HeldSends.Held(
        id = "failed-1", text = "rendered body", mode = HeldSendMode.Send, draftText = "draft reply",
        replyQuote = "quoted line", profile = "default", dashboard = "https://a.example",
        status = OutboxStatus.Failed, errorMessage = "rejected", createdAtMs = System.currentTimeMillis(),
        priorMatchingUserCount = 0,
    )
}

/** SharedPreferences in memory: the encrypted file needs a device keystore. */
internal fun memoryPrefs(): SharedPreferences {
    val values = HashMap<String, String>()
    lateinit var editor: SharedPreferences.Editor
    fun <T> proxy(type: Class<T>, answer: (String, Array<Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> answer(method.name, args ?: emptyArray()) })!!
    editor = proxy(SharedPreferences.Editor::class.java) { name, args ->
        when (name) {
            "putString" -> editor.also { values[args[0] as String] = args[1] as String }
            "remove" -> editor.also { values.remove(args[0] as String) }
            "commit" -> true
            "apply" -> Unit
            else -> editor
        }
    }
    return proxy(SharedPreferences::class.java) { name, args ->
        when (name) {
            "getString" -> values[args[0] as String] ?: args[1]
            "edit" -> editor
            else -> null
        }
    }
}
