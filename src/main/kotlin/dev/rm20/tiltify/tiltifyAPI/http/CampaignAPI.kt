package dev.rm20.tiltify.tiltifyAPI.http

import dev.rm20.tiltify.api.models.CampaignData
import dev.rm20.tiltify.api.models.CampaignMilestone
import dev.rm20.tiltify.models.MoneyAmount
import dev.rm20.tiltify.models.RewardClaim
import dev.rm20.tiltify.models.RewardInfo
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture

class CampaignAPI(private val client: TiltifyHttpClient, private val teamCampaign: Boolean = false) {

    private fun campaignPath(campaignId: String): String =
        (if (teamCampaign) "/team_campaigns/" else "/campaigns/") + campaignId

    data class PublicDonation(
        val id: String,
        val donorName: String,
        val comment: String?,
        val amount: Double,
        val currency: String,
        val reward: RewardInfo?,
        val timestamp: String?
    )

    fun getCampaign(campaignId: String): CompletableFuture<CampaignData> {
        return client.get(campaignPath(campaignId)).thenApply { json ->
            val data = json.getJSONObject("data")
            parseCampaignData(data)
        }
    }

    fun getCampaignMilestones(campaignId: String): CompletableFuture<List<CampaignMilestone>> {
        return client.get("${campaignPath(campaignId)}/milestones").thenApply { json ->
            val dataArray = json.optJSONArray("data") ?: return@thenApply emptyList()
            val list = mutableListOf<CampaignMilestone>()
            for (i in 0 until dataArray.length()) {
                val item = dataArray.getJSONObject(i)
                val amountObj = item.optJSONObject("amount")
                list.add(
                    CampaignMilestone(
                        id = item.optString("id"),
                        name = item.optString("name"),
                        amount = MoneyAmount(
                            value = amountObj?.optString("value")?.toDoubleOrNull() ?: 0.0,
                            currency = amountObj?.optString("currency") ?: "USD"
                        ),
                        reached = item.optBoolean("reached", false)
                    )
                )
            }
            list
        }
    }


    fun getCampaignDonations(campaignId: String, maxPages: Int = 10): CompletableFuture<List<PublicDonation>> {
        val collected = mutableListOf<PublicDonation>()
        fun fetchPage(afterCursor: String?, page: Int): CompletableFuture<List<PublicDonation>> {
            if (page >= maxPages) {
                return CompletableFuture.completedFuture(collected)
            }
            val endpoint = buildString {
                append(campaignPath(campaignId)).append("/donations?limit=100")
                if (!afterCursor.isNullOrBlank()) {
                    append("&after=").append(URLEncoder.encode(afterCursor, StandardCharsets.UTF_8))
                }
            }
            return client.get(endpoint).thenCompose { json ->
                val dataArray = json.optJSONArray("data")
                if (dataArray != null) {
                    for (i in 0 until dataArray.length()) {
                        collected.add(parsePublicDonation(dataArray.getJSONObject(i)))
                    }
                }
                val nextCursor = json.optJSONObject("metadata")
                    ?.optString("after", "")
                    ?.takeIf { it.isNotBlank() && it != "null" }
                if (nextCursor != null && dataArray != null && dataArray.length() > 0) {
                    fetchPage(nextCursor, page + 1)
                } else {
                    CompletableFuture.completedFuture(collected)
                }
            }
        }
        return fetchPage(null, 0)
    }

    private fun parsePublicDonation(item: JSONObject): PublicDonation {
        val amountObj = item.optJSONObject("amount")
        val amountValue = amountObj?.optString("value")?.toDoubleOrNull() ?: 0.0
        val currency = amountObj?.optString("currency")?.takeIf { it.isNotBlank() } ?: "USD"
        val donorName = item.optString("donor_name", "").ifBlank { "Anonymous" }
        val comment = item.optString("donor_comment", "").takeIf { it.isNotBlank() && it != "null" }

        val claims = mutableListOf<RewardClaim>()
        val claimsArray = item.optJSONArray("reward_claims")
        if (claimsArray != null) {
            for (i in 0 until claimsArray.length()) {
                val c = claimsArray.getJSONObject(i)
                claims.add(
                    RewardClaim(
                        id = c.optString("id", ""),
                        rewardId = c.optString("reward_id", "").takeIf { it.isNotBlank() && it != "null" },
                        quantity = c.optInt("quantity", 1),
                        customQuestion = c.optString("custom_question", "").takeIf { it.isNotBlank() && it != "null" },
                        claimed = c.optBoolean("claimed", false)
                    )
                )
            }
        }
        val rewardId = item.optString("reward_id", "").takeIf { it.isNotBlank() && it != "null" }
        val customQuestion = item.optString("reward_custom_question", "").takeIf { it.isNotBlank() && it != "null" }
        val reward = if (rewardId != null || customQuestion != null || claims.isNotEmpty()) {
            RewardInfo(rewardId = rewardId, rewardCustomQuestion = customQuestion, claims = claims, claimed = false)
        } else {
            null
        }

        val timestamp = item.optString("completed_at", "").takeIf { it.isNotBlank() && it != "null" }
            ?: item.optString("created_at", "").takeIf { it.isNotBlank() && it != "null" }

        return PublicDonation(
            id = item.getString("id"),
            donorName = donorName,
            comment = comment,
            amount = amountValue,
            currency = currency,
            reward = reward,
            timestamp = timestamp
        )
    }

    private fun parseCampaignData(data: JSONObject): CampaignData {
        val amountRaisedObj = data.optJSONObject("amount_raised")
        val totalAmountRaisedObj = data.optJSONObject("total_amount_raised")
        val goalObj = data.optJSONObject("goal")

        return CampaignData(
            id = data.getString("id"),
            name = data.optString("name", ""),
            slug = data.optString("slug", ""),
            description = data.optString("description"),
            status = data.optString("status"),
            amountRaised = MoneyAmount(
                value = amountRaisedObj?.optString("value")?.toDoubleOrNull() ?: 0.0,
                currency = amountRaisedObj?.optString("currency") ?: "USD"
            ),
            totalAmountRaised = MoneyAmount(
                value = totalAmountRaisedObj?.optString("value")?.toDoubleOrNull() ?: 0.0,
                currency = totalAmountRaisedObj?.optString("currency") ?: "USD"
            ),
            originalGoal = goalObj?.let {
                MoneyAmount(
                    value = it.optString("value")?.toDoubleOrNull() ?: 0.0,
                    currency = it.optString("currency") ?: "USD"
                )
            },
            causeId = data.optString("cause_id"),
            userId = data.optString("user_id"),
            teamEventId = data.optString("team_event_id"),
            publishedAt = data.optString("published_at"),
            updatedAt = data.optString("updated_at")
        )
    }
}