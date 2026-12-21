package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import com.stayconnect.app.p2p.toHex
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.ContactLink
import com.stayconnect.app.crypto.fingerprint
import com.stayconnect.app.data.Contact
import com.stayconnect.app.wifi.QrImage
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfileScreen(vm: MainViewModel, onAdmin: () -> Unit = {}, onLogs: () -> Unit = {}, onDbStatus: () -> Unit = {}) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val settings = Graph.settings
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val contacts by vm.contacts.collectAsStateWithLifecycle()

    var name by rememberSaveable { mutableStateOf(settings.displayName) }
    var wigleName by rememberSaveable { mutableStateOf(settings.wigleName) }
    var wigleToken by rememberSaveable { mutableStateOf(settings.wigleToken) }
    var prefilter by remember { mutableStateOf(settings.ocrPrefilter) }
    var confirmUpload by remember { mutableStateOf<Int?>(null) }
    var deleteContact by remember { mutableStateOf<Contact?>(null) }

    val link = remember(name) { ContactLink.build(Graph.identity, name) }
    val qr = remember(link) { QrImage.render(link, 512) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { vm.handleScanned(it) } }

    VmEffects(vm, snackbar)

    Scaffold(
        topBar = { TopAppBar(title = { Text(str(R.string.s_a46c3723)) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (vm.isAdmin || vm.isReader) Button(onClick = onAdmin, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.AdminPanelSettings, null)
                Spacer(Modifier.size(8.dp))
                Text(if (vm.isAdmin) str(R.string.s_c8b1fe53) else str(R.string.s_5dd61b1a))
            }
            LanguageRow(vm)
            OutlinedButton(onClick = { vm.changeSimpleMode(true) }, modifier = Modifier.fillMaxWidth()) {
                Text(str(R.string.s_9645bc85))
            }
            OutlinedButton(onClick = onLogs, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.AutoMirrored.Filled.Article, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.logs_open))
            }
            // Ход добавления и синхронизации, состояние базы и её уборка.
            OutlinedButton(onClick = onDbStatus, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Dns, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.dbstate_open))
            }
            // Фоновая работа: как часто обновлять, как часто мерить сигнал, экономный режим.
            var bgInterval by remember { mutableStateOf(settings.backgroundIntervalMin) }
            var signalInterval by remember { mutableStateOf(settings.signalIntervalSec) }
            var saver by remember { mutableStateOf(settings.batterySaver) }
            SectionTitle(str(R.string.bg_title))
            Text(
                str(R.string.bg_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(str(R.string.bg_interval), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 30, 60).forEach { m ->
                    FilterChip(
                        selected = bgInterval == m,
                        onClick = { bgInterval = m; vm.setBackgroundInterval(m) },
                        label = { Text(str(R.string.bg_minutes, m)) },
                    )
                }
            }
            Text(str(R.string.bg_signal), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 60, 120, 300).forEach { s ->
                    FilterChip(
                        selected = signalInterval == s,
                        onClick = { signalInterval = s; vm.setSignalInterval(s) },
                        label = { Text(str(R.string.bg_seconds, s)) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = saver, onCheckedChange = { saver = it; vm.setBatterySaver(it) })
                Text(str(R.string.bg_saver), style = MaterialTheme.typography.bodyMedium)
            }
            if (vm.canCreateGroup) {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(str(R.string.s_3dd6ed62), style = MaterialTheme.typography.titleSmall)
                        Text(
                            str(R.string.s_f41d6d04) +
                                str(R.string.s_fbaec479) +
                                str(R.string.s_bfd18ebc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = vm::createAdminGroup) { Text(str(R.string.s_035c2acd)) }
                    }
                }
            }
            SectionTitle(str(R.string.s_04037c1e))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(
                    qr.asImageBitmap(), str(R.string.s_5a353aca), filterQuality = FilterQuality.None,
                    modifier = Modifier.size(140.dp).clip(RoundedCornerShape(12.dp)).background(Color.White),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(str(R.string.s_45b348bb),
                        style = MaterialTheme.typography.bodySmall)
                    Text(str(R.string.s_80af404f, fingerprint(Graph.identity.id)), style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                        context.startActivity(Intent.createChooser(send, str(R.string.s_5e4a9713)))
                    }) {
                        Icon(Icons.Default.Share, null)
                        Text(str(R.string.s_cf7c9546))
                    }
                }
            }
            Text(str(R.string.public_key_title), style = MaterialTheme.typography.labelMedium)
            SelectionContainer {
                Text(vm.meHex, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(vm.meHex))
                scope.launch { snackbar.showSnackbar(str(R.string.public_key_copied)) }
            }) {
                Icon(Icons.Default.ContentCopy, null)
                Spacer(Modifier.size(8.dp))
                Text(str(R.string.public_key_copy))
            }
            OutlinedTextField(name, { name = it }, label = { Text(str(R.string.s_47932ebd)) }, singleLine = true, modifier = Modifier.fillMaxWidth())

            HorizontalDivider()
            Text(
                str(R.string.s_c6a136f2) +
                    str(R.string.s_131d7329),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(vm.syncStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.saveProfile(name) }) { Text(str(R.string.s_a26eb732)) }
                OutlinedButton(onClick = vm::syncNow) {
                    Icon(Icons.Default.Sync, null)
                    Text(str(R.string.s_41bf77a1))
                }
            }

            HorizontalDivider()
            ServersSection(vm)

            HorizontalDivider()
            WalletAndNode(vm)

            HorizontalDivider()
            FullAccessSection(vm)

            HorizontalDivider()
            SectionTitle(str(R.string.s_75768c49))
            if (contacts.isEmpty()) Text(str(R.string.s_7c079198), style = MaterialTheme.typography.bodyMedium)
            contacts.forEach { c ->
                ListItem(
                    leadingContent = { Icon(Icons.Default.Person, null) },
                    headlineContent = { Text(c.name) },
                    supportingContent = { Text(fingerprint(c.signKey)) },
                    trailingContent = { IconButton(onClick = { deleteContact = c }) { Icon(Icons.Default.Delete, str(R.string.s_065dc99c)) } },
                )
            }
            FilledTonalButton(onClick = { scanLauncher.launch(scanOptions(str(R.string.s_52d12024))) }) {
                Icon(Icons.Default.QrCodeScanner, null)
                Text(str(R.string.s_6c800521))
            }

            HorizontalDivider()
            SectionTitle("WiGLE")
            Text(
                str(R.string.s_08dcf653) +
                    str(R.string.s_d833215a),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(wigleName, { wigleName = it }, label = { Text("API Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                wigleToken, { wigleToken = it }, label = { Text("API Token") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    settings.wigleName = wigleName
                    settings.wigleToken = wigleToken
                    scope.launch { snackbar.showSnackbar(str(R.string.s_3e080d7e)) }
                }) { Text(str(R.string.s_74ea58b6)) }
                OutlinedButton(enabled = settings.wigleConfigured, onClick = {
                    scope.launch { confirmUpload = vm.wigleUploadCount() }
                }) { Text(str(R.string.s_5f59b139)) }
            }

            HorizontalDivider()
            OcrSection(vm)
        }
    }

    confirmUpload?.let { count ->
        AlertDialog(
            onDismissRequest = { confirmUpload = null },
            title = { Text(str(R.string.s_df14b152)) },
            text = {
                Text(
                    if (count == 0) str(R.string.s_9ec1cac9)
                    else str(R.string.s_f9343037, count)
                )
            },
            confirmButton = {
                if (count > 0) TextButton(onClick = { confirmUpload = null; vm.uploadToWigle() }) { Text(str(R.string.s_23641d8e)) }
            },
            dismissButton = { TextButton(onClick = { confirmUpload = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
    deleteContact?.let { c ->
        AlertDialog(
            onDismissRequest = { deleteContact = null },
            title = { Text(str(R.string.s_74c24c32, c.name)) },
            text = { Text(str(R.string.s_a8d76f11)) },
            confirmButton = { TextButton(onClick = { vm.deleteContact(c); deleteContact = null }) { Text(str(R.string.s_ed2bbfbc)) } },
            dismissButton = { TextButton(onClick = { deleteContact = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
}

@Composable
private fun WalletAndNode(vm: MainViewModel) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val me = vm.meHex
    var persistent by remember { mutableStateOf(Graph.settings.nodePersistent) }
    var notary by remember { mutableStateOf(Graph.settings.notaryEnabled) }

    SectionTitle(str(R.string.s_21ba111c))
    if (!vm.deviceRegistered) {
        Text(
            str(R.string.s_72986e48) +
                str(R.string.s_e07da849),
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = vm::registerDevice) { Text(str(R.string.s_2f5c549a)) }
    } else {
        Text(str(R.string.s_14aad6c1, ledger?.balance(me) ?: 0), style = MaterialTheme.typography.titleMedium)
        val history = ledger?.history.orEmpty().asReversed().asSequence()
            .flatMap { e -> e.transfers.asSequence().map { e to it } }
            .filter { (_, t) -> t.to.toHexString() == me || t.from.toHexString() == me }
            .take(15).toList()
        history.forEach { (e, t) ->
            val plus = t.to.toHexString() == me
            val what = when (e.type) {
                com.stayconnect.app.p2p.TxType.REGISTER -> str(R.string.s_a993ac5f)
                com.stayconnect.app.p2p.TxType.CONFIRM -> if (e.actor.toHexString() == me) str(R.string.s_dd89a488) else str(R.string.s_e67fa28d)
                com.stayconnect.app.p2p.TxType.PURCHASE -> if (plus) str(R.string.s_5ff16d7c) else str(R.string.s_d2f02769)
                com.stayconnect.app.p2p.TxType.REFUND -> if (plus) str(R.string.s_a6fd21c0) else str(R.string.s_0badc6b6)
                com.stayconnect.app.p2p.TxType.ADMIN -> str(R.string.s_7c31fc85)
                com.stayconnect.app.p2p.TxType.GRANT -> str(R.string.s_43811e72) +
                    (runCatching { com.stayconnect.app.p2p.TxBody.parseGrant(e.body).memo }.getOrNull()?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                else -> str(R.string.s_9bb03087)
            }
            Text("${if (plus) "+" else "−"}${t.amount}  $what  · №${e.seq}", style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = vm::refreshLedger) { Text(str(R.string.s_c7bd0180)) }
    }

    HorizontalDivider()
    SectionTitle(str(R.string.s_c8d025f9))
    P2PNodeOption(
        vm,
        persistent,
        onEnabledChange = { persistent = it },
        required = notary,
    )
    YggSettingsSection()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(str(R.string.notary_title))
            Text(
                str(R.string.notary_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = notary,
            enabled = false,
            onCheckedChange = {
                notary = it
                if (it) {
                    persistent = true
                    vm.setNodePersistent(true)
                }
                vm.setNotary(it)
            },
        )
    }
    val elect by vm.election.collectAsStateWithLifecycle()
    if (notary) {
        val who = when {
            elect.notary == null -> str(R.string.elect_none)
            elect.iAm -> str(R.string.elect_me)
            else -> elect.notary!!.take(12)
        }
        Text(
            str(R.string.elect_status, elect.term, who, elect.live),
            style = MaterialTheme.typography.bodySmall,
            color = if (elect.iAm) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    OcrServeSection(persistent || notary)
    OutlinedButton(onClick = vm::crawlNow) { Text(str(R.string.s_a3382941)) }
}

private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

/** Обычный доступ (полный каталог с паролями): купить себе или другому участнику за 100 баллов. */
@Composable
fun FullAccessSection(vm: MainViewModel) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val snap by Graph.dist.snapshot.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    val me = vm.meHex
    val balance = ledger?.balance(me) ?: 0
    val members = snap?.state?.members.orEmpty()
    val names = remember(contacts) {
        contacts.mapNotNull { c -> runCatching { com.stayconnect.app.crypto.B64.dec(c.signKey).toHex() to c.name }.getOrNull() }.toMap()
    }
    fun short(k: String) = k.take(8) + "…" + k.takeLast(4)

    SectionTitle(str(R.string.s_1461b556))
    Text(
        (if (vm.isMember) str(R.string.s_17d7ab8a)
        else str(R.string.s_bd9dfa41)) +
            str(R.string.s_43190e77),
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!vm.isMember) Button(enabled = balance >= 100, onClick = vm::buyFullCatalog) { Text(str(R.string.s_dd8b58ab)) }
        OutlinedButton(enabled = balance >= 100, onClick = { picking = true }) { Text(str(R.string.s_a4fc065a)) }
    }
    if (balance < 100) Text(str(R.string.s_8c1dc8f8, balance), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)

    if (picking) {
        var filter by remember { mutableStateOf("") }
        val candidates = remember(ledger, members, filter, names) {
            val l = ledger ?: return@remember emptyList()
            val q = filter.trim().lowercase()
            (l.devices.keys + l.balances.keys).distinct()
                .filter { it != me && it !in l.disabled && it in l.devices && it !in members }
                .filter { q.isEmpty() || it.startsWith(q) || (names[it] ?: "").lowercase().contains(q) }
        }
        val pasted = filter.trim().let { t ->
            if (t.length == 64 && t.all { it in "0123456789abcdefABCDEF" }) t.lowercase()
            else runCatching { com.stayconnect.app.crypto.B64.dec(t).takeIf { it.size == 32 }?.toHex() }.getOrNull()
        }?.takeIf { it != me && it !in members }
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(str(R.string.s_1ff02de3)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(filter, { filter = it }, singleLine = true, label = { Text(str(R.string.s_2be0d174)) })
                    if (pasted != null) TextButton(onClick = { confirm = pasted to (names[pasted] ?: ""); picking = false }) {
                        Text(str(R.string.s_b420c939, short(pasted)))
                    }
                    if (candidates.isEmpty()) Text(str(R.string.s_ab780d31), style = MaterialTheme.typography.bodySmall)
                    candidates.take(30).forEach { k ->
                        TextButton(onClick = { confirm = k to (names[k] ?: ""); picking = false }) {
                            Text(names[k]?.let { "$it · ${short(k)}" } ?: short(k))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { picking = false }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
    confirm?.let { (k, name) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(str(R.string.s_bdcd448b)) },
            text = { Text(str(R.string.s_0e5729e9, name.ifBlank { str(R.string.s_cffbfd55) }, short(k))) },
            confirmButton = { TextButton(onClick = { vm.buyAccessFor(k); confirm = null }) { Text(str(R.string.s_27e77c53)) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
}

/** Язык интерфейса: как в системе (по умолчанию), English или Русский. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun LanguageRow(vm: MainViewModel) {
    val activity = LocalContext.current as? android.app.Activity
    val current = Graph.settings.language
    Text(str(R.string.lang_title), style = MaterialTheme.typography.titleSmall)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("" to R.string.lang_system, "en" to R.string.lang_en, "ru" to R.string.lang_ru).forEach { (tag, label) ->
            androidx.compose.material3.FilterChip(
                selected = current == tag,
                onClick = { if (current != tag) vm.changeLanguage(tag, activity) },
                label = { Text(str(label)) },
            )
        }
    }
}

/** Постоянный узел со своим ключом OpenRouter может распознавать фото других участников: 1 балл за снимок. */
@Composable
private fun OcrServeSection(persistent: Boolean) {
    val hasKey = Graph.settings.openRouterKey.isNotBlank() || Graph.settings.ocrBaseUrl.isNotBlank()
    var on by remember { mutableStateOf(Graph.settings.ocrServe) }
    var perUser by remember { mutableStateOf(Graph.settings.ocrServePerUser.toString()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(str(R.string.ocr_serve_title))
            Text(
                str(if (!persistent) R.string.ocr_serve_need_node else if (!hasKey) R.string.ocr_serve_need_key else R.string.ocr_serve_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on && persistent && hasKey, enabled = persistent && hasKey, onCheckedChange = { on = it; Graph.settings.ocrServe = it })
    }
    if (on && persistent && hasKey) OutlinedTextField(
        value = perUser,
        onValueChange = { v ->
            perUser = v.filter(Char::isDigit).take(5)
            perUser.toIntOrNull()?.let { Graph.settings.ocrServePerUser = it }
        },
        singleLine = true, label = { Text(str(R.string.ocr_serve_limit)) }, modifier = Modifier.fillMaxWidth(),
    )
}
