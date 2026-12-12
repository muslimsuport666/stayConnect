package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.ContactLink
import java.io.File
import java.util.UUID

/**
 * Простой режим: всё нужное обычному пользователю на одном экране — поиск сетей вокруг,
 * добавление новой сети, профиль и покупка обычного доступа (подписки). Остальное — в полном режиме.
 */
@Composable
fun SimpleScreen(
    vm: MainViewModel,
    onNearby: () -> Unit,
    onMyNetworks: () -> Unit,
    onManual: () -> Unit,
    onImported: () -> Unit,
    onOpenNetwork: (Long) -> Unit,
    onAdmin: () -> Unit,
    onFullMode: () -> Unit,
    onLogs: () -> Unit = {},
) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val networkCount by vm.networkCount.collectAsStateWithLifecycle()
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    var addMenu by remember { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf(Graph.settings.displayName) }
    var persistentNode by remember { mutableStateOf(Graph.settings.nodePersistent) }

    val afterPhoto: (List<Long>) -> Unit = { ids -> if (ids.size == 1) onOpenNetwork(ids.first()) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { if (vm.handleScanned(it)) onImported() } }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri?.let(Uri::parse)
        if (ok && uri != null) vm.analyzePhoto(uri, afterPhoto)
    }
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.analyzePhoto(uri, afterPhoto)
        }
    }
    val qrImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.importQrImage(uri) { onImported() }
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

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("stayConnect", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)

            BigButton(Icons.Default.WifiFind, str(R.string.s_1c01d521), str(R.string.s_eb7060c7), onNearby)

            Box {
                BigButton(Icons.Default.Add, str(R.string.s_d362c8a5), str(R.string.s_8c7abec8)) { addMenu = true }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text(str(R.string.s_32151aae)) }, leadingIcon = { Icon(Icons.Default.CameraAlt, null) },
                        onClick = { addMenu = false; takePhoto() })
                    DropdownMenuItem(text = { Text(str(R.string.s_fb89766b)) }, leadingIcon = { Icon(Icons.Default.Image, null) },
                        onClick = { addMenu = false; pickLauncher.launch(arrayOf("image/*")) })
                    DropdownMenuItem(text = { Text(str(R.string.s_1bab14ca)) }, leadingIcon = { Icon(Icons.Default.QrCodeScanner, null) },
                        onClick = { addMenu = false; scanLauncher.launch(scanOptions(str(R.string.s_d2e82618))) })
                    DropdownMenuItem(text = { Text(str(R.string.s_d5036c64)) }, leadingIcon = { Icon(Icons.Default.Screenshot, null) },
                        onClick = { addMenu = false; qrImageLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                    DropdownMenuItem(text = { Text(str(R.string.s_887d8b6f)) }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { addMenu = false; onManual() })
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
                        onClick = { addMenu = false; csvLauncher.launch(csvMimeTypes) },
                    )
                }
            }

            OutlinedButton(onClick = onMyNetworks, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.List, null)
                Text(str(R.string.s_42cc3c14, networkCount))
            }

            // --- Профиль ---
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str(R.string.s_a46c3723), style = MaterialTheme.typography.titleMedium)
                    Text(str(R.string.s_14aad6c1, ledger?.balance(vm.meHex) ?: 0), style = MaterialTheme.typography.bodyLarge)
                    OutlinedTextField(name, { name = it }, label = { Text(str(R.string.s_47932ebd)) }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { vm.saveProfile(name) }) { Text(str(R.string.s_74ea58b6)) }
                        TextButton(onClick = {
                            val link = ContactLink.build(Graph.identity, name)
                            context.startActivity(Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), str(R.string.s_5e4a9713)))
                        }) {
                            Icon(Icons.Default.Share, null)
                            Text(str(R.string.s_ab04ab40))
                        }
                    }
                    TextButton(onClick = onLogs) {
                        Icon(Icons.AutoMirrored.Filled.Article, null)
                        Text(str(R.string.logs_open))
                    }
                    if (!vm.deviceRegistered) {
                        Text(str(R.string.s_1644ef3a), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = vm::registerDevice) { Text(str(R.string.s_2f5c549a)) }
                    }
                    P2PNodeOption(
                        vm,
                        persistentNode,
                        onEnabledChange = { persistentNode = it },
                        required = Graph.settings.notaryEnabled,
                    )
                }
            }

            // --- Подписка (обычный доступ) ---
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FullAccessSection(vm)
                }
            }

            if (vm.isAdmin || vm.isReader) OutlinedButton(onClick = onAdmin, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.AdminPanelSettings, null)
                Text(if (vm.isAdmin) str(R.string.s_86ef5173) else str(R.string.s_2b855429))
            }
            HorizontalDivider()
            LanguageRow(vm)
            TextButton(onClick = onFullMode, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(str(R.string.s_a5a0a45c))
            }
        }
    }
}

@Composable
private fun BigButton(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(88.dp),
        shape = MaterialTheme.shapes.large,
        contentPadding = ButtonDefaults.ContentPadding,
    ) {
        Icon(icon, null, Modifier.size(32.dp))
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}
