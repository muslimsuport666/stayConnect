package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.stayconnect.app.data.LocationSource
import com.stayconnect.app.data.RecordSource
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.wifi.NearbyNetwork
import com.stayconnect.app.wifi.WifiTools
import kotlinx.coroutines.launch

private val scanPermissions: Array<String> = WifiTools.scanPermissions

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditNetworkScreen(
    vm: MainViewModel,
    id: Long,
    onBack: () -> Unit,
    onSaved: (Long) -> Unit,
) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var ssid by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var security by rememberSaveable { mutableStateOf(WifiSecurity.WPA) }
    var hidden by rememberSaveable { mutableStateOf(false) }
    var note by rememberSaveable { mutableStateOf("") }
    var bssid by rememberSaveable { mutableStateOf("") }
    var latText by rememberSaveable { mutableStateOf("") }
    var lonText by rememberSaveable { mutableStateOf("") }
    var fromQr by rememberSaveable { mutableStateOf(false) }
    var loaded by rememberSaveable { mutableStateOf(false) }
    var triedSave by rememberSaveable { mutableStateOf(false) }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var original by remember { mutableStateOf<WifiNetwork?>(null) }
    var nearby by remember { mutableStateOf<List<NearbyNetwork>?>(null) }

    LaunchedEffect(id) {
        original = if (id > 0) vm.get(id) else null
        if (!loaded) {
            original?.let {
                ssid = it.ssid; password = it.password; security = it.security
                hidden = it.hidden; note = it.note; bssid = it.bssid
                latText = it.lat?.toString().orEmpty(); lonText = it.lon?.toString().orEmpty()
            }
            vm.pendingImport?.takeIf { id == 0L }?.let {
                ssid = it.ssid; password = it.password; security = it.security; hidden = it.hidden
                fromQr = true
                vm.pendingImport = null
            }
            vm.pendingNearby?.takeIf { id == 0L }?.let {
                ssid = it.ssid; security = it.security; bssid = it.bssid
                vm.pendingNearby = null
            }
            loaded = true
        }
    }

    fun loadNearby() {
        if (!WifiTools.isWifiEnabled(context)) {
            scope.launch { snackbar.showSnackbar(str(R.string.s_53888ae7)) }
            return
        }
        nearby = WifiTools.nearby(context)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) loadNearby()
        else scope.launch { snackbar.showSnackbar(str(R.string.s_51483249)) }
    }

    fun openNearby() {
        val granted = scanPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) loadNearby() else permissionLauncher.launch(scanPermissions)
    }

    val ssidError = if (ssid.isBlank()) str(R.string.s_cac7091a) else null
    val passwordError = when (security) {
        WifiSecurity.WPA -> if (password.length !in 8..63) str(R.string.s_2872903f) else null
        WifiSecurity.WEP -> if (password.isEmpty()) str(R.string.s_87e635df) else null
        WifiSecurity.OPEN -> null
    }

    val normalizedBssid = bssid.trim().uppercase().replace('-', ':')
    val bssidError = if (normalizedBssid.isNotEmpty() && !MAC_RE.matches(normalizedBssid)) str(R.string.s_ccb84f13) else null
    val lat = latText.trim().replace(',', '.').toDoubleOrNull()
    val lon = lonText.trim().replace(',', '.').toDoubleOrNull()
    val coordsBlank = latText.isBlank() && lonText.isBlank()
    val coordError = when {
        coordsBlank -> null
        lat == null || lon == null -> str(R.string.s_783cebf5)
        lat !in -90.0..90.0 || lon !in -180.0..180.0 -> str(R.string.s_d1bc4f09)
        else -> null
    }

    fun save() {
        triedSave = true
        if (ssidError != null || passwordError != null || bssidError != null || coordError != null) return
        val newLat = if (coordsBlank) null else lat
        val newLon = if (coordsBlank) null else lon
        val coordsChanged = newLat != original?.lat || newLon != original?.lon
        val base = original ?: WifiNetwork(ssid = "", password = "", security = security)
        vm.save(
            base.copy(
                ssid = ssid.trim(),
                password = if (security == WifiSecurity.OPEN) "" else password,
                security = security,
                hidden = hidden,
                note = note.trim(),
                bssid = normalizedBssid,
                lat = newLat,
                lon = newLon,
                locationSource = when {
                    newLat == null -> null
                    coordsChanged -> LocationSource.MANUAL
                    else -> base.locationSource
                },
                source = if (original == null && fromQr) RecordSource.QR else base.source,
            ),
            onSaved,
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (id > 0) str(R.string.s_149d28fb) else str(R.string.s_ab73ad22)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = str(R.string.s_2b0b0225))
                    }
                },
                actions = {
                    IconButton(onClick = ::save) { Icon(Icons.Default.Check, contentDescription = str(R.string.s_74ea58b6)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = ssid,
                onValueChange = { ssid = it },
                label = { Text(str(R.string.s_624dafd1)) },
                singleLine = true,
                isError = triedSave && ssidError != null,
                supportingText = { if (triedSave && ssidError != null) Text(ssidError) },
                trailingIcon = {
                    IconButton(onClick = ::openNearby) {
                        Icon(Icons.Default.WifiFind, contentDescription = str(R.string.s_56ef3c70))
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )

            Text(str(R.string.s_600d9ef6), style = MaterialTheme.typography.labelLarge)
            val options = listOf(WifiSecurity.WPA to "WPA", WifiSecurity.WEP to "WEP", WifiSecurity.OPEN to str(R.string.s_1084cc4d))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, (value, label) ->
                    SegmentedButton(
                        selected = security == value,
                        onClick = { security = value },
                        shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    ) { Text(label) }
                }
            }

            if (security != WifiSecurity.OPEN) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(str(R.string.s_5ebe553e)) },
                    singleLine = true,
                    isError = triedSave && passwordError != null,
                    supportingText = { if (triedSave && passwordError != null) Text(passwordError) },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (showPassword) str(R.string.s_dc3edf40) else str(R.string.s_c6c672db),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                Modifier.fillMaxWidth().clickable { hidden = !hidden },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = hidden, onCheckedChange = { hidden = it })
                Text(str(R.string.s_9f2c660f))
            }

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text(str(R.string.s_3470f1e9)) },
                placeholder = { Text(str(R.string.s_12459d64)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )

            OutlinedTextField(
                value = bssid,
                onValueChange = { bssid = it },
                label = { Text(str(R.string.s_b2dcb1bf)) },
                placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                singleLine = true,
                isError = triedSave && bssidError != null,
                supportingText = {
                    Text(if (triedSave && bssidError != null) bssidError else str(R.string.s_9057965c))
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = latText,
                    onValueChange = { latText = it },
                    label = { Text(str(R.string.s_2ed78978)) },
                    singleLine = true,
                    isError = triedSave && coordError != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = lonText,
                    onValueChange = { lonText = it },
                    label = { Text(str(R.string.s_fb04bb05)) },
                    singleLine = true,
                    isError = triedSave && coordError != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
            }
            if (triedSave && coordError != null) {
                Text(coordError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(onClick = ::save, modifier = Modifier.fillMaxWidth()) { Text(str(R.string.s_74ea58b6)) }
        }
    }

    nearby?.let { list ->
        AlertDialog(
            onDismissRequest = { nearby = null },
            title = { Text(str(R.string.s_aaafe51f)) },
            text = {
                if (list.isEmpty()) {
                    Text(
                        str(R.string.s_20467b2a) +
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) str(R.string.s_e2d50b77) else "."
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        items(list, key = { it.ssid }) { item ->
                            ListItem(
                                leadingContent = { Icon(Icons.Default.Wifi, contentDescription = null) },
                                headlineContent = { Text(item.ssid) },
                                supportingContent = { Text("${item.security.label} · ${item.bssid}") },
                                modifier = Modifier.clickable {
                                    ssid = item.ssid
                                    security = item.security
                                    bssid = item.bssid
                                    nearby = null
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = ::loadNearby) { Text(str(R.string.s_dbe5444a)) } },
            dismissButton = { TextButton(onClick = { nearby = null }) { Text(str(R.string.s_dd9463bd)) } },
        )
    }
}

private val MAC_RE = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
