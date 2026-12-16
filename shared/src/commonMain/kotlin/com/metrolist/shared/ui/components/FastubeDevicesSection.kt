/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The FasTUBE section of the devices sheet, in two blocks: Device control
 * (the PC's own channel - the id from its settings card, linked once, the
 * phone rejoins on its own; where the sound comes out; the PC's volume) and
 * Group Control (the jam room, join by code).
 */

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.metrolist.shared.fastube.FastubeCode
import com.metrolist.shared.fastube.FastubeManager
import com.metrolist.shared.fastube.FastubePhase
import com.metrolist.shared.fastube.FastubeRoom
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.fastube_code_hint
import com.metrolist.shared.generated.resources.fastube_connect_device
import com.metrolist.shared.generated.resources.fastube_create
import com.metrolist.shared.generated.resources.fastube_device_id_hint
import com.metrolist.shared.generated.resources.fastube_device_title
import com.metrolist.shared.generated.resources.fastube_end_group
import com.metrolist.shared.generated.resources.fastube_group_title
import com.metrolist.shared.generated.resources.fastube_guests_add
import com.metrolist.shared.generated.resources.fastube_guests_control
import com.metrolist.shared.generated.resources.fastube_join
import com.metrolist.shared.generated.resources.fastube_leave
import com.metrolist.shared.generated.resources.fastube_outputs
import com.metrolist.shared.generated.resources.fastube_pc_volume
import com.metrolist.shared.generated.resources.fastube_relay_hint
import com.metrolist.shared.generated.resources.fastube_this_phone
import com.metrolist.shared.generated.resources.fastube_title
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FastubeDevicesSection(modifier: Modifier = Modifier) {
    val phase by FastubeManager.phase.collectAsState()
    val room by FastubeManager.room.collectAsState()
    val linked = FastubeManager.deviceLinked
    val scope = rememberCoroutineScope()
    var relay by remember { mutableStateOf(Settings.shared.fastubeRelayUrl) }
    var deviceId by remember { mutableStateOf(Settings.shared.fastubeDeviceId) }
    var code by remember { mutableStateOf(Settings.shared.fastubeLastCode) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(Res.string.fastube_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )

        // Device control: the PC's own channel. Connecting is saved; after
        // that the phone follows the PC until Leave is pressed.
        BlockTitle(stringResource(Res.string.fastube_device_title))
        val deviceConnected = linked && phase != FastubePhase.CLOSED
        if (deviceConnected) {
            Text(
                FastubeManager.pcLabel(),
                style = MaterialTheme.typography.titleMedium,
            )
            // Where the sound comes out: this phone, or one of the PC's outputs.
            BlockLabel(stringResource(Res.string.fastube_outputs))
            val onPhone = room.speaker == "phone"
            OutputRow(
                name = stringResource(Res.string.fastube_this_phone),
                active = onPhone,
                first = true,
                last = room.hostOutputs.isEmpty(),
            ) {
                scope.launch { FastubeManager.client.requestSpeaker(!onPhone) }
            }
            room.hostOutputs.forEachIndexed { index, name ->
                OutputRow(
                    name = name,
                    active = !onPhone && name == room.hostOutput,
                    first = false,
                    last = index == room.hostOutputs.lastIndex,
                ) {
                    scope.launch { FastubeManager.client.setOutput(name) }
                }
            }
            if (!onPhone) PcVolume(room)
            Button(
                onClick = { scope.launch { FastubeManager.disconnect() } },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.fastube_leave))
            }
        } else {
            OutlinedTextField(
                value = relay,
                onValueChange = {
                    relay = it
                    Settings.shared.fastubeRelayUrl = it
                },
                label = { Text(stringResource(Res.string.fastube_relay_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = deviceId,
                onValueChange = {
                    deviceId = it
                    Settings.shared.fastubeDeviceId = it
                },
                label = { Text(stringResource(Res.string.fastube_device_id_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                val shown = error
                Text(shown.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    scope.launch {
                        val ok = FastubeManager.connectDevice(deviceId)
                        if (!ok) error = "connect failed"
                    }
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.fastube_connect_device))
            }
        }

        // Group Control: the jam room, join by code - separate from the
        // device link above in every way.
        BlockTitle(stringResource(Res.string.fastube_group_title))
        val jamConnected = !linked && phase != FastubePhase.CLOSED
        if (jamConnected) {
            JamControls(room, scope)
        } else {
            OutlinedTextField(
                value = code,
                onValueChange = {
                    code = it
                    Settings.shared.fastubeLastCode = it
                },
                label = { Text(stringResource(Res.string.fastube_code_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            val ok = FastubeManager.connect(code, create = false, remote = true)
                            if (!ok) error = "join failed"
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.fastube_join))
                }
                Button(
                    onClick = {
                        scope.launch {
                            val wanted = code.ifBlank { FastubeCode.newCode() }
                            code = wanted
                            val ok = FastubeManager.connect(wanted, create = true, remote = false)
                            if (!ok) error = "create failed"
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.fastube_create))
                }
            }
        }
    }
}

@Composable
private fun BlockTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun BlockLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** One place the sound can come out. The one it comes out of now is highlighted. */
@Composable
private fun OutputRow(
    name: String,
    active: Boolean,
    first: Boolean,
    last: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color =
            if (active) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        shape =
            RoundedCornerShape(
                topStart = if (first) 20.dp else 5.dp,
                topEnd = if (first) 20.dp else 5.dp,
                bottomStart = if (last) 20.dp else 5.dp,
                bottomEnd = if (last) 20.dp else 5.dp,
            ),
    ) {
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** The PC's volume, moved from here while the PC is the speaker. */
@Composable
private fun PcVolume(room: FastubeRoom) {
    val scope = rememberCoroutineScope()
    var shown by remember { mutableFloatStateOf(room.pcVolume ?: 1f) }
    var moving by remember { mutableStateOf(false) }
    LaunchedEffect(room.pcVolume) {
        if (!moving) room.pcVolume?.let { shown = it }
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(Res.string.fastube_pc_volume),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = shown,
            onValueChange = {
                moving = true
                shown = it
            },
            onValueChangeFinished = {
                moving = false
                scope.launch { FastubeManager.client.requestVolume(shown.toDouble()) }
            },
            modifier = Modifier.weight(1f),
        )
    }
}

/** The host's toggles, and the way out of the room. */
@Composable
private fun JamControls(
    room: FastubeRoom,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val isHost = room.you == room.host
    if (isHost) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(Res.string.fastube_guests_control))
            Switch(
                checked = room.control,
                onCheckedChange = { on ->
                    scope.launch { FastubeManager.client.setControl(on, room.queueAllowed) }
                },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(Res.string.fastube_guests_add))
            Switch(
                checked = room.queueAllowed,
                onCheckedChange = { on ->
                    scope.launch { FastubeManager.client.setControl(room.control, on) }
                },
            )
        }
    }
    Button(
        onClick = { scope.launch { FastubeManager.disconnect() } },
        shapes = ButtonDefaults.shapes(),
    ) {
        Text(stringResource(if (isHost) Res.string.fastube_end_group else Res.string.fastube_leave))
    }
}
