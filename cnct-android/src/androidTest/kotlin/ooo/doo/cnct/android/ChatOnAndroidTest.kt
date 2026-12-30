package ooo.doo.cnct.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ooo.doo.cnct.CnctChatAuthor
import ooo.doo.cnct.CnctChatClient
import ooo.doo.cnct.CnctChatEvent
import ooo.doo.cnct.CnctChatPublicKey
import ooo.doo.cnct.CnctChatState
import ooo.doo.cnct.CnctChatStatus
import ooo.doo.cnct.CnctConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The client as an app holds it, on Android itself: real connections, the real Keystore, and the main
 * thread, where Android does not forgive a network call. Everything else is tested faster on the JVM.
 * What is here is what the JVM cannot say.
 */
@RunWith(AndroidJUnit4::class)
class ChatOnAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = ChatServer()

    /** What a view model's scope is. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val heard = CopyOnWriteArrayList<CnctChatEvent>()

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
        runBlocking { CnctKeystoreTokenStore(context).clear(STORED_AS) }
    }

    private fun client() = CnctChatClient(
        config = CnctConfig(baseUrl = server.url),
        credentials = CnctChatPublicKey(ChatServer.KEY),
        tokenStore = CnctKeystoreTokenStore(context),
        storageKey = STORED_AS,
        scope = scope,
    ).also { chat -> scope.launch(start = CoroutineStart.UNDISPATCHED) { chat.events.collect { heard += it } } }

    private suspend fun CnctChatClient.until(matches: (CnctChatState) -> Boolean): CnctChatState =
        withTimeout(PATIENCE) { state.first(matches) }

    private fun CnctChatState.bodies() = messages.map { it.body }

    @Test
    fun aWholeChatWithAHandOver() = runBlocking {
        val chat = client()
        chat.start(displayName = "Layla")
        chat.until { it.status == CnctChatStatus.LIVE }
        assertTrue(chat.state.value.canHandOver)

        chat.send("My internet is down")
        assertEquals(CnctChatAuthor.ASSISTANT, chat.send("Let me check.", from = CnctChatAuthor.ASSISTANT).from)
        val waiting = chat.handOver(reason = "Internet is down", phone = "33112233")
        assertTrue(waiting.handover!!.waiting)
        assertTrue(waiting.withPerson)

        server.take()
        server.say("Hello, this is Sara.")
        chat.until { "Hello, this is Sara." in it.bodies() && it.conversation?.handover?.waiting == false }
        val first = chat.state.value.conversation!!.id

        server.endConversation()
        chat.until { it.status == CnctChatStatus.ENDED }
        assertFalse(chat.state.value.conversation!!.withPerson)

        chat.send("One more thing")
        chat.until { it.status == CnctChatStatus.LIVE }
        assertTrue(first != chat.state.value.conversation!!.id)
        assertEquals(listOf("One more thing"), chat.state.value.bodies())
        assertEquals(1, heard.count { it == CnctChatEvent.Closed })
    }

    @Test
    fun aReturningCustomerIsKeptInTheKeystore() = runBlocking {
        val before = client()
        before.start(displayName = "Layla")
        before.send("Remember me")
        before.close()

        val kept = context.dataDir.walk().filter { it.isFile && "shared_prefs" in it.path }.map { it.readText() }.toList()
        assertTrue(kept.any { STORED_AS in it })
        assertFalse(kept.any { ChatServer.TOKEN in it })

        val after = client()
        assertTrue(after.resume())
        assertEquals(listOf("Remember me"), after.state.value.bodies())
    }

    @Test
    fun aMessageOnALineThatDiedArrivesOnTheNext() = runBlocking {
        val chat = client()
        chat.start(displayName = "Layla")
        chat.until { it.status == CnctChatStatus.LIVE }
        chat.send("Hello")

        server.line.die()
        server.say("Are you there?")
        val sending = async { chat.send("Yes, I am") }

        assertEquals("Yes, I am", withTimeout(PATIENCE) { sending.await() }.body)
        chat.until { "Are you there?" in it.bodies() }
        assertEquals(1, chat.state.value.bodies().count { it == "Yes, I am" })
        assertTrue(chat.state.value.messages.none { it.failed || it.pending })
        assertEquals(2, server.signedIn)
        assertEquals(1, heard.count { it == CnctChatEvent.Disconnected })
    }

    @Test
    fun backFromTheBackground() = runBlocking {
        val chat = client()
        chat.start(displayName = "Layla")
        chat.until { it.status == CnctChatStatus.LIVE }

        chat.disconnect()
        chat.until { it.status == CnctChatStatus.OFFLINE }
        server.say("Are you there?")
        assertTrue(chat.resume())
        assertEquals(listOf("Are you there?"), chat.state.value.bodies())
        chat.until { it.status == CnctChatStatus.LIVE }
        assertEquals("Back", chat.send("Back").body)
    }

    private companion object {
        const val STORED_AS = "on-android-test"

        /** Ten seconds until a dead line is noticed, and the rest for an emulator having a bad day. */
        const val PATIENCE = 60_000L
    }
}
