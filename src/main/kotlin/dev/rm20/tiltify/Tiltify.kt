package dev.rm20.tiltify

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.HytaleServer
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.event.events.player.PlayerReadyEvent
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.util.Config
import com.melodic.thankmasnet.LeaderLock
import com.melodic.thankmasnet.ThankmasNet
import com.sun.net.httpserver.HttpServer
import dev.rm20.tiltify.api.TiltifyAPI
import dev.rm20.tiltify.api.TiltifyProvider
import dev.rm20.tiltify.commands.LinkCommand
import dev.rm20.tiltify.commands.TiltifyCommand
import dev.rm20.tiltify.config.TiltifyConfig
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.LinkedTiltifyAccount
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.iEvent.TiltifyAccountLinkEvent
import dev.rm20.tiltify.iEvent.TiltifyDonationEvent
import dev.rm20.tiltify.tiltifyAPI.http.CampaignAPI
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient
import dev.rm20.tiltify.tiltifyAPI.oauth.TiltifyOAuthService
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.subscribeToTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.SubscribeManager.unsubscribeFromTiltify
import dev.rm20.tiltify.tiltifyAPI.webhook.TiltifyWebhook
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.util.UUID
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

    val oauthService by lazy {
        TiltifyOAuthService(database, httpClient)
    }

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
    private val syncedOnStart = AtomicBoolean(false)

    val api: TiltifyAPI by lazy { TiltifyProvider(database, httpClient, config.isTeamCampaign) }

    companion object {
        const val DONATION_BUS_TOPIC = TiltifyDonationsDatabase.DONATION_BUS_TOPIC
        const val ACCOUNT_LINK_EVENT_BUS_TOPIC = TiltifyOAuthService.ACCOUNT_LINK_EVENT_BUS_TOPIC
        const val LEADER_NAME = "tiltify.webhook"

        @JvmStatic
        lateinit var instance: Tiltify
            private set

        val LOGGER: HytaleLogger = HytaleLogger.forEnclosingClass()
        val httpClient = HttpClient.newHttpClient()

        fun getApi(): TiltifyAPI {
            return instance.api
        }

        fun publishAccountLinkEvent(
            database: TiltifyDonationsDatabase,
            account: LinkedTiltifyAccount
        ) {
            val stats = database.getDonationStatsByUuid(account.hytaleUuid)
            val event = TiltifyAccountLinkEvent(
                hytaleUuid = account.hytaleUuid,
                hytaleUsername = account.hytaleUsername,
                tiltifyUserId = account.tiltifyUserId,
                tiltifyUsername = account.tiltifyUsername,
                hasDonated = account.hasDonated || stats.donationCount > 0,
                donationCount = stats.donationCount,
                totalDonated = stats.totalDonated
            )
            runCatching {
                ThankmasNet.get().core().bus().publish(ACCOUNT_LINK_EVENT_BUS_TOPIC, event)
            }.onFailure { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to publish TiltifyAccountLinkEvent")
            }
        }
    }

    init {
        instance = this
    }

    override fun setup() {
        LOGGER.at(Level.INFO).log("Setting up Hytale x Tiltify!")
        configWrapper.save()
        configWrapper.load()

        val netCore = ThankmasNet.get().core()
        database = TiltifyDonationsDatabase(netCore.db())

        commandRegistry.registerCommand(LinkCommand(database, oauthService, netCore.ioExecutor()))
        commandRegistry.registerCommand(TiltifyCommand(database, oauthService, netCore.ioExecutor()))
    }

    override fun start() {
        LOGGER.at(Level.INFO).log("Starting Hytale x Tiltify!")
        val netCore = ThankmasNet.get().core()

        netCore.bus().subscribe(DONATION_BUS_TOPIC, TiltifyDonationEvent::class.java) { event ->
            netCore.ioExecutor().execute {
                HytaleServer.get().eventBus.dispatchFor(TiltifyDonationEvent::class.java).dispatch(event)
            }
        }

        netCore.bus().subscribe(ACCOUNT_LINK_EVENT_BUS_TOPIC, TiltifyAccountLinkEvent::class.java) { event ->
            netCore.ioExecutor().execute {
                HytaleServer.get().eventBus.dispatchFor(TiltifyAccountLinkEvent::class.java).dispatch(event)
            }
        }

        netCore.bus().subscribe(
            TiltifyOAuthService.LINK_BUS_TOPIC,
            TiltifyOAuthService.AccountLinkNotice::class.java
        ) { notice ->
            val uuid = runCatching { UUID.fromString(notice.hytaleUuid) }.getOrNull() ?: return@subscribe
            val player = Universe.get().getPlayer(uuid) ?: return@subscribe
            val msg = if (notice.linked) {
                val extra = if (notice.donationCount > 0) {
                    String.format(
                        " Found %d donation%s totaling $%.2f and linked to account!",
                        notice.donationCount,
                        if (notice.donationCount == 1) "" else "s",
                        notice.totalDonated
                    )
                } else {
                    ""
                }
                Message.raw("[Tiltify] Your Hytale account is now linked to Tiltify (${notice.tiltifyDisplay})!$extra")
                    .color("#55FF55")
            } else {
                Message.raw("[Tiltify] Your Tiltify account link (${notice.tiltifyDisplay}) has been removed by an administrator.")
                    .color("#FFAA00")
            }
            player.sendMessage(msg)
        }

        netCore.bus().subscribe(
            TiltifyOAuthService.NAME_CLAIM_BUS_TOPIC,
            TiltifyOAuthService.PendingNameClaim::class.java
        ) { claim ->
            val matchedPlayer = Universe.get().players.firstOrNull {
                it.username.equals(claim.donorName, ignoreCase = true)
            } ?: return@subscribe
            sendPendingNameClaimPrompt(matchedPlayer, claim)
        }

        eventRegistry.registerGlobal(PlayerReadyEvent::class.java) { event ->
            val ref = event.player.reference ?: return@registerGlobal
            val playerRef = ref.store.getComponent(ref, PlayerRef.getComponentType()) ?: return@registerGlobal
            val world = event.player.world
            netCore.ioExecutor().execute {
                val unlinked = database.findUnlinkedDonationsByName(playerRef.username)
                if (unlinked.isEmpty()) return@execute
                val total = unlinked.sumOf { it.totalAmount }
                val first = unlinked.first()
                val claim = TiltifyOAuthService.PendingNameClaim(
                    donorName = first.donorName,
                    emailHash = first.emailHash,
                    amount = total,
                    currency = "USD"
                )
                if (world != null) {
                    world.execute { sendPendingNameClaimPrompt(playerRef, claim) }
                } else {
                    sendPendingNameClaimPrompt(playerRef, claim)
                }
            }
        }

        val lock = netCore.leader(LEADER_NAME)
        leaderLock = lock

        startWebhookServer()
        leaderCheckTask = netCore.scheduler().scheduleAtFixedRate({
            try {
                if (lock.isLeader) {
                    if (config.autoSubscribeOnStart && subscribedAsLeader.compareAndSet(false, true)) {
                        LOGGER.at(Level.INFO).log("Acquired Tiltify webhook leadership; subscribing to Tiltify...")
                        subscribeToTiltify()
                    }
                    if (syncedOnStart.compareAndSet(false, true)) {
                        netCore.ioExecutor().execute { syncMissedDonations() }
                    }
                } else {
                    subscribedAsLeader.set(false)
                }
            } catch (e: Exception) {
                LOGGER.at(Level.WARNING).log("Error during Tiltify leader check", e)
            }
        }, 0, 5, TimeUnit.SECONDS)
    }

    private fun syncMissedDonations() {
        val campaignId = config.eventId.trim()
        if (campaignId.isEmpty() || campaignId == "YOUR_CAMPAIGN_OR_EVENT_ID" || config.clientId == "YOUR_CLIENT_ID") {
            return
        }
        try {
            val donations = CampaignAPI(httpClient, config.isTeamCampaign).getCampaignDonations(campaignId).join()
            var insertedCount = 0
            for (d in donations) {
                if (database.donationExists(d.id)) continue
                val linkedAccount = d.donorName.takeIf { it.isNotBlank() && it != "Anonymous" }
                    ?.let { database.getLinkedAccountByTiltifyUsername(it) }
                val backupUsername = if (linkedAccount == null) {
                    database.extractBackupUsername(d.reward, config.backupUsernameRewardId)
                } else {
                    null
                }
                val result = database.saveDonation(
                    email = null,
                    name = d.donorName,
                    uuid = linkedAccount?.hytaleUuid,
                    username = linkedAccount?.hytaleUsername,
                    donation = DonationData(
                        id = d.id,
                        amount = d.amount,
                        currency = d.currency,
                        comment = d.comment,
                        reward = d.reward,
                        timestamp = d.timestamp
                    )
                )
                if (result == TiltifyDonationsDatabase.SaveResult.SUCCESS) {
                    insertedCount++
                }
            }
            LOGGER.at(Level.INFO).log("Startup Tiltify donation sync complete: checked ${donations.size}, backfilled $insertedCount missed donation(s).")
        } catch (e: Exception) {
            LOGGER.at(Level.WARNING).withCause(e).log("Failed startup Tiltify donation sync for campaign $campaignId")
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

    private fun sendPendingNameClaimPrompt(playerRef: PlayerRef, claim: TiltifyOAuthService.PendingNameClaim) {
        val formattedAmount = String.format("%.2f %s", claim.amount, claim.currency)
        playerRef.sendMessage(
            Message.join(
                Message.raw("[Tiltify] ").color("#55FFFF"),
                Message.raw("A donation from '${claim.donorName}' ($formattedAmount) matched your username! ")
                    .color("#FFAA00"),
                Message.raw("Run /tiltify confirm").color("#55FF55").bold(true),
                Message.raw(" to link it to your account.").color("#FFAA00")
            )
        )
    }

    private fun startWebhookServer() {
        try {
            val callbackPath = config.oauthCallbackPath.let { if (it.startsWith("/")) it else "/$it" }
            httpServer = HttpServer.create(InetSocketAddress(config.serverPort), 0).apply {
                createContext("/webhooks/tiltify", TiltifyWebhook.TiltifyWebhookHandler(database))
                createContext(callbackPath, oauthService.CallbackHandler())
                executor = Executors.newCachedThreadPool()
                start()
            }
            LOGGER.at(Level.INFO).log("Tiltify HTTP listener started on port ${config.serverPort} (webhook: /webhooks/tiltify, oauth: $callbackPath)")
        } catch (e: IOException) {
            LOGGER.at(Level.SEVERE).log("Failed to start HTTP server", e)
        }
    }

    private fun stopWebhookServer() {
        httpServer?.stop(0)
        LOGGER.at(Level.INFO).log("Tiltify Webhook listener stopped.")
    }
}
