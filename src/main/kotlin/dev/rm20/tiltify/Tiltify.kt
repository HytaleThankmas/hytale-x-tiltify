package dev.rm20.tiltify

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.hypixel.hytale.server.core.util.Config
import com.sun.net.httpserver.HttpServer
import dev.rm20.tiltify.config.TiltifyConfig
import dev.rm20.tiltify.api.TiltifyAPI
import dev.rm20.tiltify.api.TiltifyProvider
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.subscribeToTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.unsubscribeFromTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.TiltifyWebhook
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.util.concurrent.Executors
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

    val api: TiltifyAPI by lazy { TiltifyProvider(database,httpClient) }
    companion object {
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

        database = TiltifyDonationsDatabase()
    }

    override fun start() {
        LOGGER.at(Level.INFO).log("Starting Hytale x Tiltify!")
        startWebhookServer()
        if (config.autoSubscribeOnStart) {
            subscribeToTiltify()
        }
    }

    override fun shutdown() {
        LOGGER.at(Level.INFO).log("Shutting down Hytale x Tiltify!")
        if (config.autoUnsubscribeOnShutdown) {
            unsubscribeFromTiltify()
        }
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
