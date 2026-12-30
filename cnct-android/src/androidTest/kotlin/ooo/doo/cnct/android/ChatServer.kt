package ooo.doo.cnct.android

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The platform as an app with its own assistant meets it, over real connections on the device: one open
 * conversation per visitor, a hand-over, and a closed conversation that refuses to be written in.
 */
class ChatServer : Dispatcher(), Closeable {
    private val http = MockWebServer().also {
        it.dispatcher = this
        it.start(InetAddress.getByName("127.0.0.1"), 0)
    }
    private val sockets = CopyOnWriteArrayList<WebSocket>()
    private val messages = mutableListOf<JSONObject>()
    private var number = 0
    private var closed = false
    private var asked = false
    private var taken = false

    /** How many sockets have signed in. */
    @Volatile var signedIn = 0
        private set

    /** The line this app reaches the server over. */
    val line = Line(http.port)
    val url get() = "http://127.0.0.1:${line.port}"

    @Synchronized
    fun take() {
        taken = true
        push("chat.conversation.updated", JSONObject().put("withPerson", true).put("handover", handover()))
    }

    @Synchronized
    fun say(body: String) {
        val message = message("OPERATOR", body)
        messages += message
        push("chat.message", JSONObject().put("message", message))
    }

    /** The platform's order: the status, the close, and then it hangs up. */
    @Synchronized
    fun endConversation() {
        closed = true
        push("chat.conversation.updated", JSONObject().put("status", "CLOSED").put("withPerson", taken))
        push("chat.closed", JSONObject())
        sockets.forEach { it.close(1000, "Conversation closed") }
    }

    override fun close() {
        line.close()
        http.shutdown()
    }

    private fun push(type: String, payload: JSONObject) {
        val frame = JSONObject().put("type", type).put("payload", payload).toString()
        sockets.forEach { it.send(frame) }
    }

    private fun handover() = JSONObject()
        .put("waiting", asked && !taken && !closed)
        .put("agentsOnline", true)
        .put("position", if (asked && !taken && !closed) 1 else JSONObject.NULL)

    private fun conversation() = JSONObject()
        .put("id", "conv_$number")
        .put("status", if (closed) "CLOSED" else "OPEN")
        .put("startedAt", "2026-09-08T09:59:00.000Z")
        .put("withPerson", taken)
        .put("handover", handover())

    private fun message(speaker: String, body: String) = JSONObject()
        .put("id", "msg_${number}_${messages.size}")
        .put("speaker", speaker)
        .put("type", "TEXT")
        .put("body", body)
        .put("createdAt", "2026-09-08T10:00:%02d.000Z".format(messages.size))

    private fun write(sent: JSONObject): JSONObject {
        messages.firstOrNull { it.optString("clientKey") == sent.getString("clientKey") }?.let { return it }
        val row = message("CALLER", sent.getString("body")).put("clientKey", sent.getString("clientKey"))
        if (sent.has("from")) row.put("from", sent.getString("from"))
        messages += row
        return row
    }

    private fun session() = JSONObject()
        .put("visitor", JSONObject().put("displayName", "Layla"))
        .put("conversation", conversation())
        .put("messages", JSONArray(messages))

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.requestUrl!!.encodedPath
        if (path == "/ws/chat") return MockResponse().withWebSocketUpgrade(Visitor())
        val known = request.getHeader("x-chat-token") == TOKEN
        return when ("${request.method} ${path.removePrefix("/api/chat/public/")}") {
            "POST $KEY/session" -> {
                if (number == 0 || closed || !known) begin()
                ok(session().put("token", TOKEN))
            }
            "GET session" -> if (known) ok(session()) else refuse(401)
            "GET conversations" -> ok(JSONObject().put("conversations", JSONArray(listOf(conversation()))))
            "POST messages" -> if (closed) refuse(409) else ok(write(JSONObject(request.body.readUtf8())))
            "POST handover" -> {
                asked = true
                ok(JSONObject().put("conversation", conversation()))
            }
            else -> refuse(404)
        }
    }

    private fun begin() {
        number += 1
        closed = false
        asked = false
        taken = false
        messages.clear()
    }

    private fun ok(body: JSONObject) = MockResponse().setHeader("content-type", "application/json").setBody(body.toString())

    private fun refuse(status: Int) = ok(JSONObject().put("error", "No.")).setResponseCode(status)

    private inner class Visitor : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(this@ChatServer) {
            val frame = JSONObject(text)
            when (frame.getString("type")) {
                "auth" -> if (closed || frame.getString("token") != TOKEN) {
                    webSocket.close(1008, "Unauthorized")
                } else {
                    sockets += webSocket
                    signedIn += 1
                    webSocket.send("""{"type":"authenticated","accepts":["ping","typing","send"]}""")
                }
                "ping" -> webSocket.send("""{"type":"pong"}""")
                "send" -> webSocket.send(
                    JSONObject().put("type", "ack").put("id", frame.getString("id")).put("message", write(frame)).toString(),
                )
            }
            Unit
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            sockets -= webSocket
            webSocket.close(code, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            sockets -= webSocket
        }
    }

    companion object {
        const val KEY = "inbox-public-key"
        const val TOKEN = "visitor-token-1"
    }
}

/**
 * What lies between the phone and the server. [die] is what a changed network or a carrier's timeout does:
 * every connection open now stays open and carries nothing, and neither end is told. A later one works.
 */
class Line(private val server: Int) : Closeable {
    private val door = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val open = CopyOnWriteArrayList<Connection>()

    val port: Int get() = door.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val phone = try {
                    door.accept()
                } catch (_: IOException) {
                    return@thread
                }
                open += Connection(phone, Socket("127.0.0.1", server))
            }
        }
    }

    fun die() = open.forEach { it.dead = true }

    override fun close() {
        door.close()
        open.forEach { it.close() }
    }

    private class Connection(private val phone: Socket, private val server: Socket) : Closeable {
        @Volatile var dead = false

        init {
            carry(phone, server)
            carry(server, phone)
        }

        private fun carry(from: Socket, to: Socket) = thread(isDaemon = true) {
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val count = from.getInputStream().read(buffer)
                    if (count < 0) break
                    if (!dead) to.getOutputStream().write(buffer, 0, count)
                }
            } catch (_: IOException) {
                // Closed from the other side.
            }
            if (!dead) close()
        }

        override fun close() {
            phone.close()
            server.close()
        }
    }
}
