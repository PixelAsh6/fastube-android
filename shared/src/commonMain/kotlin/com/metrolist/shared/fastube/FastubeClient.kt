/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * A client for the FasTUBE jam relay: the Group Control protocol the Windows
 * app hosts. Wire semantics mirror the PC's `jam.rs` so both sides and the
 * Cloudflare worker agree.
 */

package com.metrolist.shared.fastube

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import com.metrolist.shared.fastube.FastubeWire as W

/** The room as the client sees it, updated by every wire message. */
data class FastubeRoom(
    val you: String = "",
    val host: String = "",
    val control: Boolean = false,
    val queueAllowed: Boolean = true,
    val members: List<JsonObject> = emptyList(),
    val state: JsonObject? = null,
    val tick: JsonObject? = null,
    /** The host's output device name, when it says so ("G435"). */
    val hostOutput: String? = null,
    /** The host's switchable outputs ("Headphones", "Speakers", ...). */
    val hostOutputs: List<String> = emptyList(),
    /** Milliseconds behind the host's clock, from the join-time pings. */
    val clockOffsetMs: Long = 0,
    val ended: Boolean = false,
    /** Where the sound comes out on the device channel: "pc", or the id of the phone that carries it. */
    val speaker: String = "pc",
    /** The PC's shuffle and repeat, as its state and ticks carry them. */
    val shuffle: Boolean = false,
    val repeat: String = "off",
    val pcVolume: Float? = null,
)

/** A frame's type. A state the relay kept from before it re-tagged it arrives
 * bare, and it is the only frame that carries a queue. */
private fun JsonObject.type(): String? = this["t"]?.jsonPrimitive?.contentOrNull ?: if (containsKey("queue")) "state" else null

private fun JsonObject.volumeOrNull(): Float? = this["volume"]?.jsonPrimitive?.floatOrNull

enum class FastubePhase { CLOSED, CONNECTING, CONNECTED, RECONNECTING }

/** Which relay endpoint a client talks to: the jam room, or the PC's device channel. */
enum class FastubeMode { JAM, DEVICE }

sealed interface FastubeEvent {
    data class Welcome(
        val room: FastubeRoom,
    ) : FastubeEvent

    data class Updated(
        val room: FastubeRoom,
    ) : FastubeEvent

    /** A guest's control request, for the host to apply. */
    data class Request(
        val from: String,
        val name: String,
        val cmd: JsonObject,
    ) : FastubeEvent

    data class Notice(
        val text: String,
    ) : FastubeEvent

    data class Closed(
        val reason: String?,
    ) : FastubeEvent
}

/**
 * One jam connection. To steer a PC, join with `remote = true`: the relay
 * keeps such members out of the audio path entirely.
 */
class FastubeClient(
    private val client: HttpClient,
    private val scope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _phase = MutableStateFlow(FastubePhase.CLOSED)
    val phase: StateFlow<FastubePhase> = _phase.asStateFlow()

    private val _room = MutableStateFlow(FastubeRoom())
    val room: StateFlow<FastubeRoom> = _room.asStateFlow()

    private val _events = MutableSharedFlow<FastubeEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<FastubeEvent> = _events.asSharedFlow()

    private var socket: DefaultClientWebSocketSession? = null
    private var session: Job? = null
    private val sendLock = Mutex()

    /**
     * Join (or create, `create = true`) the room `code` on `relay`
     * (`https://...`, the socket scheme follows it). In [FastubeMode.DEVICE]
     * the code is the PC's device id and the path is `/device/{id}`: the PC's
     * own channel, no room, no members.
     */
    suspend fun join(
        relay: String,
        code: String,
        name: String,
        create: Boolean,
        remote: Boolean,
        avatar: String? = null,
        mode: FastubeMode = FastubeMode.JAM,
    ): Boolean {
        if (_phase.value != FastubePhase.CLOSED) return false
        _phase.value = FastubePhase.CONNECTING
        _room.value = FastubeRoom()
        val base =
            when (relay.substringBefore("://")) {
                "https" -> "wss://" + relay.substringAfter("://")
                "http" -> "ws://" + relay.substringAfter("://")
                else -> relay
            }
        val url =
            buildString {
                append(base.trimEnd('/'))
                append(if (mode == FastubeMode.DEVICE) "/device/" else "/jam/")
                append(code)
                append("?create=")
                append(if (create) "1" else "0")
                append("&v=1")
                if (mode == FastubeMode.JAM) {
                    append("&name=")
                    append(W.encodeParam(name))
                    if (remote) append("&role=remote")
                    if (avatar != null) {
                        append("&avatar=")
                        append(W.encodeParam(avatar))
                    }
                }
            }
        val session =
            try {
                withTimeout(10_000L) {
                    client.webSocketSession { this.url(url) }
                }
            } catch (e: Exception) {
                _phase.value = FastubePhase.CLOSED
                _events.emit(FastubeEvent.Closed(e.message ?: "timed out"))
                return false
            }
        socket = session
        _phase.value = FastubePhase.CONNECTED
        this.session = scope.launch { run(session) }
        return true
    }

    /** No relay is set: surface it like any other failed join. */
    suspend fun emitNoRelay() {
        _events.emit(FastubeEvent.Notice("no relay configured"))
    }

    private suspend fun run(session: DefaultClientWebSocketSession) {
        val keepalive =
            scope.launch {
                while (true) {
                    delay(25_000L)
                    sendJson(JsonObject(W.mapOf("t" to "ping", "c" to W.now())))
                }
            }
        try {
            for (frame in session.incoming) {
                val text = (frame as? Frame.Text)?.readText() ?: continue
                handle(text)
            }
            _events.emit(FastubeEvent.Closed(null))
        } catch (e: Exception) {
            _events.emit(FastubeEvent.Closed(e.message))
        } finally {
            keepalive.cancel()
            _phase.value = FastubePhase.CLOSED
            socket = null
        }
    }

    private suspend fun handle(text: String) {
        val obj =
            try {
                json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                return
            }
        when (obj.type()) {
            "welcome" -> {
                _room.value =
                    FastubeRoom(
                        you = obj.str("you"),
                        host = obj.str("host"),
                        control = obj.bool("control"),
                        queueAllowed = obj.bool("queue", true),
                        members = obj.arr("members"),
                        state = obj["state"]?.jsonObject,
                        tick = obj["tick"]?.jsonObject,
                        hostOutput = obj.strOrNull("output"),
                        hostOutputs = obj.strList("dests"),
                    )
                _events.emit(FastubeEvent.Welcome(_room.value))
            }

            "members" -> {
                _room.value =
                    _room.value.copy(
                        host = obj.str("host"),
                        members = obj.arr("members"),
                        hostOutput = obj.strOrNull("output") ?: _room.value.hostOutput,
                    )
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "control" -> {
                _room.value =
                    _room.value.copy(
                        control = obj.bool("on"),
                        queueAllowed = obj.bool("queue", true),
                    )
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "state" -> {
                _room.value = _room.value.copy(state = obj, tick = obj).withModes(obj)
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "tick" -> {
                _room.value = _room.value.copy(tick = obj).withModes(obj)
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "req" -> {
                val cmd = obj["cmd"]?.jsonObject ?: return
                _events.emit(FastubeEvent.Request(obj.str("from"), obj.str("name"), cmd))
            }

            "vol" -> {
                // Guests hear the host's volume as part of their own state.
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "hostinfo" -> {
                // The device channel's standalone frame: what the PC plays
                // through, and what it could switch to.
                _room.value =
                    _room.value.copy(
                        hostOutput = obj.strOrNull("output"),
                        hostOutputs = obj.strList("dests"),
                    )
                _events.emit(FastubeEvent.Updated(_room.value))
            }

            "controllers" -> {
                // Host-side bookkeeping; a controller ignores it.
            }

            "error" -> {
                _events.emit(FastubeEvent.Notice(obj.strOrNull("msg") ?: obj.str("code")))
            }

            "ended" -> {
                _room.value = _room.value.copy(ended = true)
                _events.emit(FastubeEvent.Updated(_room.value))
                leave()
            }
        }
    }

    /** The shuffle, repeat, volume and speaker a state or a tick rides along. */
    private fun FastubeRoom.withModes(frame: JsonObject): FastubeRoom =
        copy(
            speaker = frame.strOrNull("speaker") ?: speaker,
            shuffle = frame.bool("shuffle") ?: shuffle,
            repeat = frame.strOrNull("repeat") ?: repeat,
            pcVolume = frame.volumeOrNull() ?: pcVolume,
        )

    suspend fun sendJson(obj: JsonObject) {
        val s = socket ?: return
        sendLock.withLock {
            try {
                s.send(Frame.Text(obj.toString()))
            } catch (e: Exception) {
                // A dead socket ends the read loop, which reports the close.
            }
        }
    }

    /** Host: hand the room to `member`. Any member may ask for themselves. */
    suspend fun handover(to: String) = sendJson(JsonObject(W.mapOf("t" to "handover", "to" to to)))

    /** Host: the volume slider moved; the room follows. */
    suspend fun broadcastVolume(v: Double) = sendJson(JsonObject(W.mapOf("t" to "vol", "v" to v)))

    /** Host: publish the whole queue and where it is. */
    suspend fun sendState(state: JsonObject) = sendJson(JsonObject(W.mapOf("t" to "state") + state))

    /** Host: a periodic playhead, so joiners land where the song is. */
    suspend fun sendTick(
        vid: String,
        posMs: Long,
        playing: Boolean,
        ts: Long = W.now(),
    ) = sendJson(
        JsonObject(
            W.mapOf("t" to "tick", "vid" to vid, "pos" to posMs, "playing" to playing, "ts" to ts),
        ),
    )

    /** Host: what guests may do. */
    suspend fun setControl(
        on: Boolean,
        queue: Boolean,
    ) = sendJson(JsonObject(W.mapOf("t" to "control", "on" to on, "queue" to queue)))

    /** Guest: ask the host for a playback command (`{"k":"seek","pos":ms}`). */
    suspend fun request(cmd: JsonObject) = sendJson(JsonObject(W.mapOf("t" to "req", "cmd" to cmd)))

    /** Move the PC's volume. */
    suspend fun requestVolume(v: Double) = request(JsonObject(W.mapOf("k" to "vol", "v" to v)))

    /** The sound comes out of this phone (`phone = true`, by its `id`), or back on the PC. */
    suspend fun requestSpeaker(
        phone: Boolean,
        id: String,
    ) = request(JsonObject(W.mapOf("k" to "speaker", "phone" to phone, "id" to id)))

    /** This phone is on the channel: its id and its name, for the PC's "Play on". */
    suspend fun hello(
        id: String,
        name: String,
    ) = request(JsonObject(W.mapOf("k" to "hello", "id" to id, "name" to name)))

    /** Ask the host to switch its output device (a `req` with the `out` kind). */
    suspend fun setOutput(name: String) = request(JsonObject(W.mapOf("k" to "out", "name" to name)))

    /** Host: close the room for everyone. */
    suspend fun end() = sendJson(JsonObject(W.mapOf("t" to "end")))

    suspend fun leave() {
        sendJson(JsonObject(W.mapOf("t" to "bye")))
        socket?.close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        socket = null
        _phase.value = FastubePhase.CLOSED
        session?.cancel()
        session = null
    }
}
