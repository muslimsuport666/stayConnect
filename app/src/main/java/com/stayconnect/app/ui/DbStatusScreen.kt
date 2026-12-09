package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.data.DbInfo
import com.stayconnect.app.data.DbInspector
import com.stayconnect.app.data.DbMaintenance
import com.stayconnect.app.data.DbProgress
import com.stayconnect.app.data.DbTask
import com.stayconnect.app.str

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Состояние базы» — как идёт добавление и синхронизация, сколько данных в базе
 * и как освободить место. Экран полного режима: Профиль → «Состояние базы».
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DbStatusScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by DbProgress.tasks.collectAsStateWithLifecycle()
    var info by remember { mutableStateOf<DbInfo?>(null) }
    var reload by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reload) {
        runCatching { withContext(Dispatchers.IO) { DbInspector.collect(context) } }
            .onSuccess { info = it }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.dbstate_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.logs_back)) }
                },
                actions = {
                    IconButton(onClick = { reload++ }) { Icon(Icons.Default.Refresh, str(R.string.logs_refresh)) }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Ход работы: что сейчас добавляется, синхронизируется и обходится.
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(str(R.string.dbstate_progress_title), style = MaterialTheme.typography.titleMedium)
                    if (tasks.isEmpty()) {
                        Text(str(R.string.dbstate_progress_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        tasks.forEach { task -> DbTaskRow(task) }
                    }
                }
            }

            // Обслуживание: чистка старых замеров и упаковка файла базы.
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str(R.string.dbstate_tools_title), style = MaterialTheme.typography.titleMedium)
                    Text(str(R.string.dbstate_tools_hint), style = MaterialTheme.typography.bodySmall)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Button(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                note = null
                                scope.launch {
                                    val r = runCatching { DbMaintenance.compact(context) }
                                    note = r.fold(
                                        { str(R.string.dbstate_tools_done, it.removedSamples, it.removedShared, it.freedBytes / 1024) },
                                        { str(R.string.dbstate_tools_failed, it.message ?: it.javaClass.simpleName) },
                                    )
                                    busy = false
                                    reload++
                                }
                            },
                        ) { Text(str(R.string.dbstate_tools_compact)) }
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                    note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }

            val data = info
            if (data != null) {
                InfoCard(str(R.string.logs_db_files), data.files)
                InfoCard(str(R.string.logs_db_tables), data.tables)
            } else {
                Text(str(R.string.logs_db_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Одна операция: название, сколько сделано из скольких и полоса хода. */
@Composable
private fun DbTaskRow(task: DbTask) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(task.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                if (task.total > 0) "${task.done} / ${task.total}" else "${task.done}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (task.total > 0) {
            LinearProgressIndicator(progress = { task.percent / 100f }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        task.detail?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
