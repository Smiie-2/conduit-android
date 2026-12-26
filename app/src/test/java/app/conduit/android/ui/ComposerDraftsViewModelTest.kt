package app.conduit.android.ui

import android.content.SharedPreferences
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.BusyInputMode
import app.conduit.android.data.ChatIds
import app.conduit.android.data.ComposerSendChoice
import app.conduit.android.data.Credentials
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.RedirectOutcome
import app.conduit.android.proto.SlashExecResult
import app.conduit.android.data.ComposerDraft
import app.conduit.android.data.ComposerDrafts
import app.conduit.android.data.OutboxStatus
import app.conduit.android.data.Resumed
import app.conduit.android.location.SharingStorage
import androidx.lifecycle.ViewModelStore
import app.conduit.android.net.RpcSocketClosedException
import kotlinx.coroutines.CompletableDeferred
import app.conduit.android.proto.SessionSummary
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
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
    private val drafts = restart()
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

    /** A store as the next process would open it. */
    private fun restart() = ComposerDrafts(dispatcher) { SharingStorage("drafts", prefs, null) }

    private fun TestScope.chat(
        stored: String = "chat-1",
        profile: String? = null,
        dashboard: String = "dash-a",
        store: ComposerDrafts = drafts,
        link: ConduitConnection = conn,
    ) = ChatViewModel.forStored(link, stored, profile = profile, ioDispatcher = dispatcher, dashboardIdProvider = { dashboard }, drafts = store)
        .also { advanceUntilIdle() }

    /** Back: the screen's ViewModel is cleared. */
    private fun TestScope.leave(vm: ChatViewModel) {
        ViewModelStore().apply { put("chat", vm) }.clear()
        advanceUntilIdle()
    }

    /** Every send waits for the returned gate. */
    private fun gatedSend(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        conn.sendHandler = { _, _, _, _ -> gate.await() }
        return gate
    }

    private fun TestScope.send(vm: ChatViewModel, text: String) {
        type(vm, text)
        vm.send(text)
        advanceUntilIdle()
    }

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

    @Test fun `dropping retried words leaves anything else in the draft`() = runTest(dispatcher) {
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
        for (i in 1..12) store.put("chat-$i", ComposerDraft(text = "draft $i"))
        store.put("chat-1", ComposerDraft(text = "draft 1 again", files = listOf(kept, gone)))
        store.put("chat-13", ComposerDraft(text = "draft 13"))
        File(dir, "gone.txt").delete()
        assertNull(store.get("chat-2"))
        assertEquals(listOf("kept.txt"), store.get("chat-1")?.files?.map { it.name })
        assertEquals(setOf(File(dir, "kept.txt").absoluteFile), drafts.attachmentFiles())
    }

    @Test fun `leaving mid-upload keeps the words and the file`() = runTest(dispatcher) {
        val never = object : ConduitConnection by conn {
            override suspend fun attachFile(id: String, dataUrl: String, name: String): String? = CompletableDeferred<String>().await()
        }
        val attached = file()
        val vm = chat(link = never)
        vm.addAttachment(attached)
        send(vm, "with a file")
        assertEquals("", vm.composer.value)
        leave(vm)
        val again = chat()
        assertEquals("with a file", again.composer.value)
        assertEquals(listOf(attached), again.attachments.value)
    }

    @Test fun `a process killed mid-send comes back with the words, quote and file`() = runTest(dispatcher) {
        val never = object : ConduitConnection by conn {
            override suspend fun attachFile(id: String, dataUrl: String, name: String): String? = CompletableDeferred<String>().await()
        }
        val attached = file()
        val vm = chat(link = never)
        vm.addAttachment(attached)
        vm.replyTo("quoted line")
        send(vm, "half way")
        assertEquals("" to null, chat().words())

        val next = chat(store = restart())
        assertEquals("half way" to "quoted line", next.words())
        assertEquals(listOf(attached), next.attachments.value)
    }

    @Test fun `a send accepted after the chat was left does not come back`() = runTest(dispatcher) {
        val gate = gatedSend()
        val vm = chat()
        send(vm, "goes out")
        assertEquals("goes out", chat(store = restart()).composer.value)
        leave(vm)
        assertEquals("", chat().composer.value)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("", chat().composer.value)
        assertEquals("", chat(store = restart()).composer.value)
    }

    @Test fun `a send held in the outbox does not come back and newer typing stays`() = runTest(dispatcher) {
        val gate = gatedSend()
        val vm = chat()
        send(vm, "held words")
        type(vm, "next words")
        gate.completeExceptionally(RpcSocketClosedException("socket closed: EOF"))
        advanceUntilIdle()
        assertEquals(1, HeldSends.all("chat-1").size)
        assertEquals("next words", vm.composer.value)
        assertEquals("next words", chat(store = restart()).composer.value)
    }

    @Test fun `words typed while a send is out stay apart until it is settled`() = runTest(dispatcher) {
        val gate = gatedSend()
        val vm = chat()
        send(vm, "first")
        type(vm, "second")
        assertEquals("first\nsecond", chat(store = restart()).composer.value)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("second", vm.composer.value)
        assertEquals("second", chat(store = restart()).composer.value)
    }

    @Test fun `a second blank character stays`() = runTest(dispatcher) {
        val vm = chat()
        type(vm, " ")
        type(vm, "  ")
        assertEquals("  ", vm.composer.value)
    }

    @Test fun `a screen whose draft was evicted keeps its words`() = runTest(dispatcher) {
        val vm = chat()
        type(vm, "still here")
        vm.setOnScreen(false)
        val store = drafts.forDashboard("dash-a")
        for (i in 1..12) store.put("default|other-$i", ComposerDraft(text = "draft $i"))
        vm.setOnScreen(true)
        advanceUntilIdle()
        assertEquals("still here", vm.composer.value)
        assertEquals("still here", chat().composer.value)
    }

    @Test fun `a file Android deleted does not double the words`() = runTest(dispatcher) {
        val vm = chat()
        vm.addAttachment(file())
        type(vm, "old")
        File(dir, "notes.txt").delete()
        type(vm, "old!")
        assertEquals("old!", vm.composer.value)
    }

    @Test fun `merging does not repeat what the newer words begin with`() {
        assertEquals("failed\nnewer", ComposerDraft(text = "failed\nnewer").above(ComposerDraft(text = "failed")).text)
    }

    @Test fun `a draft moving to a new id keeps what is already there`() = runTest(dispatcher) {
        type(chat("seg-2"), "theirs")
        val gate = CompletableDeferred<Unit>()
        conn.resumeHandler = { stored, _ ->
            if (stored == "seg-1") gate.await()
            Resumed(ChatIds(live = "live", stored = "seg-2"), emptyList(), false)
        }
        val vm = chat("seg-1")
        type(vm, "mine")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("mine\ntheirs", vm.composer.value)
    }

    @Test fun `a screen that knows fewer ids does not forget the others`() = runTest(dispatcher) {
        conn.sessionsResult = listOf(row("seg-1", root = "root"))
        type(chat("seg-1"), "kept")
        conn.sessionsResult = emptyList()
        type(chat("seg-1"), "kept, edited")
        conn.sessionsResult = listOf(row("seg-2", root = "root"))
        assertEquals("kept, edited", chat("seg-2").composer.value)
    }

    @Test fun `writing waits for the background and sign-out wins over a waiting write`() = runTest(dispatcher) {
        val store = drafts.forDashboard("dash-a")
        store.put("k", ComposerDraft(text = "last words"))
        assertNull(prefs.getString("drafts", null))
        drafts.flush()
        assertEquals("last words", restart().forDashboard("dash-a").get("k")?.text)

        store.put("k", ComposerDraft(text = "typed just before sign-out"))
        drafts.forgetDashboard("dash-a")
        advanceUntilIdle()
        assertNull(restart().forDashboard("dash-a").get("k"))
    }

    @Test fun `Retry from a notification clears the chat that is on screen`() = runTest(dispatcher) {
        type(chat().apply { replyTo("quoted line") }, "draft reply")
        HeldSends.add("chat-1", failed())
        val vm = chat()
        assertEquals("draft reply" to "quoted line", vm.words())
        // What OutboxRetryReceiver does.
        HeldSends.retry("chat-1", "failed-1")
        drafts.dropRetried("dash-a", "default", "chat-1", "draft reply", "quoted line")
        advanceUntilIdle()
        assertEquals("" to null, vm.words())
    }

    @Test fun `a draft saved with a field this version lacks is not overwritten`() {
        prefs.edit().putString("drafts", """{"drafts":{"dash-a":{"default|chat-1":{"text":"kept","later":1}}}}""").apply()
        val store = restart()
        store.forDashboard("dash-a").put("default|chat-2", ComposerDraft(text = "new"))
        store.flush()
        assertEquals("kept", restart().forDashboard("dash-a").get("default|chat-1")?.text)
    }

    // --- a send that outlives its screen stays where it started ---

    private var activeDashboard = "dash-a"

    private fun account(url: String = "https://a.example", profile: String = "default") =
        Credentials(url, AuthMode.Token("secret"), profile)

    /** A send from a signed-in chat that is left before Hermes answers. */
    private fun TestScope.sendAndLeave(words: String): CompletableDeferred<Unit> {
        conn.saved = account()
        val gate = gatedSend()
        val vm = ChatViewModel.forStored(conn, "chat-1", ioDispatcher = dispatcher, dashboardIdProvider = { activeDashboard }, drafts = drafts)
        advanceUntilIdle()
        send(vm, words)
        leave(vm)
        return gate
    }

    private fun TestScope.drop(gate: CompletableDeferred<Unit>) {
        gate.completeExceptionally(RpcSocketClosedException("socket closed"))
        advanceUntilIdle()
    }

    @Test fun `words sent before a sign-out go nowhere`() = runTest(dispatcher) {
        val gate = sendAndLeave("signed out words")
        drafts.forgetDashboard("dash-a")
        conn.saved = null
        drop(gate)
        assertEquals(emptyList<HeldSends.Held>(), HeldSends.all("chat-1"))
        conn.saved = account()
        assertEquals("", chat().composer.value)
        assertEquals("", chat(store = restart()).composer.value)
    }

    @Test fun `a send failing after a dashboard switch returns to its own draft`() = runTest(dispatcher) {
        val gate = sendAndLeave("for a")
        activeDashboard = "dash-b"
        conn.saved = account("https://b.example")
        drop(gate)
        assertEquals(emptyList<HeldSends.Held>(), HeldSends.all("chat-1"))
        assertEquals("", chat(dashboard = "dash-b").composer.value)
        conn.saved = account()
        assertEquals("for a", chat().composer.value)
    }

    @Test fun `a send failing after a profile switch returns to its own draft`() = runTest(dispatcher) {
        val gate = sendAndLeave("for default")
        conn.saved = account(profile = "work")
        drop(gate)
        assertEquals(emptyList<HeldSends.Held>(), HeldSends.all("chat-1"))
        assertEquals("", chat(profile = "work").composer.value)
        assertEquals("for default", chat(profile = "default").composer.value)
    }

    @Test fun `a rejected steer is not submitted to a dashboard switched to meanwhile`() = runTest(dispatcher) {
        conn.saved = account()
        val gate = CompletableDeferred<Unit>()
        val slow = object : ConduitConnection by conn {
            override suspend fun redirect(id: String, text: String): RedirectOutcome {
                gate.await()
                return RedirectOutcome.Rejected
            }
        }
        val vm = ChatViewModel.forStored(slow, "chat-1", ioDispatcher = dispatcher, dashboardIdProvider = { activeDashboard }, drafts = drafts)
        advanceUntilIdle()
        type(vm, "steer a")
        vm.steer("steer a")
        advanceUntilIdle()
        leave(vm)
        activeDashboard = "dash-b"
        conn.saved = account("https://b.example")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<Pair<String, String>>(), conn.sendCalls)
        conn.saved = account()
        assertEquals("steer a", chat().composer.value)
    }

    @Test fun `a steer whose socket drops is held once and not kept as a draft`() = runTest(dispatcher) {
        conn.redirectError = RpcSocketClosedException("socket closed: EOF")
        val vm = chat()
        type(vm, "steer this")
        vm.steer("steer this")
        advanceUntilIdle()
        assertEquals(listOf("steer this"), HeldSends.all("chat-1").map { it.text })
        assertEquals("", chat(store = restart()).composer.value)
    }

    @Test fun `a refused interrupt returns the words`() = runTest(dispatcher) {
        conn.sendHandler = { _, _, _, _ -> throw IllegalStateException("refused") }
        val vm = chat()
        type(vm, "stop and do this")
        vm.submitInMode("stop and do this", BusyInputMode.Interrupt)
        advanceUntilIdle()
        assertEquals("stop and do this", vm.composer.value)
        assertEquals("stop and do this", chat(store = restart()).composer.value)
    }

    @Test fun `a slash command that times out returns its words`() = runTest(dispatcher) {
        val slow = object : ConduitConnection by conn {
            override suspend fun slashExec(id: String, command: String): SlashExecResult = withTimeout(30_000) { awaitCancellation() }
        }
        val vm = chat(link = slow)
        type(vm, "/x a long question")
        vm.send("/x a long question")
        advanceUntilIdle()
        assertEquals("/x a long question", vm.composer.value)
        assertEquals("/x a long question", chat().composer.value)
    }

    @Test fun `a side agent that times out returns its words`() = runTest(dispatcher) {
        val slow = object : ConduitConnection by conn {
            override suspend fun slashExec(id: String, command: String): SlashExecResult = withTimeout(30_000) { awaitCancellation() }
        }
        val vm = chat(link = slow)
        type(vm, "look into this")
        vm.submitChoice("look into this", ComposerSendChoice.Background)
        advanceUntilIdle()
        assertEquals("look into this", vm.composer.value)
        assertEquals("look into this", chat(store = restart()).composer.value)
    }

    @Test fun `a command whose message is refused returns the typed words`() = runTest(dispatcher) {
        conn.slashExecResult = SlashExecResult.Send("the expanded skill")
        conn.sendHandler = { _, _, _, _ -> throw IllegalStateException("refused") }
        val vm = chat()
        type(vm, "/skill do it")
        vm.send("/skill do it")
        advanceUntilIdle()
        assertEquals("/skill do it", vm.composer.value)
        assertEquals("/skill do it", chat(store = restart()).composer.value)
    }

    @Test fun `a command's message is kept until Hermes accepts it`() = runTest(dispatcher) {
        conn.slashExecResult = SlashExecResult.Send("the expanded skill")
        val gate = gatedSend()
        val vm = chat()
        type(vm, "/skill do it")
        vm.send("/skill do it")
        advanceUntilIdle()
        assertEquals("/skill do it", chat(store = restart()).composer.value)
        leave(vm)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("", chat(store = restart()).composer.value)
    }

    @Test fun `words begun during a send that fails are kept though the sent words start with them`() = runTest(dispatcher) {
        val gate = gatedSend()
        val vm = chat()
        send(vm, "no, stop")
        type(vm, "no")
        gate.completeExceptionally(IllegalStateException("refused"))
        advanceUntilIdle()
        assertEquals("no, stop\nno", vm.composer.value)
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
