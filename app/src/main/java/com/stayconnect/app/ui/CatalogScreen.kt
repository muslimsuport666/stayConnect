package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.p2p.CatalogEntity
import com.stayconnect.app.p2p.LedgerState
import com.stayconnect.app.p2p.MarketState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun stateLabel(entry: CatalogEntity, ledger: LedgerState?): String =
    ledger?.state(entry.id)?.label ?: str(R.string.s_0f7736ea)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CatalogScreen(
    vm: MainViewModel,
    onOpen: (String) -> Unit,
    onNearby: () -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    val catalog by vm.catalog.collectAsStateWithLifecycle()
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val node by vm.nodeStatus.collectAsStateWithLifecycle()
    val alive by vm.alivePeers.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var query by rememberSaveable { mutableStateOf("") }
    var onlyConfirmed by rememberSaveable { mutableStateOf(false) }
    val scan by vm.lastScan.collectAsStateWithLifecycle()
    val isMember = vm.isMember
    val meHex = vm.meHex
    // Без обычного доступа видны только сети, которые телефон видит рядом (совпал BSSID).
    var filtered by remember { mutableStateOf(emptyList<CatalogEntity>()) }
    LaunchedEffect(scan, catalog, query, onlyConfirmed, isMember, meHex, ledger) {
        filtered = withContext(Dispatchers.Default) {
            val nearbyIds = if (isMember) emptySet() else {
                com.stayconnect.app.wifi.NearbyMatcher.match(
                    scan,
                    emptyList(),
                    catalog.map { com.stayconnect.app.wifi.CatalogRef(it.id, it.ssid, it.bssid) },
                )
                    .filter { it.catalog != null && it.catalogKind != com.stayconnect.app.wifi.MatchKind.NAME }
                    .mapNotNull { it.catalog?.id }
                    .toSet()
            }
            catalog.filter {
                (isMember || it.id in nearbyIds || it.owner == meHex) &&
                    (query.isBlank() || it.ssid.contains(query.trim(), true) || it.bssid.contains(query.trim(), true)) &&
                    (!onlyConfirmed || ledger?.state(it.id) == MarketState.CONFIRMED)
            }
        }
    }

    VmEffects(vm, snackbar)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (vm.isMember) str(R.string.s_b4e483d1) else str(R.string.s_aaafe51f)) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225))
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 4.dp, bottom = padding.calculateBottomPadding() + 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Hub, null, tint = MaterialTheme.colorScheme.primary)
                            Text(str(R.string.s_ffacfe66, alive, catalog.size), style = MaterialTheme.typography.titleSmall)
                        }
                        Text(
                            buildString {
                                append(if (node.address != null) str(R.string.s_1c2acb68, node.address) else node.error ?: str(R.string.s_2d9691b9))
                                Graph.settings.lastCrawlSummary?.let { append(str(R.string.s_4227492e, it)) }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = vm::crawlNow) {
                                Icon(Icons.Default.Sync, null)
                                Text(str(R.string.s_c50591a6))
                            }
                            FilledTonalButton(onClick = onNearby) {
                                Icon(Icons.Default.WifiFind, null)
                                Text(str(R.string.s_13e592e8))
                            }
                        }
                    }
                }
            }
            if (!vm.isMember) item {
                androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(str(R.string.s_2a4db6e4, filtered.size), style = MaterialTheme.typography.titleSmall)
                        Text(
                            str(R.string.s_8d31c926, catalog.size) +
                                str(R.string.s_7f61388f, ledger?.balance(vm.meHex) ?: 0),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        androidx.compose.material3.Button(
                            enabled = (ledger?.balance(vm.meHex) ?: 0) >= 100, onClick = vm::buyFullCatalog,
                        ) { Text(str(R.string.s_d31404e1)) }
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text(str(R.string.s_e67f7027)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) }, modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                AssistChip(
                    onClick = { onlyConfirmed = !onlyConfirmed },
                    label = { Text(if (onlyConfirmed) str(R.string.s_ff5c7ac3) else str(R.string.s_ad693291)) },
                )
            }
            if (filtered.isEmpty()) item {
                Text(
                    if (vm.isMember) str(R.string.s_41e385b9)
                    else str(R.string.s_a3de43d4),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(filtered, key = { it.id }) { e ->
                val mine = e.owner == vm.meHex
                val bought = ledger?.purchases?.containsKey(e.id to vm.meHex) == true
                ElevatedCard(onClick = { onOpen(e.id) }) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        headlineContent = { Text(e.ssid) },
                        supportingContent = {
                            Text(listOfNotNull(if (vm.isMember || mine) stateLabel(e, ledger) else str(R.string.s_7d076228), str(R.string.s_038e6c16).takeIf { mine }, str(R.string.s_4d2c5905).takeIf { bought },
                                str(R.string.s_3e784c69).takeIf { e.lat != null }).joinToString(" · "))
                        },
                        trailingContent = { Text(str(R.string.s_4de50bcc, e.price), style = MaterialTheme.typography.titleMedium) },
                    )
                }
            }
        }
    }
}
