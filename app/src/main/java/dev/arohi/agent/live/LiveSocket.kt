package dev.arohi.agent.live

import android.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** A function call requested by the model. */
data class FunctionCall(val id: String, val name: String, val args: JsonObject)

/** Token counts reported by the server for the session so far. */
data class Usage(val prompt: Int, val response: Int, val thoughts: Int, val total: Int)

sealed interface LiveEvent {
    data object SetupComplete : LiveEvent
    class Audio(val pcm: ByteArray) : LiveEvent
    data class InputTranscript(val text: String) : LiveEvent

    /** The server heard the user start ([started]) or stop talking. */
    data class UserSpeech(val started: Boolean) : LiveEvent
    data class OutputTranscript(val text: String) : LiveEvent
    data object Interrupted : LiveEvent
    data object GenerationComplete : LiveEvent

    /** [idle] is false while the model is still reasoning in the background. */
    data class TurnComplete(val idle: Boolean) : LiveEvent
    data class ToolCalls(val calls: List<FunctionCall>) : LiveEvent
    data class ToolCancelled(val ids: List<String>) : LiveEvent
    data class GoAway(val timeLeftMillis: Long) : LiveEvent
    data class ResumeHandle(val handle: String) : LiveEvent
    data class UsageUpdate(val usage: Usage) : LiveEvent

    /** The socket is gone. [code] is the WebSocket close code, or null for a network failure. */
    data class Closed(val code: Int?, val reason: String) : LiveEvent
}

/**
 * One WebSocket connection to the Gemini Live API. Events arrive on [events] in order; the
 * channel is closed after [LiveEvent.Closed].
 */
class LiveSocket(private val client: OkHttpClient) {
    val events = Channel<LiveEvent>(Channel.UNLIMITED)

    private var socket: WebSocket? = null

    fun connect(baseUrl: String, apiVersion: String, apiKey: String, setup: JsonObject) {
        val request = Request.Builder()
            .url("wss://$baseUrl/ws/google.ai.generativelanguage.$apiVersion.GenerativeService.BidiGenerateContent")
            // Header instead of a query parameter so the key never appears in a URL or log line.
            .header("x-goog-api-key", apiKey)
            .build()
        socket = client.newWebSocket(request, Listener(setup))
    }

    fun sendAudio(pcm: ByteArray, length: Int) = send {
        putJsonObject("realtimeInput") {
            putJsonObject("audio") {
                put("data", Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP))
                put("mimeType", LiveSetup.INPUT_MIME)
            }
        }
    }

    /** Tells the server the microphone was switched off so it can close the open turn. */
    fun sendAudioStreamEnd() = send {
        putJsonObject("realtimeInput") { put("audioStreamEnd", true) }
    }

    fun sendText(text: String) = send {
        putJsonObject("realtimeInput") { put("text", text) }
    }

    /** Appends earlier conversation turns. [turns] are (isUser, text) pairs in order. */
    fun sendHistory(turns: List<Pair<Boolean, String>>, turnComplete: Boolean) = send {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                turns.forEach { (isUser, text) ->
                    add(
                        buildJsonObject {
                            put("role", if (isUser) "user" else "model")
                            putJsonArray("parts") { add(buildJsonObject { put("text", text) }) }
                        },
                    )
                }
            }
            put("turnComplete", turnComplete)
        }
    }

    fun sendToolResponse(call: FunctionCall, response: JsonObject) = send {
        putJsonObject("toolResponse") {
            putJsonArray("functionResponses") {
                add(
                    buildJsonObject {
                        put("id", call.id)
                        put("name", call.name)
                        put("response", response)
                    },
                )
            }
        }
    }

    fun close() {
        socket?.close(NORMAL_CLOSURE, "client closed")
    }

    /** Drops the connection at once, even when it has not finished opening. */
    fun abort() {
        socket?.cancel()
    }

    private fun send(build: JsonObjectBuilder.() -> Unit): Boolean =
        socket?.send(buildJsonObject(build).toString()) ?: false

    private inner class Listener(private val setup: JsonObject) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(setup.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

        // The server sends its JSON messages as binary frames.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish(code, reason)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = response?.let { "HTTP ${it.code} ${it.message}" } ?: (t.message ?: t.javaClass.simpleName)
            finish(null, detail)
        }

        private fun finish(code: Int?, reason: String) {
            events.trySend(LiveEvent.Closed(code, reason))
            events.close()
        }

        private fun handle(raw: String) {
            val message = try {
                Json.parseToJsonElement(raw).jsonObject
            } catch (e: SerializationException) {
                events.trySend(LiveEvent.Closed(null, "Unreadable server message: ${e.message}"))
                socket?.cancel()
                return
            } catch (e: IllegalArgumentException) {
                events.trySend(LiveEvent.Closed(null, "Unexpected server message: ${e.message}"))
                socket?.cancel()
                return
            }
            parse(message).forEach { events.trySend(it) }
        }
    }

    private fun parse(message: JsonObject): List<LiveEvent> = buildList {
        if ("setupComplete" in message) add(LiveEvent.SetupComplete)

        message.obj("serverContent")?.let { content ->
            content.obj("inputTranscription")?.text("text")?.let { add(LiveEvent.InputTranscript(it)) }
            content.obj("outputTranscription")?.text("text")?.let { add(LiveEvent.OutputTranscript(it)) }
            content.obj("modelTurn")?.arr("parts")?.forEach { part ->
                val data = (part as? JsonObject)?.obj("inlineData")?.text("data") ?: return@forEach
                add(LiveEvent.Audio(Base64.decode(data, Base64.DEFAULT)))
            }
            if (content.flag("interrupted")) add(LiveEvent.Interrupted)
            if (content.flag("generationComplete")) add(LiveEvent.GenerationComplete)
            if (content.flag("turnComplete")) {
                add(LiveEvent.TurnComplete(idle = content.text("interactionStatus") != "IN_PROGRESS"))
            }
        }

        when (message.obj("voiceActivity")?.text("type")) {
            "ACTIVITY_START" -> add(LiveEvent.UserSpeech(started = true))
            "ACTIVITY_END" -> add(LiveEvent.UserSpeech(started = false))
        }

        message.obj("toolCall")?.arr("functionCalls")?.let { calls ->
            val parsed = calls.mapNotNull { element ->
                val call = element as? JsonObject ?: return@mapNotNull null
                val name = call.text("name") ?: return@mapNotNull null
                FunctionCall(call.text("id").orEmpty(), name, call.obj("args") ?: JsonObject(emptyMap()))
            }
            if (parsed.isNotEmpty()) add(LiveEvent.ToolCalls(parsed))
        }

        message.obj("toolCallCancellation")?.arr("ids")?.let { ids ->
            add(LiveEvent.ToolCancelled(ids.map { it.jsonPrimitive.content }))
        }

        message.obj("goAway")?.let { add(LiveEvent.GoAway(parseDurationMillis(it.text("timeLeft")))) }

        message.obj("sessionResumptionUpdate")?.let { update ->
            val handle = update.text("newHandle")
            if (update.flag("resumable") && !handle.isNullOrEmpty()) add(LiveEvent.ResumeHandle(handle))
        }

        message.obj("usageMetadata")?.let { usage ->
            add(
                LiveEvent.UsageUpdate(
                    Usage(
                        prompt = usage.count("promptTokenCount"),
                        response = usage.count("responseTokenCount"),
                        thoughts = usage.count("thoughtsTokenCount"),
                        total = usage.count("totalTokenCount"),
                    ),
                ),
            )
        }
    }

    companion object {
        const val NORMAL_CLOSURE = 1000

        /** Parses a protobuf JSON duration such as "57s" or "9.5s". Unknown input gives 0. */
        fun parseDurationMillis(value: String?): Long =
            value?.removeSuffix("s")?.toDoubleOrNull()?.let { (it * 1000).toLong() } ?: 0L
    }
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.flag(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.content == "true"

private fun JsonObject.count(key: String): Int =
    (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
