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
import ooo.doo.cnct.support.AssistantInbox.Companion.KEY
import ooo.doo.cnct.support.AssistantInbox.Companion.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What 1.1 adds: an app whose own assistant answers hands a chat to the team, says which lines are the
 * assistant's, and never loses what is written after a chat has closed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HandOverTest {
    private val inbox = AssistantInbox()

    private suspend fun TestScope.started(): CnctChatClient {
        val chat = inbox.client(backgroundScope)
        chat.start(displayName = "Layla")
        runCurrent()
        return chat
    }

    /** Everything announced that an app acts on, in order, and every state that was ever drawn. */
    private inner class Watch(scope: TestScope, chat: CnctChatClient) {
        val said = mutableListOf<String>()
        val states = mutableListOf<CnctChatState>()
        val failed get() = states.flatMap { it.failed }.map { it.body }

        init {
            val now = UnconfinedTestDispatcher(scope.testScheduler)
            scope.backgroundScope.launch(now) {
                chat.events.collect { event ->
                    when (event) {
                        CnctChatEvent.Closed -> said += "closed"
                        is CnctChatEvent.ConversationUpdated -> said += "conversation ${event.conversation.id}"
                        is CnctChatEvent.Errored -> said += "error ${event.error.code}"
                        else -> Unit
                    }
                }
            }
            scope.backgroundScope.launch(now) { chat.state.collect { states += it } }
        }
    }

    private suspend fun CnctChatClient.uploadBill() = upload(ByteArray(20), "bill.png", "image/png")

    private fun CnctChatClient.bodies() = state.value.messages.map { it.body }

    // ── Handing over ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `asks with the reason and the number, and keeps where the customer stands`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        assertTrue(chat.state.value.canHandOver)
        assertFalse(chat.state.value.conversation!!.withPerson)

        val conversation = chat.handOver(reason = " Wants a refund ", phone = "3311 2233")

        assertEquals("""{"reason":"Wants a refund","phone":"3311 2233"}""", inbox.asked("handover").single().toString())
        assertEquals(CnctChatHandover(waiting = true, agentsOnline = true, position = 3), conversation.handover)
        assertTrue(conversation.withPerson)
        assertEquals(conversation, chat.state.value.conversation)
        assertEquals(listOf("conversation conv_1"), watch.said)
    }

    @Test
    fun `needs neither a reason nor a number`() = runTest {
        val chat = started()
        chat.handOver()
        chat.handOver(reason = "  ", phone = "")
        assertEquals(listOf("{}", "{}"), inbox.asked("handover").map { it.toString() })
    }

    @Test
    fun `follows the line as it moves, and forgets it when the chat closes`() = runTest {
        val chat = started()
        chat.handOver()
        inbox.push(
            """{"type":"chat.conversation.updated","payload":{"status":"OPEN","withPerson":false,"assignee":null,
               "handover":{"waiting":true,"agentsOnline":false,"position":1}}}""",
        )
        runCurrent()
        assertEquals(CnctChatHandover(waiting = true, agentsOnline = false, position = 1), chat.state.value.conversation?.handover)

        inbox.endConversation()
        runCurrent()
        val after = chat.state.value.conversation!!.handover!!
        assertFalse(after.waiting)
        assertNull(after.position)
    }

    /** Asks, and answers with a place in line once [meanwhile] has been heard over the socket. */
    private suspend fun TestScope.answeredLate(chat: CnctChatClient, meanwhile: () -> Unit): CnctChatConversation {
        inbox.server.holdNext()
        val asking = async { chat.handOver() }
        runCurrent()
        meanwhile()
        runCurrent()
        inbox.stub(
            "POST handover",
            200,
            """{"conversation":{"id":"conv_1","status":"OPEN","withPerson":false,"assignee":null,
               "handover":{"waiting":true,"agentsOnline":true,"position":3}}}""",
        )
        inbox.server.letGo()
        return asking.await()
    }

    @Test
    fun `keeps what was announced while its own answer was on the way`() = runTest {
        val chat = started()
        val conversation = answeredLate(chat) { inbox.take() }
        assertFalse(conversation.handover!!.waiting)
        assertEquals("Sara", conversation.assignee?.name)
        assertEquals(conversation, chat.state.value.conversation)
    }

    @Test
    fun `but not what was announced before the team had it`() = runTest {
        val chat = started()
        val conversation = answeredLate(chat) {
            inbox.push(
                """{"type":"chat.conversation.updated","payload":{"withPerson":false,
                   "handover":{"waiting":false,"agentsOnline":false,"position":null}}}""",
            )
        }
        assertEquals(3, conversation.handover?.position)
        assertTrue(chat.state.value.conversation!!.withPerson)
    }

    @Test
    fun `does not reopen a chat that closed while its answer was on the way`() = runTest {
        val chat = started()
        val conversation = answeredLate(chat) { inbox.endConversation() }
        assertEquals(CnctConversationStatus.CLOSED, conversation.status)
        assertEquals(CnctConversationStatus.CLOSED, chat.state.value.conversation?.status)
        assertFalse(chat.state.value.conversation!!.handover!!.waiting)
    }

    @Test
    fun `the team no longer has it once it closes, whatever the server goes on saying`() = runTest {
        val chat = started()
        chat.handOver()
        assertTrue(chat.state.value.conversation!!.withPerson, "from the hand-over, whatever the wait")
        inbox.take()
        runCurrent()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        // Found out by a refusal, so no frame said so first.
        assertFailsWith<CnctException> { chat.uploadBill() }
        runCurrent()
        assertEquals(1, inbox.asked("conversations", "GET").size)
        val closed = watch.states.mapNotNull { it.conversation }.filter { it.status == CnctConversationStatus.CLOSED }
        assertTrue(closed.isNotEmpty() && closed.none { it.withPerson })
    }

    @Test
    fun `starts a conversation first where there is none`() = runTest {
        val chat = inbox.client(backgroundScope)
        chat.handOver(reason = "Straight to a person")
        assertEquals(1, inbox.sessions)
        assertTrue(chat.state.value.conversation!!.handover!!.waiting)
    }

    @Test
    fun `starts a new one where the last has closed`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        val conversation = chat.handOver()
        assertEquals("conv_2", conversation.id)
        assertTrue(conversation.handover!!.waiting)
        assertEquals(listOf("closed", "conversation conv_2", "conversation conv_2"), watch.said)
    }

    @Test
    fun `is refused where the inbox does not take one, and the state says so beforehand`() = runTest {
        inbox.takesHandover = false
        val chat = started()
        assertNull(chat.state.value.conversation?.handover)
        assertFalse(chat.state.value.canHandOver)
        assertEquals(CnctErrorCode.HANDOVER_UNAVAILABLE, assertFailsWith<CnctException> { chat.handOver() }.code)
        assertEquals(1, inbox.sessions, "nothing was started over it")
    }

    @Test
    fun `gives a server older than the call the same answer`() = runTest {
        val chat = started()
        inbox.stub("POST handover", 404, """{"error":"Not Found"}""")
        assertEquals(CnctErrorCode.HANDOVER_UNAVAILABLE, assertFailsWith<CnctException> { chat.handOver() }.code)
    }

    // ── Who is speaking ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `marks the assistant's lines, and only those, over the socket`() = marks(socket = true)

    @Test
    fun `marks the assistant's lines, and only those, over HTTP`() = marks(socket = false)

    private fun marks(socket: Boolean) = runTest {
        inbox.answersSockets = socket
        val chat = started()
        val watch = Watch(this, chat)

        val sent = chat.send("Your bill is due on Sunday.", from = CnctChatAuthor.ASSISTANT)
        assertEquals(CnctSpeaker.CALLER, sent.speaker)
        assertEquals(CnctChatAuthor.ASSISTANT, sent.from)
        assertFalse(sent.isVisitors)
        chat.send("Thanks")
        chat.send("Really", from = CnctChatAuthor.VISITOR)

        assertEquals(if (socket) 0 else 3, inbox.asked("messages").size)
        assertEquals(listOf("assistant", null, null), inbox.sends.map { it.text("from") })
        assertEquals(listOf(CnctChatAuthor.ASSISTANT, null, null), chat.state.value.messages.map { it.from })
        // The bubble says so from the first moment, before the server has answered.
        val first = watch.states.first { it.messages.firstOrNull()?.pending == true }.messages.first()
        assertEquals(CnctChatAuthor.ASSISTANT, first.from)
    }

    @Test
    fun `says it again on a retry`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.stub("POST messages", 500, """{"error":"No."}""")
        assertFailsWith<CnctException> { chat.send("Let me check.", clientKey = "k1", from = CnctChatAuthor.ASSISTANT) }
        chat.retry("k1")
        val once = """{"body":"Let me check.","clientKey":"k1","from":"assistant"}"""
        assertEquals(listOf(once, once), inbox.asked("messages").map { it.toString() })
    }

    // ── Writing after the conversation has closed ────────────────────────────────────────────────

    @Test
    fun `finds out over the socket, says so, and sends it to a new one`() = findsOut(socket = true)

    @Test
    fun `finds out over HTTP, says so, and sends it to a new one`() = findsOut(socket = false)

    private fun findsOut(socket: Boolean) = runTest {
        inbox.answersSockets = socket
        val chat = started()
        chat.send("The first conversation")
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)

        val message = chat.send("Are you there?", clientKey = "k2")

        assertEquals("Are you there?", message.body)
        assertEquals("k2", message.clientKey)
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status)
        assertEquals(listOf("Are you there?"), chat.bodies())
        assertEquals(2, inbox.sessions)
        assertNull(chat.state.value.error)
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(emptyList(), watch.failed, "it never looked like a failure")
        val onScreen = watch.states.map { state -> state.messages.any { it.clientKey == "k2" } }.dropWhile { !it }
        assertTrue(onScreen.isNotEmpty() && onScreen.all { it }, "and never left the screen")

        runCurrent()
        assertEquals(if (socket) CnctChatStatus.LIVE else CnctChatStatus.CONNECTING, chat.state.value.status)
        chat.send("Still here")
        assertEquals(2, inbox.sessions, "the next one goes where this one did")
    }

    @Test
    fun `does not ask the old conversation once it is known to be over`() = runTest {
        val chat = started()
        inbox.endConversation()
        runCurrent()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        val watch = Watch(this, chat)
        chat.send("One more thing")
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(listOf("conversation conv_2"), watch.said, "closed was said when it closed")
        assertEquals(1, inbox.sends.size, "whichever way it went")
    }

    @Test
    fun `starts one conversation for several messages at once, the close known`() = several(silently = false)

    @Test
    fun `starts one conversation for several messages at once, the close found out`() = several(silently = true)

    private fun several(silently: Boolean) = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently)
        runCurrent()
        val sending = listOf(
            async { chat.send("My bill is wrong") },
            async { chat.send("Let me look at that.", from = CnctChatAuthor.ASSISTANT) },
            async { chat.send("Hello?") },
        )
        sending.forEach { it.await() }
        assertEquals(2, inbox.sessions)
        assertEquals(listOf("Hello?", "Let me look at that.", "My bill is wrong"), chat.bodies().sorted())
        val before = if (silently) emptyList() else listOf("conversation conv_1")
        assertEquals(before + listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(emptyList(), watch.failed)
    }

    @Test
    fun `joins the conversation another message has begun, when its own refusal comes late`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        inbox.refusedOnce += "Slow"
        inbox.server.holdNext()
        val slow = async { chat.send("Slow") }
        runCurrent()
        chat.send("Quick")
        assertEquals("conv_2", chat.state.value.conversation?.id)
        inbox.server.letGo()
        assertEquals("Slow", slow.await().body)
        assertEquals(2, inbox.sessions)
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(listOf("Quick", "Slow"), chat.bodies().sorted())
    }

    @Test
    fun `starts yet another where the next one has closed as well by the time it is refused`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.endConversation(silently = true)
        inbox.refusedOnce += "Slow"
        inbox.server.holdNext()
        val slow = async { chat.send("Slow") }
        runCurrent()
        chat.send("Quick")
        inbox.endConversation(silently = true)
        chat.resume()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        inbox.server.letGo()
        assertEquals("Slow", slow.await().body)
        assertEquals("conv_3", chat.state.value.conversation?.id)
    }

    @Test
    fun `takes along a message the old connection never answered`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.unanswered += "Into the void"
        val unheard = async { chat.send("Into the void") }
        runCurrent()
        inbox.unanswered.clear()
        inbox.endConversation(silently = true)
        chat.send("Hello?")
        assertEquals("Into the void", unheard.await().body)
        assertEquals(emptyList(), watch.failed)
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(2, chat.state.value.messages.size)
    }

    @Test
    fun `goes to a new one when the message and the close cross`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.unanswered += "And one more thing"
        val crossed = async { chat.send("And one more thing") }
        runCurrent()
        inbox.unanswered.clear()
        inbox.endConversation()
        assertEquals("And one more thing", crossed.await().body)
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(listOf("conversation conv_1", "closed", "conversation conv_2"), watch.said)
        assertEquals(emptyList(), watch.failed)
    }

    @Test
    fun `a visitor who ends it does not begin another with what was on its way`() = runTest {
        val chat = started()
        inbox.unanswered += "Never mind"
        val sending = async { runCatching { chat.send("Never mind") } }
        runCurrent()
        // `chat.closed` gets there before the answer to the call does.
        inbox.server.holdNext()
        val ending = async { chat.end() }
        runCurrent()
        inbox.endConversation()
        runCurrent()
        inbox.server.letGo()
        ending.await()
        assertEquals(CnctErrorCode.OFFLINE, (sending.await().exceptionOrNull() as CnctException).code)
        assertEquals(1, inbox.sessions)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
    }

    @Test
    fun `nor where that is refused only after they have ended it`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.server.holdNext()
        val sending = async { runCatching { chat.send("Never mind", clientKey = "k5") } }
        runCurrent()
        chat.end()
        inbox.server.letGo()
        assertEquals(CnctErrorCode.OFFLINE, (sending.await().exceptionOrNull() as CnctException).code)
        assertEquals(1, inbox.sessions)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        // Theirs to send after all, if they want to.
        chat.retry("k5")
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `still moves a message on where the visitor's own end did not get through`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.stub("POST close", 500, """{"error":"No."}""")
        assertFailsWith<CnctException> { chat.end() }
        inbox.endConversation(silently = true)
        chat.send("Hello?")
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `announces the visitor's own end where the answer gets here before the frame`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        // Answered with no frame sent yet, which is an order a real network gives too.
        inbox.endConversation(silently = true)
        inbox.stub("POST close", 200, """{"ok":true}""")
        chat.end()
        runCurrent()
        assertEquals(listOf("closed"), watch.said)
        inbox.endConversation()
        runCurrent()
        assertEquals(listOf("closed"), watch.said)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
    }

    @Test
    fun `and once where the frame gets here first`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.server.holdNext()
        val ending = async { chat.end() }
        runCurrent()
        inbox.endConversation()
        runCurrent()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        inbox.server.letGo()
        ending.await()
        runCurrent()
        assertEquals(listOf("conversation conv_1", "closed"), watch.said)
    }

    @Test
    fun `is not closed by the answer to an end that the next conversation overtook`() = runTest {
        val chat = started()
        inbox.server.holdNext()
        val ending = async { chat.end() }
        runCurrent()
        inbox.endConversation()
        inbox.stub("POST close", 200, """{"ok":true}""")
        runCurrent()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        chat.send("Something else")
        inbox.server.letGo()
        ending.await()
        runCurrent()
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `is not undone by a reading of the old conversation that arrives after`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        inbox.server.holdNext()
        val reading = async { chat.resume() }
        runCurrent()
        chat.send("Hello?")
        inbox.stub(
            "GET session",
            200,
            """{"conversation":{"id":"conv_1","status":"CLOSED","startedAt":"2026-09-08T09:59:00.000Z"},"messages":[]}""",
        )
        inbox.server.letGo()
        assertTrue(reading.await())
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status)
        assertEquals(listOf("Hello?"), chat.bodies())
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
    }

    /** Reads the session back, with [meanwhile] heard after the server had already written its answer. */
    private suspend fun TestScope.readSlowly(chat: CnctChatClient, meanwhile: () -> Unit) {
        inbox.stub(
            "GET session",
            200,
            """{"conversation":{"id":"conv_1","status":"OPEN","startedAt":"2026-09-08T09:59:00.000Z","withPerson":false,
               "assignee":null,"handover":{"waiting":true,"agentsOnline":true,"position":3}},"messages":[]}""",
        )
        inbox.server.holdNext()
        val reading = async { chat.resume() }
        runCurrent()
        meanwhile()
        runCurrent()
        inbox.server.letGo()
        assertTrue(reading.await())
        runCurrent()
    }

    @Test
    fun `is not reopened by a reading from before it closed`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        // The close alone, with no status before it to be laid over the reading.
        inbox.endConversation(silently = true)
        readSlowly(chat) { inbox.push("""{"type":"chat.closed","payload":{}}""") }
        assertEquals(CnctConversationStatus.CLOSED, chat.state.value.conversation?.status)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        chat.send("Hello?")
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
    }

    @Test
    fun `keeps who took it, over a reading from before they did`() = runTest {
        val chat = started()
        chat.handOver()
        readSlowly(chat) { inbox.take() }
        val conversation = chat.state.value.conversation!!
        assertEquals("Sara", conversation.assignee?.name)
        assertEquals(CnctChatHandover(waiting = false, agentsOnline = true, position = null), conversation.handover)
        // What was said before a reading is not news to it.
        inbox.stub("GET session", 200, """{"conversation":{"id":"conv_1","status":"OPEN","assignee":null},"messages":[]}""")
        chat.resume()
        assertNull(chat.state.value.conversation?.assignee)
    }

    @Test
    fun `follows the visitor when another of their devices has moved on`() = runTest {
        val chat = started()
        inbox.moveOn()
        chat.send("From the first phone")
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(listOf("From the first phone"), chat.bodies())
    }

    @Test
    fun `tries once - refused in the new one as well, it fails and can be retried`() = runTest {
        inbox.answersSockets = false
        inbox.closesAtOnce = true
        val chat = started()
        inbox.endConversation(silently = true)
        val refused = assertFailsWith<CnctException> { chat.send("Hello", clientKey = "k3") }
        assertEquals(CnctErrorCode.CONVERSATION_CLOSED, refused.code)
        assertEquals(2, inbox.sessions)
        assertTrue(chat.state.value.messages.last().failed)
        inbox.closesAtOnce = false
        chat.retry("k3")
        assertEquals("conv_3", chat.state.value.conversation?.id)
        assertEquals(listOf("k3"), chat.state.value.messages.map { it.clientKey })
    }

    @Test
    fun `fails with why, where a new conversation cannot be started`() = runTest {
        val chat = started()
        inbox.endConversation()
        runCurrent()
        inbox.stub("POST $KEY/session", 409, """{"error":"This chat is not accepting messages right now."}""")
        val why = assertFailsWith<CnctException> { chat.send("Hello", clientKey = "k4") }
        assertEquals("This chat is not accepting messages right now.", why.message)
        assertTrue(chat.state.value.messages.last().failed)
        chat.retry("k4")
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `brings along what never got there, with its way back`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.stub("POST messages", 500, """{"error":"No."}""")
        assertFailsWith<CnctException> { chat.send("Lost") }
        inbox.endConversation(silently = true)
        chat.send("New")
        assertEquals(listOf("Lost", "New"), chat.bodies().sorted())
        chat.retry(chat.state.value.failed.single().clientKey!!)
        assertEquals(emptyList(), chat.state.value.failed)
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    // ── Files ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `does not move files over the socket, wherever the conversation went`() = filesStay(socket = true)

    @Test
    fun `does not move files over HTTP, wherever the conversation went`() = filesStay(socket = false)

    private fun filesStay(socket: Boolean) = runTest {
        inbox.answersSockets = socket
        val chat = started()
        val stale = chat.uploadBill()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        val refused = assertFailsWith<CnctException> { chat.send("The bill", listOf(stale.id)) }
        assertEquals(CnctErrorCode.CONVERSATION_CLOSED, refused.code)
        assertEquals(1, inbox.sessions, "and starts nothing over it")
        assertEquals(listOf("closed", "error conversation_closed"), watch.said, "but the close is news")

        chat.send("Hello?")
        assertEquals("conv_2", chat.state.value.conversation?.id)
        val before = inbox.sends.size
        val again = assertFailsWith<CnctException> { chat.send("The bill", listOf(stale.id)) }
        assertEquals(CnctErrorCode.CONVERSATION_CLOSED, again.code)
        assertEquals(before, inbox.sends.size, "not even asked")
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status, "and the new one is not over")
    }

    @Test
    fun `does not send files after the visitor ended it, and says why`() = runTest {
        val chat = started()
        val bill = chat.uploadBill()
        chat.end()
        val refused = assertFailsWith<CnctException> { chat.send("The bill", listOf(bill.id)) }
        assertEquals(CnctErrorCode.CONVERSATION_CLOSED, refused.code)
        assertEquals(1, inbox.sessions)
    }

    @Test
    fun `says it has closed when an upload is how it finds out`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        assertEquals(CnctErrorCode.CONVERSATION_CLOSED, assertFailsWith<CnctException> { chat.uploadBill() }.code)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        // The frame that crossed with the refusal is not a second close, and nothing signs in again.
        inbox.endConversation()
        advanceTimeBy(60.seconds)
        assertEquals(listOf("closed"), watch.said)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        chat.uploadBill()
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `uploads into a new one, and the message goes with it`() = runTest {
        val chat = started()
        inbox.endConversation()
        runCurrent()
        val file = chat.uploadBill()
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(1, chat.send("The bill", listOf(file.id)).attachments.size)
        assertEquals(2, inbox.sessions)
    }

    // ── A close nobody was connected to hear ─────────────────────────────────────────────────────

    @Test
    fun `is announced when the session is read back, once`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        chat.resume()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        chat.resume()
        // Nor when the frame that was on its way turns up.
        inbox.endConversation()
        runCurrent()
        assertEquals(listOf("closed"), watch.said)
    }

    @Test
    fun `is announced when the connection comes back and is refused, and the visitor is kept`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        inbox.hangUp(1006)
        advanceTimeBy(5.seconds)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        assertEquals(listOf("closed"), watch.said)
        assertTrue(chat.hasSession)
        chat.send("Still me")
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `is announced once where the status is all that arrived`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        inbox.push("""{"type":"chat.conversation.updated","payload":{"status":"CLOSED"}}""")
        runCurrent()
        assertEquals(listOf("conversation conv_1", "closed"), watch.said)
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
    }

    @Test
    fun `tries again after a pause when the refusal was about neither`() = runTest {
        val chat = started()
        inbox.refusesSockets = true
        val before = inbox.asked("session", "GET").size
        inbox.hangUp(1006)
        advanceTimeBy(700.milliseconds)
        assertEquals(CnctChatStatus.OFFLINE, chat.state.value.status)
        assertTrue(chat.hasSession)
        assertEquals(before + 1, inbox.asked("session", "GET").size, "not at once")
        inbox.refusesSockets = false
        advanceTimeBy(5.seconds)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
    }

    @Test
    fun `is announced when another of their devices has begun the next one`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.moveOn()
        inbox.hangUp(1006)
        advanceTimeBy(5.seconds)
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        chat.send("Here now")
        assertEquals(2, inbox.connections.size, "the new connection is already the new conversation's")
        assertEquals(emptyList(), inbox.asked("messages"), "and still in use")
        assertEquals(1, inbox.sessions)
        assertEquals("conv_2", chat.state.value.conversation?.id)
    }

    @Test
    fun `lets go of a connection that belongs to the one that was replaced`() = replacedUnderTheSocket(1) { it.resume() }

    @Test
    fun `is announced when starting is how the next one turns up`() = replacedUnderTheSocket(2) { it.start() }

    private fun replacedUnderTheSocket(sessions: Int, find: suspend (CnctChatClient) -> Unit) = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.moveOn()
        find(chat)
        runCurrent()
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        assertEquals(2, inbox.connections.size)
        chat.send("Here now")
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(sessions, inbox.sessions)
    }

    @Test
    fun `a late refusal by the replaced one is not a close of the next`() = runTest {
        inbox.answersSockets = false
        val chat = started()
        val watch = Watch(this, chat)
        inbox.refusedOnce += "Slow"
        inbox.server.holdNext()
        val sending = async { chat.send("Slow") }
        runCurrent()
        inbox.moveOn()
        chat.resume()
        inbox.server.letGo()
        assertEquals("Slow", sending.await().body)
        assertEquals(listOf("closed", "conversation conv_2"), watch.said)
        assertEquals(1, inbox.sessions)
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status)
    }

    @Test
    fun `comes back to life where the next one was begun elsewhere, with nothing said twice`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation()
        runCurrent()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        inbox.moveOn()
        chat.resume()
        runCurrent()
        assertEquals(CnctChatStatus.LIVE, chat.state.value.status)
        assertEquals(listOf("conversation conv_1", "closed", "conversation conv_2"), watch.said)
    }

    @Test
    fun `is announced when signing in is how it comes out`() = runTest {
        val chat = started()
        val watch = Watch(this, chat)
        inbox.endConversation(silently = true)
        chat.identify(CnctChatIdentity(userId = "u1", userHash = "hash"))
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        assertEquals(listOf("closed"), watch.said)
    }

    @Test
    fun `a late reading for a token no longer held is let go`() =
        lateAnswer(200, """{"conversation":{"id":"conv_0","status":"CLOSED"},"messages":[]}""")

    @Test
    fun `a late refusal of a token no longer held is let go`() = lateAnswer(401, """{"error":"Expired."}""")

    @Test
    fun `there is no session once another reading has forgotten it`() = forgottenMeanwhile(401, """{"error":"Expired."}""")

    @Test
    fun `whatever this one read`() = forgottenMeanwhile(200, """{"conversation":{"id":"conv_1","status":"OPEN"}}""")

    private fun forgottenMeanwhile(status: Int, body: String) = runTest {
        inbox.answersSockets = false
        val chat = started()
        inbox.server.holdNext()
        val slow = async { chat.resume() }
        runCurrent()
        inbox.stub("GET session", 401, """{"error":"Expired."}""")
        inbox.stub("GET session", status, body)
        assertFalse(chat.resume())
        inbox.server.letGo()
        assertFalse(slow.await())
        assertFalse(chat.hasSession)
    }

    private fun lateAnswer(status: Int, body: String) = runTest {
        inbox.answersSockets = false
        val chat = started()
        val watch = Watch(this, chat)
        inbox.server.holdNext()
        val reading = async { chat.resume() }
        runCurrent()
        chat.identify(CnctChatIdentity(userId = "u1", userHash = "hash"))
        inbox.stub("GET session", status, body)
        inbox.server.letGo()
        assertTrue(reading.await())
        assertTrue(chat.hasSession)
        assertEquals("conv_1", chat.state.value.conversation?.id)
        assertEquals(CnctConversationStatus.OPEN, chat.state.value.conversation?.status)
        assertFalse("closed" in watch.said)
    }

    @Test
    fun `is not news about a conversation this client never knew`() = runTest {
        val store = CnctTokenStore.memory()
        inbox.client(backgroundScope, store).apply { start(displayName = "Layla") }.close()
        inbox.endConversation(silently = true)

        val chat = inbox.client(backgroundScope, store)
        val watch = Watch(this, chat)
        chat.resume()
        assertEquals(CnctChatStatus.ENDED, chat.state.value.status)
        assertEquals(emptyList(), watch.said)
    }

    @Test
    fun `starts over from a stored session nobody has read back`() = runTest {
        val store = CnctTokenStore.memory()
        inbox.client(backgroundScope, store).apply { start(displayName = "Layla") }.close()
        inbox.endConversation(silently = true)

        val chat = inbox.client(backgroundScope, store)
        val watch = Watch(this, chat)
        val back = async { chat.send("I am back") }
        val hello = async { chat.send("Hello?") }
        back.await()
        hello.await()
        assertEquals("conv_2", chat.state.value.conversation?.id)
        assertEquals(2, inbox.sessions)
        assertEquals(listOf("conversation conv_2"), watch.said)
    }
}
