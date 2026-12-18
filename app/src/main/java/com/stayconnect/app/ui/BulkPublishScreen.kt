package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.p2p.PublishedEntity

/** Что нужно сделать с сетью при пакетной публикации. */
private enum class PubState(private val labelRes: Int) {
    NEW(R.string.s_6f89ccff),
    CHANGED(R.string.s_6adf5825),
    PUBLISHED(R.string.s_3b59e02b),;
    val label: String get() = str(labelRes)
}

private fun stateOf(n: WifiNetwork, p: PublishedEntity?): PubState = when {
    p == null -> PubState.NEW
    n.updatedAt > p.sourceUpdatedAt -> PubState.CHANGED
    else -> PubState.PUBLISHED
}

/** Быстрая публикация: выбрать свои сети и выложить все разом по одной цене. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BulkPublishScreen(vm: MainViewModel, onBack: () -> Unit) {
    if (!vm.isAdmin) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(str(R.string.s_ec3eb6cb)) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
                )
            },
        ) { padding ->
            Text(
                str(R.string.fast_publish_admin_only),
                Modifier.padding(padding).padding(24.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val networks by vm.ownedNetworks.collectAsStateWithLifecycle()
    val localCount by vm.networkCount.collectAsStateWithLifecycle()
    val published by vm.publishedAll.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val maxPrice = vm.notaryInfo?.maxPrice?.toInt() ?: 20
    val price = networkPrice()
    // По умолчанию — всё, что ещё не опубликовано или изменилось.
    var showPublished by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Set<Long>?>(null) }
    val running = vm.bgTasks.any { it.key == "publish-many" }

    VmEffects(vm, snackbar)

    val byUuid = remember(published) { published.associateBy { it.uuid } }
    val owned = remember(networks) { networks.filter { it.owner == vm.me } }
    val mine = remember(networks, byUuid) {
        owned
            .filter { !it.dataKey.isNullOrBlank() && it.bssid.isNotBlank() }
            .map { it to stateOf(it, byUuid[it.uuid]) }
            .sortedBy { it.second.ordinal }
    }
    val missingBssid = owned.count { it.bssid.isBlank() }
    val missingDataKey = owned.count { it.dataKey.isNullOrBlank() }
    val pending = mine.filter { it.second != PubState.PUBLISHED }
    val visible = if (showPublished) mine else pending
    val sel = selected ?: pending.map { it.first.id }.toSet()
    val chosen = mine.filter { it.first.id in sel }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.s_ec3eb6cb)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(str(R.string.price_fixed), style = MaterialTheme.typography.titleMedium)
                    Button(
                        onClick = {
                            vm.publishMany(chosen.map { it.first }, price)
                            onBack()
                        },
                        enabled = chosen.isNotEmpty() && !running,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (running) str(R.string.s_cc598638) else str(R.string.s_783cfafc, chosen.size, price))
                    }
                    Text(
                        str(R.string.s_f7f290c0) +
                            str(R.string.s_1f543951),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())) {
            item {
                Text(
                    str(R.string.bulk_publish_counts, localCount, owned.size, mine.size),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (missingBssid > 0) {
                    Text(
                        str(R.string.bulk_publish_missing_bssid, missingBssid),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (missingDataKey > 0) {
                    Text(
                        str(R.string.bulk_publish_missing_key, missingDataKey),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = showPublished, onClick = { showPublished = !showPublished },
                        label = { Text(str(R.string.s_00b1cc0b, mine.size - pending.size)) },
                    )
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                        val allIds = visible.map { it.first.id }.toSet()
                        val all = allIds.isNotEmpty() && sel.containsAll(allIds)
                        TextButton(onClick = { selected = if (all) sel - allIds else sel + allIds }) {
                            Text(if (all) str(R.string.s_e8d12b8d) else str(R.string.s_4d09821e))
                        }
                    }
                }
                HorizontalDivider()
            }
            if (visible.isEmpty()) item {
                Text(
                    when {
                        owned.isEmpty() -> str(R.string.s_38210da6)
                        mine.isEmpty() -> str(R.string.bulk_publish_no_eligible)
                        else -> str(R.string.s_ef0ff152)
                    },
                    Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(visible, key = { it.first.id }) { (n, st) ->
                val p = byUuid[n.uuid]
                ListItem(
                    modifier = Modifier.padding(horizontal = 4.dp),
                    leadingContent = {
                        Checkbox(checked = n.id in sel, onCheckedChange = { on -> selected = if (on) sel + n.id else sel - n.id })
                    },
                    headlineContent = { Text(n.ssid) },
                    supportingContent = {
                        Text(listOfNotNull(st.label, p?.let { str(R.string.s_55e9aa61, it.price, points(it.price)) }, n.security.label).joinToString(" · "))
                    },
                )
            }
        }
    }
}

private fun points(n: Int): String = if (!com.stayconnect.app.Lang.isRussian) {
    if (n == 1) str(R.string.s_58f1217c) else str(R.string.s_ce62b4a7)
} else when {
    n % 100 in 11..14 -> str(R.string.s_ce62b4a7)
    n % 10 == 1 -> str(R.string.s_58f1217c)
    n % 10 in 2..4 -> str(R.string.s_ac80cfde)
    else -> str(R.string.s_ce62b4a7)
}
