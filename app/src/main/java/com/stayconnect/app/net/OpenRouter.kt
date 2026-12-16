package com.stayconnect.app.net

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import com.stayconnect.app.Settings
import com.stayconnect.app.p2p.P2pClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Модель OpenRouter, умеющая читать изображения. Цены — в долларах за 1 млн токенов. */
data class OrModel(
    val id: String,
    val name: String,
    val promptPerM: Double,
    val completionPerM: Double,
    val imagePrice: Double,
    val structured: Boolean,
    val contextLength: Long,
) {
    /** Грубая оценка за 1000 фото: ~1500 токенов на фото и промпт, ~300 токенов ответа. */
    val per1000Photos: Double get() = (1500 * promptPerM + 300 * completionPerM) / 1000.0 + imagePrice * 1000
    val free: Boolean get() = promptPerM == 0.0 && completionPerM == 0.0
}

data class KeyInfo(val label: String, val usage: Double, val limit: Double?) {
    val remaining: Double? get() = limit?.let { it - usage }
}

/**
 * Прямые запросы к OpenRouter со своим ключом пользователя: фото не проходят через сервер.
 * Промпт и схема ответа соответствуют формату серверной библиотеки.
 */
class OpenRouterClient(private val context: Context, private val settings: Settings) {
    private val client = OkHttpClient.Builder()
        .addNetworkInterceptor(P2pClient.cleartextGuard)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .build()
    /** Пусто в настройках — облако OpenRouter; иначе свой OpenAI-совместимый адрес (локальная модель). */
    private val isOpenRouter get() = settings.ocrBaseUrl.isBlank()
    private val base get() = settings.ocrBaseUrl.ifBlank { DEFAULT_BASE }
    private val cache get() = File(context.cacheDir, "openrouter-models.json")

    private fun get(url: String, key: String? = null): String {
        val b = Request.Builder().url(url)
        if (key != null) b.header("Authorization", "Bearer $key")
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw ApiException(r.code, errorText(r.code, text))
            return text
        }
    }

    private fun errorText(code: Int, body: String): String {
        val msg = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
        return when (code) {
            401 -> str(R.string.s_b49afed5)
            402 -> str(R.string.s_b2a7d77f)
            429 -> str(R.string.s_a3cc6d10)
            else -> "OpenRouter $code: ${msg ?: body.take(200)}"
        }
    }

    /** Модели с вводом изображений; список кешируется на сутки. */
    suspend fun models(force: Boolean = false): List<OrModel> = withContext(Dispatchers.IO) {
        val f = cache
        val text = if (!force && f.isFile && System.currentTimeMillis() - f.lastModified() < 24 * 3600_000L) f.readText()
        else get("$base/models").also { f.writeText(it) }
        json.parseToJsonElement(text).jsonObject["data"]!!.jsonArray.mapNotNull { el ->
            val m = el.jsonObject
            val inputs = m["architecture"]?.jsonObject?.get("input_modalities")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            if ("image" !in inputs) return@mapNotNull null
            val p = m["pricing"]?.jsonObject
            fun price(k: String) = p?.get(k)?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
            val params = m["supported_parameters"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            OrModel(
                id = m["id"]!!.jsonPrimitive.content,
                name = m["name"]?.jsonPrimitive?.contentOrNull ?: m["id"]!!.jsonPrimitive.content,
                promptPerM = price("prompt") * 1e6,
                completionPerM = price("completion") * 1e6,
                imagePrice = price("image"),
                structured = "structured_outputs" in params || "response_format" in params,
                contextLength = m["context_length"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0,
            )
        }.filter { it.promptPerM >= 0 && it.completionPerM >= 0 }.sortedBy { it.per1000Photos }
    }

    suspend fun keyInfo(key: String): KeyInfo = withContext(Dispatchers.IO) {
        val d = json.parseToJsonElement(get("$base/key", key)).jsonObject["data"]!!.jsonObject
        KeyInfo(
            label = d["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            usage = d["usage"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            limit = d["limit"]?.jsonPrimitive?.doubleOrNull,
        )
    }

    suspend fun extract(jpeg: ByteArray): ExtractResp = withContext(Dispatchers.IO) {
        // OpenRouter требует ключ; у локального сервера ключ необязателен.
        val key = if (isOpenRouter) settings.openRouterKey.ifBlank { throw ApiException(0, str(R.string.s_c84e1cac)) }
        else settings.openRouterKey
        val model = settings.ocrModel
        val structured = if (isOpenRouter) runCatching { models().firstOrNull { it.id == model }?.structured }.getOrNull() ?: true
        else settings.ocrStructured
        val body = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", SYSTEM_PROMPT) }
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", "Extract Wi-Fi credentials from this photo. Answer with JSON only.") }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)) }
                        }
                    }
                }
            }
            if (structured) putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") { put("name", "wifi_label"); put("strict", true); put("schema", SCHEMA) }
            }
            // Фото содержат пароли: только провайдеры OpenRouter без сохранения данных (локального сервера не касается).
            if (isOpenRouter) putJsonObject("provider") { put("data_collection", "deny"); put("require_parameters", structured) }
            put("temperature", 0)
            put("max_tokens", 2500)
        }
        val req = Request.Builder().url("$base/chat/completions")
            .apply {
                if (key.isNotBlank()) header("Authorization", "Bearer $key")
                if (isOpenRouter) header("X-Title", "stayConnect")
            }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val text = client.newCall(req).execute().use { r ->
            val t = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw ApiException(r.code, errorText(r.code, t))
            t
        }
        val root = json.parseToJsonElement(text).jsonObject
        root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull?.let { throw ApiException(502, "OpenRouter: $it") }
        val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: throw ApiException(502, str(R.string.s_95c1dc3d))
        parseModelOutput(content, root["model"]?.jsonPrimitive?.contentOrNull ?: model)
    }

    companion object {
        const val DEFAULT_MODEL = "google/gemini-3.1-flash-lite"
        const val DEFAULT_BASE = "https://openrouter.ai/api/v1"

        private val MAC = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

        /** Разбор ответа модели в формате серверной библиотеки. */
        fun parseModelOutput(content: String, model: String): ExtractResp {
            val cleaned = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) throw ApiException(502, str(R.string.s_0b6b6d6a))
            val obj = runCatching { json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject }
                .getOrElse { throw ApiException(502, str(R.string.s_0b6b6d6a)) }
            val nets = (obj["networks"] as? JsonArray).orEmpty().mapNotNull { el ->
                val n = el as? JsonObject ?: return@mapNotNull null
                fun s(k: String) = (n[k] as? JsonPrimitive)?.contentOrNull?.trim()
                val ssid = s("ssid")?.takeIf { it.isNotEmpty() && it.toByteArray().size <= 32 } ?: return@mapNotNull null
                val password = s("password")?.takeIf { it.isNotEmpty() }
                val bssid = s("bssid")?.uppercase()?.replace('-', ':')?.takeIf { MAC.matches(it) }
                val security = when (val sec = s("security")) {
                    "WPA", "WEP", "OPEN" -> sec
                    else -> if (password != null) "WPA" else "UNKNOWN"
                }
                ExtractedNetwork(ssid, password, security, bssid, s("band"), (n["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.0)
            }
            val isLabel = (obj["is_router_label"] as? JsonPrimitive)?.contentOrNull == "true"
            return ExtractResp(isLabel, nets, model, obj["router"] as? JsonObject)
        }

        private val SYSTEM_PROMPT by lazy { "You read photos of Wi-Fi routers, modems, ONT terminals and their labels/stickers, " +
            "and also photos/screenshots of Wi-Fi credential cards or settings screens.\n" +
            "Extract every Wi-Fi network whose name (SSID) is visible.\n" +
            "Rules:\n" +
            "- Copy SSID and password EXACTLY, character by character, preserving case. Carefully distinguish 0/O, 1/l/I, 5/S, 8/B, 2/Z.\n" +
            "- The Wi-Fi password is usually labeled \"Wireless Password\", \"WLAN Key\", \"Wi-Fi Key\", \"Network Key\", \"WPA Key\", \"PSK\", \"Password\", \"Пароль Wi-Fi\", \"Ключ сети\".\n" +
            "- A \"WPS PIN\" (usually 8 digits) is NOT the Wi-Fi password. Router web-admin login/password (e.g. \"admin/admin\", \"Username\", \"Login\") is NOT the Wi-Fi password — ignore it.\n" +
            "- If the label shows two SSIDs (e.g. 2.4 GHz and 5 GHz) return two networks; if one shared password is printed, use it for both. Set band to \"2.4\", \"5\", \"6\" or null.\n" +
            "- bssid: only a MAC printed as WLAN/Wi-Fi/Wireless MAC, or the only MAC on the label. Normalize to AA:BB:CC:DD:EE:FF. Otherwise null.\n" +
            "- security: \"WPA\" if a password is present (WPA/WPA2/WPA3), \"WEP\" only if explicitly WEP, \"OPEN\" if explicitly no password, else \"UNKNOWN\".\n" +
            "- confidence: 0..1, how sure you are that SSID and password are read correctly.\n" +
            "- If the photo has nothing to do with Wi-Fi credentials, set is_router_label=false and networks=[].\n" +
            ROUTER_PROMPT + "\n" +
            "Output JSON: {\"is_router_label\": bool, \"networks\": [{\"ssid\", \"password\", \"security\", \"bssid\", \"band\", \"confidence\"}], " +
            "\"router\": {\"is_network_device\", \"description\", \"wifi_standards\", \"bands\", \"macs\", " +
            ROUTER_STR_FIELDS.joinToString(", ") { "\"$it\"" } + "}}"
        }

        /** Сбор сведений об устройстве для библиотеки знаний. */
        private const val ROUTER_PROMPT =
            "Also fill \"router\" with everything you can learn about the network device in the photo, for a knowledge base of router models:\n" +
            "- is_network_device: true if a router, modem, ONT, mesh unit, repeater, access point or its label/box/manual is shown.\n" +
            "- device_type: one of router, modem, ont, mesh, repeater, access_point, switch, other; null if not a network device.\n" +
            "- manufacturer, model, hardware_version (e.g. \"V2.0\"), firmware_version, isp (operator branding, e.g. \"Rostelecom\", \"Beeline\"), serial_number, product_code (P/N, EAN), fcc_id, manufacture_date, country_of_origin, power_input (e.g. \"12V 1A\"), default_admin_url (e.g. \"192.168.0.1\", \"tplinkwifi.net\"), default_admin_login, default_admin_password: copy exactly as printed, null if not visible. Never guess.\n" +
            "- wifi_standards: e.g. [\"802.11ax\", \"Wi-Fi 6\", \"AC1200\"]; bands: e.g. [\"2.4\", \"5\"]; [] if unknown.\n" +
            "- macs: every MAC address on the label with its caption, e.g. {\"label\": \"WAN MAC\", \"mac\": \"AA:BB:CC:DD:EE:FF\"}.\n" +
            "- ports: visible ports and buttons (e.g. \"4×LAN 1G, WAN, USB 3.0, WPS/Reset\").\n" +
            "- other_text: all remaining legible text from the label, verbatim, one item per line — EXCEPT Wi-Fi passwords and WPS PIN.\n" +
            "- description: 2–4 sentences in Russian about the DEVICE ONLY: type, look (color, shape, antennas, LEDs, buttons, port layout), branding, label contents, condition. Do not mention people, rooms, furniture, location or other objects."

        private val ROUTER_STR_FIELDS = listOf(
            "device_type", "manufacturer", "model", "hardware_version", "firmware_version", "isp",
            "serial_number", "product_code", "fcc_id", "manufacture_date", "country_of_origin", "power_input",
            "default_admin_url", "default_admin_login", "default_admin_password", "ports", "other_text",
        )

        private val SCHEMA = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonArray("required") { add("is_router_label"); add("networks"); add("router") }
            putJsonObject("properties") {
                putJsonObject("is_router_label") { put("type", "boolean") }
                putJsonObject("router") {
                    put("type", "object")
                    put("additionalProperties", false)
                    putJsonArray("required") {
                        listOf("is_network_device", "description", "wifi_standards", "bands", "macs").forEach { add(it) }
                        ROUTER_STR_FIELDS.forEach { add(it) }
                    }
                    putJsonObject("properties") {
                        putJsonObject("is_network_device") { put("type", "boolean") }
                        putJsonObject("description") { put("type", "string") }
                        putJsonObject("wifi_standards") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                        putJsonObject("bands") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                        putJsonObject("macs") {
                            put("type", "array")
                            putJsonObject("items") {
                                put("type", "object")
                                put("additionalProperties", false)
                                putJsonArray("required") { add("label"); add("mac") }
                                putJsonObject("properties") {
                                    putJsonObject("label") { put("type", "string") }
                                    putJsonObject("mac") { put("type", "string") }
                                }
                            }
                        }
                        ROUTER_STR_FIELDS.forEach { f -> putJsonObject(f) { put("type", buildJsonArray { add("string"); add("null") }) } }
                    }
                }
                putJsonObject("networks") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        put("additionalProperties", false)
                        putJsonArray("required") { listOf("ssid", "password", "security", "bssid", "band", "confidence").forEach { add(it) } }
                        putJsonObject("properties") {
                            putJsonObject("ssid") { put("type", "string") }
                            putJsonObject("password") { put("type", buildJsonArray { add("string"); add("null") }) }
                            putJsonObject("security") { put("type", "string"); put("enum", buildJsonArray { listOf("WPA", "WEP", "OPEN", "UNKNOWN").forEach { add(it) } }) }
                            putJsonObject("bssid") { put("type", buildJsonArray { add("string"); add("null") }) }
                            putJsonObject("band") { put("type", buildJsonArray { add("string"); add("null") }) }
                            putJsonObject("confidence") { put("type", "number") }
                        }
                    }
                }
            }
        }
    }
}

