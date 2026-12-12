package dev.rm20.tiltify.api

import dev.rm20.tiltify.Tiltify.Companion.httpClient
import dev.rm20.tiltify.api.models.CampaignData
import dev.rm20.tiltify.api.models.CampaignMilestone
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.DonorProfile
import dev.rm20.tiltify.database.LinkedTiltifyAccount
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.tiltifyAPI.http.CampaignAPI
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient

import java.util.UUID
import java.util.concurrent.CompletableFuture

class TiltifyProvider(
    private val database: TiltifyDonationsDatabase,
    private val httpClient: TiltifyHttpClient,
    teamCampaign: Boolean = false
) : TiltifyAPI {

    private val campaignApi = CampaignAPI(httpClient, teamCampaign)

    override fun getDonorProfile(emailOrName: String): DonorProfile? {
        return database.getDonorProfileByEmail(emailOrName)
    }

    override fun getDonorProfileByUuid(uuid: UUID): DonorProfile? {
        return database.getDonorProfileByUuid(uuid)
    }

    override fun getTotalDonatedByUuid(uuid: UUID): Double {
        return getDonorProfileByUuid(uuid)?.totalDonated ?: 0.0
    }

    override fun getDonationsByUuid(uuid: UUID): List<DonationData> {
        return getDonorProfileByUuid(uuid)?.donations ?: emptyList()
    }

    override fun hasPlayerPurchasedReward(uuid: UUID, rewardId: String): Boolean {
        val profile = getDonorProfileByUuid(uuid) ?: return false
        return profile.donations.any { donation ->
            donation.reward?.rewardId == rewardId ||
                    donation.reward?.claims?.any { claim -> claim.rewardId == rewardId } == true
        }
    }

    override fun getCampaign(campaignId: String): CompletableFuture<CampaignData> {
        return campaignApi.getCampaign(campaignId)
    }

    override fun getCampaignMilestones(campaignId: String): CompletableFuture<List<CampaignMilestone>> {
        return campaignApi.getCampaignMilestones(campaignId)
    }

    override fun getLinkedAccountByUuid(uuid: UUID): LinkedTiltifyAccount? {
        return database.getLinkedAccountByUuid(uuid)
    }

    override fun getLinkedAccountByTiltifyId(tiltifyUserId: String): LinkedTiltifyAccount? {
        return database.getLinkedAccountByTiltifyId(tiltifyUserId)
    }

    override fun hasPlayerDonated(uuid: UUID): Boolean {
        if (database.getLinkedAccountByUuid(uuid)?.hasDonated == true) {
            return true
        }
        return database.getDonationStatsByUuid(uuid).donationCount > 0
    }
}