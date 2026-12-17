package com.stayconnect.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.stayconnect.app.ui.BulkPublishScreen
import com.stayconnect.app.ui.TopStatus
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import com.stayconnect.app.ui.AccessScreen
import com.stayconnect.app.ui.CatalogDetailScreen
import com.stayconnect.app.ui.CatalogScreen
import com.stayconnect.app.ui.EditNetworkScreen
import com.stayconnect.app.ui.LibraryScreen
import com.stayconnect.app.ui.MainViewModel
import com.stayconnect.app.ui.MapScreen
import com.stayconnect.app.ui.NetworkDetailScreen
import com.stayconnect.app.ui.NearbyScreen
import com.stayconnect.app.ui.NetworkListScreen
import com.stayconnect.app.ui.ProfileScreen
import com.stayconnect.app.ui.theme.StayConnectTheme

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(Lang.wrap(newBase))
    }

    /** Изображения или текст, присланные через «Поделиться» из другого приложения. */
    private var shared by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) shared = intent.takeIf { it.isShare() }
        setContent { StayConnectTheme { AppRoot(shared) { shared = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.isShare()) shared = intent
    }

    private fun Intent.isShare() = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE

}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs get() = listOf(
    Tab("catalog", str(R.string.s_ad51225e), Icons.Default.Storefront),
    Tab("list", str(R.string.s_7a8fa9f8), Icons.Default.Wifi),
    Tab("map", str(R.string.s_69bf9f61), Icons.Default.Map),
    Tab("library", str(R.string.s_5a34e544), Icons.Default.PhotoLibrary),
    Tab("profile", str(R.string.s_a46c3723), Icons.Default.Person),
)

@Composable
private fun AppRoot(shared: Intent?, onSharedHandled: () -> Unit) {
    val nav = rememberNavController()
    val vm: MainViewModel = viewModel()
    val servers by vm.serverList.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val activeServers = servers.filter { it.enabled }
    val hasActiveServer = activeServers.any { it.online }
    var previousConnection by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(hasActiveServer, activeServers.isNotEmpty()) {
        if (activeServers.isEmpty()) {
            previousConnection = null
        } else {
            previousConnection?.let { wasConnected ->
                if (wasConnected != hasActiveServer) {
                    snackbar.showSnackbar(
                        str(if (hasActiveServer) R.string.server_connection_restored else R.string.server_connection_lost),
                    )
                }
            }
            previousConnection = hasActiveServer
        }
    }
    LaunchedEffect(shared) {
        val i = shared ?: return@LaunchedEffect
        onSharedHandled()
        val toEditor = { nav.navigate("edit/0") }
        val toNetwork = { id: Long -> nav.navigate("network/$id") }
        @Suppress("DEPRECATION")
        val uris: List<Uri> = when (i.action) {
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM))
        }
        when {
            uris.isNotEmpty() -> vm.receiveImages(uris, toEditor, toNetwork)
            i.getStringExtra(Intent.EXTRA_TEXT) != null -> vm.receiveText(i.getStringExtra(Intent.EXTRA_TEXT)!!, toEditor)
        }
    }
    val idArg = listOf(navArgument("id") { type = NavType.LongType })
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route

    // Пока приложение на экране — обновлять серверы, баланс и синхронизацию в фоне.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.refreshAll()
                delay(Graph.settings.backgroundIntervalMin * 60_000L)
            }
        }
    }

    // Замеры сигнала Wi-Fi и доступ к сетям рядом — пока приложение открыто.
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.signalTick()
                delay(Graph.settings.signalIntervalSec * 1000L)
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopStatus(vm, onClick = {
                nav.navigate("profile") {
                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            })
        },
        bottomBar = {
            if (!vm.simpleMode && tabs.any { it.route == route }) NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = route == tab.route,
                        onClick = {
                            nav.navigate(tab.route) {
                                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { padding ->
        // Переключение режима: начинаем с главного экрана выбранного режима.
        LaunchedEffect(vm.simpleMode) {
            val target = if (vm.simpleMode) "simple" else "list"
            val currentRoute = nav.currentBackStackEntryFlow.first().destination.route
            if (currentRoute != target) {
                nav.navigate(target) {
                    popUpTo(nav.graph.findStartDestination().id) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
        NavHost(nav, startDestination = if (vm.simpleMode) "simple" else "list", modifier = Modifier.fillMaxSize()) {
            composable("simple") {
                com.stayconnect.app.ui.SimpleScreen(
                    vm,
                    onNearby = { nav.navigate("nearby") },
                    onMyNetworks = { nav.navigate("list") },
                    onManual = { nav.navigate("edit/0") },
                    onImported = { nav.navigate("edit/0") },
                    onOpenNetwork = { nav.navigate("network/$it") },
                    onAdmin = { nav.navigate("admin") },
                    onFullMode = { vm.changeSimpleMode(false) },
                    onLogs = { nav.navigate("logs") },
                )
            }
            composable("list") {
                NetworkListScreen(
                    vm = vm,
                    onOpen = { nav.navigate("network/$it") },
                    onAdd = { nav.navigate("edit/0") },
                    onImported = { nav.navigate("edit/0") },
                    onNearby = { nav.navigate("nearby") },
                    onBulkPublish = { nav.navigate("publish-many") },
                )
            }
            composable("publish-many") { BulkPublishScreen(vm, onBack = { nav.popBackStack() }) }
            composable("nearby") {
                NearbyScreen(
                    vm,
                    onBack = { nav.popBackStack() },
                    onOpenNetwork = { nav.navigate("network/$it") },
                    onOpenCatalog = { nav.navigate("catalog/$it") },
                    onAdd = { nav.navigate("edit/0") },
                    onBrowseCatalog = { nav.navigate("catalog") },
                )
            }
            composable("map") {
                MapScreen(vm)
            }
            composable("catalog") {
                CatalogScreen(
                    vm,
                    onOpen = { nav.navigate("catalog/$it") },
                    onNearby = { nav.navigate("nearby") },
                )
            }
            composable("catalog/{rid}") { e ->
                CatalogDetailScreen(
                    vm, e.arguments!!.getString("rid")!!,
                    onBack = { nav.popBackStack() },
                    onOpenNetwork = { nav.navigate("network/$it") },
                )
            }
            composable("library") { LibraryScreen(vm) }
            composable("profile") {
                ProfileScreen(
                    vm,
                    onAdmin = { nav.navigate("admin") },
                    onLogs = { nav.navigate("logs") },
                    onDbStatus = { nav.navigate("dbstatus") },
                )
            }
            composable("logs") { com.stayconnect.app.ui.LogsScreen(onBack = { nav.popBackStack() }) }
            composable("dbstatus") { com.stayconnect.app.ui.DbStatusScreen(onBack = { nav.popBackStack() }) }
            composable("admin") { com.stayconnect.app.ui.AdminScreen(vm, onBack = { nav.popBackStack() }) }
            composable("network/{id}", arguments = idArg) { e ->
                NetworkDetailScreen(
                    vm = vm,
                    id = e.arguments!!.getLong("id"),
                    onBack = { nav.popBackStack() },
                    onEdit = { nav.navigate("edit/$it") },
                    onAccess = { nav.navigate("access/$it") },
                )
            }
            composable("access/{id}", arguments = idArg) { e ->
                AccessScreen(vm, e.arguments!!.getLong("id"), onBack = { nav.popBackStack() })
            }
            composable("edit/{id}", arguments = idArg) { e ->
                val id = e.arguments!!.getLong("id")
                EditNetworkScreen(
                    vm = vm,
                    id = id,
                    onBack = { nav.popBackStack() },
                    onSaved = { savedId ->
                        if (id > 0) nav.popBackStack()
                        else nav.navigate("network/$savedId") {
                            popUpTo(nav.graph.findStartDestination().id)
                        }
                    },
                )
            }
        }
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.align(Alignment.TopCenter).padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}
