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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.Graph
import com.stayconnect.app.data.JobStatus
import com.stayconnect.app.photo.Album
import com.stayconnect.app.photo.Gallery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val mediaPermissions: Array<String> = buildList {
    add(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
    add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    if (Build.VERSION.SDK_INT >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
}.toTypedArray()

/** Полный доступ к фото или (Android 14+) доступ только к выбранным снимкам — их и обработаем. */
private fun hasPhotoAccess(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, mediaPermissions[0]) == PackageManager.PERMISSION_GRANTED ||
        (Build.VERSION.SDK_INT >= 34 && ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        ) == PackageManager.PERMISSION_GRANTED)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val counts by vm.jobCounts.collectAsStateWithLifecycle()
    val running by vm.libraryRunning.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(hasPhotoAccess(context)) }
    var albums by remember { mutableStateOf<List<Album>?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasPhotoAccess(context)
    }
    LaunchedEffect(granted) {
        if (granted) albums = withContext(Dispatchers.IO) { Gallery.albums(context) }
    }

    VmEffects(vm, snackbar)

    Scaffold(
        topBar = { TopAppBar(title = { Text(str(R.string.s_b90e57bd)) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { ProgressCard(vm, counts.associateBy { it.status }, running) }
            item { KnowledgeShareCard(vm) }
            if (Graph.settings.openRouterKey.isBlank() && Graph.settings.ocrBaseUrl.isBlank() && Graph.settings.notaryKey == null) item {
                Text(
                    str(R.string.s_51d95ade),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (!granted) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(str(R.string.s_88abaac3))
                        Button(onClick = { permissionLauncher.launch(mediaPermissions) }) { Text(str(R.string.s_314cf09e)) }
                    }
                }
                return@LazyColumn
            }
            item {
                val total = albums.orEmpty().filter { it.id in selected }.sumOf { it.count }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionTitle(str(R.string.s_4613fab0))
                    Text(
                        str(R.string.s_1cf51b59) +
                            str(R.string.s_367cabff, Graph.settings.ocrModel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            selected = if (selected.size == albums.orEmpty().size) emptySet() else albums.orEmpty().map { it.id }.toSet()
                        }) { Text(if (selected.size == albums.orEmpty().size && selected.isNotEmpty()) str(R.string.s_e8d12b8d) else str(R.string.s_4d09821e)) }
                        Button(enabled = total > 0, onClick = { vm.processAlbums(selected) }) { Text(str(R.string.s_929a45c4, total)) }
                    }
                }
            }
            items(albums.orEmpty(), key = { it.id }) { album ->
                ListItem(
                    leadingContent = { Checkbox(checked = album.id in selected, onCheckedChange = null) },
                    headlineContent = { Text(album.name) },
                    supportingContent = { Text(str(R.string.s_40bca2b5, album.count)) },
                    modifier = Modifier.clickable {
                        selected = if (album.id in selected) selected - album.id else selected + album.id
                    },
                )
            }
        }
    }
}

@Composable
private fun ProgressCard(vm: MainViewModel, byStatus: Map<JobStatus, com.stayconnect.app.data.StatusCount>, running: Boolean) {
    fun c(s: JobStatus) = byStatus[s]?.count ?: 0
    val total = byStatus.values.sumOf { it.count }
    val pending = c(JobStatus.PENDING) + c(JobStatus.PROCESSING)
    val processed = total - pending
    val found = byStatus[JobStatus.DONE]?.found ?: 0
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row {
                Icon(Icons.Default.PhotoLibrary, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.size(8.dp))
                Text(
                    if (total == 0) str(R.string.s_0ae07d03) else str(R.string.s_9f37ac8c, processed, total),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (total > 0) {
                LinearProgressIndicator(progress = { processed.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                Text(
                    str(R.string.s_2d97568b, found, c(JobStatus.DONE), c(JobStatus.NOT_LABEL), c(JobStatus.FAILED)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (!running) vm.libraryStopReason?.let {
                Text(str(R.string.s_d1f03110, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    running -> OutlinedButton(onClick = vm::stopLibrary) { Text(str(R.string.s_b3d0be75)) }
                    pending > 0 -> FilledTonalButton(onClick = vm::resumeLibrary) { Text(str(R.string.s_18a55d07, pending)) }
                }
                if (c(JobStatus.FAILED) > 0 && !running) {
                    OutlinedButton(onClick = { vm.retryFailed() }) { Text(str(R.string.s_891e6a0d)) }
                }
            }
        }
    }
}

/** Согласие на отправку снимков роутеров в библиотеку знаний. */
@Composable
private fun KnowledgeShareCard(vm: MainViewModel) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(Graph.settings.libraryShare) }
    val pending = remember(on) { com.stayconnect.app.photo.Knowledge.pending(context) }
    androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(str(R.string.s_e07bb203), style = MaterialTheme.typography.titleSmall)
                Text(
                    buildString {
                        append(str(R.string.s_cc7cdcaa))
                        append(str(R.string.s_52da18b6))
                        if (vm.isAdmin) append(str(R.string.s_e785f88b))
                        if (pending > 0) append(str(R.string.s_f4f93017, pending))
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(checked = on || vm.isAdmin, enabled = !vm.isAdmin, onCheckedChange = {
                on = it
                Graph.settings.libraryShare = it
            })
        }
    }
}
