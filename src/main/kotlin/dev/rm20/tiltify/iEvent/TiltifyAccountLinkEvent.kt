package dev.rm20.tiltify.iEvent

import com.hypixel.hytale.event.IEvent
import java.util.UUID

data class TiltifyAccountLinkEvent(
    val hytaleUuid: UUID = UUID(0L, 0L),
    val hytaleUsername: String = "",
    val tiltifyUserId: String? = null,
    val tiltifyUsername: String? = null,
    val hasDonated: Boolean = false,
    val donationCount: Int = 0,
    val totalDonated: Double = 0.0
) : IEvent<Void>
