package ooo.doo.cnct

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import ooo.doo.cnct.support.AssistantInbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A line that has died without either end being told: the phone changed networks, or slept past what
 * the carrier keeps open. The socket still says it is open, HTTP works, and nothing arrives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuietLineTest {
    private val inbox = AssistantInbox()
    private val heard = mutableListOf<String>()

    /** What the phone slept through: the wall clock moved, and no timer ran. */
    private var slept = 0L

    private suspend fun TestScope.started(): CnctChatClient {
        val chat = inbox.client(backgroundScope)
        chat.clock = { testScheduler.currentTime + slept }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            chat.events.collect {
                when (it) {
                    CnctChatEvent.Connected -> heard += "connected"
                    CnctChatEvent.Disconnected -> heard += "disconnected"
                    CnctChatEvent.Closed -> heard += "closed"
                    else -> Unit
                }
            }
        }
        chat.start(displayName = "Layla")
        runCurrent()
        return chat
    }

    private fun TestScope.pass(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    private val lines get() = inbox.connections

    @Test
    fun `it is replaced once a ping goes unanswered`() = runTest {
        val chat = started()
        lines[0].cut = true

        pass(25.seconds)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        pass(10.seconds)
        assertEquals(listOf("connected", "disconnected"), heard)
        assertTrue(lines[0].closedByClient)
        pass(1.seconds)

        assertEquals(2, lines.size)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        assertEquals(listOf("connected", "disconnected", "connected"), heard)
    }

    @Test
    fun `it is left alone while the server answers, however long the chat goes on`() = runTest {
        val chat = started()
        pass(10.minutes)
        assertEquals(1, lines.size)
        assertEquals(24, lines[0].pings)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `it costs a message nothing but time, which goes again on the next line, once and in order`() = runTest {
        val chat = started()
        lines[0].cut = true
        val first = async { chat.send("Is anybody there?") }
        pass(10.seconds)
        // Between the two lines: this one waits as well.
        assertEquals(listOf("connected", "disconnected"), heard)
        val second = async { chat.send("Hello?") }
        runCurrent()
        assertEquals(2, chat.state.value.messages.count { it.pending })
        pass(1.seconds)

        assertEquals("Is anybody there?", first.await().body)
        assertEquals("Hello?", second.await().body)
        assertEquals(listOf("Is anybody there?", "Hello?"), chat.state.value.messages.map { it.body })
        assertTrue(chat.state.value.messages.none { it.failed || it.pending })
        assertTrue(inbox.asked("messages").isEmpty())
        assertEquals(2, lines.size)
    }

    @Test
    fun `a message fails in its own time where no other line opens, and can be retried`() = runTest {
        val chat = started()
        lines[0].cut = true
        inbox.answersSockets = false
        val sending = async { runCatching { chat.send("Is anybody there?") } }
        pass(15.seconds)
        val error = assertIs<CnctException>(sending.await().exceptionOrNull())
        assertEquals(CnctErrorCode.TIMEOUT, error.code)
        assertTrue(error.isRetryable)

        // The line that never signed in is given up on, and from then on HTTP is what there is.
        pass(16.seconds)
        chat.retry(chat.state.value.failed.single().clientKey!!)
        assertEquals(listOf("Is anybody there?"), chat.state.value.messages.map { it.body })
        assertEquals(1, inbox.asked("messages").size)
    }

    @Test
    fun `messages are left to HTTP on a network that swallows every socket`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        for (body in listOf("One", "Two", "Three")) {
            assertEquals(body, chat.send(body).body)
            pass(21.seconds)
        }
        assertEquals(3, inbox.asked("messages").size)
    }

    @Test
    fun `the reload is tried until it works, for what was missed is nowhere else`() = runTest {
        val chat = started()
        inbox.stub("GET session", 503, """{"error":"No."}""")
        val before = inbox.asked("session", "GET").size
        inbox.hangUp(1006)
        pass(1.minutes)
        assertEquals(before + 2, inbox.asked("session", "GET").size)
        assertEquals(listOf("connected", "disconnected", "connected"), heard)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `it is not what a server slow to store a message has`() = runTest {
        val chat = started()
        inbox.unanswered += "Take your time"
        val sending = async { runCatching { chat.send("Take your time") } }
        pass(15.seconds)
        assertEquals(CnctErrorCode.TIMEOUT, assertIs<CnctException>(sending.await().exceptionOrNull()).code)
        pass(5.seconds)
        assertEquals(1, lines.size)
        assertEquals(listOf("connected"), heard)
    }

    @Test
    fun `resume replaces it at once when nothing was heard for longer than a ping takes`() = runTest {
        val chat = started()
        lines[0].cut = true
        slept = 5.minutes.inWholeMilliseconds

        assertTrue(chat.resume())
        runCurrent()

        assertEquals(2, lines.size)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        assertEquals("Back again", chat.send("Back again").body)
    }

    @Test
    fun `resume replaces it even where reading the session back fails`() = runTest {
        val chat = started()
        lines[0].cut = true
        slept = 5.minutes.inWholeMilliseconds
        // Every read, because the next line reads the session as well, and may be the first to.
        inbox.readsSessions = false

        assertTrue(runCatching { chat.resume() }.exceptionOrNull() is CnctException)
        pass(1.seconds)

        assertEquals(2, lines.size)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `resume asks when it was heard from a moment ago`() = runTest {
        val chat = started()
        chat.resume()
        runCurrent()
        assertEquals(1, lines[0].pings)
        pass(10.seconds)
        assertEquals(1, lines.size)

        lines[0].cut = true
        chat.resume()
        pass(11.seconds)
        assertEquals(2, lines.size)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `it is given up on when it never signs in`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        assertEquals(CnctChatStatus.CONNECTING, chat.state.value.status)
        inbox.answersSockets = true
        pass(21.seconds)
        assertEquals(2, lines.size)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `nothing is asked of it after disconnect`() = runTest {
        val chat = started()
        lines[0].cut = true
        pass(25.seconds)
        chat.disconnect()
        pass(1.minutes)
        assertEquals(1, lines.size)
        assertEquals(CnctChatStatus.OFFLINE, chat.state.value.status)
    }

    @Test
    fun `a conversation stays closed whatever the server says of it a moment later`() = runTest {
        val chat = started()
        inbox.take()
        runCurrent()
        // Written into just as it closed, and open again on the server by the time it is read back.
        inbox.stub(
            "GET conversations",
            200,
            """{"conversations":[{"id":"conv_1","status":"OPEN","withPerson":true,"closedAt":null,
               "handover":{"waiting":false,"agentsOnline":true,"position":null}}]}""",
        )
        inbox.endConversation()
        runCurrent()

        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        val conversation = chat.state.value.conversation!!
        assertEquals(CnctConversationStatus.CLOSED, conversation.status)
        assertFalse(conversation.withPerson)
        assertTrue(conversation.closedAt != null)
    }
}
