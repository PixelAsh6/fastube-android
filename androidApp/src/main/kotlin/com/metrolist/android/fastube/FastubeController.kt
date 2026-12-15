/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Glue between the jam connection and this phone's player: while the phone
 * steers the PC its own playback pauses, its commands ride the room, and
 * the sheet reads the room's queue from the host's state.
 */

package com.metrolist.android.fastube

import com.metrolist.android.playback.PlayerConnection
import com.metrolist.shared.fastube.FastubeManager
import com.metrolist.shared.fastube.FastubePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** One row of the room's queue, as the host's state carries it. */
data class RoomSong(
    val id: String,
    val title: String,
    val artist: String,
    val index: Int,
)

data class RoomPlayback(
    val vid: String = "",
    val posMs: Long = 0,
    val playing: Boolean = false,
)

object FastubeController {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _queue = MutableStateFlow<List<RoomSong>>(emptyList())
    val queue: StateFlow<List<RoomSong>> = _queue.asStateFlow()

    private val _playback = MutableStateFlow(RoomPlayback())
    val playback: StateFlow<RoomPlayback> = _playback.asStateFlow()

    private val _steering = MutableStateFlow(false)
    val steering: StateFlow<Boolean> = _steering.asStateFlow()

    fun bind(playerConnection: PlayerConnection) {
        FastubeManager.scope.launch {
            FastubeManager.room.collect { room ->
                if (FastubeManager.phase.value == FastubePhase.CONNECTED) refresh(room.state)
            }
        }
        scope.launch {
            FastubeManager.phase.collect { phase ->
                // Steering means this phone stays quiet: the PC is the speaker.
                val room = FastubeManager.room.value
                _steering.value =
                    phase == FastubePhase.CONNECTED && room.you.isNotEmpty() && room.you != room.host
                if (phase == FastubePhase.CONNECTED) playerConnection.pauseForFastube()
                if (phase == FastubePhase.CONNECTED) refresh(room.state)
            }
        }
    }

    /** The room's queue and playhead, from the host's state and ticks. */
    fun refresh(state: JsonObject?) {
        fun JsonObject.text(key: String): String =
            this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

        val queueJson = state?.get("queue")?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        val index = state?.get("index")?.jsonPrimitive?.longOrNull?.toInt() ?: -1
        _queue.value = queueJson.mapIndexedNotNull { i, t ->
            val id = t.text("id").takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val title = t.text("title").ifBlank { id }
            val artist = (t["artists"] as? JsonArray)
                ?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
            RoomSong(id, title, artist, i)
        }
        val current = _queue.value.getOrNull(index)
        _playback.value = RoomPlayback(
            vid = current?.id ?: state?.text("vid").orEmpty(),
            posMs = state?.get("pos")?.jsonPrimitive?.longOrNull ?: 0L,
            playing = state?.get("playing")?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    fun toggle() = request("""{"k":"toggle"}""")
    fun skip() = request("""{"k":"skip"}""")
    fun prev() = request("""{"k":"prev"}""")
    fun seekTo(ms: Long) = request("""{"k":"seek","pos":$ms}""")
    fun jumpTo(index: Int) = request("""{"k":"jump","index":$index}""")
    fun setVolume(v: Double) = request("""{"k":"vol","v":$v}""")

    private fun request(cmd: String) {
        FastubeManager.scope.launch {
            FastubeManager.client.request(
                kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), cmd)
            )
        }
    }
}
