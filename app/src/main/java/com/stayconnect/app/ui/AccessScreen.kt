package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.fingerprint
import com.stayconnect.app.net.GrantInfo
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccessScreen(vm: MainViewModel, id: Long, onBack: () -> Unit) {
    val flow = remember(id) { vm.observe(id) }
    val network by flow.collectAsStateWithLifecycle(initialValue = null)
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var grants by remember { mutableStateOf<List<GrantInfo>?>(null) }
    var working by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { vm.handleScanned(it) } }

    VmEffects(vm, snackbar)

    LaunchedEffect(network?.uuid, reload) {
        val n = network ?: return@LaunchedEffect
        grants = runCatching { vm.grants(n) }.getOrElse {
            snackbar.showSnackbar(it.message ?: str(R.string.s_7c9f9426))
            emptyList()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.s_12e95d3e, network?.ssid.orEmpty()), maxLines = 1) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val n = network ?: return@Scaffold
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                str(R.string.s_86d6ab16) +
                    str(R.string.s_3deed053),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val current = grants
            if (current == null) {
                CircularProgressIndicator(Modifier.size(32.dp))
                return@Column
            }
            val granted = current.map { it.recipient }.toSet()
            contacts.forEach { c ->
                ListItem(
                    leadingContent = { Icon(Icons.Default.Person, null) },
                    headlineContent = { Text(c.name) },
                    supportingContent = { Text(fingerprint(c.signKey)) },
                    trailingContent = {
                        if (working == c.signKey) CircularProgressIndicator(Modifier.size(24.dp))
                        else Switch(
                            checked = c.signKey in granted,
                            onCheckedChange = { on ->
                                working = c.signKey
                                scope.launch {
                                    runCatching { if (on) vm.grant(n, c) else vm.revoke(n, c.signKey) }
                                        .onFailure { snackbar.showSnackbar(it.message ?: str(R.string.s_c6fd3c6a)) }
                                    working = null
                                    reload++
                                }
                            },
                        )
                    },
                )
            }
            // Доступ, выданный ключам, которых уже нет в контактах.
            current.filter { g -> contacts.none { it.signKey == g.recipient } }.forEach { g ->
                ListItem(
                    leadingContent = { Icon(Icons.Default.Person, null) },
                    headlineContent = { Text(g.name.ifBlank { str(R.string.s_be5a5db6) }) },
                    supportingContent = { Text(fingerprint(g.recipient)) },
                    trailingContent = {
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { vm.revoke(n, g.recipient) }.onFailure { snackbar.showSnackbar(it.message ?: str(R.string.s_c6fd3c6a)) }
                                reload++
                            }
                        }) { Text(str(R.string.s_7e645147)) }
                    },
                )
            }
            if (contacts.isEmpty()) Text(str(R.string.s_256f50ef))
            FilledTonalButton(onClick = { scanLauncher.launch(scanOptions(str(R.string.s_52d12024))) }) {
                Icon(Icons.Default.QrCodeScanner, null)
                Text(str(R.string.s_6c800521))
            }
            Text(
                str(R.string.s_21caf10b),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
