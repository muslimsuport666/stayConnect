package com.stayconnect.app.ui

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.Manifest
import android.graphics.Color
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stayconnect.app.wifi.Coverage
import com.stayconnect.app.wifi.WifiTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay

/** Цвет зоны по среднему уровню: зелёный — сильный, жёлтый — средний, красный — слабый. */
private fun zoneColor(rssi: Int): Int = when {
    rssi >= -60 -> Color.rgb(46, 160, 67)
    rssi >= -72 -> Color.rgb(230, 170, 20)
    else -> Color.rgb(210, 60, 50)
}

/**
 * Карта сигнала: только полупрозрачные зоны, где есть Wi-Fi, и его средний уровень.
 * Имён сетей и паролей на карте нет — сети видно только через поиск Wi-Fi рядом.
 */
@Composable
fun MapScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val samples by vm.sampleZones.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var fitted by remember { mutableStateOf(false) }
    var hasLocation by remember { mutableStateOf(WifiTools.hasScanPermission(context)) }
    // Зоны одного роутера (2,4 и 5 ГГц) почти совпадают — рисуем одну, с лучшим сигналом.
    // Считаем вне главного потока: замеров много, экран должен оставаться плавным.
    var zones by remember { mutableStateOf<List<com.stayconnect.app.wifi.Zone>>(emptyList()) }
    LaunchedEffect(samples) {
        zones = withContext(Dispatchers.Default) {
            Coverage.zonesFrom(samples).values.groupBy { it.bssid.take(14) }.map { (_, z) -> z.maxBy { it.avgRssi } }
                .filter { it.avgRssi >= -85 } // еле слышные сети — не покрытие
                .sortedBy { it.avgRssi } // сильные — сверху
        }
    }

    val map = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            controller.setZoom(3.0)
            controller.setCenter(GeoPoint(55.75, 37.62))
        }
    }
    val myLocation = remember { MyLocationNewOverlay(GpsMyLocationProvider(context), map) }
    fun goToMe() {
        myLocation.enableMyLocation()
        val here = myLocation.myLocation
        if (here != null) map.controller.animateTo(here, 18.0, 600L)
        else myLocation.runOnFirstFix { map.post { myLocation.myLocation?.let { map.controller.animateTo(it, 18.0, 600L) } } }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        hasLocation = WifiTools.hasScanPermission(context)
        if (granted.values.any { it }) goToMe() else vm.notify(str(R.string.s_aad0d9e2))
    }
    fun locate() {
        if (!WifiTools.hasScanPermission(context)) {
            permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else goToMe()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                map.onResume()
                if (WifiTools.hasScanPermission(context)) myLocation.enableMyLocation()
            }
            if (e == Lifecycle.Event.ON_PAUSE) {
                map.onPause()
                myLocation.disableMyLocation()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            myLocation.disableMyLocation()
            map.onDetach()
        }
    }

    VmEffects(vm, snackbar)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            FloatingActionButton(onClick = ::locate) { Icon(Icons.Default.MyLocation, contentDescription = str(R.string.s_930b317a)) }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            AndroidView(
                factory = { map },
                modifier = Modifier.fillMaxSize(),
                update = { m ->
                    m.overlays.clear()
                    zones.forEach { z ->
                        m.overlays += Polygon(m).apply {
                            points = Polygon.pointsAsCircle(GeoPoint(z.lat, z.lon), z.radiusM)
                            val col = zoneColor(z.avgRssi)
                            // Слабая заливка: где зоны пересекаются, цвет гуще — сигнал есть от нескольких сетей.
                            fillPaint.color = Color.argb(28, Color.red(col), Color.green(col), Color.blue(col))
                            outlinePaint.color = Color.TRANSPARENT
                            outlinePaint.strokeWidth = 0f
                            setOnClickListener { _, _, _ ->
                                vm.notify(str(R.string.s_04080601, z.avgRssi, z.radiusM.toInt(), z.samples))
                                true
                            }
                        }
                    }
                    m.overlays += myLocation
                    m.invalidate()
                    if (!fitted && zones.isNotEmpty()) {
                        fitted = true
                        val points = zones.map { GeoPoint(it.lat, it.lon) }
                        m.post {
                            val box = BoundingBox.fromGeoPointsSafe(points)
                            if (points.size == 1 || box.diagonalLengthInMeters < 300) {
                                // Замеры с одного места: показываем квартал вокруг, а не самый крупный масштаб.
                                m.controller.setZoom(17.0)
                                m.controller.setCenter(box.centerWithDateLine)
                            } else {
                                m.zoomToBoundingBox(box.increaseByScale(1.5f), false, 96)
                                if (m.zoomLevelDouble > 17.0) m.controller.setZoom(17.0)
                            }
                        }
                    }
                },
            )
            Surface(
                Modifier.align(Alignment.TopStart).padding(8.dp),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
            ) {
                Text(
                    str(R.string.s_09aef5b5, zones.size, samples.sumOf { it.count }),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            if (!hasLocation) Surface(
                Modifier.align(Alignment.BottomCenter).padding(start = 8.dp, end = 80.dp, bottom = 12.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        str(R.string.s_06bee1f7) +
                            str(R.string.s_ee5724d0),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = {
                        permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }) { Text(str(R.string.s_7ddbb3ec)) }
                }
            }
            Text(
                "© OpenStreetMap contributors",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
            )
        }
    }
}
