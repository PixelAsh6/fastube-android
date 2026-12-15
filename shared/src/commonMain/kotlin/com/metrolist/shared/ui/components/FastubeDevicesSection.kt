/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The Group Control section of the devices sheet: joining, the PC row with
 * its switchable outputs, and the host's toggles. The playback transfers
 * arrive with the player bridge.
 */

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.metrolist.shared.fastube.FastubeCode
import com.metrolist.shared.fastube.arr
import com.metrolist.shared.fastube.num
import com.metrolist.shared.fastube.requestJson
import com.metrolist.shared.fastube.str
import com.metrolist.shared.fastube.FastubeManager
import com.metrolist.shared.fastube.FastubePhase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.fastube_code_hint
import com.metrolist.shared.generated.resources.fastube_create
import com.metrolist.shared.generated.resources.fastube_end_group
import com.metrolist.shared.generated.resources.fastube_guests_add
import com.metrolist.shared.generated.resources.fastube_guests_control
import com.metrolist.shared.generated.resources.fastube_join
import com.metrolist.shared.generated.resources.fastube_queue
import com.metrolist.shared.generated.resources.fastube_leave
import com.metrolist.shared.generated.resources.fastube_outputs
import com.metrolist.shared.generated.resources.fastube_relay_hint
import com.metrolist.shared.generated.resources.fastube_title
import com.metrolist.shared.settings.Settings
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FastubeDevicesSection(modifier: Modifier = Modifier) {
    val phase by FastubeManager.phase.collectAsState()
    val room by FastubeManager.room.collectAsState()
    val scope = rememberCoroutineScope()
    var relay by remember { mutableStateOf(Settings.shared.fastubeRelayUrl) }
    var code by remember { mutableStateOf(Settings.shared.fastubeLastCode) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(Res.string.fastube_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )

        when (phase) {
            FastubePhase.CLOSED -> {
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
                    value = code,
                    onValueChange = {
                        code = it
                        Settings.shared.fastubeLastCode = it
                    },
                    label = { Text(stringResource(Res.string.fastube_code_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    val shown = error
                    Text(shown.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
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

            else -> {
                val isHost = room.you == room.host
                Text(
                    FastubeManager.pcLabel(),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (room.hostOutputs.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.fastube_outputs),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        room.hostOutputs.forEachIndexed { index, name ->
                            Surface(
                                onClick = { scope.launch { FastubeManager.client.setOutput(name) } },
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                shape = rowShape(index, room.hostOutputs.size),
                            ) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
                // The room's queue, straight from the host's state: tap a row to
                // jump there (the host applies it as a guest request).
                val queue = room.state?.arr("queue").orEmpty()
                if (queue.isNotEmpty()) {
                    val index = room.state?.num("index")?.toInt() ?: -1
                    Text(
                        stringResource(Res.string.fastube_queue),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        queue.forEachIndexed { i, t ->
                            val title = t.str("title").ifBlank { t.str("id") }
                            val artist = t.arr("artists").firstOrNull()?.str("name").orEmpty()
                            Surface(
                                onClick = { scope.launch { FastubeManager.client.request(requestJson("jump", i)) } },
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                shape = rowShape(i, queue.size),
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        (if (i == index) "▶ " else "") + title,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                    if (artist.isNotBlank()) {
                                        Text(
                                            artist,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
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
        }
    }
}

internal fun rowShape(index: Int, count: Int): RoundedCornerShape =
    RoundedCornerShape(
        topStart = if (index == 0) 20.dp else 5.dp,
        topEnd = if (index == 0) 20.dp else 5.dp,
        bottomStart = if (index == count - 1) 20.dp else 5.dp,
        bottomEnd = if (index == count - 1) 20.dp else 5.dp,
    )
