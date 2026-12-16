package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.stayconnect.app.Graph
import com.stayconnect.app.net.OpenRouterClient
import com.stayconnect.app.net.OrModel
import java.util.Locale

private fun money(v: Double): String = when {
    v == 0.0 -> str(R.string.s_1b8de022)
    v < 0.01 -> "<$0.01"
    else -> "$" + String.format(Locale.US, "%.2f", v)
}

private fun perM(v: Double): String = if (v == 0.0) "0" else String.format(Locale.US, "%.3g", v)

/** Раздел профиля: ключ OpenRouter, модель распознавания, фильтр на телефоне. */
@Composable
fun OcrSection(vm: MainViewModel) {
    val settings = Graph.settings
    var key by rememberSaveable { mutableStateOf(settings.openRouterKey) }
    var model by remember { mutableStateOf(settings.ocrModel) }
    var baseUrl by rememberSaveable { mutableStateOf(settings.ocrBaseUrl) }
    var networkOcr by remember { mutableStateOf(settings.ocrNetworkEnabled) }
    var structured by remember { mutableStateOf(settings.ocrStructured) }
    var prefilter by remember { mutableStateOf(settings.ocrPrefilter) }
    var picker by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.loadModels() }
    val current = vm.models?.firstOrNull { it.id == model }
    val hasOwnApi = key.isNotBlank() || baseUrl.isNotBlank()

    SectionTitle(str(R.string.s_8c5795ff))
    Text(
        if (!hasOwnApi) str(R.string.s_2c815832) +
            str(R.string.s_31842b65)
        else str(R.string.s_31d11b42),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(str(R.string.ocr_network_title))
            Text(
                str(R.string.ocr_network_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = networkOcr,
            onCheckedChange = {
                networkOcr = it
                settings.ocrNetworkEnabled = it
            },
        )
    }
    OutlinedTextField(
        value = key, onValueChange = { key = it.trim() }, singleLine = true,
        label = { Text(str(R.string.s_6ced8ec9)) },
        placeholder = { Text(str(R.string.s_90fe18c8)) },
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            settings.openRouterKey = key
            vm.notify(if (key.isBlank()) str(R.string.s_135c1cb0) else str(R.string.s_7a5a1557))
        }) { Text(str(R.string.s_74ea58b6)) }
        OutlinedButton(enabled = key.isNotBlank(), onClick = { vm.checkOpenRouterKey(key) }) { Text(str(R.string.s_60fed4b6)) }
    }

    OutlinedCard(Modifier.fillMaxWidth().clickable { picker = true }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(str(R.string.s_23c9d9be), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(current?.name ?: model, style = MaterialTheme.typography.bodyLarge)
            Text(
                current?.let { str(R.string.s_7f8cc5ad, money(it.per1000Photos), perM(it.promptPerM)) + if (it.structured) str(R.string.s_5e5f2050) else "" }
                    ?: model,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(str(R.string.s_47e2436e), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        }
    }
    if (!hasOwnApi) {
        Text(
            str(R.string.s_4d165813),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    // --- Локальная модель через свой OpenAI-совместимый API ---
    SectionTitle(str(R.string.ocr_local_title))
    Text(str(R.string.ocr_local_help), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedTextField(
        value = baseUrl, onValueChange = { baseUrl = it.trim() }, singleLine = true,
        label = { Text(str(R.string.ocr_local_url)) },
        placeholder = { Text("http://192.168.1.50:11434/v1") },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = model, onValueChange = { model = it.trim() }, singleLine = true,
        label = { Text(str(R.string.ocr_model_name)) },
        placeholder = { Text("qwen2.5vl:7b") },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(str(R.string.ocr_structured))
            Text(str(R.string.ocr_structured_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = structured, onCheckedChange = { structured = it })
    }
    Button(onClick = {
        settings.ocrBaseUrl = baseUrl
        settings.ocrModel = model
        settings.ocrStructured = structured
        vm.notify(if (baseUrl.isBlank()) str(R.string.ocr_local_off) else str(R.string.ocr_local_on))
    }) { Text(str(R.string.s_74ea58b6)) }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(str(R.string.s_ebb909bc))
            Text(
                str(R.string.s_ba6fb6a2),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = prefilter, onCheckedChange = { prefilter = it; settings.ocrPrefilter = it })
    }

    if (picker) {
        ModelPicker(
            vm = vm,
            selected = model,
            onPick = {
                model = it.id
                settings.ocrModel = it.id
                picker = false
            },
            onDismiss = { picker = false },
        )
    }
}

private enum class Sort(private val labelRes: Int) { PRICE(R.string.s_c9023b40), NAME(R.string.s_dba5bed5), CONTEXT(R.string.s_fa060ba5);
    val label: String get() = str(labelRes)
}

@Composable
private fun ModelPicker(vm: MainViewModel, selected: String, onPick: (OrModel) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(Sort.PRICE) }
    var onlyJson by remember { mutableStateOf(true) }
    var hideFree by remember { mutableStateOf(false) }
    val all = vm.models

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(str(R.string.s_2524a6e3)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    placeholder = { Text("gemini, qwen, gpt, claude…") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Sort.entries.forEach { s -> FilterChip(selected = sort == s, onClick = { sort = s }, label = { Text(s.label) }) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = onlyJson, onClick = { onlyJson = !onlyJson }, label = { Text(str(R.string.s_d0ee5dcc)) })
                    FilterChip(selected = hideFree, onClick = { hideFree = !hideFree }, label = { Text(str(R.string.s_22857207)) })
                }
                when {
                    all == null && vm.modelsError != null -> {
                        Text(str(R.string.s_97d34810, vm.modelsError), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { vm.loadModels(force = true) }) { Text(str(R.string.s_b914bbbd)) }
                    }
                    all == null -> CircularProgressIndicator()
                    else -> {
                        val q = query.trim()
                        val list = all
                            .filter { q.isEmpty() || it.id.contains(q, true) || it.name.contains(q, true) }
                            .filter { !onlyJson || it.structured }
                            .filter { !hideFree || !it.free }
                            .let { l ->
                                when (sort) {
                                    Sort.PRICE -> l.sortedBy { it.per1000Photos }
                                    Sort.NAME -> l.sortedBy { it.name.lowercase() }
                                    Sort.CONTEXT -> l.sortedByDescending { it.contextLength }
                                }
                            }
                        Text(str(R.string.s_573bb9ce, list.size), style = MaterialTheme.typography.labelSmall)
                        LazyColumn(Modifier.heightIn(max = 380.dp)) {
                            items(list, key = { it.id }) { m ->
                                ListItem(
                                    modifier = Modifier.clickable { onPick(m) },
                                    headlineContent = { Text(m.name, maxLines = 2) },
                                    supportingContent = {
                                        Text(
                                            str(R.string.s_7cc37340, m.id, money(m.per1000Photos), perM(m.promptPerM), perM(m.completionPerM)) +
                                                (if (m.id == OpenRouterClient.DEFAULT_MODEL) str(R.string.s_8a93ec12) else "") +
                                                (if (m.free) str(R.string.s_39fefceb) else ""),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    },
                                    trailingContent = { if (m.id == selected) Icon(Icons.Default.Check, str(R.string.s_52890ed9), tint = MaterialTheme.colorScheme.primary) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(str(R.string.s_dd9463bd)) } },
        dismissButton = { TextButton(onClick = { vm.loadModels(force = true) }) { Text(str(R.string.s_782ad049)) } },
    )
}
