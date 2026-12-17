package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SignalWifi0Bar
import androidx.compose.material.icons.filled.SignalWifi4Bar
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.NetworkWifi1Bar
import androidx.compose.material.icons.filled.NetworkWifi2Bar
import androidx.compose.material.icons.filled.NetworkWifi3Bar
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.data.NetworkRef
import com.stayconnect.app.p2p.CatalogEntity
import com.stayconnect.app.p2p.MarketState
import com.stayconnect.app.wifi.CatalogRef
import com.stayconnect.app.wifi.LocalRef
import com.stayconnect.app.wifi.MatchKind
import com.stayconnect.app.wifi.NearbyMatch
import com.stayconnect.app.wifi.NearbyMatcher
import com.stayconnect.app.wifi.NearbyNetwork
import com.stayconnect.app.wifi.WifiTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class NearbyScreenData(
    val matches: List<NearbyMatch> = emptyList(),
    val localsById: Map<Long, NetworkRef> = emptyMap(),
    val catalogById: Map<String, CatalogEntity> = emptyMap(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onOpenNetwork: (Long) -> Unit,
    onOpenCatalog: (String) -> Unit,
    onAdd: () -> Unit,
    onBrowseCatalog: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val localRefs by vm.localRefs.collectAsStateWithLifecycle()
    val catalog by vm.catalog.collectAsStateWithLifecycle()
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var granted by remember { mutableStateOf(WifiTools.hasScanPermission(context)) }
    var wifiOn by remember { mutableStateOf(WifiTools.isWifiEnabled(context)) }
    var scan by remember { mutableStateOf<List<NearbyNetwork>>(emptyList()) }
    var scannedAt by remember { mutableLongStateOf(0L) }
    /** Результаты сканирования устарели — показать их нельзя. */
    var stale by remember { mutableStateOf(false) }
    var onlyKnown by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = WifiTools.hasScanPermission(context)
    }
    suspend fun read() {
        val result = withContext(Dispatchers.IO) {
            val enabled = WifiTools.isWifiEnabled(context)
            // Все результаты и отдельно свежие: в списке — только те, что Wi-Fi видит сейчас.
            val all = if (granted && enabled) WifiTools.scanResults(context, maxAgeMs = 0L) else emptyList()
            val nowUs = android.os.SystemClock.elapsedRealtime() * 1000L
            val fresh = all.filter { WifiTools.isFreshScanResult(it.seenAtUs, nowUs, WifiTools.SCAN_FRESH_MS) }
            Triple(enabled, all, fresh)
        }
        wifiOn = result.first
        scan = result.third
        stale = result.second.isNotEmpty() && result.third.isEmpty()
        scannedAt = result.third.maxOfOrNull { it.seenAtEpochMs() }?.takeIf { it > 0 } ?: System.currentTimeMillis()
    }
    fun rescan() {
        if (!granted) return
        scope.launch {
            if (!withContext(Dispatchers.IO) { WifiTools.requestScan(context) }) vm.notify(str(R.string.s_3d5ae36b))
            read()
        }
    }

    // Результаты приходят широковещательно; плюс повторный запрос каждые 30 секунд, пока экран открыт.
    DisposableEffect(granted) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                scope.launch { read() }
            }
        }
        if (granted) ContextCompat.registerReceiver(
            context, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { if (granted) runCatching { context.unregisterReceiver(receiver) } }
    }
    LaunchedEffect(granted) {
        if (!granted) return@LaunchedEffect
        read()
        while (true) {
            withContext(Dispatchers.IO) { WifiTools.requestScan(context) }
            delay(30_000)
            read()
        }
    }

    var screenData by remember { mutableStateOf(NearbyScreenData()) }
    LaunchedEffect(scan, localRefs, catalog) {
        screenData = withContext(Dispatchers.Default) {
            val locals = localRefs.map { LocalRef(it.id, it.ssid, it.bssid) }
            val refs = catalog.map { CatalogRef(it.id, it.ssid, it.bssid) }
            val matches = NearbyMatcher.match(scan, locals, refs)
            val localIds = matches.mapNotNull { it.local?.id }.toSet()
            val catalogIds = matches.mapNotNull { it.catalog?.id }.toSet()
            NearbyScreenData(
                matches = matches,
                localsById = localRefs.asSequence().filter { it.id in localIds }.associateBy { it.id },
                catalogById = catalog.asSequence().filter { it.id in catalogIds }.associateBy { it.id },
            )
        }
    }
    val matches = screenData.matches
    val shown = if (onlyKnown) matches.filter { it.known } else matches

    VmEffects(vm, snackbar)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.s_aaafe51f)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
                actions = {
                    IconButton(onClick = onBrowseCatalog) { Icon(Icons.Default.Storefront, str(R.string.s_ad51225e)) }
                    if (granted) IconButton(onClick = ::rescan) { Icon(Icons.Default.Refresh, str(R.string.s_f9d5ef30)) }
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
            when {
                !granted -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(str(R.string.s_183f1069))
                        Button(onClick = { permissionLauncher.launch(WifiTools.scanPermissions) }) { Text(str(R.string.s_7ddbb3ec)) }
                    }
                }
                !wifiOn -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(str(R.string.s_da9c873f))
                        Button(onClick = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }) { Text(str(R.string.s_372fdad4)) }
                    }
                }
                else -> {
                    item {
                        val known = matches.count { it.known }
                        Text(
                            str(R.string.s_073af4af, matches.size, known) +
                                if (scannedAt > 0) str(R.string.s_3741fb66, android.text.format.DateUtils.getRelativeTimeSpanString(scannedAt)) else "",
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(selected = !onlyKnown, onClick = { onlyKnown = false }, label = { Text(str(R.string.s_984bf149)) })
                            FilterChip(selected = onlyKnown, onClick = { onlyKnown = true }, label = { Text(str(R.string.s_a8b0c337)) })
                            OutlinedButton(onClick = vm::crawlNow) { Text(str(R.string.s_4b8d78b2)) }
                        }
                    }
                    if (stale) item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(str(R.string.nearby_stale), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(onClick = ::rescan) { Text(str(R.string.s_f9d5ef30)) }
                        }
                    }
                    if (!stale && scan.isEmpty()) item { Text(str(R.string.s_56d97c2e), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(shown, key = { it.ssid.ifEmpty { it.best.bssid } }) { m ->
                        val localNet = m.local?.let { ref -> screenData.localsById[ref.id] }
                        val ownerName = localNet?.let { n ->
                            when {
                                n.owner == B64.enc(com.stayconnect.app.Graph.identity.signPub) -> str(R.string.s_038e6c16)
                                else -> contacts.firstOrNull { it.signKey == n.owner }?.name?.let { str(R.string.s_2bb71fc6, it) } ?: str(R.string.s_92c5390d)
                            }
                        }
                        val catalogEntry = m.catalog?.let { ref -> screenData.catalogById[ref.id] }
                        val state = catalogEntry?.let { ledger?.state(it.id) }
                        NearbyCard(
                            m = m,
                            localLabel = ownerName,
                            // Без обычного доступа — только «есть в базе», без пароля и проверки.
                            catalogLabel = catalogEntry?.let { e ->
                                if (vm.isMember || e.owner == vm.meHex) listOfNotNull(state?.label ?: str(R.string.s_34956427), str(R.string.s_4de50bcc, e.price)).joinToString(" · ")
                                else str(R.string.s_cf1500c7)
                            },
                            canEarn = vm.isMember && catalogEntry != null && localNet == null && state == MarketState.UNVERIFIED &&
                                catalogEntry.owner != vm.meHex,
                            // Подключение с автоподстановкой известного пароля: из локальной сети напрямую,
                            // из каталога с доступом — сначала получаем пароль, затем системный диалог Wi-Fi.
                            onConnect = when {
                                localNet != null -> ({ vm.connectLocal(localNet.id) })
                                catalogEntry != null && (vm.isMember || catalogEntry.owner == vm.meHex) &&
                                    state != null && state != MarketState.FAILED && state != MarketState.STALE ->
                                    ({ vm.connectNearby(catalogEntry.id) })
                                else -> null
                            },
                            onOpenLocal = localNet?.let { n -> { onOpenNetwork(n.id) } },
                            onOpenCatalog = catalogEntry?.let { e -> { onOpenCatalog(e.id) } },
                            onAdd = if (m.local == null && m.ssid.isNotEmpty()) ({
                                vm.pendingNearby = m.best
                                onAdd()
                            }) else null,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyCard(
    m: NearbyMatch,
    localLabel: String?,
    catalogLabel: String?,
    canEarn: Boolean,
    onConnect: (() -> Unit)?,
    onOpenLocal: (() -> Unit)?,
    onOpenCatalog: (() -> Unit)?,
    onAdd: (() -> Unit)?,
) {
    val b = m.best
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when (b.bars) {
                        4 -> Icons.Default.SignalWifi4Bar
                        3 -> Icons.Default.NetworkWifi3Bar
                        2 -> Icons.Default.NetworkWifi2Bar
                        1 -> Icons.Default.NetworkWifi1Bar
                        else -> Icons.Default.SignalWifi0Bar
                    },
                    contentDescription = str(R.string.s_9f24cf7a, b.level),
                    tint = if (m.known) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                )
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(m.ssid.ifEmpty { str(R.string.s_26105d43) }, style = MaterialTheme.typography.titleMedium)
                    Text(
                        listOfNotNull(b.security.label, b.band.takeIf { it.isNotEmpty() }, "${b.level} dBm",
                            str(R.string.s_34ca2289, m.points.size).takeIf { m.points.size > 1 }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (localLabel != null) Text(str(R.string.s_7fd045cc, localLabel, m.localKind?.label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            if (catalogLabel != null) Text(str(R.string.s_8f1c452e, catalogLabel, m.catalogKind?.label), style = MaterialTheme.typography.bodyMedium)
            if (!m.known) Text(str(R.string.s_20bb8ad1), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (m.localKind == MatchKind.NAME || m.catalogKind == MatchKind.NAME) {
                Text(
                    str(R.string.s_11c9b3c1),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (canEarn) {
                Text(
                    str(R.string.s_dc75fb61),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                onConnect?.let { Button(onClick = it) { Text(str(R.string.s_666bb3ee)) } }
                onOpenLocal?.let { OutlinedButton(onClick = it) { Text(str(R.string.s_e946df6c)) } }
                onOpenCatalog?.let { if (onOpenLocal == null) FilledTonalButton(onClick = it) { Text(if (canEarn) str(R.string.s_340be1dc) else str(R.string.s_8a1e5fec)) } }
                onAdd?.let { if (onOpenCatalog == null) OutlinedButton(onClick = it) { Text(str(R.string.s_5eba283b)) } }
            }
        }
    }
}

