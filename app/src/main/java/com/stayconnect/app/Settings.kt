package com.stayconnect.app

import android.content.Context
import androidx.core.content.edit
import com.stayconnect.app.crypto.KeystoreBox

class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = p.getString("serverUrl", "").orEmpty()
        set(v) = p.edit { putString("serverUrl", v.trim().trimEnd('/')) }

    var registrationToken: String
        get() = p.getString("regToken", "").orEmpty()
        set(v) = p.edit { putString("regToken", v.trim()) }

    var displayName: String
        get() = p.getString("name", "").orEmpty()
        set(v) = p.edit { putString("name", v.trim()) }

    /** Для какого сервера и имени уже выполнена регистрация. */
    var registeredAs: String
        get() = p.getString("registeredAs", "").orEmpty()
        set(v) = p.edit { putString("registeredAs", v) }

    /** Свои записи переведены в объекты сети (версия 4). */
    var networkRecords: Boolean
        get() = p.getBoolean("networkRecords", false)
        set(v) = p.edit { putBoolean("networkRecords", v) }

    var lastSeq: Long
        get() = p.getLong("lastSeq", 0)
        set(v) = p.edit { putLong("lastSeq", v) }

    var lastSyncAt: Long
        get() = p.getLong("lastSyncAt", 0)
        set(v) = p.edit { putLong("lastSyncAt", v) }

    var lastSyncError: String?
        get() = p.getString("lastSyncError", null)
        set(v) = p.edit { putString("lastSyncError", v) }

    var wigleName: String
        get() = p.getString("wigleName", "").orEmpty()
        set(v) = p.edit { putString("wigleName", v.trim()) }

    var wigleToken: String
        get() = p.getString("wigleToken", null)?.let {
            String(KeystoreBox.open(it), Charsets.UTF_8)
        }.orEmpty()
        set(v) = p.edit {
            if (v.isBlank()) remove("wigleToken") else putString("wigleToken", KeystoreBox.seal(v.trim().toByteArray()))
        }

    val wigleConfigured: Boolean get() = wigleName.isNotBlank() && wigleToken.isNotBlank()

    /** Свой ключ OpenRouter: если задан, фото распознаются напрямую, минуя сервер. */
    var openRouterKey: String
        get() = p.getString("orKey", null)?.let { String(KeystoreBox.open(it), Charsets.UTF_8) }.orEmpty()
        set(v) = p.edit { if (v.isBlank()) remove("orKey") else putString("orKey", KeystoreBox.seal(v.trim().toByteArray())) }

    /** Модель для распознавания (id OpenRouter или имя локальной модели). */
    var ocrModel: String
        get() = p.getString("ocrModel", null) ?: com.stayconnect.app.net.OpenRouterClient.DEFAULT_MODEL
        set(v) = p.edit { putString("ocrModel", v) }

    /** Свой адрес OpenAI-совместимого API (локальная модель, напр. Ollama/LM Studio). Пусто — OpenRouter. */
    var ocrBaseUrl: String
        get() = p.getString("ocrBaseUrl", "").orEmpty()
        set(v) = p.edit { putString("ocrBaseUrl", v.trim().trimEnd('/')) }

    /** Разрешать отправку снимков узлам распознавания в P2P-сети. */
    var ocrNetworkEnabled: Boolean
        get() = p.getBoolean("ocrNetworkEnabled", false)
        set(v) = p.edit { putBoolean("ocrNetworkEnabled", v) }

    /** Запрашивать строгий JSON (response_format). Выключить для локальных моделей без его поддержки. */
    var ocrStructured: Boolean
        get() = p.getBoolean("ocrStructured", true)
        set(v) = p.edit { putBoolean("ocrStructured", v) }

    /** Распознавать фото других участников (постоянный узел со своим ключом OpenRouter). */
    var ocrServe: Boolean
        get() = p.getBoolean("ocrServe", false)
        set(v) = p.edit { putBoolean("ocrServe", v) }

    /** Сколько снимков в сутки принимать от одного участника. */
    var ocrServePerUser: Int
        get() = p.getInt("ocrServePerUser", 10)
        set(v) = p.edit { putInt("ocrServePerUser", v.coerceIn(1, 10000)) }

    /**
     * Язык интерфейса: "" — как в системе, "en", "ru".
     * Пока пользователь ничего не выбирал — русский: приложение русскоязычное (журнал, подписи),
     * иначе на одном экране смешиваются английский интерфейс и русские сообщения журнала.
     */
    var language: String
        get() = if (p.contains("language")) p.getString("language", "").orEmpty() else DEFAULT_LANGUAGE
        set(v) = p.edit { putString("language", v) }

    /** Простой режим для обычных пользователей: один экран с главными действиями. */
    var simpleMode: Boolean
        get() = p.getBoolean("simpleMode", true)
        set(v) = p.edit { putBoolean("simpleMode", v) }

    /** Согласие отправлять снимки роутеров в библиотеку знаний на сервере. */
    var libraryShare: Boolean
        get() = p.getBoolean("libraryShare", false)
        set(v) = p.edit { putBoolean("libraryShare", v) }

    var ocrPrefilter: Boolean
        get() = p.getBoolean("ocrPrefilter", true)
        set(v) = p.edit { putBoolean("ocrPrefilter", v) }

    var autoWigleLookup: Boolean
        get() = p.getBoolean("autoWigle", false)
        set(v) = p.edit { putBoolean("autoWigle", v) }

    /** Ключ нотариуса (hex), закрепляется при первом подключении. */
    var notaryKey: String?
        get() = p.getString("notaryKey", null)
        set(v) = p.edit { putString("notaryKey", v) }

    var notaryInfoHex: String?
        get() = p.getString("notaryInfo", null)
        set(v) = p.edit { putString("notaryInfo", v) }

    /** Whether the elected local notary temporarily owns the active ledger selection. */
    var electionNotaryOverride: Boolean
        get() = p.getBoolean("electionNotaryOverride", false)
        set(v) = p.edit { putBoolean("electionNotaryOverride", v) }

    var electionFallbackNotaryKey: String?
        get() = p.getString("electionFallbackNotaryKey", null)
        set(v) = p.edit { putString("electionFallbackNotaryKey", v) }

    var electionFallbackNotaryInfoHex: String?
        get() = p.getString("electionFallbackNotaryInfo", null)
        set(v) = p.edit { putString("electionFallbackNotaryInfo", v) }

    /** Телефон сам ведёт журнал (нотариус своей сети). */
    var notaryEnabled: Boolean
        get() = p.getBoolean("notaryEnabled", false)
        set(v) = p.edit { putBoolean("notaryEnabled", v) }

    /** Секретный ключ нотариуса этого телефона (hex 32-байтный seed Ed25519). Его публичная часть — ключ сети. */
    var notaryOwnSeed: String?
        get() = getSeedSecret("notaryOwnSeed")
        set(v) = setSeedSecret("notaryOwnSeed", v)

    /** Ключ узла для выборов нотариуса (hex seed Ed25519): им подписываются пульс и голоса. */
    var electionSeed: String?
        get() = getSeedSecret("electionSeed")
        set(v) = setSeedSecret("electionSeed", v)

    private fun getSeedSecret(key: String): String? {
        val stored = p.getString(key, null) ?: return null
        if (stored.startsWith(ENCRYPTED_SEED_PREFIX)) {
            return String(KeystoreBox.open(stored.removePrefix(ENCRYPTED_SEED_PREFIX)), Charsets.UTF_8)
        }
        val sealed = ENCRYPTED_SEED_PREFIX + KeystoreBox.seal(stored.toByteArray(Charsets.UTF_8))
        check(p.edit().putString(key, sealed).commit()) { "Could not persist encrypted setting: $key" }
        return stored
    }

    private fun setSeedSecret(key: String, value: String?) = p.edit {
        if (value == null) remove(key)
        else putString(key, ENCRYPTED_SEED_PREFIX + KeystoreBox.seal(value.toByteArray(Charsets.UTF_8)))
    }

    /** Сети баллов (ключи нотариусов), где это устройство уже зарегистрировано: «ключ|мой id». */
    var registeredNotaries: Set<String>
        get() = p.getStringSet("registeredNotaries", emptySet()).orEmpty()
        set(v) = p.edit { putStringSet("registeredNotaries", v) }

    var serverIndexSince: Long
        get() = p.getLong("serverIndexSince", 0)
        set(v) = p.edit { putLong("serverIndexSince", v) }

    var nodePersistent: Boolean
        get() = p.getBoolean("nodePersistent", false)
        set(v) = p.edit { putBoolean("nodePersistent", v) }

    var yggUsePublicPeers: Boolean
        get() = p.getBoolean("yggUsePublicPeers", true)
        set(v) = p.edit { putBoolean("yggUsePublicPeers", v) }

    /** One TCP peer URI per line, e.g. tcp://peer.example:12345. */
    var yggManualPeers: String
        get() = p.getString("yggManualPeers", "").orEmpty()
        set(v) = p.edit { putString("yggManualPeers", v) }

    /** Desired number of outbound Ygg peer connections (1..32). */
    var yggTargetPeers: Int
        get() = p.getInt("yggTargetPeers", 3).coerceIn(1, 32)
        set(v) = p.edit { putInt("yggTargetPeers", v.coerceIn(1, 32)) }

    /** TCP connect and candidate-probe timeout, in seconds (2..30). */
    var yggPeerTimeoutSeconds: Int
        get() = p.getInt("yggPeerTimeoutSeconds", 15).coerceIn(2, 30)
        set(v) = p.edit { putInt("yggPeerTimeoutSeconds", v.coerceIn(2, 30)) }

    /** Ygg overlay quality/routing recheck interval, in seconds (10..3600). */
    var yggQualityIntervalSeconds: Int
        get() = p.getInt("yggQualityIntervalSeconds", 300).coerceIn(10, 3600)
        set(v) = p.edit { putInt("yggQualityIntervalSeconds", v.coerceIn(10, 3600)) }

    var yggRespondToPings: Boolean
        get() = p.getBoolean("yggRespondToPings", false)
        set(v) = p.edit { putBoolean("yggRespondToPings", v) }

    var lastCrawlAt: Long
        get() = p.getLong("lastCrawlAt", 0)
        set(v) = p.edit { putLong("lastCrawlAt", v) }

    /** Доступы к сетям рядом, за которые ещё не засчитано использование: uuid записи → номер квитанции. */
    var pendingUses: Map<String, Long>
        get() = p.getString("pendingUses", null)?.split(';')?.mapNotNull { e ->
            e.split('=').takeIf { it.size == 2 }?.let { (k, v) -> v.toLongOrNull()?.let { k to it } }
        }?.toMap().orEmpty()
        set(v) = p.edit { putString("pendingUses", v.entries.joinToString(";") { "${it.key}=${it.value}" }) }

    /** Замеры сигнала Wi-Fi, пока приложение открыто. */
    var signalRecording: Boolean
        get() = p.getBoolean("signalRecording", true)
        set(v) = p.edit { putBoolean("signalRecording", v) }

    var lastCrawlSummary: String?
        get() = p.getString("lastCrawlSummary", null)
        set(v) = p.edit { putString("lastCrawlSummary", v) }

    /** Как часто фоновое обновление и синхронизация, минут (15, 30, 60). */
    var backgroundIntervalMin: Int
        get() = p.getInt("bgInterval", 15).coerceIn(15, 240)
        set(v) = p.edit { putInt("bgInterval", v.coerceIn(15, 240)) }

    /** Как часто мерить сигнал Wi-Fi, секунд (30, 60, 120, 300). */
    var signalIntervalSec: Int
        get() = p.getInt("signalInterval", 60)
        set(v) = p.edit { putInt("signalInterval", v.coerceIn(30, 600)) }

    /** Экономный режим: обход сети и замеры сигнала не запускаются на низком заряде. */
    var batterySaver: Boolean
        get() = p.getBoolean("batterySaver", false)
        set(v) = p.edit { putBoolean("batterySaver", v) }

    var libraryStopReason: String?
        get() = p.getString("libraryStop", null)
        set(v) = p.edit { putString("libraryStop", v) }

    companion object {
        private const val ENCRYPTED_SEED_PREFIX = "enc:"

        /** Язык по умолчанию, пока пользователь не выбрал свой. */
        const val DEFAULT_LANGUAGE = "ru"
    }
}
