package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.p2p.ServerEntity
import com.stayconnect.app.p2p.ServerRegistry

private fun netName(key: String) = key.take(12).chunked(4).joinToString(" ")

private fun sourceLabel(s: String) = when (s) {
    ServerRegistry.SOURCE_DEFAULT -> str(R.string.s_dba3c632)
    ServerRegistry.SOURCE_MANUAL -> str(R.string.s_18ca522a)
    ServerRegistry.SOURCE_CLUSTER -> str(R.string.s_a29613bd)
    ServerRegistry.SOURCE_FOUND -> str(R.string.s_6370b811)
    else -> s
}

private fun statusLabel(s: ServerEntity) = when {
    s.keyChanged -> str(R.string.s_7411249f)
    !s.enabled -> str(R.string.s_345843de)
    s.lastTry == 0L -> str(R.string.s_86f5d067)
    s.online -> str(R.string.s_fa7957ad, s.rttMs)
    else -> str(R.string.s_a1a2ecaf, s.failures)
}

/** Серверы, сгруппированные по сетям баллов (ключам нотариусов). */
@Composable
fun ServersSection(vm: MainViewModel) {
    val servers by vm.serverList.collectAsStateWithLifecycle()
    var newUrl by rememberSaveable { mutableStateOf("") }
    val active = vm.activeNotary
    val groups = servers.groupBy { it.notaryKey }

    SectionTitle(str(R.string.s_d1255eb4))
    Text(
        str(R.string.s_f9af878e) +
            str(R.string.s_b9bbe58e) +
            str(R.string.s_18413947),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FilledTonalButton(onClick = vm::discoverServers) {
        Icon(Icons.Default.TravelExplore, null)
        Text(str(R.string.s_ad79ffcd))
    }

    val ordered = groups.entries.sortedWith(compareByDescending<Map.Entry<String?, List<ServerEntity>>> { it.key == active }.thenBy { it.key == null })
    for ((key, list) in ordered) {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                key == null -> str(R.string.s_1145229c)
                                key == active -> str(R.string.s_dca1bcc2, netName(key))
                                else -> str(R.string.s_d2af92fe, netName(key))
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = if (key == active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(str(R.string.s_5edbc8e4, list.count { it.enabled && it.online }, list.size), style = MaterialTheme.typography.bodySmall)
                    }
                    if (key != null && key != active) TextButton(onClick = { vm.activateNetwork(key) }) { Text(str(R.string.s_330496c7)) }
                }
                list.sortedByDescending { it.online }.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.url.removePrefix("http://"), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Text("${statusLabel(s)} · ${sourceLabel(s.source)}", style = MaterialTheme.typography.bodySmall,
                                color = if (s.online && s.enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        }
                        Switch(checked = s.enabled, onCheckedChange = { vm.setServerEnabled(s.url, it) })
                        IconButton(onClick = { vm.removeServer(s.url) }) { Icon(Icons.Default.Delete, str(R.string.s_b2a13efd)) }
                    }
                }
            }
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = newUrl, onValueChange = { newUrl = it }, singleLine = true, modifier = Modifier.weight(1f),
            label = { Text(str(R.string.s_3a63d4bc)) }, placeholder = { Text(str(R.string.s_982b740a)) },
        )
        Button(enabled = newUrl.isNotBlank(), onClick = { vm.addServer(newUrl); newUrl = "" }) { Text(str(R.string.s_5eba283b)) }
    }
}
