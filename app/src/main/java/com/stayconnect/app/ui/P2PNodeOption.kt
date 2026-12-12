package com.stayconnect.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.R
import com.stayconnect.app.p2p.YggNode
import com.stayconnect.app.str

@Composable
fun P2PNodeOption(
    vm: MainViewModel,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    required: Boolean = false,
) {
    val context = LocalContext.current
    val node by vm.nodeStatus.collectAsStateWithLifecycle()
    val alive by vm.alivePeers.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(str(R.string.p2p_node_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    str(R.string.p2p_node_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled || required,
                enabled = !required,
                onCheckedChange = {
                    onEnabledChange(it)
                    vm.setNodePersistent(it)
                },
            )
        }
        val error = node.error
        val address = node.address
        val serverUrl = address?.let { Graph.p2pClient.nodeUrl(it, YggNode.STORE_PORT) }
        val status = when {
            error != null -> error
            address != null && (enabled || required) ->
                str(R.string.p2p_node_status, address, node.peersUp, alive)
            enabled -> str(R.string.p2p_node_starting)
            else -> str(R.string.p2p_node_off)
        }
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = if (error != null) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
        if (serverUrl != null && (enabled || required)) {
            Text(
                str(R.string.p2p_node_server_address, serverUrl),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, str(R.string.p2p_node_share_message, serverUrl))
                    context.startActivity(Intent.createChooser(send, str(R.string.p2p_node_share_title)))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Share, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.p2p_node_share))
            }
        }
        if (enabled || required) {
            node.transit?.let {
                Text(
                    str(if (it) R.string.node_transit_on else R.string.node_transit_off),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Graph.settings.lastCrawlSummary?.let {
                Text(str(R.string.s_4227492e, it), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
