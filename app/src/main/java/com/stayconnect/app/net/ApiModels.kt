package com.stayconnect.app.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class ApiException(val code: Int, message: String) : Exception(message)

val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

@Serializable
data class GrantInfo(val recipient: String, val name: String = "", val grantedAt: Long = 0)

@Serializable
data class ExtractedNetwork(
    val ssid: String,
    val password: String? = null,
    val security: String = "UNKNOWN",
    val bssid: String? = null,
    val band: String? = null,
    val confidence: Double = 0.0,
)

@Serializable
data class ExtractResp(
    val isRouterLabel: Boolean,
    val networks: List<ExtractedNetwork>,
    val model: String = "",
    val router: JsonObject? = null,
)
