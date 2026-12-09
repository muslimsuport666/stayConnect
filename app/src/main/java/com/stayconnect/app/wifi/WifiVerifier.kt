package com.stayconnect.app.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Проверка данных реальным подключением: система подключается к сети именно с этим паролем
 * (и BSSID, если известен). Это и есть доказательство для подтверждения или возврата.
 */
object WifiVerifier {
    enum class Result { CONNECTED, FAILED, UNSUPPORTED }

    suspend fun test(context: Context, network: WifiNetwork): Result {
        val spec = WifiNetworkSpecifier.Builder().setSsid(network.ssid)
        runCatching { if (network.bssid.isNotBlank()) spec.setBssid(MacAddress.fromString(network.bssid)) }
        when (network.security) {
            WifiSecurity.WPA -> spec.setWpa2Passphrase(network.password)
            WifiSecurity.OPEN -> Unit
            WifiSecurity.WEP -> return Result.UNSUPPORTED
        }
        if (network.hidden) spec.setIsHiddenSsid(true)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(runCatching { spec.build() }.getOrElse { return Result.FAILED })
            .build()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return suspendCancellableCoroutine { cont ->
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (cont.isActive) cont.resume(Result.CONNECTED)
                    runCatching { cm.unregisterNetworkCallback(this) }
                }

                override fun onUnavailable() {
                    if (cont.isActive) cont.resume(Result.FAILED)
                    runCatching { cm.unregisterNetworkCallback(this) }
                }
            }
            cm.requestNetwork(request, callback, 90_000)
            cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
        }
    }
}
