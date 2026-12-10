package dev.rm20.tiltify.api

import dev.rm20.tiltify.api.models.CampaignData
import dev.rm20.tiltify.api.models.CampaignMilestone
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.DonorProfile
import dev.rm20.tiltify.database.LinkedTiltifyAccount
import java.util.UUID
import java.util.concurrent.CompletableFuture


interface TiltifyAPI {
    /**
     * Retrieves the donor profile by email or donor name.
     *
     * @param emailOrName the email or name
     * @return the donor profile
     */
    fun getDonorProfile(emailOrName: String): DonorProfile?

    /**
     * Retrieves the donor profile by Hytale player UUID.
     *
     * @param uuid
     * @return the donor profile
     */
    fun getDonorProfileByUuid(uuid: UUID): DonorProfile?

    /**
     * Returns the total amount donated by a player's UUID.
     *
     * @param uuid
     * @return the double
     */
    fun getTotalDonatedByUuid(uuid: UUID): Double

    /**
     * Returns all donations tied to a specific player's UUID.
     *
     * @param uuid
     * @return the donation datas
     */
    fun getDonationsByUuid(uuid: UUID): List<DonationData>

    /**
     * Checks whether a player has purchased a specific reward ID.
     *
     * @param uuid
     * @param rewardId the reward id
     * @return `true` if the condition holds, `false` otherwise
     */
    fun hasPlayerPurchasedReward(uuid: UUID, rewardId: String): Boolean



    // API


    fun getCampaign(campaignId: String): CompletableFuture<CampaignData>

    fun getCampaignMilestones(campaignId: String): CompletableFuture<List<CampaignMilestone>>

    // Account Linking

    fun getLinkedAccountByUuid(uuid: UUID): LinkedTiltifyAccount?

    fun getLinkedAccountByTiltifyId(tiltifyUserId: String): LinkedTiltifyAccount?

    fun hasPlayerDonated(uuid: UUID): Boolean
}