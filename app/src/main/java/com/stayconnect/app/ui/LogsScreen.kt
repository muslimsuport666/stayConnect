package com.stayconnect.app.ui

import com.stayconnect.app.AppLog
import com.stayconnect.app.LogEntry
import com.stayconnect.app.LogLevel
import com.stayconnect.app.R
import com.stayconnect.app.data.DbInfo
import com.stayconnect.app.data.DbInspector
import com.stayconnect.app.data.DbRow
import com.stayconnect.app.str

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Страница «Журнал»: что происходит в приложении и как устроена база. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(0) }
    var reload by remember { mutableStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.logs_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.logs_back)) }
                },
                actions = {
                    if (tab == 0) {
                        IconButton(onClick = { AppLog.clear() }) { Icon(Icons.Default.Delete, str(R.string.logs_clear)) }
                        IconButton(onClick = { shareLog(context) }) { Icon(Icons.Default.Share, str(R.string.logs_share)) }
                    } else {
                        IconButton(onClick = { reload++ }) { Icon(Icons.Default.Refresh, str(R.string.logs_refresh)) }
                    }
                },
            )
        },
        bottomBar = {
            // Панель вкладок прижата к низу экрана: без отступа системная навигация перекрывает подписи.
            TabRow(selectedTabIndex = tab, modifier = Modifier.navigationBarsPadding()) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(str(R.string.logs_tab_log)) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(str(R.string.logs_tab_db)) })
            }
        },
    ) { padding ->
        when (tab) {
            0 -> LogTab(padding)
            else -> DbTab(padding, reload)
        }
    }
}

/** Журнал событий: время, уровень, источник и сообщение. */
@Composable
private fun LogTab(padding: PaddingValues) {
    val entries = AppLog.entries
    val listState = rememberLazyListState()
    var filter by remember { mutableStateOf(0) }
    val visible = when (filter) {
        1 -> entries.filter { it.level == LogLevel.WARN || it.level == LogLevel.ERROR }
        2 -> entries.filter { it.level == LogLevel.ERROR }
        else -> entries
    }
    LaunchedEffect(visible.size) {
        if (visible.isNotEmpty()) listState.scrollToItem(visible.size - 1)
    }
    Column(Modifier.fillMaxSize().padding(padding)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(selected = filter == 0, onClick = { filter = 0 }, label = { Text(str(R.string.logs_filter_all)) })
            FilterChip(
                selected = filter == 1,
                onClick = { filter = 1 },
                label = { Text(str(R.string.logs_filter_problems)) },
            )
            FilterChip(selected = filter == 2, onClick = { filter = 2 }, label = { Text(str(R.string.logs_filter_errors)) })
        }
        if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(str(R.string.logs_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            ) {
                items(visible) { e -> LogRow(e) }
            }
        }
    }
}

@Composable
private fun LogRow(e: LogEntry) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stamp(e.at),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
            )
            Text(e.level.badge, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = levelColor(e.level))
            Text(e.tag, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Text(e.message, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun levelColor(level: LogLevel): Color = when (level) {
    LogLevel.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
    LogLevel.INFO -> MaterialTheme.colorScheme.primary
    LogLevel.WARN -> Color(0xFFB26A00)
    LogLevel.ERROR -> MaterialTheme.colorScheme.error
}

/** Состояние базы: файлы, наполненность таблиц и короткое объяснение, как всё устроено. */
@Composable
private fun DbTab(padding: PaddingValues, reload: Int) {
    val context = LocalContext.current
    var info by remember { mutableStateOf<DbInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        runCatching { withContext(Dispatchers.IO) { DbInspector.collect(context) } }
            .onSuccess { info = it; error = null }
            .onFailure { error = it.message ?: it.javaClass.simpleName }
    }
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val data = info
        if (data == null) {
            Text(str(R.string.logs_db_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            InfoCard(str(R.string.logs_db_files), data.files)
            InfoCard(str(R.string.logs_db_tables), data.tables)
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str(R.string.logs_db_how_title), style = MaterialTheme.typography.titleMedium)
                    listOf(
                        R.string.logs_db_how_1,
                        R.string.logs_db_how_2,
                        R.string.logs_db_how_3,
                        R.string.logs_db_how_4,
                    ).forEachIndexed { i, res ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                (i + 1).toString() + ".",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(str(res), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun InfoCard(title: String, rows: List<DbRow>) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        row.title,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                    )
                    Text(row.value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

/** Выгружает журнал в файл и отдаёт его в «Поделиться». */
private fun shareLog(context: Context) {
    runCatching {
        val file = AppLog.exportFile(context)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, context.getString(R.string.logs_share)))
    }.onFailure {
        AppLog.e("logs", "не удалось выгрузить журнал: " + (it.message ?: it.javaClass.simpleName))
        android.widget.Toast.makeText(context, str(R.string.logs_share_failed), android.widget.Toast.LENGTH_SHORT).show()
    }
}

private fun stamp(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))
