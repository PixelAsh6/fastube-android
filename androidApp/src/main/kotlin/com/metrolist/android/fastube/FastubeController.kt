/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The bridge between the jam room and this phone's player, in steering mode:
 * the room's queue is mirrored into the local player muted, so the queue
 * drawer, the cover and the progress bar all read the PC's playback, while
 * every control on the phone goes to the PC as a guest request.
 */

package com.metrolist.android.fastube

import com.metrolist.android.playback.PlayerConnection
import com.metrolist.shared.fastube.FastubeManager
import com.metrolist.shared.fastube.FastubePhase
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** The last mirror signature, so whole-queue rebuilds only happen on change. */
private var lastQueueSignature: String = ""

object FastubeController {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _steering = MutableStateFlow(false)

    /** The phone is a steering member of the PC's room and its player is muted. */
    val steering: StateFlow<Boolean> = _steering.asStateFlow()

    private var mirrorJob: Job? = null
    private var roomJob: Job? = null
    private var playerConnection: PlayerConnection? = null
    private var localVolumeBeforeMute: Float? = null
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Local playback started while steering: the phone's player is the PC's
     * mirror and muted, so user presses go to the PC as requests instead.
     */
    val steeringActive: Boolean
        get() = _steering.value

    fun bind(connection: PlayerConnection) {
        playerConnection = connection
        mirrorJob?.cancel()
        mirrorJob =
            FastubeManager.scope.launch {
                FastubeManager.phase.collect { phase ->
                    val room = FastubeManager.room.value
                    // The device channel has no welcome frame and no members: a
                    // linked phone steers by its link, not by the room shape.
                    val steering =
                        phase == FastubePhase.CONNECTED &&
                            (FastubeManager.deviceLinked || (room.you.isNotEmpty() && room.you != room.host))
                    if (steering && !_steering.value) enterSteering(connection)
                    if (!steering && _steering.value) exitSteering(connection)
                }
            }
        roomJob?.cancel()
        roomJob =
            FastubeManager.scope.launch {
                FastubeManager.room.collect { room ->
                    if (!_steering.value) return@collect
                    room.state?.let { mirrorState(it) }
                    room.tick?.let { mirrorTick(it) }
                }
            }
        // Set up once: a linked phone picks its PC back up when the app starts.
        if (FastubeManager.phase.value == FastubePhase.CLOSED &&
            Settings.shared.fastubeDeviceLinked &&
            Settings.shared.fastubeRelayUrl.isNotBlank()
        ) {
            FastubeManager.scope.launch {
                FastubeManager.connectDevice(Settings.shared.fastubeDeviceId)
            }
        }
    }

    private fun enterSteering(connection: PlayerConnection) {
        _steering.value = true
        localVolumeBeforeMute = connection.volume.value
        connection.pauseForFastube()
    }

    private fun exitSteering(connection: PlayerConnection) {
        if (!_steering.value) return
        _steering.value = false
        lastQueueSignature = ""
        localVolumeBeforeMute?.let { connection.setVolume(it) }
        localVolumeBeforeMute = null
    }

    /** Leave clears the auto-join wish, too: a leave is a leave. */
    fun leave() {
        FastubeManager.scope.launch { FastubeManager.disconnect() }
    }

    // mirror

    private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun JsonObject.bool(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.num(key: String): Long = this[key]?.jsonPrimitive?.longOrNull ?: 0L

    private fun JsonObject.songs(): List<SongItem> {
        val rows = this["queue"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        return rows.mapNotNull { row ->
            val id = row.text("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SongItem(
                id = id,
                title = row.text("title").ifBlank { id },
                thumbnail = row.thumb(),
                artists =
                    (row["artists"] as? JsonArray)
                        ?.mapNotNull { it as? JsonObject }
                        ?.map { ArtistTiny(name = it.text("name"), id = it.textOrNull("id")) }
                        .orEmpty(),
                album = null,
                duration = row["duration"]?.jsonPrimitive?.longOrNull,
            )
        }
    }

    private fun JsonObject.textOrNull(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.thumb(): String? {
        val thumbs = this["thumbs"] as? JsonArray ?: return null
        // The widest thumb the PC sent, as the PC's own rows pick.
        return thumbs
            .mapNotNull { it as? JsonObject }
            .maxByOrNull { it.num("width") }
            ?.textOrNull("url")
    }

    private suspend fun mirrorState(state: JsonObject) {
        val connection = playerConnection ?: return
        val songs = state.songs()
        val index = state.num("index").toInt().coerceIn(0, (songs.size - 1).coerceAtLeast(0))
        val signature = songs.joinToString("|") { it.id } + "@" + index
        if (signature != lastQueueSignature) {
            lastQueueSignature = signature
            if (songs.isNotEmpty()) {
                connection.playQueueFromRemote(songs, index, "FasTUBE")
            }
        }
        // Where playback is, from the state's own playhead.
        connection.seekToFromRemote(state.num("pos"))
        state.bool("playing")?.let { connection.setPlayingFromRemote(it) }
    }

    private suspend fun mirrorTick(tick: JsonObject) {
        val connection = playerConnection ?: return
        val playing = tick.bool("playing")
        if (playing != null) connection.setPlayingFromRemote(playing)
        // Nudge on every tick: ticks arrive every few seconds, so drift stays small.
        connection.seekToFromRemote(tick.num("pos"))
        // Volume: the phone stays muted while steering; the PC carries sound.
        if (localVolumeBeforeMute == null) {
            localVolumeBeforeMute = connection.volume.value
        }
        connection.setVolume(0f)
    }

    // outgoing: local controls become guest requests

    private fun request(cmd: JsonObject) {
        FastubeManager.scope.launch { FastubeManager.client.request(cmd) }
    }

    fun requestToggle() = request(jsonRequest("toggle"))

    fun requestSkip() = request(jsonRequest("skip"))

    fun requestPrev() = request(jsonRequest("prev"))

    fun requestSeek(positionMs: Long) = request(jsonRequest("seek", positionMs))

    fun requestJump(index: Int) = request(jsonRequest("jump", positionMs = 0, index = index))

    fun requestVolume(v: Float) = request(jsonRequest("vol", v = v))

    fun requestAdd(song: SongItem) {
        val track =
            JsonObject(
                mapOf(
                    "id" to jsonPrimitive(song.id),
                    "title" to jsonPrimitive(song.title),
                    "artists" to JsonArray(song.artists.map { JsonObject(mapOf("name" to jsonPrimitive(it.name))) }),
                    "thumbs" to JsonArray(emptyList()),
                ),
            )
        request(JsonObject(mapOf("k" to jsonPrimitive("add"), "track" to track)))
    }

    private fun jsonRequest(
        kind: String,
        positionMs: Long = 0,
        index: Int = 0,
        v: Float = 0f,
    ): JsonObject {
        val fields =
            mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
                "k" to jsonPrimitive(kind),
            )
        when (kind) {
            "seek" -> fields["pos"] = jsonPrimitive(positionMs)
            "jump" -> fields["index"] = jsonPrimitive(index)
            "vol" -> fields["v"] = jsonPrimitive(v.toDouble())
        }
        return JsonObject(fields)
    }

    private fun jsonPrimitive(v: String) = kotlinx.serialization.json.JsonPrimitive(v)

    private fun jsonPrimitive(v: Long) = kotlinx.serialization.json.JsonPrimitive(v)

    private fun jsonPrimitive(v: Int) = kotlinx.serialization.json.JsonPrimitive(v)

    private fun jsonPrimitive(v: Double) = kotlinx.serialization.json.JsonPrimitive(v)

    private fun jsonPrimitive(v: Float) = kotlinx.serialization.json.JsonPrimitive(v.toDouble())
}
