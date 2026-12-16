/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The bridge between the PC's channel and this phone's player. While linked,
 * the phone's player is a mirror of the PC: its queue, its song, its playhead
 * and its modes, corrected at every tick, so nothing can play here that the
 * PC isn't playing. Every control on the phone goes to the PC as a request
 * and comes back as state. Which of the two makes the sound is the speaker:
 * the PC's, or this phone's.
 */

package com.metrolist.android.fastube

import android.util.Log
import androidx.media3.common.Player
import com.metrolist.android.playback.PlayerConnection
import com.metrolist.shared.fastube.FastubeManager
import com.metrolist.shared.fastube.FastubePhase
import com.metrolist.shared.fastube.FastubeRoom
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs

/** The playhead this far from the PC's is corrected; closer than that is the network's delay. */
private const val DRIFT_MS = 1500L

/** How long a queue that was just loaded whole is left alone, however far it seems off. */
private const val RELOAD_EVERY_MS = 5000L

object FastubeController {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _steering = MutableStateFlow(false)

    /** This phone follows a PC: its player is the PC's mirror and its controls are requests. */
    val steering: StateFlow<Boolean> = _steering.asStateFlow()

    private val _speakerPhone = MutableStateFlow(false)

    /** The PC plays silently and this phone carries the sound. */
    val speakerPhone: StateFlow<Boolean> = _speakerPhone.asStateFlow()

    private var phaseJob: Job? = null
    private var roomJob: Job? = null
    private var playerConnection: PlayerConnection? = null

    /** The song ids of the queue loaded in the player: a change there reloads it. */
    private var loadedQueue: String = ""
    private var lastState: JsonObject? = null
    private var cachedSongs: List<SongItem> = emptyList()

    /** The PC sends a window of a long queue; this is where it starts on the PC. */
    private var windowFirst: Int = 0

    /** When the queue was last loaded whole: a song that keeps going missing must not reload it every tick. */
    private var lastReloadAt: Long = 0L

    /**
     * Local playback started while steering: the phone's player is the PC's
     * mirror, so user presses go to the PC as requests instead.
     */
    val steeringActive: Boolean
        get() = _steering.value

    /** Runs [body] as a request to the PC while steering; true when it did. */
    inline fun steeringActiveRun(body: FastubeController.() -> Unit): Boolean {
        if (!steeringActive) return false
        body()
        return true
    }

    fun bind(connection: PlayerConnection) {
        playerConnection = connection
        phaseJob?.cancel()
        phaseJob =
            scope.launch {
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
            scope.launch {
                FastubeManager.room.collect { room ->
                    if (!_steering.value) return@collect
                    try {
                        mirror(room)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // One bad frame must not end the mirror; the next tick retries.
                        Log.w("Fastube", "mirror failed", e)
                    }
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
        loadedQueue = ""
        lastState = null
        // Quiet at once: the PC is the speaker until its state says otherwise.
        connection.pauseForFastube()
        connection.setVolumeFromRemote(0f)
    }

    private fun exitSteering(connection: PlayerConnection) {
        if (!_steering.value) return
        _steering.value = false
        _speakerPhone.value = false
        loadedQueue = ""
        lastState = null
        // The mirrored song is this phone's own again: stopped, not blasting.
        connection.pauseForFastube()
        connection.setVolumeFromRemote(Settings.shared.volume)
    }

    /** Leave clears the auto-join wish, too: a leave is a leave. */
    fun leave() {
        FastubeManager.scope.launch { FastubeManager.disconnect() }
    }

    // mirror

    private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun JsonObject.bool(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.num(key: String): Long = this[key]?.jsonPrimitive?.longOrNull ?: 0L

    private fun JsonObject.textOrNull(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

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

    private fun JsonObject.thumb(): String? {
        val thumbs = this["thumbs"] as? JsonArray ?: return null
        // The widest thumb the PC sent, as the PC's own rows pick.
        return thumbs
            .mapNotNull { it as? JsonObject }
            .maxByOrNull { it.num("width") }
            ?.textOrNull("url")
    }

    /**
     * Makes the player match the PC: the queue, the song, the playhead, the
     * playing state, the modes, the speaker. Called for every state and tick.
     */
    private suspend fun mirror(room: FastubeRoom) {
        val connection = playerConnection ?: return
        val state = room.state ?: return
        if (state !== lastState) {
            lastState = state
            cachedSongs = state.songs()
        }
        val songs = cachedSongs
        if (songs.isEmpty()) return
        val tick = room.tick
        val first = state.num("first").toInt()
        windowFirst = first
        val index = ((tick?.num("i") ?: state.num("index")) - first).toInt().coerceIn(0, songs.lastIndex)
        val vid = tick?.text("vid") ?: state.text("vid")
        if (vid.isBlank()) {
            // Nothing plays on the PC: nothing plays here either.
            if (connection.isPlaying.value) connection.setPlayingFromRemote(false)
            return
        }
        val wantId = vid
        val ids = songs.joinToString("|") { it.id }
        val pos = tick?.num("pos") ?: state.num("pos")

        // The queue: reloaded only when its start changed. Songs the PC appended
        // (autoplay) are picked up when the PC reaches them.
        var landed = false
        if (ids != loadedQueue) {
            val loaded = loadedQueue
            loadedQueue = ids
            val grew = loaded.isNotEmpty() && ids.startsWith(loaded)
            val local = connection.queueState.value
            if (!grew || local.entries.none { it.song.id == wantId }) {
                connection.playQueueFromRemote(songs, index, "FasTUBE")
                lastReloadAt = System.currentTimeMillis()
                landed = true
            }
        }
        if (!landed) {
            // The same queue, another song, or one that strayed: a skip keeps the rest loaded.
            val local = connection.queueState.value
            val here =
                local.entries
                    .getOrNull(index)
                    ?.song
                    ?.id
            if (here != wantId) {
                val at = local.entries.indexOfFirst { it.song.id == wantId }
                val stale = System.currentTimeMillis() - lastReloadAt > RELOAD_EVERY_MS
                if (at >= 0) {
                    connection.skipToQueueItemFromRemote(at)
                    landed = true
                } else if (stale) {
                    connection.playQueueFromRemote(songs, index, "FasTUBE")
                    lastReloadAt = System.currentTimeMillis()
                    landed = true
                }
            }
        }
        if (landed || abs(connection.currentPositionMs() - pos) > DRIFT_MS) {
            connection.seekToFromRemote(pos)
        }
        val playing = tick?.bool("playing") ?: state.bool("playing")
        if (playing != null && playing != connection.isPlaying.value) {
            connection.setPlayingFromRemote(playing)
        }
        connection.setModesFromRemote(room.shuffle, repeatMode(room.repeat))

        val onPhone = room.speaker == "phone"
        _speakerPhone.value = onPhone
        val volume = if (onPhone) Settings.shared.volume else 0f
        if (abs(connection.volume.value - volume) > 0.01f) connection.setVolumeFromRemote(volume)
    }

    private fun repeatMode(mode: String): Int =
        when (mode) {
            "one" -> Player.REPEAT_MODE_ONE
            "all" -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }

    // outgoing: local controls become requests to the PC

    private fun request(cmd: JsonObject) {
        FastubeManager.scope.launch { FastubeManager.client.request(cmd) }
    }

    private fun cmd(kind: String): JsonObject = JsonObject(mapOf("k" to JsonPrimitive(kind)))

    private fun requestValue(
        kind: String,
        field: String,
        value: Number,
    ): JsonObject = JsonObject(mapOf("k" to JsonPrimitive(kind), field to JsonPrimitive(value)))

    fun requestToggle() = request(cmd("toggle"))

    fun requestPause() = request(cmd("pause"))

    fun requestResume() = request(cmd("resume"))

    fun requestSkip() = request(cmd("skip"))

    fun requestPrev() = request(cmd("prev"))

    fun requestSeek(positionMs: Long) = requestValue("seek", "pos", positionMs.coerceAtLeast(0L))

    /** [index] is a row of the mirrored queue; the PC counts from its own start. */
    fun requestJump(index: Int) = requestValue("jump", "index", index + windowFirst)

    fun requestVolume(v: Float) = requestValue("vol", "v", v.toDouble().coerceIn(0.0, 1.0))

    fun requestShuffle(on: Boolean) = request(JsonObject(mapOf("k" to JsonPrimitive("shuffle"), "on" to JsonPrimitive(on))))

    /** [mode] is a Media3 repeat mode; the PC takes it by name. */
    fun requestRepeat(mode: Int) {
        val name =
            when (mode) {
                Player.REPEAT_MODE_ONE -> "one"
                Player.REPEAT_MODE_ALL -> "all"
                else -> "off"
            }
        request(JsonObject(mapOf("k" to JsonPrimitive("repeat"), "mode" to JsonPrimitive(name))))
    }

    /** The sound comes out of this phone, or goes back to the PC. */
    fun requestSpeaker(phone: Boolean) = request(JsonObject(mapOf("k" to JsonPrimitive("speaker"), "phone" to JsonPrimitive(phone))))

    /** A tapped song starts on the PC right after the one playing. */
    fun requestPlay(song: SongItem) = request(JsonObject(mapOf("k" to JsonPrimitive("play"), "track" to track(song))))

    /** A song queued next up on the PC, not now. */
    fun requestPlayNext(song: SongItem) = request(JsonObject(mapOf("k" to JsonPrimitive("next"), "track" to track(song))))

    /** A playlist or an album: the PC plays the whole list from [startIndex]. */
    fun requestQueue(
        songs: List<SongItem>,
        startIndex: Int,
        title: String?,
    ) {
        if (songs.isEmpty()) return
        request(
            JsonObject(
                mapOf(
                    "k" to JsonPrimitive("queue"),
                    "tracks" to JsonArray(songs.map(::track)),
                    "index" to JsonPrimitive(startIndex.coerceIn(0, songs.lastIndex)),
                    "title" to JsonPrimitive(title.orEmpty()),
                ),
            ),
        )
    }

    /** Songs added to the PC's queue: at its end, or right after the current one. */
    fun requestAddMany(
        songs: List<SongItem>,
        playNext: Boolean,
    ) {
        if (songs.isEmpty()) return
        request(
            JsonObject(
                mapOf(
                    "k" to JsonPrimitive(if (playNext) "next" else "addmany"),
                    "tracks" to JsonArray(songs.map(::track)),
                ),
            ),
        )
    }

    /** What the PC needs to play and show a song; nothing it would fetch on its own. */
    private fun track(song: SongItem): JsonObject =
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(song.id),
                "title" to JsonPrimitive(song.title),
                "artists" to JsonArray(song.artists.map { JsonObject(mapOf("name" to JsonPrimitive(it.name))) }),
                "thumbs" to JsonArray(emptyList()),
                "duration" to JsonPrimitive(song.duration),
            ),
        )
}
