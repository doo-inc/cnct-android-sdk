package ooo.doo.cnct.support

import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ooo.doo.cnct.CnctChatClient
import ooo.doo.cnct.CnctChatPublicKey
import ooo.doo.cnct.CnctConfig
import ooo.doo.cnct.CnctSocket
import ooo.doo.cnct.CnctSocketFactory
import ooo.doo.cnct.CnctSocketListener
import ooo.doo.cnct.CnctTokenStore
import ooo.doo.cnct.CnctTransport

/**
 * The platform as an app with its own assistant meets it: one open conversation per visitor, a closed
 * one that refuses to be written in over either transport, and a hand-over with a place in line. A
 * socket belongs to the conversation that was open when it signed in, as the real one does.
 */
class AssistantInbox {
    private var number = 0
    private var closed = false
    private var asked = false
    private var taken = false
    private val stored = mutableListOf<JsonObject>()
    private val stubs = HashMap<String, ArrayDeque<FakeHttp.Answer>>()

    /** False on an inbox that is not set up for one, which then says nothing about it. */
    var takesHandover = true

    /** False is the moment between connections, when everything goes over HTTP. */
    var answersSockets = true

    /** False is a server that cannot read a session back, however often it is asked. */
    var readsSessions = true

    /** Every socket refused, by a server whose sessions are otherwise fine. */
    var refusesSockets = false

    /** Closed again the moment it opens. */
    var closesAtOnce = false

    /** Bodies the socket takes and never answers, as when the connection dies under a send. */
    val unanswered = mutableSetOf<String>()

    /** Bodies refused once over HTTP, whatever has begun since: their conversation had ended. */
    val refusedOnce = mutableSetOf<String>()

    val connections = mutableListOf<Connection>()
    val server = FakeHttp(::answer)

    inner class Connection(val listener: CnctSocketListener) : CnctSocket {
        val sent = mutableListOf<JsonObject>()
        var pings = 0
        var closedByClient = false

        /** Dead, with neither end told: nothing the client writes arrives, and nothing reaches it. */
        var cut = false
        private var boundTo = 0

        override fun send(text: String): Boolean {
            val frame = Json.parseToJsonElement(text).jsonObject
            if (frame.text("type") == "ping") pings++ else sent += frame
            if (!answersSockets || cut) return true
            when (frame.text("type")) {
                "ping" -> listener.onMessage("""{"type":"pong"}""")
                "auth" -> {
                    // The platform will not sign a socket in to a conversation that has closed, and
                    // says so with the code it uses for a dead token.
                    if (closed || refusesSockets) {
                        listener.onClosed(1008, null)
                        return true
                    }
                    boundTo = number
                    listener.onMessage("""{"type":"authenticated","accepts":["ping","typing","send"]}""")
                }
                "send" -> {
                    val id = frame.text("id")
                    val refusal = when {
                        frame.text("body") in unanswered -> return true
                        boundTo != number -> "conversation_changed"
                        closed -> "conversation_closed"
                        else -> null
                    }
                    listener.onMessage(
                        if (refusal != null) {
                            """{"type":"error","id":"$id","code":"$refusal","error":"It has ended."}"""
                        } else {
                            """{"type":"ack","id":"$id","message":${write(frame)}}"""
                        },
                    )
                }
            }
            return true
        }

        override fun close(code: Int, reason: String?) {
            closedByClient = true
        }
    }

    fun client(scope: CoroutineScope, store: CnctTokenStore = CnctTokenStore.memory()): CnctChatClient {
        val config = CnctConfig(baseUrl = "https://cnct.test")
        return CnctChatClient(
            config = config,
            credentials = CnctChatPublicKey(KEY),
            tokenStore = store,
            transport = CnctTransport(config, server.client),
            socketFactory = CnctSocketFactory { _, _, listener -> Connection(listener).also { connections += it } },
            scope = scope,
        )
    }

    fun push(frame: String) = connections.last().run { if (!cut) listener.onMessage(frame) }

    /** Answer the next request to a path with this instead, once. */
    fun stub(path: String, status: Int, body: String) {
        stubs.getOrPut(path) { ArrayDeque() } += FakeHttp.Answer(status, body)
    }

    /** Close the conversation. `silently` is a close nobody was connected to hear. */
    fun endConversation(silently: Boolean = false) {
        closed = true
        if (!silently) hearOfTheClose()
    }

    /**
     * Somebody on the team takes it. Only from here does the platform call it a person's, and it goes on
     * doing so after the close.
     */
    fun take() {
        taken = true
        push(
            """{"type":"chat.conversation.updated","payload":{"status":"OPEN","withPerson":true,
               "assignee":{"kind":"person","name":"Sara"},
               "handover":{"waiting":false,"agentsOnline":true,"position":null}}}""",
        )
    }

    /** The platform's order: the status, the close, and then it hangs up. */
    private fun hearOfTheClose() {
        push("""{"type":"chat.conversation.updated","payload":{"status":"CLOSED","withPerson":$taken}}""")
        push("""{"type":"chat.closed","payload":{}}""")
        hangUp(1000)
    }

    fun hangUp(code: Int) = connections.last().listener.onClosed(code, null)

    /** Another of the visitor's devices starts the next conversation. */
    fun moveOn() = open()

    fun asked(path: String, method: String = "POST"): List<JsonObject> =
        server.seen.filter { it.method == method && it.path == "/api/chat/public/$path" }.map { if (it.body.isEmpty()) JsonObject(emptyMap()) else it.json }

    val sessions: Int get() = asked("$KEY/session").size

    /** Every attempt to write a message, over either transport. */
    val sends: List<JsonObject> get() = asked("messages") + connections.flatMap { it.sent }.filter { it.text("type") == "send" }

    private fun open() {
        number += 1
        closed = false
        asked = false
        taken = false
        stored.clear()
    }

    private val waiting get() = asked && !taken && !closed

    private fun conversation(): JsonObject = buildJsonObject {
        put("id", "conv_$number")
        put("status", if (closed) "CLOSED" else "OPEN")
        put("startedAt", "2026-09-08T09:59:00.000Z")
        put("withPerson", taken)
        put("assignee", JsonNull)
        if (takesHandover) {
            put(
                "handover",
                buildJsonObject {
                    put("waiting", waiting)
                    put("agentsOnline", true)
                    put("position", if (waiting) JsonPrimitive(3) else JsonNull)
                },
            )
        }
    }

    private fun write(body: JsonObject): JsonObject {
        val key = body.text("clientKey")
        stored.firstOrNull { it.text("clientKey") == key }?.let { return it }
        val row = buildJsonObject {
            put("id", "msg_${number}_${stored.size}")
            put("speaker", "CALLER")
            put("type", "TEXT")
            put("body", body.text("body"))
            put("clientKey", key)
            put("createdAt", "2026-09-08T10:00:0${stored.size}.000Z")
            val files = body["attachmentIds"]?.jsonArray.orEmpty().map { JsonObject(mapOf("id" to it)) }
            put("attachments", JsonArray(files))
            if (takesHandover) body["from"]?.let { put("from", it) }
        }
        stored += row
        return row
    }

    private fun ok(body: JsonObject) = FakeHttp.Answer(200, body.toString())

    private fun session(at: JsonObject = conversation()) = buildJsonObject {
        put("token", "visitor-token-1")
        put("visitor", buildJsonObject { put("displayName", "Layla") })
        put("conversation", at)
        put("messages", JsonArray(stored.toList()))
    }

    private fun answer(request: FakeHttp.Seen): FakeHttp.Answer {
        val path = request.path.removePrefix("/api/chat/public/")
        stubs["${request.method} $path"]?.removeFirstOrNull()?.let { return it }
        val ended = FakeHttp.Answer(409, """{"error":"This conversation has ended."}""")
        return when ("${request.method} $path") {
            "POST $KEY/session" -> {
                if (number == 0 || closed || request.headers["x-chat-token"] == null) open()
                val opened = session()
                if (closesAtOnce && number > 1) closed = true
                ok(opened)
            }
            "GET session" ->
                if (readsSessions) ok(JsonObject(session() - "token")) else FakeHttp.Answer(503, """{"error":"No."}""")
            "GET conversations" -> ok(buildJsonObject { put("conversations", JsonArray(listOf(conversation()))) })
            "POST $KEY/identify" ->
                FakeHttp.Answer(200, """{"token":"signed-in-token","visitor":{"displayName":"Layla","identified":true}}""")
            "POST messages" -> when {
                refusedOnce.remove(request.json.text("body")) || closed -> ended
                else -> ok(write(request.json))
            }
            "POST attachments" ->
                if (closed) ended else FakeHttp.Answer(200, """{"attachment":{"id":"att_$number","mimeType":"image/png","bytes":20}}""")
            "POST close" -> {
                closed = true
                hearOfTheClose()
                FakeHttp.Answer(200, """{"ok":true}""")
            }
            "POST handover" -> when {
                !takesHandover -> FakeHttp.Answer(409, """{"error":"Not here.","code":"handover_unavailable"}""")
                closed -> FakeHttp.Answer(409, """{"error":"This conversation has ended.","code":"conversation_closed"}""")
                else -> {
                    asked = true
                    ok(buildJsonObject { put("conversation", conversation()) })
                }
            }
            else -> FakeHttp.Answer(404, """{"error":"not found"}""")
        }
    }

    companion object {
        const val KEY = "inbox-public-key"

        fun JsonObject.text(name: String): String? = (this[name] ?: JsonNull).jsonPrimitive.contentOrNull
    }
}
