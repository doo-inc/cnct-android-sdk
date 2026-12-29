package ooo.doo.cnct.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import ooo.doo.cnct.CnctChatClient
import ooo.doo.cnct.CnctChatPublicKey
import ooo.doo.cnct.CnctConfig
import ooo.doo.cnct.CnctConversationStatus
import ooo.doo.cnct.CnctSocket
import ooo.doo.cnct.CnctSocketFactory
import ooo.doo.cnct.CnctSocketListener
import ooo.doo.cnct.CnctTransport
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** A file belongs to the conversation it was uploaded to, and the screen does not offer it to the next one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClosedWithFilesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var number = 1
    private lateinit var socket: CnctSocketListener

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val conversation = """{"id":"conv_$number","status":"OPEN","startedAt":"2026-12-28T10:00:00.000Z"}"""
        val body = when {
            path.endsWith("/attachments") -> """{"attachment":{"id":"att_$number","filename":"bill.pdf","mimeType":"application/pdf"}}"""
            path.endsWith("/session") -> """{"token":"t","visitor":{},"conversation":$conversation,"messages":[]}"""
            path.endsWith("/conversations") -> """{"conversations":[]}"""
            path.endsWith("/messages") -> """{"error":"This conversation has ended."}"""
            path.endsWith("/close") -> """{"ok":true}"""
            else -> """{"name":"Shop","isActive":true,"widget":{"chat":{"start":"message"}}}"""
        }
        val code = if (path.endsWith("/messages")) 409 else 200
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val client = CnctConfig(baseUrl = "https://cnct.test").let { config ->
        CnctChatClient(
            config = config,
            credentials = CnctChatPublicKey("inbox-public-key"),
            transport = CnctTransport(config, http),
            socketFactory = CnctSocketFactory { _, _, listener ->
                socket = listener
                object : CnctSocket {
                    override fun send(text: String) = true
                    override fun close(code: Int, reason: String?) = Unit
                }
            },
            scope = scope,
        )
    }
    private val controller = ChatController(client, scope, null, null) { null }

    @After
    fun done() = scope.cancel()

    private fun until(what: String, true_: () -> Boolean) {
        repeat(400) {
            ShadowLooper.idleMainLooper()
            if (true_()) return
            Thread.sleep(10)
        }
        throw AssertionError("Never: $what")
    }

    private fun withABillAttached() {
        controller.open()
        until("open") { controller.phase.value == ChatController.Phase.Chat }
        controller.addFiles(listOf(PickedFile("bill.pdf", "application/pdf", 10) { ByteArray(10).inputStream() }))
        until("uploaded") { controller.uploads.value.singleOrNull()?.status == ChatController.UploadStatus.DONE }
    }

    private fun closes() = socket.onMessage("""{"type":"chat.closed","payload":{}}""")

    @Test
    fun `a file still in the tray when the team closes the chat goes, and says so`() {
        withABillAttached()
        closes()
        until("ended") { client.state.value.conversation?.status == CnctConversationStatus.CLOSED }
        until("gone") { controller.uploads.value.isEmpty() }
        assertEquals(ChatController.Notice.Word(R.string.cnct_upload_failed, listOf("bill.pdf")), controller.notice.value)
    }

    @Test
    fun `but nothing is said where the visitor ended it`() {
        withABillAttached()
        controller.end()
        assertTrue(controller.uploads.value.isEmpty())
        closes()
        until("ended") { client.state.value.conversation?.status == CnctConversationStatus.CLOSED }
        assertNull(controller.notice.value)
    }

    @Test
    fun `a retry that cannot work says why`() {
        withABillAttached()
        controller.send("The bill") {}
        until("failed") { client.state.value.failed.size == 1 }
        val why = ChatController.Notice.Word(R.string.cnct_upload_failed, listOf("bill.pdf"))
        until("said") { controller.notice.value == why }
        number = 2
        controller.startNew()
        until("the next one") { client.state.value.conversation?.id == "conv_2" }
        val left = client.state.value.messages.single { it.failed }
        assertNull(controller.notice.value)
        controller.retry(left.clientKey!!)
        until("said again") { controller.notice.value == why }
    }
}
