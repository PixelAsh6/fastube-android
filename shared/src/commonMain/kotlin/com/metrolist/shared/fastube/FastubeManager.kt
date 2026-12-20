/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The app-wide handle on the relay connection: one client, the saved relay
 * and display name, the label the devices sheet shows for the PC, and the
 * device-control link with its auto-rejoin ("set up once").
 */

package com.metrolist.shared.fastube

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metrolist.shared.deviceconnect.getDeviceModelString
import com.metrolist.shared.network.createHttpClient
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** How often a linked phone says it's on the PC's channel. */
private const val HELLO_EVERY_MS = 10_000L

object FastubeManager {
    // Dispatchers.IO is JVM-only (internal on native); the session's work
    // is delay-and-socket waiting, so the default pool carries it fine.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val client = FastubeClient(createHttpClient(), scope)

    val phase get() = client.phase
    val room get() = client.room
    val events get() = client.events

    /**
     * The device-control link is wanted: the phone reconnects to the PC on
     * its own until it's explicitly unset. Backed by a preference, so a
     * linked phone picks the PC up again on every app start.
     */
    var deviceLinked by mutableStateOf(Settings.shared.fastubeDeviceLinked)
        private set

    /**
     * This phone's own id on the PC's channel: made once and kept. The PC
     * tells the phones on its channel apart by it, as "Play on" lists them.
     */
    val phoneId: String
        get() = Settings.shared.fastubePhoneId.ifBlank { FastubeCode.newCode().also { Settings.shared.fastubePhoneId = it } }

    private var rejoin: Job? = null
    private var hello: Job? = null

    /**
     * The sheet's row for the PC: its current output device when the host
     * says so ("PC:G435"), "PC" while it doesn't.
     */
    fun pcLabel(): String {
        val out = room.value.hostOutput?.takeIf { it.isNotBlank() } ?: return "PC"
        return "PC:$out"
    }

    fun displayName(): String = Settings.shared.fastubeName.ifBlank { Settings.shared.listenTogetherUsername.ifBlank { "Guest" } }

    /**
     * Join the room `code` on the saved relay. `create` makes the room and
     * makes this member the host; `remote` joins as a steering-only member
     * (the phone controlling the PC). A jam join replaces a device link.
     */
    suspend fun connect(
        code: String,
        create: Boolean,
        remote: Boolean,
        avatar: String? = null,
    ): Boolean {
        val relay = Settings.shared.fastubeRelayUrl.trim()
        if (relay.isBlank()) {
            client.emitNoRelay()
            return false
        }
        unlinkDevice()
        Settings.shared.fastubeLastCode = code
        return client.join(relay.trimEnd('/'), code.trim(), displayName(), create, remote, avatar)
    }

    /**
     * Link to the PC's device channel: its id from the settings card. The
     * link persists (a preference) and the client rejoins every 20s until
     * [disconnect] unlinks it - set up once.
     */
    suspend fun connectDevice(id: String): Boolean {
        val relay = Settings.shared.fastubeRelayUrl.trim()
        if (relay.isBlank()) {
            client.emitNoRelay()
            return false
        }
        val deviceId = id.trim()
        if (deviceId.isBlank()) return false
        Settings.shared.fastubeDeviceId = deviceId
        Settings.shared.fastubeDeviceLinked = true
        deviceLinked = true
        val base = relay.trimEnd('/')
        val ok = client.join(base, deviceId, displayName(), create = false, remote = false, mode = FastubeMode.DEVICE)
        if (ok) {
            watchRejoin(base, deviceId)
            watchHello()
        }
        return ok
    }

    /**
     * While linked, this phone says it is on the channel as soon as it's on
     * it and every [HELLO_EVERY_MS] after. The PC lists it under "Play on"
     * while it hears that, and drops it when it stops.
     */
    private fun watchHello() {
        hello?.cancel()
        hello =
            scope.launch {
                while (isActive) {
                    client.phase.first { it == FastubePhase.CONNECTED }
                    client.hello(phoneId, getDeviceModelString())
                    delay(HELLO_EVERY_MS)
                }
            }
    }

    /** Rejoin after every drop while the link is wanted. */
    private fun watchRejoin(
        base: String,
        id: String,
    ) {
        rejoin?.cancel()
        rejoin =
            scope.launch {
                while (isActive) {
                    client.phase.first { it == FastubePhase.CLOSED }
                    if (!deviceLinked) return@launch
                    delay(20_000L)
                    if (!deviceLinked || client.phase.value != FastubePhase.CLOSED) continue
                    client.join(base, id, displayName(), create = false, remote = false, mode = FastubeMode.DEVICE)
                }
            }
    }

    /** The device link is no longer wanted (the phone plays on its own). */
    private fun unlinkDevice() {
        deviceLinked = false
        Settings.shared.fastubeDeviceLinked = false
        rejoin?.cancel()
        rejoin = null
        hello?.cancel()
        hello = null
    }

    /** Leave whatever is connected and stop the device auto-rejoin. */
    suspend fun disconnect() {
        unlinkDevice()
        client.leave()
    }
}
