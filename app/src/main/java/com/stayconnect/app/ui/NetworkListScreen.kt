package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.stayconnect.app.data.RecordSource
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkListScreen(
    vm: MainViewModel,
    onOpen: (Long) -> Unit,
    onAdd: () -> Unit,
    onImported: () -> Unit,
    onNearby: () -> Unit = {},
    onBulkPublish: () -> Unit = {},
) {
    val context = LocalContext.current
    val networks by vm.networks.collectAsStateWithLifecycle()
    val networkCount by vm.networkCount.collectAsStateWithLifecycle()
    val hasMoreNetworks by vm.hasMoreNetworks.collectAsStateWithLifecycle()
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var query by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }

    val afterPhoto: (List<Long>) -> Unit = { ids -> if (ids.size == 1) onOpen(ids.first()) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { if (vm.handleScanned(it)) onImported() }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri?.let(Uri::parse)
        if (ok && uri != null) vm.analyzePhoto(uri, afterPhoto)
    }
    val qrImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.importQrImage(uri) { onImported() }
    }
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.analyzePhoto(uri, afterPhoto)
        }
    }
    val csvLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importCsv(uri)
    }
    fun takePhoto() {
        val file = File(context.filesDir, "photos/${UUID.randomUUID()}.jpg").apply { parentFile?.mkdirs() }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        cameraUri = uri.toString()
        cameraLauncher.launch(uri)
    }

    VmEffects(vm, snackbar)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("stayConnect") },
                actions = {
                    if (vm.isAdmin) {
                        IconButton(onClick = onBulkPublish) { Icon(Icons.Default.CloudUpload, contentDescription = str(R.string.s_ec3eb6cb)) }
                    }
                    IconButton(onClick = onNearby) { Icon(Icons.Default.WifiFind, contentDescription = str(R.string.s_aaafe51f)) }
                    IconButton(onClick = { scanLauncher.launch(scanOptions(str(R.string.s_b9f46f2f))) }) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = str(R.string.s_1bab14ca))
                    }
                },
            )
        },
        floatingActionButton = {
            Box {
                ExtendedFloatingActionButton(
                    onClick = { menu = true },
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = { Text(str(R.string.s_5eba283b)) },
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(str(R.string.s_32151aae)) },
                        leadingIcon = { Icon(Icons.Default.CameraAlt, null) },
                        onClick = { menu = false; takePhoto() },
                    )
                    DropdownMenuItem(
                        text = { Text(str(R.string.s_fb89766b)) },
                        leadingIcon = { Icon(Icons.Default.Image, null) },
                        onClick = { menu = false; pickLauncher.launch(arrayOf("image/*")) },
                    )
                    DropdownMenuItem(
                        text = { Text(str(R.string.s_1bab14ca)) },
                        leadingIcon = { Icon(Icons.Default.QrCodeScanner, null) },
                        onClick = { menu = false; scanLauncher.launch(scanOptions(str(R.string.s_d2e82618))) },
                    )
                    DropdownMenuItem(
                        text = { Text(str(R.string.s_d5036c64)) },
                        leadingIcon = { Icon(Icons.Default.Screenshot, null) },
                        onClick = {
                            menu = false
                            qrImageLauncher.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(str(R.string.s_887d8b6f)) },
                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { menu = false; onAdd() },
                    )
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(str(R.string.csv_import))
                                Text(
                                    str(R.string.csv_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        leadingIcon = { Icon(Icons.Default.UploadFile, null) },
                        onClick = { menu = false; csvLauncher.launch(csvMimeTypes) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val all = networks ?: return@Scaffold
        if (all.isEmpty() && query.isBlank()) {
            EmptyState(Modifier.padding(padding))
            return@Scaffold
        }
        val names = remember(contacts) { contacts.associate { it.signKey to it.name } }
        // Поиск делает база: список приходит уже отфильтрованным.
        val filtered = all
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 88.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (networkCount > 0) item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it; vm.setNetworkSearch(it) },
                    placeholder = { Text(str(R.string.s_584fd118)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (filtered.isEmpty()) {
                item {
                    Text(
                        str(R.string.networks_no_search_results),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(filtered, key = { it.id }) { network ->
                val ownerName = if (network.owner == vm.me) null else names[network.owner] ?: str(R.string.s_116194c5)
                NetworkCard(network, ownerName, onClick = { onOpen(network.id) })
            }
            if (hasMoreNetworks) {
                item {
                    OutlinedButton(
                        onClick = vm::loadMoreNetworks,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(str(R.string.networks_load_more, MainViewModel.PAGE))
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkCard(network: WifiNetwork, ownerName: String?, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            leadingContent = {
                Icon(
                    when {
                        ownerName != null -> Icons.Default.Person
                        network.source == RecordSource.PHOTO -> Icons.Default.Image
                        else -> Icons.Default.Wifi
                    },
                    contentDescription = null,
                )
            },
            headlineContent = { Text(network.ssid, style = MaterialTheme.typography.titleMedium) },
            supportingContent = {
                val details = listOfNotNull(
                    ownerName?.let { str(R.string.s_2bb71fc6, it) },
                    network.security.label,
                    str(R.string.s_619956c9).takeIf { network.hidden },
                    network.note.takeIf { it.isNotBlank() },
                )
                Text(details.joinToString(" · "), maxLines = 2)
            },
            trailingContent = {
                if (network.hasLocation) {
                    Icon(Icons.Default.Place, contentDescription = str(R.string.s_91abcb2e), tint = MaterialTheme.colorScheme.primary)
                } else {
                    Icon(
                        if (network.security == WifiSecurity.OPEN) Icons.Default.LockOpen else Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                    )
                }
            },
        )
    }
}

@Composable
private fun EmptyState(modifier: Modifier) {
    Box(modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Wifi, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(16.dp))
            Text(str(R.string.s_d3d9edee), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                str(R.string.s_8956c402) +
                    str(R.string.s_e9652504),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
