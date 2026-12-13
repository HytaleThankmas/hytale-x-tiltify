package dev.rm20.tiltify.commands

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.AbstractCommand
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractCommandCollection
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.melodic.thankmasnet.ThankmasNet
import dev.rm20.tiltify.Tiltify
import dev.rm20.tiltify.Tiltify.Companion.LOGGER
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.tiltifyAPI.oauth.TiltifyOAuthService
import dev.rm20.tiltify.ui.TiltifyDonationsAdminPage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.logging.Level
import javax.annotation.Nonnull

private fun sendTiltifyLinkPrompt(
    playerRef: PlayerRef,
    database: TiltifyDonationsDatabase,
    oauthService: TiltifyOAuthService,
    ioExecutor: ExecutorService
) {
    val uuid = playerRef.uuid
    val username = playerRef.username

    CompletableFuture.runAsync({
        val existing = database.getLinkedAccountByUuid(uuid)
        if (existing != null && existing.tiltifyUserId != null) {
            val tiltifyDisplay = existing.tiltifyUsername ?: existing.tiltifyUserId
            playerRef.sendMessage(
                Message.raw("[Tiltify] Your Hytale account is already linked to Tiltify ($tiltifyDisplay).")
                    .color("#FFAA00")
            )
            return@runAsync
        }

        val authorizeUrl = oauthService.createAuthorizationUrl(uuid, username)
        val message = Message.join(
            Message.raw("[Tiltify] ").color("#55FFFF"),
            Message.raw("Click here to link your Tiltify account")
                .color("#55FF55")
                .bold(true)
                .link(authorizeUrl),
            Message.raw(" (expires in 10 minutes).").color("#AAAAAA")
        )
        playerRef.sendMessage(message)
    }, ioExecutor).exceptionally { ex ->
        LOGGER.at(Level.WARNING).withCause(ex).log("Failed to create Tiltify OAuth link for $username ($uuid)")
        playerRef.sendMessage(
            Message.raw("[Tiltify] Failed to generate link URL. Please try again later.").color("#FF5555")
        )
        null
    }
}

class LinkCommand(
    private val database: TiltifyDonationsDatabase,
    private val oauthService: TiltifyOAuthService,
    private val ioExecutor: ExecutorService
) : AbstractPlayerCommand("link", "Link your Hytale account to Tiltify") {

    init {
        requireNoPermission()
    }

    override fun execute(
        @Nonnull context: CommandContext,
        @Nonnull store: Store<EntityStore>,
        @Nonnull ref: Ref<EntityStore>,
        @Nonnull playerRef: PlayerRef,
        @Nonnull world: World
    ) {
        sendTiltifyLinkPrompt(playerRef, database, oauthService, ioExecutor)
    }
}

class TiltifyCommand(
    private val database: TiltifyDonationsDatabase,
    private val oauthService: TiltifyOAuthService,
    private val ioExecutor: ExecutorService
) : AbstractCommandCollection("tiltify", "Tiltify commands") {

    init {
        requireNoPermission()
        addSubCommand(LinkSubCommand())
        addSubCommand(ConfirmSubCommand())
        addSubCommand(TotalSubCommand())
        addSubCommand(DonationsAdminSubCommand())
        addSubCommand(LinkDonationSubCommand())
        addSubCommand(UnlinkSubCommand())
    }

    private inner class LinkSubCommand :
        AbstractPlayerCommand("link", "Link your Hytale account to Tiltify") {

        init {
            requireNoPermission()
        }

        override fun execute(
            @Nonnull context: CommandContext,
            @Nonnull store: Store<EntityStore>,
            @Nonnull ref: Ref<EntityStore>,
            @Nonnull playerRef: PlayerRef,
            @Nonnull world: World
        ) {
            sendTiltifyLinkPrompt(playerRef, database, oauthService, ioExecutor)
        }
    }

    private inner class ConfirmSubCommand :
        AbstractPlayerCommand("confirm", "Confirm a username-matched Tiltify donation") {

        init {
            requireNoPermission()
        }

        override fun execute(
            @Nonnull context: CommandContext,
            @Nonnull store: Store<EntityStore>,
            @Nonnull ref: Ref<EntityStore>,
            @Nonnull playerRef: PlayerRef,
            @Nonnull world: World
        ) {
            val uuid = playerRef.uuid
            val username = playerRef.username

            CompletableFuture.runAsync({
                val linked = database.confirmAllUnlinkedByName(uuid, username)
                if (linked == null) {
                    playerRef.sendMessage(
                        Message.raw("[Tiltify] You have no pending donation name match to confirm.")
                            .color("#FFAA00")
                    )
                    return@runAsync
                }

                val stats = database.getDonationStatsByUuid(uuid)
                Tiltify.publishAccountLinkEvent(database, linked)
                playerRef.sendMessage(
                    Message.raw(
                        String.format(
                            "[Tiltify] Confirmed! Found %d donation%s totaling $%.2f and linked to account (%s).",
                            stats.donationCount,
                            if (stats.donationCount == 1) "" else "s",
                            stats.totalDonated,
                            username
                        )
                    ).color("#55FF55")
                )
            }, ioExecutor).exceptionally { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to confirm Tiltify name claim for $username ($uuid)")
                playerRef.sendMessage(
                    Message.raw("[Tiltify] Failed to confirm donation link. Please try again later.")
                        .color("#FF5555")
                )
                null
            }
        }
    }

    private inner class TotalSubCommand :
        AbstractPlayerCommand("total", "Show your Tiltify link status and total donated") {

        init {
            requireNoPermission()
            addAliases("donated", "status")
        }

        override fun execute(
            @Nonnull context: CommandContext,
            @Nonnull store: Store<EntityStore>,
            @Nonnull ref: Ref<EntityStore>,
            @Nonnull playerRef: PlayerRef,
            @Nonnull world: World
        ) {
            val uuid = playerRef.uuid
            CompletableFuture.runAsync({
                val link = database.getLinkedAccountByUuid(uuid)
                val profile = database.getDonorProfileByUuid(uuid)
                val total = profile?.totalDonated ?: 0.0
                val count = profile?.donations?.size ?: 0

                val linkText = when {
                    link == null -> "Not linked (run /link)"
                    link.tiltifyUsername != null -> "Linked to ${link.tiltifyUsername}"
                    link.tiltifyUserId != null -> "Linked (${link.tiltifyUserId})"
                    else -> "Email-linked"
                }

                playerRef.sendMessage(
                    Message.raw(
                        String.format(
                            "[Tiltify] %s | Total donated: $%.2f (%d donation%s)",
                            linkText,
                            total,
                            count,
                            if (count == 1) "" else "s"
                        )
                    ).color("#55FFFF")
                )
            }, ioExecutor).exceptionally { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to fetch donation total for $uuid")
                playerRef.sendMessage(
                    Message.raw("[Tiltify] Failed to load your donation total.").color("#FF5555")
                )
                null
            }
        }
    }

    private inner class DonationsAdminSubCommand :
        AbstractPlayerCommand("donations", "Open the admin Tiltify donations UI") {

        init {
            addAliases("admin")
            setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
        }

        override fun execute(
            @Nonnull context: CommandContext,
            @Nonnull store: Store<EntityStore>,
            @Nonnull ref: Ref<EntityStore>,
            @Nonnull playerRef: PlayerRef,
            @Nonnull world: World
        ) {
            val player = store.getComponent(ref, Player.getComponentType())
            if (player == null) {
                context.sendMessage(Message.raw("[Tiltify] Unable to open UI.").color("#FF5555"))
                return
            }
            CompletableFuture.supplyAsync({ database.getRecentDonations(100) }, ioExecutor)
                .thenAccept { donations ->
                    world.execute {
                        val page = TiltifyDonationsAdminPage(playerRef, database, ioExecutor, donations)
                        player.pageManager.openCustomPage(ref, store, page)
                    }
                }
                .exceptionally { ex ->
                    LOGGER.at(Level.WARNING).withCause(ex).log("Failed to load donations for admin UI")
                    playerRef.sendMessage(
                        Message.raw("[Tiltify] Failed to load donations.").color("#FF5555")
                    )
                    null
                }
        }
    }

    private inner class LinkDonationSubCommand :
        AbstractCommand("linkdonation", "Link a specific donation ID to a Hytale player") {

        private val donationIdArg = withRequiredArg("donationId", "Tiltify donation ID", ArgTypes.STRING)
        private val playerArg = withRequiredArg("player", "Hytale username or UUID", ArgTypes.STRING)

        init {
            setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
        }

        override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
            val donationId = donationIdArg.get(context).trim()
            val playerInput = playerArg.get(context).trim()

            return CompletableFuture.runAsync({
                val resolved = TiltifyDonationsAdminPage.resolveHytalePlayer(database, playerInput)
                if (resolved == null) {
                    context.sendMessage(
                        Message.raw("[Tiltify] Player '$playerInput' not found online or in linked accounts.")
                            .color("#FF5555")
                    )
                    return@runAsync
                }

                val ok = database.linkDonationById(donationId, resolved.first, resolved.second)
                if (ok) {
                    val stats = database.getDonationStatsByUuid(resolved.first)
                    database.getLinkedAccountByUuid(resolved.first)?.let {
                        Tiltify.publishAccountLinkEvent(database, it)
                    }
                    context.sendMessage(
                        Message.raw(
                            String.format(
                                "[Tiltify] Found %d donation%s totaling $%.2f and linked to account (%s).",
                                stats.donationCount,
                                if (stats.donationCount == 1) "" else "s",
                                stats.totalDonated,
                                resolved.second
                            )
                        ).color("#55FF55")
                    )
                } else {
                    context.sendMessage(
                        Message.raw("[Tiltify] Donation '$donationId' was not found.").color("#FF5555")
                    )
                }
            }, ioExecutor).exceptionally { ex ->
                val cause = ex.cause ?: ex
                LOGGER.at(Level.WARNING).withCause(cause).log("Failed to link donation $donationId")
                context.sendMessage(
                    Message.raw("[Tiltify] Failed to link donation: ${cause.message ?: cause::class.simpleName}")
                        .color("#FF5555")
                )
                null
            }
        }
    }

    private inner class UnlinkSubCommand :
        AbstractCommand("unlink", "Unlink a player's Hytale account from Tiltify") {

        private val targetArg = withRequiredArg(
            "player",
            "Hytale username, UUID, or Tiltify user ID",
            ArgTypes.GREEDY_STRING
        )

        init {
            setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
        }

        override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
            val target = targetArg.get(context).trim()
            return CompletableFuture.runAsync({
                val removed = database.unlinkAccount(target)
                if (removed == null) {
                    context.sendMessage(
                        Message.raw("[Tiltify] No linked Tiltify account found for '$target'.")
                            .color("#FF5555")
                    )
                    return@runAsync
                }

                val tiltifyDisplay = removed.tiltifyUsername ?: removed.tiltifyUserId ?: "email-linked"
                runCatching {
                    ThankmasNet.get().core().bus().publish(
                        TiltifyOAuthService.LINK_BUS_TOPIC,
                        TiltifyOAuthService.AccountLinkNotice(
                            hytaleUuid = removed.hytaleUuid.toString(),
                            linked = false,
                            tiltifyDisplay = tiltifyDisplay
                        )
                    )
                }.onFailure { ex ->
                    LOGGER.at(Level.WARNING).withCause(ex).log("Failed to broadcast Tiltify unlink notice")
                }

                context.sendMessage(
                    Message.raw(
                        "[Tiltify] Unlinked ${removed.hytaleUsername} (${removed.hytaleUuid}) from Tiltify ($tiltifyDisplay)."
                    ).color("#55FF55")
                )
            }, ioExecutor).exceptionally { ex ->
                val cause = ex.cause ?: ex
                LOGGER.at(Level.WARNING).withCause(cause).log("Failed to unlink Tiltify account for '$target'")
                context.sendMessage(
                    Message.raw("[Tiltify] Failed to unlink account: ${cause.message ?: cause::class.simpleName}")
                        .color("#FF5555")
                )
                null
            }
        }
    }
}
