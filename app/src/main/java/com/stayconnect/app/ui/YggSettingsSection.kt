package com.stayconnect.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.R
import com.stayconnect.app.p2p.YggNode
import com.stayconnect.app.p2p.parseYggPeerUris
import com.stayconnect.app.str
import kotlinx.coroutines.launch

@Composable
fun YggSettingsSection() {
    val context = LocalContext.current
    val settings = Graph.settings
    val node by YggNode.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var usePublic by rememberSaveable { mutableStateOf(settings.yggUsePublicPeers) }
    var manualPeers by rememberSaveable { mutableStateOf(settings.yggManualPeers) }
    var target by rememberSaveable { mutableStateOf(settings.yggTargetPeers.toString()) }
    var timeout by rememberSaveable { mutableStateOf(settings.yggPeerTimeoutSeconds.toString()) }
    var quality by rememberSaveable { mutableStateOf(settings.yggQualityIntervalSeconds.toString()) }
    var respondToPings by rememberSaveable { mutableStateOf(settings.yggRespondToPings) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }

    val parsedPeers = remember(manualPeers) { runCatching { parseYggPeerUris(manualPeers) } }
    val targetValue = target.toIntOrNull()?.takeIf { it in 1..32 }
    val timeoutValue = timeout.toIntOrNull()?.takeIf { it in 2..30 }
    val qualityValue = quality.toIntOrNull()?.takeIf { it in 10..3600 }
    val canSave = parsedPeers.isSuccess && targetValue != null && timeoutValue != null && qualityValue != null

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(str(R.string.ygg_settings_title), style = MaterialTheme.typography.titleSmall)
        Text(
            str(
                R.string.ygg_network_status,
                node.error ?: node.address ?: str(if (node.running) R.string.p2p_node_starting else R.string.p2p_node_off),
                node.peersUp,
                node.bestPeerRttMs?.let { "$it ms" } ?: "—",
                node.rootRttMs?.let { "$it ms" } ?: "—",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(str(R.string.ygg_public_peers))
                Text(
                    str(R.string.ygg_public_peers_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = usePublic, onCheckedChange = { usePublic = it })
        }
        OutlinedTextField(
            value = manualPeers,
            onValueChange = { manualPeers = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(str(R.string.ygg_manual_peers)) },
            supportingText = {
                Text(
                    if (parsedPeers.isFailure) str(R.string.ygg_settings_invalid_peers)
                    else str(R.string.ygg_manual_peers_description),
                    color = if (parsedPeers.isFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            minLines = 2,
            maxLines = 4,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberSettingField(
                value = target,
                onValueChange = { target = it.filter(Char::isDigit).take(2) },
                label = str(R.string.ygg_target_peers),
                modifier = Modifier.weight(1f),
            )
            NumberSettingField(
                value = timeout,
                onValueChange = { timeout = it.filter(Char::isDigit).take(2) },
                label = str(R.string.ygg_peer_timeout),
                modifier = Modifier.weight(1f),
            )
            NumberSettingField(
                value = quality,
                onValueChange = { quality = it.filter(Char::isDigit).take(4) },
                label = str(R.string.ygg_quality_interval),
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            str(R.string.ygg_settings_limits),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(str(R.string.ygg_ping_replies))
                Text(
                    str(R.string.ygg_ping_replies_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = respondToPings, onCheckedChange = { respondToPings = it })
        }
        Button(
            enabled = canSave && !applying,
            onClick = {
                settings.yggUsePublicPeers = usePublic
                settings.yggManualPeers = parsedPeers.getOrThrow().joinToString("\n")
                settings.yggTargetPeers = requireNotNull(targetValue)
                settings.yggPeerTimeoutSeconds = requireNotNull(timeoutValue)
                settings.yggQualityIntervalSeconds = requireNotNull(qualityValue)
                settings.yggRespondToPings = respondToPings
                val wasRunning = node.running
                applying = true
                statusMessage = str(R.string.ygg_settings_saving)
                scope.launch {
                    try {
                        if (!YggNode.restart(context)) {
                            statusMessage = str(R.string.ygg_settings_restart_failed)
                        } else {
                            statusMessage = str(
                                if (wasRunning) R.string.ygg_settings_applied else R.string.ygg_settings_saved,
                            )
                        }
                    } catch (e: Exception) {
                        statusMessage = str(R.string.ygg_settings_error, e.message ?: e.javaClass.simpleName)
                    } finally {
                        applying = false
                    }
                }
            },
        ) {
            Text(str(R.string.ygg_settings_apply))
        }
        statusMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun NumberSettingField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}
