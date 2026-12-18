package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Map
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.crypto.fingerprint
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.p2p.MarketState
import com.stayconnect.app.p2p.hexToBytes
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CatalogDetailScreen(vm: MainViewModel, id: String, onBack: () -> Unit, onOpenNetwork: (Long) -> Unit) {
    val context = LocalContext.current
    val flow = remember(id) { vm.observeCatalogEntry(id) }
    val entry by flow.collectAsStateWithLifecycle(initialValue = null)
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val localFlow = remember(id) { vm.observeLocalNetwork(id) }
    val local by localFlow.collectAsStateWithLifecycle(initialValue = null)

    VmEffects(vm, snackbar)

    LaunchedEffect(id, entry?.id) {
        if (entry != null && ledger?.state(id) == null) vm.refreshCatalogLedger()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(entry?.ssid.orEmpty()) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val e = entry ?: return@Scaffold
        val me = vm.meHex
        val mine = e.owner == me
        val market = ledger?.market?.get(e.id)
        val state = ledger?.state(e.id)
        val purchaseSeq = ledger?.purchases?.get(e.id to me)
        val info = vm.notaryInfo
        val purchase = purchaseSeq?.let { seq -> ledger?.history?.firstOrNull { it.seq == seq } }
        val canRefund = purchase != null && purchaseSeq !in ledger!!.refunded &&
            System.currentTimeMillis() - purchase.ts < (info?.refundWindowMs ?: 0)
        val ownerB64 = B64.enc(e.owner.hexToBytes())
        val ownerName = when {
            mine -> str(R.string.s_095be3df)
            else -> contacts.firstOrNull { it.signKey == ownerB64 }?.name ?: str(R.string.s_f944f70f, fingerprint(ownerB64))
        }

        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                InfoRow(str(R.string.s_547743e8), e.ssid)
                HorizontalDivider()
                InfoRow(str(R.string.s_600d9ef6), WifiSecurity.entries.getOrNull(e.security)?.label ?: "?")
                if (e.bssid.isNotBlank()) { HorizontalDivider(); InfoRow("BSSID", e.bssid) }
                HorizontalDivider()
                InfoRow(str(R.string.s_83841888), ownerName)
                HorizontalDivider()
                InfoRow(str(R.string.s_7203f7a4), state?.label ?: str(R.string.s_11994352))
                HorizontalDivider()
                InfoRow(str(R.string.s_682fa8db), str(R.string.s_993a85ac, e.price))
                if (e.lat != null && e.lon != null) {
                    HorizontalDivider()
                    InfoRow(str(R.string.s_67d861b4), "%.5f, %.5f".format(Locale.US, e.lat, e.lon)) {
                        IconButton(onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${e.lat},${e.lon}?q=${e.lat},${e.lon}(${Uri.encode(e.ssid)})"))) }
                        }) { Icon(Icons.Default.Map, str(R.string.s_8eb31e99)) }
                    }
                }
            }
            if (state == null) {
                OutlinedButton(onClick = vm::refreshCatalogLedger, modifier = Modifier.fillMaxWidth()) {
                    Text(str(R.string.catalog_refresh_ledger))
                }
            }
            Text(
                str(R.string.s_14aad6c1, ledger?.balance(me) ?: 0),
                style = MaterialTheme.typography.titleSmall,
            )

            local?.let { n ->
                Button(onClick = { onOpenNetwork(n.id) }, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_22f6d992)) }
            }
            if (vm.isMember && !mine && local == null && state != MarketState.FAILED && state != MarketState.STALE) {
                Button(onClick = { vm.getPassword(e.id, onOpenNetwork) }, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_130594b9)) }
            }
            if (!vm.isMember && !mine && local == null) {
                Text(str(R.string.s_d6e0a4db), style = MaterialTheme.typography.bodyMedium)
                Button(
                    enabled = (ledger?.balance(vm.meHex) ?: 0) >= 100, onClick = vm::buyFullCatalog, modifier = Modifier.fillMaxWidth(),
                ) { Text(str(R.string.s_f25eb938)) }
            } else when {
                mine -> Text(str(R.string.s_75ae1ddd), color = MaterialTheme.colorScheme.onSurfaceVariant)
                state == MarketState.UNVERIFIED -> {
                    Text(
                        str(R.string.s_fa00ed0a) +
                            str(R.string.s_e9f88522, info?.confirmReward ?: "?", info?.publishReward ?: "?"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FilledTonalButton(onClick = { vm.verify(e.id) }, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_585f3139)) }
                }
                state == MarketState.TICKETED && market?.ticketHolder == me ->
                    FilledTonalButton(onClick = { vm.verify(e.id) }, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_ade0f1e7)) }
                state == MarketState.TICKETED -> Text(str(R.string.s_f450b2e6))
                state == MarketState.CONFIRMED && purchaseSeq == null && local == null ->
                    Button(onClick = { vm.buy(e.id, onOpenNetwork) }, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_043624e7, e.price)) }
                state == MarketState.FAILED -> Text(str(R.string.s_8496c335))
                state == MarketState.STALE -> Text(str(R.string.s_f25ef018))
            }
            if (canRefund) {
                OutlinedButton(onClick = { vm.reportBroken(e.id) }, modifier = Modifier.fillMaxWidth()) {
                    Text(str(R.string.s_e5e6c633))
                }
            }
        }
    }

    vm.pendingFailedCheck?.let { (recordId, seq) ->
        AlertDialog(
            onDismissRequest = { vm.pendingFailedCheck = null },
            title = { Text(str(R.string.s_1fe0059c)) },
            text = { Text(str(R.string.s_b7286196)) },
            confirmButton = { TextButton(onClick = { vm.reportCheckFailed(recordId, seq) }) { Text(str(R.string.s_65a69a51)) } },
            dismissButton = { TextButton(onClick = { vm.pendingFailedCheck = null }) { Text(str(R.string.s_978ccafc)) } },
        )
    }
}
