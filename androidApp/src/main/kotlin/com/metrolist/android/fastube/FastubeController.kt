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

    private var lastState: JsonObject? = null
    private var cachedSongs: List<SongItem> = emptyList()

    /** The PC sends a window of a long queue; this is where it starts on the PC. */
    private var windowFirst: Int = 0

    /** The PC's song, as a row of its list, at the last mirror. */
    private var pcAt: Int = 0

    /** Whether the PC was playing at the last mirror: what a play or pause here acts on. */
    private var pcPlaying: Boolean = false

    /** What was last sent as the songs after the current one; the PC's list is only sent again when it changes. */
    private var sentUpcoming: List<String> = emptyList()

    /** When the queue was last loaded whole: a song that keeps going missing must not reload it every tick. */
    private var lastReloadAt: Long = 0L

    /** The volume the mirror last set on this phone's player. */
    private var playerVolume: Float? = null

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
        lastState = null
        sentUpcoming = emptyList()
        note("steering on, phone id ${FastubeManager.phoneId}")
        // Quiet at once: the PC is the speaker until its state says otherwise.
        connection.pauseForFastube()
        connection.setVolumeFromRemote(0f)
    }

    private fun exitSteering(connection: PlayerConnection) {
        if (!_steering.value) return
        _steering.value = false
        _speakerPhone.value = false
        note("steering off")
        lastState = null
        sentUpcoming = emptyList()
        playerVolume = null
        // The mirrored song is this phone's own again: stopped, not blasting.
        connection.pauseForFastube()
        connection.setVolumeFromRemote(Settings.shared.volume)
    }

    /** Leave clears the auto-join wish, too: a leave is a leave. */
    fun leave() {
        FastubeManager.scope.launch { FastubeManager.disconnect() }
    }

    // mirror

    /** logcat's "Fastube" tag: what the mirror decided, for a bug report. */
    private fun note(text: String) = Log.i("Fastube", text)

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
        windowFirst = state.num("first").toInt()
        val pcIndex = (tick?.num("i") ?: state.num("index")).toInt().coerceIn(0, songs.lastIndex)
        val vid = tick?.text("vid") ?: state.text("vid")
        if (vid.isBlank()) {
            // Nothing plays on the PC: nothing plays here either.
            if (connection.isPlaying.value) connection.setPlayingFromRemote(false)
            return
        }
        val pos = tick?.num("pos") ?: state.num("pos")

        // The song: another one is a skip inside the loaded queue when it is there,
        // and a reload when it is not.
        var landed = false
        var local = connection.queueState.value
        if (local.entries
                .getOrNull(local.currentIndex)
                ?.song
                ?.id != vid
        ) {
            val at = local.entries.indexOfFirst { it.song.id == vid }
            if (at >= 0) {
                note("song: ${local.entries.getOrNull(at)?.song?.title} (a skip in the loaded queue)")
                connection.skipToQueueItemFromRemote(at)
                landed = true
            } else if (System.currentTimeMillis() - lastReloadAt > RELOAD_EVERY_MS) {
                note("song: ${songs.getOrNull(pcIndex)?.title} (the queue loaded again)")
                connection.playQueueFromRemote(songs, pcIndex, "FasTUBE")
                lastReloadAt = System.currentTimeMillis()
                landed = true
            }
            local = connection.queueState.value
        }
        // What follows is the PC's own list: the next song is the same on both, and
        // nothing queued from either side is lost. Swapping it leaves the song playing.
        val here = local.currentIndex
        pcAt = pcIndex
        if (here >= 0 && local.entries
                .getOrNull(here)
                ?.song
                ?.id == vid
        ) {
            val upcoming = songs.drop(pcIndex + 1).map { it.id }
            if (upcoming != sentUpcoming) {
                connection.replaceUpcomingQueueFromRemote(songs.drop(pcIndex + 1))
                sentUpcoming = upcoming
            }
        }
        val playing = tick?.bool("playing") ?: state.bool("playing")
        if (playing != null) {
            // Against the intent, not `isPlaying`: a stream still loading counts as
            // playing here, and must not start after the PC has gone quiet.
            pcPlaying = playing
            if (playing != connection.wantsPlaybackState.value) {
                note(if (playing) "play, as the PC plays" else "pause, as the PC is paused")
                connection.setPlayingFromRemote(playing)
            }
        }
        connection.setModesFromRemote(room.shuffle, repeatMode(room.repeat))

        // This phone carries the sound when the PC's state names it.
        val onPhone = room.speaker == FastubeManager.phoneId
        if (onPhone != _speakerPhone.value) note(if (onPhone) "speaker: this phone" else "speaker: the PC")
        _speakerPhone.value = onPhone
        if (onPhone) {
            // This phone carries the sound, at its own volume.
            val target = Settings.shared.volume
            val set = playerVolume
            if (set == null || abs(set - target) > 0.01f) {
                connection.setVolumeFromRemote(target)
                playerVolume = target
            }
        } else {
            // The PC carries the sound: this phone is silent, and its volume control is the PC's.
            val set = playerVolume
            if (set == null || set > 0.01f) {
                connection.setVolumeFromRemote(0f)
                playerVolume = 0f
            }
            room.pcVolume?.let { connection.setVolumeShownFromRemote(it) }
        }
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

    /** Pause or resume by the PC's own state, never a blind toggle: a button that lags
     * behind must not start a song the user meant to stop. */
    fun requestPlayPause() = request(cmd(if (pcPlaying) "pause" else "resume"))

    fun requestPause() = request(cmd("pause"))

    fun requestResume() = request(cmd("resume"))

    fun requestSkip() = request(cmd("skip"))

    fun requestPrev() = request(cmd("prev"))

    fun requestSeek(positionMs: Long) = requestValue("seek", "pos", positionMs.coerceAtLeast(0L))

    /**
     * [index] is a row of this phone's queue. The rows after the current song are the
     * PC's own, in its order; a row before it is found by its song in the PC's window.
     */
    fun requestJump(index: Int) {
        val local = playerConnection?.queueState?.value ?: return
        val current = local.currentIndex
        if (current < 0) return
        val pcIndex =
            if (index > current) {
                pcAt + (index - current)
            } else {
                val id =
                    local.entries
                        .getOrNull(index)
                        ?.song
                        ?.id ?: return
                val at = cachedSongs.indexOfFirst { it.id == id }
                if (at < 0) return
                windowFirst + at
            }
        requestValue("jump", "index", pcIndex)
    }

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
    fun requestSpeaker(phone: Boolean) = requestSpeaker(phone, FastubeManager.phoneId)

    /** As [requestSpeaker], for a phone known by its id. */
    fun requestSpeaker(
        phone: Boolean,
        id: String,
    ) = request(JsonObject(mapOf("k" to JsonPrimitive("speaker"), "phone" to JsonPrimitive(phone), "id" to JsonPrimitive(id))))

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
