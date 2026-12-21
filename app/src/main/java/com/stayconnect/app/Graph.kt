package com.stayconnect.app

import com.stayconnect.app.p2p.toHex

import android.app.Application
import android.content.Context
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.crypto.IdentityStore
import com.stayconnect.app.data.AppDatabase
import com.stayconnect.app.data.Repository
import com.stayconnect.app.p2p.BlockStore
import com.stayconnect.app.p2p.Crawler
import com.stayconnect.app.p2p.CrawlWorker
import com.stayconnect.app.p2p.Market
import com.stayconnect.app.p2p.NodeService
import com.stayconnect.app.p2p.NotaryClient
import com.stayconnect.app.p2p.NotaryCore
import com.stayconnect.app.p2p.YggNode
import com.stayconnect.app.p2p.hexToBytes
import com.stayconnect.app.p2p.P2pClient
import com.stayconnect.app.p2p.P2pDatabase
import com.stayconnect.app.p2p.ServerRegistry
import com.stayconnect.app.photo.PhotoAnalyzer
import com.stayconnect.app.sync.SyncEngine
import com.stayconnect.app.sync.SyncWorker
import com.stayconnect.app.wigle.WigleClient
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import java.io.File

/** Простейший контейнер зависимостей приложения. */
object Graph {
    lateinit var app: Context; private set
    val db by lazy { AppDatabase.get(app) }
    val settings by lazy { Settings(app) }
    val identity: Identity get() = IdentityStore.get(app)
    val repo by lazy { Repository(db, settings) { identity } }
    val sync: SyncEngine by lazy { SyncEngine(db, settings, p2pDao, { blocks }, { dist }) { identity } }
    val wigle by lazy { WigleClient(settings) }
    val analyzer by lazy { PhotoAnalyzer(app, settings) }
    val openRouter by lazy { com.stayconnect.app.net.OpenRouterClient(app, settings) }

    // Распределённая сеть поверх Yggdrasil
    /** База распределённой сети — нужна и для служебных операций (упаковка файла). */
    val p2pDatabase by lazy { P2pDatabase.get(app) }
    val p2pDao by lazy { p2pDatabase.dao() }
    val blocks: BlockStore by lazy {
        BlockStore(app, p2pDao, { dist.membershipStatus(it) }, { identity.signPub.toHex() }) {
            db.networks().hasSavedDataKey(it)
        }
    }
    val p2pClient by lazy { P2pClient() }
    val servers by lazy { ServerRegistry(p2pDao, p2pClient, settings) }
    val notary by lazy { NotaryClient(app, p2pClient, settings, servers, p2pDao) { identity } }
    val dist: com.stayconnect.app.p2p.DistService by lazy {
        com.stayconnect.app.p2p.DistService({ market }, notary, servers, p2pDao, { blocks }, p2pClient,
            com.stayconnect.app.p2p.LibraryIndex(p2pDao, blocks), settings) { identity }
    }
    val market: Market by lazy { Market(app, p2pDao, blocks, p2pClient, notary, settings, db, { identity }, { crawler }) { servers } }
    val crawler: Crawler by lazy {
        Crawler(app, p2pDao, blocks, p2pClient, settings, { identity }, { market }, { servers }) {
            dist.update()
            runCatching { dist.autoGrantKeys() } // админ-узел: оплатившим выдать ключ БД автоматически
            sync.syncNow()
            com.stayconnect.app.wifi.SignalRecorder.ingest()
        }
    }

    /** Движок нотариуса (общее Rust-ядро), если этот телефон сам ведёт журнал своей сети. */
    @Volatile
    var notaryEngine: NotaryCore? = null
        private set

    /** Телефон является репликой и никогда не создаёт записывающий движок нотариуса. */
    suspend fun startNotaryEngine() {
        throw IllegalStateException("Phone nodes cannot be notary engines")

        val seedHex = settings.notaryOwnSeed ?: run {
            val s = com.google.crypto.tink.subtle.Random.randBytes(32)
            settings.notaryOwnSeed = s.toHex()
            s.toHex()
        }
        notaryEngine?.close()
        val core = NotaryCore.open(seedHex.hexToBytes(), identity.signPub.toHex())
        core.load(p2pDao.ledger(core.notaryHex).map { it.raw })
        notaryEngine = core
        YggNode.notary = true
        if (!settings.electionNotaryOverride) {
            settings.electionFallbackNotaryKey = settings.notaryKey
            settings.electionFallbackNotaryInfoHex = settings.notaryInfoHex
            settings.electionNotaryOverride = true
        }
        settings.notaryKey = core.notaryHex
        settings.notaryInfoHex = core.info().toHex()

        YggNode.address?.let { address ->
            val localServer = p2pClient.nodeUrl(address, YggNode.STORE_PORT)
            runCatching {
                servers.add(localServer, com.stayconnect.app.p2p.ServerRegistry.SOURCE_FOUND)
            }.onFailure { AppLog.w("notary", "could not register local server: ${it.message}") }
        }
    }

    /**
     * Этот узел избран нотариусом: телефон становится собственным сервером баллов.
     * Журнал остаётся отдельным от журналов других нотариусов.
     */
    suspend fun becomeNotary() {
        startNotaryEngine()
        runCatching { servers.chooseActiveIfNeeded() }
        runCatching { market.refreshLedger() }
        runCatching { dist.update() }
            .onFailure { AppLog.w("notary", "could not update administration state: ${it.message}") }
        runCatching { crawler.crawl() }
            .onFailure { AppLog.w("notary", "P2P sync after election failed: ${it.message}") }
    }

    fun stopNotaryEngine() {
        notaryEngine?.close()
        notaryEngine = null
        YggNode.notary = false
        if (settings.electionNotaryOverride) {
            settings.notaryKey = settings.electionFallbackNotaryKey
            settings.notaryInfoHex = settings.electionFallbackNotaryInfoHex
            settings.electionFallbackNotaryKey = null
            settings.electionFallbackNotaryInfoHex = null
            settings.electionNotaryOverride = false
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        Lang.init(app)
    }
}

class StayConnectApp : Application() {
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Configuration.getInstance().apply {
            userAgentValue = packageName
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        }
        SyncWorker.schedulePeriodic(this)
        CrawlWorker.schedule(this)
        if (Graph.settings.nodePersistent || Graph.settings.notaryEnabled) runCatching { NodeService.setEnabled(this, true) }
        // Участвует в выборах: движок нотариуса запустится, только если этот узел изберут.
        // Android is replica-only; never start the writable election role on app startup.
        Graph.settings.notaryEnabled = false
    }
}
