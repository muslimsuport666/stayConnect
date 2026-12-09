package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.p2p.FacetValue
import com.stayconnect.app.p2p.LedgerState
import com.stayconnect.app.p2p.LibHit
import com.stayconnect.app.p2p.LibraryIndex
import com.stayconnect.app.p2p.SearchResult
import com.stayconnect.app.p2p.TxType
import com.stayconnect.app.p2p.toHex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.text.DateFormat
import java.util.Date

/**
 * Меню администратора (и читателя базы знаний). Всё считается на этом телефоне по журналу и объектам сети:
 * главного сервера нет. Действия администратора подписываются общим ключом группы — кто именно их сделал, не видно.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdminScreen(vm: MainViewModel, onBack: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<LibHit?>(null) }
    // Списки администраторов, читателей и доступа обновляются вместе с журналом.
    val snap by Graph.dist.snapshot.collectAsStateWithLifecycle()
    VmEffects(vm, snackbar)

    open?.let { hit ->
        BackHandler { open = null }
        LibEntryScreen(hit, onBack = { open = null })
        return
    }
    val tabs = if (vm.isAdmin) listOf(str(R.string.s_21ba111c), str(R.string.s_dbf2fcc8), str(R.string.s_996abc30), str(R.string.s_5f67bf5f), str(R.string.s_b37fd07c), str(R.string.s_5e3753ce), str(R.string.s_22fbff5e))
    else listOf(str(R.string.s_22fbff5e), str(R.string.s_5e3753ce))
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (vm.isAdmin) str(R.string.s_2b93bb91) else str(R.string.s_22fbff5e)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            val t = tab.coerceIn(0, tabs.size - 1)
            ScrollableTabRow(selectedTabIndex = t, edgePadding = 0.dp) {
                tabs.forEachIndexed { i, name -> Tab(selected = t == i, onClick = { tab = i }, text = { Text(name) }) }
            }
            when (tabs[t]) {
                str(R.string.s_21ba111c) -> GrantTab(vm)
                str(R.string.s_dbf2fcc8) -> {
                    val bought = snap?.state?.boughtMembers.orEmpty()
                    MembersTab(
                        vm, snap?.state?.members?.toList().orEmpty(), vm::memberSet,
                        str(R.string.s_7ee07ea9) +
                            str(R.string.s_98616a5c) +
                            str(R.string.s_96bab22d) + " " + str(R.string.member_bought_note),
                        str(R.string.s_bfc84b49), str(R.string.s_b81d6322), minimum = 0,
                        // Купленный за баллы доступ отобрать нельзя — кнопку «Убрать» не показываем.
                        canRemove = { it !in bought },
                        rowNote = { if (it in bought) str(R.string.member_bought_tag) else null },
                    )
                }
                str(R.string.s_996abc30) -> AdminsTab(vm, (Graph.dist.adminList + (vm.notaryInfo?.admins ?: emptyList())).distinct())
                str(R.string.s_5f67bf5f) -> MembersTab(
                    vm, snap?.keys?.vault?.readers.orEmpty(), vm::readerSet,
                    str(R.string.s_a2febbde) +
                        str(R.string.s_9dfd6e78),
                    str(R.string.s_f7f10a2f), str(R.string.s_4220ab8f), minimum = 0,
                )
                str(R.string.s_b37fd07c) -> NotaryTab(vm)
                str(R.string.s_5e3753ce) -> StatsTab(vm)
                else -> LibraryTab(onOpen = { open = it })
            }
        }
    }
}

private fun parseKey(text: String): String? {
    val t = text.trim()
    if (t.length == 64 && t.all { it in "0123456789abcdefABCDEF" }) return t.lowercase()
    return runCatching { B64.dec(t).takeIf { it.size == 32 }?.toHex() }.getOrNull()
}

private fun shortKey(k: String) = k.take(8) + "…" + k.takeLast(4)

@Composable
private fun rememberNames(vm: MainViewModel): Map<String, String> {
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    return remember(contacts) { contacts.mapNotNull { c -> runCatching { B64.dec(c.signKey).toHex() to c.name }.getOrNull() }.toMap() }
}

/** Подтверждённые участники по журналу (заменённые ключи не показываются). */
private fun participants(l: LedgerState?): List<String> =
    l?.let { (it.devices.keys + it.balances.keys).distinct().filter { k -> k !in it.disabled && k in it.devices } }.orEmpty()

// --- Начисление баллов ---

@Composable
private fun GrantTab(vm: MainViewModel) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("") }
    var target by remember { mutableStateOf<Pair<String, String>?>(null) }
    val names = rememberNames(vm)
    val me = vm.meHex
    val users = remember(ledger, names, filter) {
        val q = filter.trim().lowercase()
        participants(ledger).map { k -> Triple(k, if (k == me) str(R.string.s_01017f4f) else names[k] ?: "", ledger?.balance(k) ?: 0L) }
            .filter { (k, n, _) -> q.isEmpty() || k.startsWith(q) || n.lowercase().contains(q) }
            .sortedByDescending { it.third }
    }
    val pasted = parseKey(filter)

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(
                str(R.string.s_1a504e5c),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = filter, onValueChange = { filter = it }, singleLine = true,
                label = { Text(str(R.string.s_cb180b05)) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            if (pasted != null) TextButton(onClick = { target = pasted to (names[pasted] ?: "") }) { Text(str(R.string.s_8367112b, shortKey(pasted))) }
            Text(str(R.string.s_21b306a5, users.size), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
        }
        items(users, key = { it.first }) { (k, name, bal) ->
            ListItem(
                headlineContent = { Text(name.ifBlank { shortKey(k) }) },
                supportingContent = { Text(shortKey(k), fontFamily = FontFamily.Monospace) },
                trailingContent = { Text("$bal", style = MaterialTheme.typography.titleMedium) },
                modifier = Modifier.clickable { target = k to name },
            )
        }
    }

    target?.let { (key, name) ->
        var amount by remember { mutableStateOf("10") }
        var memo by remember { mutableStateOf("") }
        val value = amount.toLongOrNull()?.takeIf { it in 1..1_000_000 }
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text(str(R.string.s_0d0c3534)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${name.ifBlank { "Участник" }} · ${shortKey(key)}")
                    OutlinedTextField(
                        value = amount, onValueChange = { amount = it.filter(Char::isDigit).take(7) }, singleLine = true,
                        label = { Text(str(R.string.s_45c21d9b)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    OutlinedTextField(value = memo, onValueChange = { memo = it.take(100) }, singleLine = true, label = { Text(str(R.string.s_b5e378e5)) })
                }
            },
            confirmButton = {
                TextButton(enabled = value != null, onClick = { vm.adminGrant(key, value!!, memo); target = null }) { Text(str(R.string.s_da24c13b)) }
            },
            dismissButton = { TextButton(onClick = { target = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
}

// --- Администраторы и читатели ---

@Composable
private fun MembersTab(
    vm: MainViewModel, members: List<String>, onSet: (String, Boolean) -> Unit,
    explain: String, addTitle: String, removeTitle: String, minimum: Int,
    canRemove: (String) -> Boolean = { true }, removeLabel: (String) -> String = { str(R.string.s_1acab364) },
    rowNote: (String) -> String? = { null },
) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val names = rememberNames(vm)
    val me = vm.meHex
    fun label(k: String) = if (k == me) str(R.string.s_01017f4f) else names[k] ?: shortKey(k)
    val set = members.toSet()
    val candidates = remember(ledger, names, filter, set) {
        val q = filter.trim().lowercase()
        participants(ledger).filter { it !in set }.filter { k -> q.isEmpty() || k.startsWith(q) || (names[k] ?: "").lowercase().contains(q) }
    }
    val pasted = parseKey(filter)?.takeIf { it !in set }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(explain, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SectionTitle(str(R.string.s_4fc18496, members.size))
            if (members.isEmpty()) Text(str(R.string.s_cd6b3c7a), style = MaterialTheme.typography.bodyMedium)
        }
        items(members, key = { "m$it" }) { k ->
            ListItem(
                headlineContent = { Text(label(k)) },
                supportingContent = { Text(shortKey(k), fontFamily = FontFamily.Monospace) },
                trailingContent = {
                    if (members.size > minimum && canRemove(k)) TextButton(onClick = { confirm = k to false }) { Text(removeLabel(k)) }
                    else rowNote(k)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                },
            )
        }
        item {
            SectionTitle(str(R.string.s_5eba283b))
            OutlinedTextField(
                value = filter, onValueChange = { filter = it }, singleLine = true,
                label = { Text(str(R.string.s_f5924373)) },
                leadingIcon = { Icon(Icons.Default.Search, null) }, modifier = Modifier.fillMaxWidth(),
            )
            if (pasted != null) TextButton(onClick = { confirm = pasted to true }) { Text(str(R.string.s_1b5b05c4, shortKey(pasted))) }
        }
        items(candidates, key = { "c$it" }) { k ->
            ListItem(
                headlineContent = { Text(label(k)) },
                supportingContent = { Text(shortKey(k), fontFamily = FontFamily.Monospace) },
                trailingContent = { TextButton(onClick = { confirm = k to true }) { Text(str(R.string.s_5eba283b)) } },
            )
        }
    }
    confirm?.let { (key, add) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (add) addTitle else removeTitle) },
            text = { Text("${label(key)} · ${shortKey(key)}") },
            confirmButton = { TextButton(onClick = { onSet(key, add); confirm = null }) { Text(if (add) str(R.string.s_5eba283b) else str(R.string.s_1acab364)) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
}

// --- Нотариусы ---

@Composable
private fun NotaryTab(vm: MainViewModel) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    val nodes = remember(ledger) { Graph.dist.state?.notaryNodes.orEmpty() }
    val servers by vm.serverList.collectAsStateWithLifecycle()
    var url by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun addFrom(urls: List<String>) {
        busy = true
        error = null
        scope.launch {
            runCatching { urls.map { vm.nodeSelf(it) } }
                .onSuccess { found -> vm.setNotaryNodes((nodes + found).distinctBy { it.id }); url = "" }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(
                str(R.string.s_60e152f4) +
                    str(R.string.s_c15ee5e0) +
                    str(R.string.s_12cd802d),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SectionTitle(str(R.string.s_fb23dfbd, nodes.size))
            if (nodes.isEmpty()) {
                Text(str(R.string.s_25527687), style = MaterialTheme.typography.bodyMedium)
                val active = servers.filter { it.enabled && it.notaryKey == vm.activeNotary }.map { it.url }
                if (active.isNotEmpty()) Button(enabled = !busy, onClick = { addFrom(active) }) { Text(str(R.string.s_36a4293c, active.size)) }
            }
        }
        items(nodes, key = { it.id }) { n ->
            ListItem(
                headlineContent = { Text(n.id) },
                supportingContent = { Text(str(R.string.s_71044f20, n.http, shortKey(n.sign)), style = MaterialTheme.typography.bodySmall) },
                trailingContent = { if (nodes.size > 1) TextButton(onClick = { vm.setNotaryNodes(nodes - n) }) { Text(str(R.string.s_1acab364)) } },
            )
        }
        item {
            SectionTitle(str(R.string.s_d2bd4995))
            OutlinedTextField(
                value = url, onValueChange = { url = it }, singleLine = true, label = { Text(str(R.string.s_17d33e66)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = url.isNotBlank() && !busy, onClick = { addFrom(listOf(url)) }) { Text(str(R.string.s_5eba283b)) }
                if (busy) CircularProgressIndicator(Modifier.padding(start = 12.dp).size(20.dp), strokeWidth = 2.dp)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

// --- Статистика ---

private fun ledgerStats(l: LedgerState): List<Pair<String, String>> {
    val active = participants(l)
    val issued = l.history.flatMap { e -> e.transfers.filter { t -> t.from.all { it.toInt() == 0 } }.map { e.type to it.amount } }
    return listOf(
        str(R.string.s_1c79d051) to active.size.toString(),
        str(R.string.s_dd85a512) to active.sumOf { l.balance(it) }.toString(),
        str(R.string.s_5c8c1201) to issued.sumOf { it.second }.toString(),
        str(R.string.s_91103609) to issued.filter { it.first == TxType.GRANT }.sumOf { it.second }.toString(),
        str(R.string.s_454451e6) to l.market.size.toString(),
        str(R.string.s_bbf3a630) to l.purchases.size.toString(),
        str(R.string.s_813eb42c) to l.refunded.size.toString(),
        str(R.string.s_6a246bcb) to l.history.size.toString(),
    )
}

@Composable
private fun StatsTab(vm: MainViewModel) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    var lib by remember { mutableStateOf<Map<String, Any>?>(null) }
    LaunchedEffect(Unit) { if (Graph.dist.keys.isReader) lib = runCatching { Graph.dist.library.stats() }.getOrNull() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(str(R.string.s_fb39458d), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ledger?.let { l ->
            SectionTitle(str(R.string.s_b3387fc9))
            Facts(ledgerStats(l))
            TopList(str(R.string.s_226349d4), l.market.values.groupingBy { it.state.label }.eachCount().map { FacetValue(it.key, it.value) }.sortedByDescending { it.count })
            TopList(str(R.string.s_022c7b54), l.market.values.groupingBy { it.price.toString() }.eachCount().map { FacetValue(it.key, it.value) }.sortedByDescending { it.count })
        }
        lib?.let { s ->
            SectionTitle(str(R.string.s_5dd61b1a))
            Facts(listOf(str(R.string.s_bf07ffd8) to s["entries"].toString(), str(R.string.s_b3adab9d) to s["contributors"].toString()))
            @Suppress("UNCHECKED_CAST")
            fun list(k: String) = s[k] as? List<FacetValue> ?: emptyList()
            TopList(str(R.string.s_bced49d0), list("manufacturers"))
            TopList(str(R.string.s_41aaafa2), list("models"))
            TopList(str(R.string.s_9da515bd), list("isps"))
            TopList(str(R.string.s_143c966d), list("deviceTypes"))
            TopList(str(R.string.s_7b57c161), list("wifiStandards"))
            TopList(str(R.string.s_fee93157), list("bands"))
            TopList(str(R.string.s_c1a07a31), list("macPrefixes"))
            TopList(str(R.string.s_59c4985d), list("months"))
        }
    }
}

@Composable
private fun Facts(rows: List<Pair<String, String>>) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEach { (k, v) ->
                Row {
                    Text(k, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
private fun TopList(title: String, rows: List<FacetValue>) {
    if (rows.isEmpty()) return
    val max = rows.maxOf { it.count }.coerceAtLeast(1)
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    rows.take(30).forEach { (k, c) ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(k.ifBlank { "—" }, Modifier.weight(0.45f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { c.toFloat() / max }, modifier = Modifier.weight(0.4f))
            Text("$c", Modifier.weight(0.15f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

// --- База знаний ---

private val FILTER_NAMES get() = linkedMapOf(
    "manufacturer" to str(R.string.s_3de143fc), "model" to str(R.string.s_23c9d9be), "device_type" to str(R.string.s_345805b8), "isp" to str(R.string.s_e426ebc4),
    "hardware_version" to str(R.string.s_1f88d4fb), "firmware_version" to str(R.string.s_e65d89c8), "wifi_standard" to str(R.string.s_ac76fb7f),
    "band" to str(R.string.s_c9753c6b), "mac_prefix" to str(R.string.s_f04b5f20), "default_admin_url" to str(R.string.s_271440ce),
    "country_of_origin" to str(R.string.s_8a02e2ef), "power_input" to str(R.string.s_4c0ccbda), "ssid" to str(R.string.field_ssid),
)

/** Таблица записей базы знаний (с текущими запросом и фильтрами) — в CSV и в меню «Поделиться». */
private fun exportTable(context: android.content.Context, query: String, filters: Map<String, String>, columns: Set<String>) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        val dir = java.io.File(context.cacheDir, "exports").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val file = java.io.File(dir, "stayconnect-routers-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".csv")
        val n = file.bufferedWriter(Charsets.UTF_8).use { Graph.dist.library.exportCsv(query, filters, columns, it) }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/csv")
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .putExtra(android.content.Intent.EXTRA_SUBJECT, file.name)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            android.widget.Toast.makeText(context, str(R.string.lib_export_done, n), android.widget.Toast.LENGTH_SHORT).show()
            context.startActivity(android.content.Intent.createChooser(send, str(R.string.lib_export)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryTab(onOpen: (LibHit) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var filters by remember { mutableStateOf(mapOf<String, String>()) }
    var result by remember { mutableStateOf<SearchResult?>(null) }
    var picking by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun run() {
        scope.launch { result = runCatching { Graph.dist.library.search(query, filters) }.getOrNull() }
    }
    LaunchedEffect(filters) { run() }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            OutlinedTextField(
                value = query, onValueChange = { query = it; run() }, singleLine = true,
                label = { Text(str(R.string.s_b84b6b72)) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { run() }),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                filters.forEach { (f, v) ->
                    InputChip(
                        selected = true, onClick = { filters = filters - f },
                        label = { Text("${FILTER_NAMES[f] ?: f}: $v") },
                        trailingIcon = { Icon(Icons.Default.Close, str(R.string.s_1acab364), Modifier.size(16.dp)) },
                    )
                }
                AssistChip(onClick = { picking = true }, label = { Text(str(R.string.s_7953a9a4)) }, leadingIcon = { Icon(Icons.Default.FilterList, null, Modifier.size(18.dp)) })
                AssistChip(onClick = { exporting = true }, label = { Text(str(R.string.lib_export)) },
                    leadingIcon = { Icon(Icons.Default.TableChart, null, Modifier.size(18.dp)) })
                if (filters.isNotEmpty()) TextButton(onClick = { filters = emptyMap() }) { Text(str(R.string.s_02d901c1)) }
            }
            val r = result
            Text(
                when {
                    r == null -> ""
                    query.isBlank() && filters.isEmpty() -> str(R.string.s_e80aad2f, r.total)
                    else -> str(R.string.s_db02ed0e, r.matched, r.total)
                },
                style = MaterialTheme.typography.labelMedium,
            )
            Text(str(R.string.s_f5d036ed),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(result?.hits.orEmpty(), key = { it.id }) { h ->
            OutlinedCard(onClick = { onOpen(h) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(listOf(h.manufacturer, h.model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { str(R.string.s_58a16d1b) },
                        style = MaterialTheme.typography.titleMedium)
                    val sub = listOfNotNull(h.deviceType.ifBlank { null }, h.isp.ifBlank { null },
                        h.hardwareVersion.ifBlank { null }?.let { "HW $it" }, h.firmwareVersion.ifBlank { null }?.let { "FW $it" })
                    if (sub.isNotEmpty()) Text(sub.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    if (h.description.isNotBlank()) Text(h.description, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(listOfNotNull(formatDate(h.received), if (query.isNotBlank()) str(R.string.s_961e8b07).format(h.score * 100) else null).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
    if (picking) FilterPicker(filters, onDismiss = { picking = false }) { field, value ->
        picking = false
        filters = filters + (field to value)
    }
    if (exporting) ColumnPicker(onDismiss = { exporting = false }) { cols ->
        exporting = false
        exportTable(context, query, filters, cols)
    }
}

/** Выбор столбцов для таблицы: по умолчанию отмечены все. Передаёт выбранные (пусто = все). */
@Composable
private fun ColumnPicker(onDismiss: () -> Unit, onExport: (Set<String>) -> Unit) {
    val all = LibraryIndex.CSV_COLUMNS
    var sel by remember { mutableStateOf(all.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(str(R.string.lib_cols_title)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = sel.size == all.size, onCheckedChange = { sel = if (it) all.toSet() else emptySet() })
                    Text(str(R.string.lib_cols_all), style = MaterialTheme.typography.labelLarge)
                }
                HorizontalDivider()
                all.forEach { c ->
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { sel = if (c in sel) sel - c else sel + c }) {
                        Checkbox(checked = c in sel, onCheckedChange = { sel = if (it) sel + c else sel - c })
                        Text(columnLabel(c))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onExport(sel) }, enabled = sel.isNotEmpty()) { Text(str(R.string.lib_export)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.s_987b33c6)) } },
    )
}

/** Название столбца для пользователя: берём из FIELD_NAMES, остальные — отдельными строками. */
@Composable
private fun columnLabel(c: String): String = FIELD_NAMES[c] ?: when (c) {
    "id" -> str(R.string.col_id)
    "received" -> str(R.string.col_received)
    "mac_prefixes" -> str(R.string.col_mac_prefixes)
    "description" -> str(R.string.col_description)
    "llm" -> str(R.string.col_llm)
    else -> c
}

@Composable
private fun FilterPicker(current: Map<String, String>, onDismiss: () -> Unit, onPick: (String, String) -> Unit) {
    var facets by remember { mutableStateOf<Map<String, List<FacetValue>>?>(null) }
    var field by remember { mutableStateOf<String?>(null) }
    var custom by remember { mutableStateOf("") }
    LaunchedEffect(current) { facets = runCatching { Graph.dist.library.facets(current) }.getOrElse { emptyMap() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(field?.let { FILTER_NAMES[it] ?: it } ?: str(R.string.s_570a21ed)) },
        text = {
            val f = facets
            if (f == null) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@AlertDialog
            }
            val sel = field
            LazyColumn(Modifier.height(420.dp)) {
                if (sel == null) {
                    items(LibraryIndex.FIELDS.filter { it !in current }) { key ->
                        val n = f[key].orEmpty().size
                        ListItem(
                            headlineContent = { Text(FILTER_NAMES[key] ?: key) },
                            supportingContent = { Text(if (n == 0) str(R.string.s_480394b4) else str(R.string.s_2e48faef, n)) },
                            modifier = Modifier.clickable { field = key },
                        )
                    }
                } else {
                    item {
                        OutlinedTextField(
                            value = custom, onValueChange = { custom = it }, singleLine = true,
                            label = { Text(if (sel == "mac_prefix") str(R.string.s_b4ef5741) else str(R.string.s_3ecb2919)) },
                            trailingIcon = { if (custom.isNotBlank()) TextButton(onClick = { onPick(sel, custom.trim()) }) { Text("OK") } },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    items(f[sel].orEmpty()) { v ->
                        ListItem(
                            headlineContent = { Text(v.key) }, trailingContent = { Text("${v.count}") },
                            modifier = Modifier.clickable { onPick(sel, v.key) },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { if (field != null) field = null else onDismiss() }) { Text(if (field != null) str(R.string.s_2b0b0225) else str(R.string.s_987b33c6)) } },
    )
}

private fun formatDate(ms: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))

/** Карточка записи базы знаний: только сведения об устройстве. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibEntryScreen(hit: LibHit, onBack: () -> Unit) {
    var entry by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(hit.id) { entry = Graph.dist.library.entry(hit.id) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(listOf(hit.manufacturer, hit.model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { str(R.string.s_72275dac) }) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.s_2b0b0225)) } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val e = entry ?: return@Column
            val router = e["router"] as? JsonObject
            router?.get("description")?.jsonPrimitive?.contentOrNull?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            HorizontalDivider()
            router?.forEach { (k, v) -> if (k != "description" && k != "is_network_device") Field(FIELD_NAMES[k] ?: k, v) }
            SectionTitle(str(R.string.s_c8053857))
            Field(str(R.string.s_2524a6e3), e["llm"])
            Field(str(R.string.s_ed463f23), JsonPrimitive(formatDate(hit.received)))
        }
    }
}

private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }

private val FIELD_NAMES get() = mapOf(
    "device_type" to str(R.string.s_345805b8), "manufacturer" to str(R.string.s_3de143fc), "model" to str(R.string.s_23c9d9be), "hardware_version" to str(R.string.s_1f88d4fb),
    "firmware_version" to str(R.string.s_e65d89c8), "isp" to str(R.string.s_e426ebc4), "serial_number" to str(R.string.s_f90e2b59), "product_code" to str(R.string.s_ccaf15e5),
    "fcc_id" to "FCC ID", "manufacture_date" to str(R.string.s_3069a702), "country_of_origin" to str(R.string.s_8a02e2ef), "power_input" to str(R.string.s_4c0ccbda),
    "default_admin_url" to str(R.string.s_271440ce), "default_admin_login" to str(R.string.s_fde5522c),
    "default_admin_password" to str(R.string.s_edfd2087), "wifi_standards" to str(R.string.s_7b57c161), "bands" to str(R.string.s_bc900532),
    "macs" to str(R.string.s_981aac72), "ports" to str(R.string.s_dcf3216d), "other_text" to str(R.string.s_1d493160),
    "ssid" to str(R.string.field_ssid), "wifi_password" to str(R.string.field_wifi_password),
)

@Composable
private fun Field(label: String, value: JsonElement?) {
    val text = when (value) {
        null, JsonNull -> return
        is JsonPrimitive -> value.contentOrNull ?: return
        is JsonArray -> value.joinToString("\n") { el ->
            (el as? JsonObject)?.let { o -> listOfNotNull(o.s("label"), o.s("mac")).joinToString(": ") } ?: el.jsonPrimitive.content
        }
        is JsonObject -> value.toString()
    }
    if (text.isBlank()) return
    Column(Modifier.padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Администраторы: ключи не показываются — только их число. Назначить можно любого участника, уйти — только самому. */
@Composable
private fun AdminsTab(vm: MainViewModel, admins: List<String>) {
    val ledger by vm.ledger.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val names = rememberNames(vm)
    val me = vm.meHex
    fun label(k: String) = if (k == me) str(R.string.s_01017f4f) else names[k] ?: shortKey(k)
    val set = admins.toSet()
    val count = admins.size
    val candidates = remember(ledger, names, filter, set) {
        val q = filter.trim().lowercase()
        participants(ledger).filter { it != me && it !in set }.filter { k -> q.isEmpty() || k.startsWith(q) || (names[k] ?: "").lowercase().contains(q) }
    }
    val pasted = parseKey(filter)?.takeIf { it != me && it !in set }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(str(R.string.s_29dfb544) + str(R.string.s_b1629f4a) + str(R.string.s_bb0c5d56) + str(R.string.s_a500f100),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SectionTitle(str(R.string.admin_count, count))
        }
        // Распределённый список админов (ключи в журнале, видны всем узлам). Снять можно только себя.
        items(admins, key = { "a$it" }) { k ->
            ListItem(
                headlineContent = { Text(label(k)) },
                supportingContent = { Text(shortKey(k), fontFamily = FontFamily.Monospace) },
                trailingContent = {
                    if (k == me && count > 1) TextButton(onClick = { confirm = me to false }) { Text(str(R.string.s_0f05cf8a)) }
                },
            )
        }
        item {
            SectionTitle(str(R.string.s_5eba283b))
            OutlinedTextField(
                value = filter, onValueChange = { filter = it }, singleLine = true,
                label = { Text(str(R.string.s_f5924373)) },
                leadingIcon = { Icon(Icons.Default.Search, null) }, modifier = Modifier.fillMaxWidth(),
            )
            if (pasted != null) TextButton(onClick = { confirm = pasted to true }) { Text(str(R.string.s_1b5b05c4, shortKey(pasted))) }
        }
        items(candidates, key = { "c$it" }) { k ->
            ListItem(
                headlineContent = { Text(label(k)) },
                supportingContent = { Text(shortKey(k), fontFamily = FontFamily.Monospace) },
                trailingContent = { TextButton(onClick = { confirm = k to true }) { Text(str(R.string.s_5eba283b)) } },
            )
        }
    }
    confirm?.let { (key, add) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (add) str(R.string.s_df225dd6) else str(R.string.s_d14fb492)) },
            text = { Text("${label(key)} · ${shortKey(key)}") },
            confirmButton = { TextButton(onClick = { vm.adminSet(key, add); confirm = null }) { Text(if (add) str(R.string.s_5eba283b) else str(R.string.s_0f05cf8a)) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(str(R.string.s_987b33c6)) } },
        )
    }
}
