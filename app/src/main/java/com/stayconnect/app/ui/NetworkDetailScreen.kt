package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.crypto.fingerprint
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.wifi.QrImage
import com.stayconnect.app.wifi.WifiQr
import com.stayconnect.app.wifi.WifiTools
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkDetailScreen(
    vm: MainViewModel,
    id: Long,
    onBack: () -> Unit,
    onEdit: (Long) -> Unit,
    onAccess: (Long) -> Unit,
) {
    val flow = remember(id) { vm.observe(id) }
    val network by flow.collectAsStateWithLifecycle(initialValue = null)
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    VmEffects(vm, snackbar)

    val n = network
    val mine = n != null && n.owner == vm.me
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(n?.ssid.orEmpty(), maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) }
                },
                actions = {
                    if (n != null && mine) {
                        IconButton(onClick = { onEdit(n.id) }) { Icon(Icons.Default.Edit, str(R.string.s_47e2436e)) }
                        IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Default.Delete, str(R.string.s_ed2bbfbc)) }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (n == null) return@Scaffold
        val qrContent = WifiQr.build(n.ssid, n.password, n.security, n.hidden)
        val bitmap = remember(qrContent) { QrImage.render(qrContent) }
        val ownerName = when {
            mine -> str(R.string.s_095be3df)
            else -> contacts.firstOrNull { it.signKey == n.owner }?.name ?: str(R.string.s_f944f70f, fingerprint(n.owner))
        }

        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = str(R.string.s_331b3711, n.ssid),
                filterQuality = FilterQuality.None,
                modifier = Modifier.size(260.dp).clip(RoundedCornerShape(16.dp)).background(Color.White),
            )
            Text(
                str(R.string.s_da058b2c),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 360.dp),
            )

            OutlinedCard(Modifier.fillMaxWidth()) {
                InfoRow(str(R.string.s_547743e8), n.ssid) {
                    IconButton(onClick = { clipboard.setText(AnnotatedString(n.ssid)) }) {
                        Icon(Icons.Default.ContentCopy, str(R.string.s_d010ee4f))
                    }
                }
                if (n.security != WifiSecurity.OPEN) {
                    HorizontalDivider()
                    InfoRow(str(R.string.s_5ebe553e), if (showPassword) n.password else "•".repeat(n.password.length.coerceIn(1, 12))) {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                if (showPassword) str(R.string.s_dc3edf40) else str(R.string.s_c6c672db),
                            )
                        }
                        IconButton(onClick = {
                            clipboard.setText(AnnotatedString(n.password))
                            Toast.makeText(context, str(R.string.s_d36ebe8e), Toast.LENGTH_SHORT).show()
                        }) { Icon(Icons.Default.ContentCopy, str(R.string.s_4c6e6ae5)) }
                    }
                }
                HorizontalDivider()
                InfoRow(str(R.string.s_600d9ef6), n.security.label + if (n.hidden) str(R.string.s_683ac672) else "")
                if (n.bssid.isNotBlank()) {
                    HorizontalDivider()
                    InfoRow("BSSID", n.bssid)
                }
                if (n.note.isNotBlank()) {
                    HorizontalDivider()
                    InfoRow(str(R.string.s_866d9377), n.note)
                }
            }

            OutlinedCard(Modifier.fillMaxWidth()) {
                InfoRow(str(R.string.s_e093c1e6), ownerName) {
                    if (!mine) Icon(
                        Icons.Default.Verified, str(R.string.s_9150892d),
                        tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 12.dp),
                    )
                }
                HorizontalDivider()
                val sourceText = buildString {
                    append(str(R.string.s_e8c00373)).append(n.source.label)
                    n.photoTakenAt?.let { append(str(R.string.s_6643114a)).append(formatDate(it)) }
                    if (n.camera.isNotBlank()) append(", ").append(n.camera)
                }
                InfoRow(str(R.string.s_7a112053), sourceText) {
                    val photo = n.photoUri
                    if (photo != null) IconButton(onClick = {
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(photo), "image/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(view) }
                    }) { Icon(Icons.Default.Image, str(R.string.s_ed38ca61)) }
                }
                HorizontalDivider()
                if (n.hasLocation) {
                    InfoRow(
                        str(R.string.s_a06a3f15, n.locationSource?.label ?: "?"),
                        "%.5f, %.5f".format(Locale.US, n.lat, n.lon),
                    ) {
                        IconButton(onClick = {
                            val geo = Uri.parse("geo:${n.lat},${n.lon}?q=${n.lat},${n.lon}(${Uri.encode(n.ssid)})")
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, geo)) }
                        }) { Icon(Icons.Default.Map, str(R.string.s_8eb31e99)) }
                    }
                } else {
                    InfoRow(str(R.string.s_67d861b4), str(R.string.s_6bb67bb1)) {
                        if (mine) TextButton(onClick = { vm.locate(n) }) {
                            Icon(Icons.Default.TravelExplore, null)
                            Spacer(Modifier.size(4.dp))
                            Text("WiGLE")
                        }
                    }
                }
            }

            Button(
                onClick = { WifiTools.connect(context, n)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() } },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Wifi, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.s_fa5286ad))
            }
            if (mine) PublishCard(vm, n)
            if (!mine) BrokenPasswordCard(vm, n)
            if (mine) FilledTonalButton(onClick = { onAccess(n.id) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Group, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.s_80e5db1f))
            }
            OutlinedButton(onClick = { QrImage.share(context, bitmap, "Wi-Fi: ${n.ssid}") }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Share, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.s_afd376e8))
            }
            OutlinedButton(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, WifiTools.shareText(n))
                    context.startActivity(Intent.createChooser(send, str(R.string.s_58e805f4)))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.s_fc7b14fe))
            }
        }

        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(str(R.string.s_864762d7)) },
                text = { Text(str(R.string.s_f4d079d6, n.ssid)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        vm.delete(n)
                        onBack()
                    }) { Text(str(R.string.s_ed2bbfbc)) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(str(R.string.s_987b33c6)) } },
            )
        }
    }
}

private fun formatDate(ms: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))

@Composable
private fun PublishCard(vm: MainViewModel, n: com.stayconnect.app.data.WifiNetwork) {
    val flow = remember(n.uuid) { vm.observePublished(n.uuid) }
    val published by flow.collectAsStateWithLifecycle(initialValue = null)
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val recordId = remember(n.uuid) { com.stayconnect.app.p2p.uuidBytes(n.uuid).let { b -> b.joinToString("") { "%02x".format(it) } } }
    val maxPrice = vm.notaryInfo?.maxPrice?.toInt() ?: 20
    var price by rememberSaveable { mutableStateOf((published?.price ?: 1).toString()) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(str(R.string.s_9379feb4), style = MaterialTheme.typography.titleSmall)
            val p = published
            val status = when {
                p == null -> str(R.string.s_b806f753)
                else -> str(R.string.s_a1435963) + (ledger?.state(recordId)?.label ?: str(R.string.s_195f4784)) +
                    if (n.updatedAt > p.sourceUpdatedAt) str(R.string.s_75dd8589) else ""
            }
            Text(status, style = MaterialTheme.typography.bodyMedium)
            Text(
                str(R.string.s_efa80575) +
                    str(R.string.s_0c870b56),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(str(R.string.price_fixed), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { vm.publish(n, networkPrice()) }) {
                    Text(if (p == null) str(R.string.s_fd47eb2e) else str(R.string.s_dbe5444a))
                }
            }
        }
    }
}

/** Чужая сеть из каталога: пароль не подходит — пожаловаться и (если знаете рабочий) заменить его своей записью. */
@Composable
private fun BrokenPasswordCard(vm: MainViewModel, n: com.stayconnect.app.data.WifiNetwork) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val rid = remember(n.uuid) { com.stayconnect.app.p2p.uuidBytes(n.uuid).joinToString("") { "%02x".format(it) } }
    val m = ledger?.market?.get(rid) ?: return // не из каталога (например, выдана контактом)
    var open by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(str(R.string.s_89990614, m.state.label) + if (m.reports.isNotEmpty()) str(R.string.s_7c05f7f1, m.reports.size) else "",
                style = MaterialTheme.typography.bodyMedium)
            if (!open) OutlinedButton(onClick = { open = true }) { Text(str(R.string.s_64b1645e)) }
            else {
                Text(
                    str(R.string.s_2b4e72c6) +
                        str(R.string.s_742293de) +
                        str(R.string.s_736a357e),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(newPassword, { newPassword = it }, singleLine = true, label = { Text(str(R.string.s_a8c027b8)) },
                    modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.fixPassword(n, newPassword.trim()) {}; open = false }) {
                        Text(if (newPassword.isBlank()) str(R.string.s_74d82080) else str(R.string.s_595c50c3))
                    }
                    TextButton(onClick = { open = false }) { Text(str(R.string.s_987b33c6)) }
                }
            }
        }
    }
}

/** Цена записи по умолчанию (с согласием на отправку данных). */
const val FIXED_PRICE = 10

/**
 * Цена публикуемой сети зависит от согласия на обработку и отправку данных:
 * с согласием — 10 баллов, без согласия — 1 балл.
 */
fun networkPrice(): Int = if (com.stayconnect.app.Graph.settings.libraryShare) FIXED_PRICE else 1
