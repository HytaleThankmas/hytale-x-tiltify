package dev.rm20.tiltify.ui

import com.hypixel.hytale.codec.Codec
import com.hypixel.hytale.codec.KeyedCodec
import com.hypixel.hytale.codec.builder.BuilderCodec
import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage
import com.hypixel.hytale.server.core.ui.builder.EventData
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.melodic.thankmasnet.ThankmasNet
import dev.rm20.tiltify.Tiltify
import dev.rm20.tiltify.database.DonationRecord
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import java.util.UUID
import java.util.concurrent.ExecutorService
import javax.annotation.Nonnull

class TiltifyDonationsAdminPage(
    playerRef: PlayerRef,
    private val database: TiltifyDonationsDatabase,
    private val ioExecutor: ExecutorService,
    initialDonations: List<DonationRecord> = emptyList()
) : InteractiveCustomUIPage<TiltifyDonationsAdminPage.AdminPageData>(
    playerRef,
    CustomPageLifetime.CanDismissOrCloseThroughInteraction,
    AdminPageData.CODEC
) {
    private var allDonations: List<DonationRecord> = initialDonations
    private var displayedDonations: List<DonationRecord> = initialDonations
    private var unlinkedOnly: Boolean = false
    private var targetUsernameInput: String = ""
    private var statusMessage: String = "Enter a Hytale username, then click Link on an unlinked row."

    override fun build(
        @Nonnull ref: Ref<EntityStore>,
        @Nonnull commandBuilder: UICommandBuilder,
        @Nonnull eventBuilder: UIEventBuilder,
        @Nonnull store: Store<EntityStore>
    ) {
        commandBuilder.append("Tiltify/DonationsAdminPage.ui")
        applyFilter()

        eventBuilder.addEventBinding(
            CustomUIEventBindingType.Activating,
            "#FilterButton",
            EventData.of("Action", "toggle_filter"),
            false
        )
        eventBuilder.addEventBinding(
            CustomUIEventBindingType.Activating,
            "#RefreshButton",
            EventData.of("Action", "refresh"),
            false
        )
        eventBuilder.addEventBinding(
            CustomUIEventBindingType.ValueChanged,
            "#TargetUsernameField",
            EventData.of("@TargetUsername", "#TargetUsernameField.Value"),
            false
        )

        renderPage(commandBuilder, eventBuilder)
    }

    override fun handleDataEvent(
        @Nonnull ref: Ref<EntityStore>,
        @Nonnull store: Store<EntityStore>,
        @Nonnull data: AdminPageData
    ) {
        data.targetUsername?.let { targetUsernameInput = it.trim() }

        when (data.action?.lowercase()) {
            "toggle_filter" -> {
                unlinkedOnly = !unlinkedOnly
                applyFilter()
                refreshUi()
            }

            "refresh" -> {
                val world = store.externalData.world
                ioExecutor.execute {
                    val fresh = database.getRecentDonations(100)
                    world.execute {
                        allDonations = fresh
                        applyFilter()
                        statusMessage = "Refreshed ${allDonations.size} donation(s)."
                        refreshUi()
                    }
                }
            }

            "link" -> {
                val idx = data.targetIndex?.toIntOrNull()
                val donation = idx?.let { displayedDonations.getOrNull(it) }
                if (donation == null) {
                    statusMessage = "Could not find selected donation."
                    refreshUi()
                    return
                }

                val targetInput = targetUsernameInput.trim()
                if (targetInput.isEmpty()) {
                    statusMessage = "Enter a Hytale username in the box above first."
                    refreshUi()
                    return
                }

                val world = store.externalData.world
                ioExecutor.execute {
                    val resolved = resolveHytalePlayer(database, targetInput)
                    if (resolved == null) {
                        world.execute {
                            statusMessage = "Player '$targetInput' not found online or in linked accounts."
                            refreshUi()
                        }
                        return@execute
                    }

                    val ok = database.linkDonationById(donation.id, resolved.first, resolved.second)
                    if (ok) {
                        val fresh = database.getRecentDonations(100)
                        val stats = database.getDonationStatsByUuid(resolved.first)
                        database.getLinkedAccountByUuid(resolved.first)?.let {
                            Tiltify.publishAccountLinkEvent(database, it)
                        }
                        world.execute {
                            allDonations = fresh
                            applyFilter()
                            statusMessage = String.format(
                                "Found %d donation%s totaling $%.2f and linked to %s.",
                                stats.donationCount,
                                if (stats.donationCount == 1) "" else "s",
                                stats.totalDonated,
                                resolved.second
                            )
                            refreshUi()
                        }
                    } else {
                        world.execute {
                            statusMessage = "Failed to link donation ${donation.id}."
                            refreshUi()
                        }
                    }
                }
            }

            "close", "back" -> close()
        }
    }

    private fun reloadDonations() {
        allDonations = database.getRecentDonations(100)
        applyFilter()
    }

    private fun applyFilter() {
        displayedDonations = if (unlinkedOnly) {
            allDonations.filter { it.hytaleUsername.isNullOrBlank() }
        } else {
            allDonations
        }
    }

    private fun refreshUi() {
        val commandBuilder = UICommandBuilder()
        val eventBuilder = UIEventBuilder()
        renderPage(commandBuilder, eventBuilder)
        sendUpdate(commandBuilder, eventBuilder, false)
    }

    private fun renderPage(commandBuilder: UICommandBuilder, eventBuilder: UIEventBuilder) {
        val unlinkedCount = allDonations.count { it.hytaleUsername.isNullOrBlank() }
        commandBuilder.set("#SummaryText.Text", "Donations: ${allDonations.size} | Unlinked: $unlinkedCount")
        commandBuilder.set("#FilterButton.Text", if (unlinkedOnly) "Show: Unlinked" else "Show: All")
        commandBuilder.set("#StatusText.Text", statusMessage)

        commandBuilder.clear("#DonationsList")
        for (i in displayedDonations.indices) {
            val donation = displayedDonations[i]
            val selector = "#DonationsList[$i]"

            commandBuilder.append("#DonationsList", "Tiltify/DonationsAdminRow.ui")
            commandBuilder.set("$selector #DonorName.Text", donation.donorName)
            commandBuilder.set(
                "$selector #Amount.Text",
                String.format("%.2f %s", donation.amount, donation.currency)
            )
            commandBuilder.set(
                "$selector #Comment.Text",
                donation.comment?.takeIf { it.isNotBlank() }?.take(64) ?: "—"
            )

            val linkedLabel = donation.hytaleUsername?.takeIf { it.isNotBlank() }?.let { "Linked: $it" } ?: "Unlinked"
            commandBuilder.set("$selector #LinkedHytale.Text", linkedLabel)
            commandBuilder.set("$selector #LinkButton.Visible", donation.hytaleUsername.isNullOrBlank())

            if (donation.hytaleUsername.isNullOrBlank()) {
                eventBuilder.addEventBinding(
                    CustomUIEventBindingType.Activating,
                    "$selector #LinkButton",
                    EventData.of("Action", "link").put("TargetIndex", i.toString()),
                    false
                )
            }
        }
    }

    companion object {
        fun resolveHytalePlayer(database: TiltifyDonationsDatabase, input: String): Pair<UUID, String>? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null

            val localOnline = Universe.get().players.firstOrNull {
                it.username.equals(trimmed, ignoreCase = true)
            }
            if (localOnline != null) {
                return localOnline.uuid to localOnline.username
            }

            val remoteUuid = runCatching {
                ThankmasNet.get().core().presence().findByName(trimmed).orElse(null)
            }.getOrNull()
            if (remoteUuid != null) {
                val remoteEntry = runCatching {
                    ThankmasNet.get().core().presence().get(remoteUuid).orElse(null)
                }.getOrNull()
                return remoteUuid to (remoteEntry?.name() ?: trimmed)
            }

            val existing = database.getLinkedAccountByHytaleUsername(trimmed)
            if (existing != null) {
                return existing.hytaleUuid to existing.hytaleUsername
            }

            val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()
            if (parsedUuid != null) {
                val byUuid = database.getLinkedAccountByUuid(parsedUuid)
                if (byUuid != null) return byUuid.hytaleUuid to byUuid.hytaleUsername
            }

            return null
        }
    }

    class AdminPageData {
        var action: String? = null
        var targetIndex: String? = null
        var targetUsername: String? = null

        companion object {
            @JvmField
            val CODEC: BuilderCodec<AdminPageData> = BuilderCodec.builder(
                AdminPageData::class.java, ::AdminPageData
            )
                .append(KeyedCodec("Action", Codec.STRING), { d, s -> d.action = s }, { it.action ?: "" }).add()
                .append(KeyedCodec("TargetIndex", Codec.STRING), { d, s -> d.targetIndex = s }, { it.targetIndex ?: "" }).add()
                .append(KeyedCodec("@TargetUsername", Codec.STRING), { d, s -> d.targetUsername = s }, { it.targetUsername ?: "" }).add()
                .build()
        }
    }
}
