package dev.rm20.tiltify.tiltifyAPI.webhook

import com.melodic.thankmasnet.ThankmasNet
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import dev.rm20.tiltify.Tiltify
import dev.rm20.tiltify.Tiltify.Companion.LOGGER
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.TiltifyCache
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.iEvent.TiltifyDonationEvent
import dev.rm20.tiltify.models.*
import dev.rm20.tiltify.tiltifyAPI.oauth.TiltifyOAuthService
import dev.rm20.tiltify.ui.TiltifyDonationsAdminPage
import org.json.JSONObject
import redis.clients.jedis.params.SetParams
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.*
import java.util.logging.Level
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec


class TiltifyWebhook {

    class TiltifyWebhookHandler(private val database: TiltifyDonationsDatabase) : HttpHandler {
        private val memoryCache = TiltifyCache()

        override fun handle(exchange: HttpExchange) {
            if (!"POST".equals(exchange.requestMethod, ignoreCase = true)) {
                exchange.sendResponseHeaders(405, -1)
                return
            }

            try {
                val rawBody = String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8)
                val config = Tiltify.instance.config

                if (config.verifySignatures) {
                    val signatureHeader = exchange.requestHeaders.getFirst("X-Tiltify-Signature")
                        ?: exchange.requestHeaders.getFirst("Signature")
                    val timestampHeader = exchange.requestHeaders.getFirst("X-Tiltify-Timestamp")
                        ?: exchange.requestHeaders.getFirst("Timestamp")

                    if (!isSignatureValid(rawBody, signatureHeader, timestampHeader, config.webhookSecret)) {
                        LOGGER.at(Level.WARNING).log("Rejected unauthorized or invalid webhook request!")
                        exchange.sendResponseHeaders(401, -1)
                        return
                    }
                }

                val json = JSONObject(rawBody)

                if (json.has("data")) {
                    val dataObj = json.getJSONObject("data")
                    val metaObj = json.optJSONObject("meta")

                    val eventMeta = EventMeta(
                        metaId = metaObj?.optNullableString("id"),
                        eventType = metaObj?.optNullableString("event_type"),
                        attemptedAt = metaObj?.optNullableString("attempted_at"),
                        generatedAt = metaObj?.optNullableString("generated_at"),
                        subscriptionSourceId = metaObj?.optNullableString("subscription_source_id"),
                        subscriptionSourceType = metaObj?.optNullableString("subscription_source_type")
                    )

                    val eventType = eventMeta.eventType ?: ""

                    when {
                        eventType.contains("donation") -> handleDonationEvent(dataObj, eventMeta)
                        else -> LOGGER.at(Level.INFO).log("Ignored unhandled Tiltify event type: $eventType")
                    }
                }

                val response = "OK"
                exchange.sendResponseHeaders(200, response.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(response.toByteArray()) }

            } catch (e: Exception) {
                LOGGER.at(Level.SEVERE).log("Error processing Tiltify webhook", e)
                exchange.sendResponseHeaders(500, -1)
            }
        }

        private fun handleDonationEvent(dataObj: JSONObject, eventMeta: EventMeta) {
            val donationId = dataObj.optNullableString("id") ?: ""
            if (donationId.isEmpty()) {
                LOGGER.at(Level.WARNING).log("Received Tiltify donation event without a valid ID.")
                return
            }
            // In memory check
            val isNewInMemory = memoryCache.markIfNew(donationId)
            if (!isNewInMemory) {
                LOGGER.at(Level.INFO).log("Donation $donationId already in Cache")
                return
            }


            val donorName = dataObj.optNullableString("donor_name") ?: ""
            val email = dataObj.optNullableString("email")
            val donorComment = dataObj.optNullableString("donor_comment") ?: ""

            val amountObj = dataObj.optJSONObject("amount")
            val amountValue = amountObj?.optNullableString("value")?.toDoubleOrNull() ?: 0.0
            val currency = amountObj?.optNullableString("currency") ?: "USD"
            val donationAmount = MoneyAmount(value = amountValue, currency = currency)

            val rewardClaimsList = mutableListOf<RewardClaim>()
            val claimsArray = dataObj.optJSONArray("reward_claims")
            if (claimsArray != null) {
                for (i in 0 until claimsArray.length()) {
                    val claimObj = claimsArray.getJSONObject(i)
                    rewardClaimsList.add(
                        RewardClaim(
                            id = claimObj.optString("id", ""),
                            rewardId = claimObj.optNullableString("reward_id"),
                            quantity = claimObj.optInt("quantity", 1),
                            customQuestion = claimObj.optNullableString("custom_question"),
                            claimed = claimObj.optBoolean("claimed", false)
                        )
                    )
                }
            }
            val globalCustomQuestion = dataObj.optNullableString("reward_custom_question")
            val rewardInfo = RewardInfo(
                rewardId = dataObj.optNullableString("reward_id"),
                rewardCustomQuestion = globalCustomQuestion,
                claims = rewardClaimsList,
                claimed = false
            )
            // TODO: add in hytale Uuid and Username
            val linkedAccount = email?.takeIf { it.isNotBlank() }?.let { database.getLinkedAccountByEmail(it) }
                ?: donorName.takeIf { it.isNotBlank() }?.let { database.getLinkedAccountByTiltifyUsername(it) }

            val backupUsername = if (linkedAccount == null) {
                database.extractBackupUsername(rewardInfo, Tiltify.instance.config.backupUsernameRewardId)
            } else {
                null
            }
            val resolvedBackupPlayer = backupUsername?.let {
                TiltifyDonationsAdminPage.resolveHytalePlayer(database, it)
            }

            val hytaleUuid = linkedAccount?.hytaleUuid ?: resolvedBackupPlayer?.first
            val hytaleUsername = linkedAccount?.hytaleUsername ?: resolvedBackupPlayer?.second
            val donorInfo = DonorInfo(
                name = donorName,
                email = email,
                comment = donorComment,
                hytaleUuid = hytaleUuid?.toString(),
                hytaleUsername = hytaleUsername
            )

            val donationData = DonationData(
                id = donationId,
                amount = amountValue,
                currency = currency,
                comment = donorComment.ifEmpty { null },
                reward = rewardInfo,
                timestamp = dataObj.optNullableString("completed_at") ?: dataObj.optNullableString("created_at")
            )


            val dbResult = database.saveDonation(
                email = email,
                name = donorName,
                uuid = hytaleUuid,
                username = hytaleUsername,
                donation = donationData
            )

            when (dbResult) {
                TiltifyDonationsDatabase.SaveResult.DUPLICATE -> {
                    LOGGER.at(Level.INFO).log("Donation $donationId is a duplicate.")
                    return
                }
                TiltifyDonationsDatabase.SaveResult.ERROR -> {
                    LOGGER.at(Level.WARNING).log("Database error occurred for donation $donationId")
                }

                else -> {}
            }

            // Build event
            val factsList = mutableListOf<FactInfo>()
            val factsArray = dataObj.optJSONArray("facts")
            if (factsArray != null) {
                for (i in 0 until factsArray.length()) {
                    val factObj = factsArray.getJSONObject(i)
                    factsList.add(
                        FactInfo(
                            id = factObj.optString("id", ""),
                            name = factObj.optString("name", ""),
                            usageType = factObj.optString("usage_type", "")
                        )
                    )
                }
            }
            val campaignContext = CampaignContext(
                campaignId = dataObj.optNullableString("campaign_id"),
                causeId = dataObj.optNullableString("cause_id"),
                fundraisingEventId = dataObj.optNullableString("fundraising_event_id"),
                teamEventId = dataObj.optNullableString("team_event_id"),
                targetId = dataObj.optNullableString("target_id"),
                facts = factsList
            )

            val pollInfo = PollInfo(
                pollId = dataObj.optNullableString("poll_id"),
                pollOptionId = dataObj.optNullableString("poll_option_id")
            )

            val event = TiltifyDonationEvent(
                id = donationId,
                donor = donorInfo,
                amount = donationAmount,
                context = campaignContext,
                reward = rewardInfo,
                poll = pollInfo,
                createdAt = dataObj.optNullableString("created_at"),
                completedAt = dataObj.optNullableString("completed_at"),
                legacyId = dataObj.optLong("legacy_id", 0L),
                sustained = dataObj.optBoolean("sustained", false),
                meta = eventMeta
            )

            val netCore = ThankmasNet.get().core()
            val guardKey = netCore.key("tiltify:donation:$donationId")
            if ("OK" != netCore.redis().set(guardKey, "1", SetParams.setParams().nx().ex(3600))) {
                LOGGER.at(Level.INFO).log("Donation $donationId already broadcast by another server.")
                return
            }

            LOGGER.at(Level.INFO).log("Publishing donation event $donationId ($amountValue $currency) for player: ${hytaleUuid ?: hytaleUsername ?: donorName}")
            netCore.bus().publish(Tiltify.DONATION_BUS_TOPIC, event)

            if (resolvedBackupPlayer != null) {
                val emailHash = TiltifyDonationsDatabase.hashEmail(email, donorName)
                val backupAccount = database.confirmUsernameLink(
                    resolvedBackupPlayer.first,
                    resolvedBackupPlayer.second,
                    emailHash
                )
                if (backupAccount != null) {
                    Tiltify.publishAccountLinkEvent(database, backupAccount)
                }
            } else if (linkedAccount == null) {
                val claimName = backupUsername ?: donorName.takeIf { it.isNotBlank() }
                if (claimName != null) {
                    val emailHash = TiltifyDonationsDatabase.hashEmail(email, donorName)
                    runCatching {
                        netCore.bus().publish(
                            TiltifyOAuthService.NAME_CLAIM_BUS_TOPIC,
                            TiltifyOAuthService.PendingNameClaim(
                                donorName = claimName,
                                emailHash = emailHash,
                                amount = amountValue,
                                currency = currency
                            )
                        )
                    }.onFailure { ex ->
                        LOGGER.at(Level.WARNING).log("Failed to publish pending username claim for $claimName", ex)
                    }
                }
            }
        }

        private fun isSignatureValid(
            rawBody: String,
            signatureHeader: String?,
            timestampHeader: String?,
            secretKey: String
        ): Boolean {
            if (signatureHeader.isNullOrEmpty() || timestampHeader.isNullOrEmpty()) {
                LOGGER.at(Level.WARNING).log("Missing signature or timestamp header.")
                return false
            }

            try {
                val signedPayload = "$timestampHeader.$rawBody"
                val mac = Mac.getInstance("HmacSHA256")
                val keySpec = SecretKeySpec(secretKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
                mac.init(keySpec)
                val rawHmac = mac.doFinal(signedPayload.toByteArray(StandardCharsets.UTF_8))
                val expectedSignature = Base64.getEncoder().encodeToString(rawHmac)
                return MessageDigest.isEqual(
                    expectedSignature.toByteArray(StandardCharsets.UTF_8),
                    signatureHeader.trim().toByteArray(StandardCharsets.UTF_8)
                )
            } catch (e: Exception) {
                LOGGER.at(Level.SEVERE).log("Exception while verifying webhook signature", e)
                return false
            }
        }

        private fun JSONObject.optNullableString(key: String): String? {
            return if (this.has(key) && !this.isNull(key)) this.getString(key) else null
        }
    }
}