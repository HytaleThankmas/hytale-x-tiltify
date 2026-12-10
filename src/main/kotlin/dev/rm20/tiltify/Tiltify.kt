package dev.rm20.tiltify

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.HytaleServer
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.hypixel.hytale.server.core.util.Config
import com.melodic.thankmasnet.LeaderLock
import com.melodic.thankmasnet.ThankmasNet
import com.sun.net.httpserver.HttpServer
import dev.rm20.tiltify.api.TiltifyAPI
import dev.rm20.tiltify.api.TiltifyProvider
import dev.rm20.tiltify.config.TiltifyConfig
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.iEvent.TiltifyDonationEvent
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.subscribeToTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.unsubscribeFromTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.TiltifyWebhook
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level

class Tiltify(init: JavaPluginInit) : JavaPlugin(init) {

    private val configWrapper: Config<TiltifyConfig> = this.withConfig(TiltifyConfig.KEY, TiltifyConfig.CODEC)
    val config: TiltifyConfig
        get() = configWrapper.get()

    lateinit var database: TiltifyDonationsDatabase
        private set

    val httpClient by lazy {
        TiltifyHttpClient(
            clientId = config.clientId,
            clientSecret = config.clientSecret
        )
    }

    private var httpServer: HttpServer? = null
    private var leaderLock: LeaderLock? = null
    private var leaderCheckTask: ScheduledFuture<*>? = null
    private val subscribedAsLeader = AtomicBoolean(false)

    val api: TiltifyAPI by lazy { TiltifyProvider(database, httpClient) }

    companion object {
        const val DONATION_BUS_TOPIC = TiltifyDonationsDatabase.DONATION_BUS_TOPIC
        const val LEADER_NAME = "tiltify.webhook"

        @JvmStatic
        lateinit var instance: Tiltify
            private set

        val LOGGER: HytaleLogger = HytaleLogger.forEnclosingClass()
        val httpClient = HttpClient.newHttpClient()

        fun getApi(): TiltifyAPI {
            return instance.api
        }
    }

    init {
        instance = this
    }

    override fun setup() {
        LOGGER.at(Level.INFO).log("Setting up Hytale x Tiltify!")
        configWrapper.save()
        configWrapper.load()

        database = TiltifyDonationsDatabase(ThankmasNet.get().core().db())
    }

    override fun start() {
        LOGGER.at(Level.INFO).log("Starting Hytale x Tiltify!")
        val netCore = ThankmasNet.get().core()

        netCore.bus().subscribe(DONATION_BUS_TOPIC, TiltifyDonationEvent::class.java) { event ->
            netCore.ioExecutor().execute {
                HytaleServer.get().eventBus.dispatchFor(TiltifyDonationEvent::class.java).dispatch(event)
            }
        }

        val lock = netCore.leader(LEADER_NAME)
        leaderLock = lock

        startWebhookServer()
        if (config.autoSubscribeOnStart) {
            leaderCheckTask = netCore.scheduler().scheduleAtFixedRate({
                try {
                    if (lock.isLeader) {
                        if (subscribedAsLeader.compareAndSet(false, true)) {
                            LOGGER.at(Level.INFO).log("Acquired Tiltify webhook leadership; subscribing to Tiltify...")
                            subscribeToTiltify()
                        }
                    } else {
                        subscribedAsLeader.set(false)
                    }
                } catch (e: Exception) {
                    LOGGER.at(Level.WARNING).log("Error during Tiltify leader subscription check", e)
                }
            }, 0, 5, TimeUnit.SECONDS)
        }
    }

    override fun shutdown() {
        LOGGER.at(Level.INFO).log("Shutting down Hytale x Tiltify!")
        leaderCheckTask?.cancel(false)
        if (config.autoUnsubscribeOnShutdown && leaderLock?.isLeader == true) {
            unsubscribeFromTiltify()
        }
        leaderLock?.close()
        stopWebhookServer()
    }

    private fun startWebhookServer() {
        try {
            httpServer = HttpServer.create(InetSocketAddress(config.serverPort), 0).apply {
                createContext("/webhooks/tiltify", TiltifyWebhook.TiltifyWebhookHandler(database))
                executor = Executors.newCachedThreadPool()
                start()
            }
            LOGGER.at(Level.INFO).log("Tiltify Webhook listener started on port ${config.serverPort}")
        } catch (e: IOException) {
            LOGGER.at(Level.SEVERE).log("Failed to start HTTP server", e)
        }
    }

    private fun stopWebhookServer() {
        httpServer?.stop(0)
        LOGGER.at(Level.INFO).log("Tiltify Webhook listener stopped.")
    }
}
