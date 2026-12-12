package com.stayconnect.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.R
import com.stayconnect.app.str

@Composable
fun P2PNodeOption(
    vm: MainViewModel,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    required: Boolean = false,
) {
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
