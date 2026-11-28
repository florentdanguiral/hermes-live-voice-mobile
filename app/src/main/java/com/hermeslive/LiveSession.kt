package com.hermeslive

import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Client WebSocket pour la gateway Hermes Live Voice (protocole v6).
 *
 * Le serveur gère le tour de parole (VAD + gate de complétude côté serveur) :
 * le client streame le micro en continu et rend les événements reçus.
 */
class LiveSession(
    private val wsUrl: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady(sessionId: String, model: String, sampleRate: Int, conversationId: String?)
        fun onTranscript(speaker: String, text: String, final: Boolean)
        fun onAudio(pcm: ByteArray, mimeType: String)
        fun onSpeechStarted()
        fun onSpeechStopped() {}
        /** Tours vocaux en file/en cours chez Hermes (`pending`), pour l'indicateur « réfléchit ». */
        fun onVoiceTurn(status: String, pending: Int) {}
        fun onResponseStarted()
        fun onResponseCompleted()
        fun onSessionError(message: String, recoverable: Boolean)
        fun onClosed(code: Int, reason: String)
        fun onConnectionFailed(reason: String)
        fun onTaskSnapshot(tasks: List<TaskSnapshot>) {}
        fun onConversationUpdated(sessionId: String?) {}
    }

    data class TaskSnapshot(
        val taskId: String,
        val title: String,
        val state: String,
        val priority: String,
        val updatedAt: Double,
        val notificationId: String? = null,
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private val requestIds = AtomicLong(1)
    @Volatile private var userClosed = false
    @Volatile private var ready = false

    val isReady: Boolean get() = ready
    @Volatile var conversationId: String? = null
        private set
    @Volatile var modelName: String? = null
        private set

    fun connect(conversationSessionId: String?) {
        userClosed = false
        ready = false
        val request = Request.Builder().url(wsUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val conversation = if (conversationSessionId != null) {
                    JSONObject().put("mode", "resume").put("sessionId", conversationSessionId)
                } else {
                    JSONObject().put("mode", "new")
                }
                val start = JSONObject()
                    .put("type", "session.start")
                    .put("id", "req-${requestIds.getAndIncrement()}")
                    .put("protocolVersion", 6)
                    .put("conversation", conversation)
                webSocket.send(start.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                if (userClosed) {
                    listener.onClosed(1000, "fermeture locale")
                } else {
                    listener.onConnectionFailed(t.message ?: "connection failed")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ready = false
                listener.onClosed(code, reason.ifEmpty { "sans raison" })
            }
        })
    }

    private fun handleMessage(raw: String) {
        val msg = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }
        when (msg.optString("type")) {
            "session.ready" -> {
                ready = true
                val sampleRate = parseSampleRate(msg.optJSONObject("realtime"))
                listener.onReady(
                    msg.optString("sessionId"),
                    msg.optString("model"),
                    sampleRate,
                    msg.optJSONObject("conversation")?.optString("sessionId")?.takeIf { it.isNotEmpty() },
                )
                conversationId = msg.optJSONObject("conversation")?.optString("sessionId")?.takeIf { it.isNotEmpty() }
                modelName = msg.optString("model").takeIf { it.isNotEmpty() }
            }
            "conversation.updated" -> {
                conversationId = msg.optJSONObject("conversation")?.optString("sessionId")?.takeIf { it.isNotEmpty() }
                listener.onConversationUpdated(conversationId)
            }
            "session.error" -> listener.onSessionError(msg.optString("message"), msg.optBoolean("recoverable", false))
            "transcript.delta" -> listener.onTranscript(
                msg.optString("speaker", "user"),
                msg.optString("text"),
                msg.optBoolean("final", false),
            )
            "input.speech_started" -> listener.onSpeechStarted()
            "input.speech_stopped" -> listener.onSpeechStopped()
            "voice.turn" -> listener.onVoiceTurn(msg.optString("status"), msg.optInt("pending", 0))
            "audio.output" -> {
                val data = msg.optString("data")
                if (data.isNotEmpty()) {
                    val pcm = android.util.Base64.decode(data, android.util.Base64.NO_WRAP)
                    listener.onAudio(pcm, msg.optString("mimeType"))
                }
            }
            "response.started" -> listener.onResponseStarted()
            "response.completed" -> listener.onResponseCompleted()
            "response.failed" -> listener.onSessionError(msg.optString("error"), true)
            "task.snapshot" -> {
                val arr = msg.optJSONArray("tasks") ?: return
                val tasks = (0 until arr.length()).mapNotNull { i ->
                    val t = arr.optJSONObject(i) ?: return@mapNotNull null
                    TaskSnapshot(
                        taskId = t.optString("taskId"),
                        title = t.optString("title"),
                        state = t.optString("state"),
                        priority = t.optString("priority", "normal"),
                        updatedAt = t.optDouble("updatedAt", 0.0),
                        notificationId = t.optJSONObject("notification")?.optString("notificationId")?.takeIf { it.isNotEmpty() },
                    )
                }
                listener.onTaskSnapshot(tasks)
            }
            "task.notification" -> {
                val t = msg.optJSONObject("task") ?: msg
                listener.onTaskSnapshot(
                    listOf(
                        TaskSnapshot(
                            taskId = t.optString("taskId"),
                            title = t.optString("title"),
                            state = t.optString("state", "completed"),
                            priority = t.optString("priority", "normal"),
                            updatedAt = t.optDouble("updatedAt", 0.0),
                            notificationId = msg.optJSONObject("notification")
                                ?.optString("notificationId")?.takeIf { it.isNotEmpty() },
                        )
                    )
                )
            }
            "log" -> Unit
            else -> Unit
        }
    }

    /** mimeType "audio/pcm;rate=24000" -> 24000 ; défaut 24000. */
    private fun parseSampleRate(realtime: JSONObject?): Int {
        val mime = realtime?.optJSONObject("audio")?.optJSONObject("output")?.optString("mimeType") ?: return 24000
        val match = Regex("rate=(\\d+)").find(mime) ?: return 24000
        return match.groupValues[1].toIntOrNull() ?: 24000
    }

    /** pcm : trame PCM16 little-endian à la fréquence d'entrée (16 kHz). */
    fun sendAudioFrame(pcm: ByteArray) {
        if (!ready) return
        val payload = JSONObject()
            .put("type", "audio.input")
            .put("id", "a-${requestIds.getAndIncrement()}")
            .put("data", android.util.Base64.encodeToString(pcm, android.util.Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        socket?.send(payload.toString())
    }

    fun sendText(text: String) {
        if (!ready || text.isBlank()) return
        val payload = JSONObject()
            .put("type", "text.input")
            .put("id", "t-${requestIds.getAndIncrement()}")
            .put("text", text.trim())
        socket?.send(payload.toString())
    }

    /** Barge-in : demande à la gateway d'annuler la réponse en cours (TTS compris). */
    /** Rebind la session live sur une autre conversation (null = unbound/nouvelle). */
    fun sendConversationSet(sessionId: String?) {
        val id = "conv-${requestIds.incrementAndGet()}"
        val conv = if (sessionId != null) {
            JSONObject().put("mode", "resume").put("sessionId", sessionId)
        } else {
            JSONObject().put("mode", "unbound")
        }
        socket?.send(JSONObject().apply {
            put("type", "conversation.set")
            put("id", id)
            put("conversation", conv)
        }.toString())
    }

    /** Crée une NOUVELLE conversation et la lie à la session live. */
    fun sendConversationNew() {
        val id = "conv-${requestIds.incrementAndGet()}"
        socket?.send(JSONObject().apply {
            put("type", "conversation.set")
            put("id", id)
            put("conversation", JSONObject().put("mode", "new"))
        }.toString())
    }

    fun sendTaskList(limit: Int = 25) {
        val id = "tasks-${requestIds.incrementAndGet()}"
        socket?.send(JSONObject().apply {
            put("type", "task.list")
            put("id", id)
            put("limit", limit)
        }.toString())
    }

    fun sendTaskNotificationAck(taskId: String, notificationId: String?) {
        val id = "ack-${requestIds.incrementAndGet()}"
        socket?.send(JSONObject().apply {
            put("type", "task.notification.ack")
            put("id", id)
            put("taskId", taskId)
            if (notificationId != null) put("notificationId", notificationId)
        }.toString())
    }

    fun sendCancel() {
        if (!ready) return
        val payload = JSONObject()
            .put("type", "response.cancel")
            .put("id", "c-${requestIds.getAndIncrement()}")
        socket?.send(payload.toString())
    }

    fun close() {
        userClosed = true
        ready = false
        socket?.close(1000, "client close")
        socket = null
    }
}
