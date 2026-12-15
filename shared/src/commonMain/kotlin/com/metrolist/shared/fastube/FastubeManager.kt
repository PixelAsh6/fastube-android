/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The app-wide handle on the jam connection: one client, the saved relay
 * and display name, and the label the devices sheet shows for the PC.
 */

package com.metrolist.shared.fastube

import com.metrolist.shared.network.createHttpClient
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

object FastubeManager {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val client = FastubeClient(createHttpClient(), scope)

    val phase get() = client.phase
    val room get() = client.room
    val events get() = client.events

    /**
     * The sheet's row for the PC: its current output device when the host
     * says so ("PC:G435"), "PC" while it doesn't.
     */
    fun pcLabel(): String {
        val out = room.value.hostOutput?.takeIf { it.isNotBlank() } ?: return "PC"
        return "PC:$out"
    }

    fun displayName(): String =
        Settings.shared.fastubeName.ifBlank { Settings.shared.listenTogetherUsername.ifBlank { "Guest" } }

    /**
     * Join the room `code` on the saved relay. `create` makes the room and
     * makes this member the host; `remote` joins as a steering-only member
     * (the phone controlling the PC).
     */
    suspend fun connect(code: String, create: Boolean, remote: Boolean, avatar: String? = null): Boolean {
        val relay = Settings.shared.fastubeRelayUrl.trim()
        if (relay.isBlank()) {
            client.emitNoRelay()
            return false
        }
        Settings.shared.fastubeLastCode = code
        return client.join(relay.trimEnd('/'), code.trim(), displayName(), create, remote, avatar)
    }

    suspend fun disconnect() = client.leave()
}
