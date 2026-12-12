package dev.rm20.tiltify.tiltifyAPI.webhook

import dev.rm20.tiltify.Tiltify
import dev.rm20.tiltify.Tiltify.Companion.LOGGER
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.logging.Level

object SubscribeManager {

    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private var cachedToken: String? = null
    private var tokenExpiryTime: Long = 0

    private fun fetchAccessToken(): String? {
        if (cachedToken != null && System.currentTimeMillis() < tokenExpiryTime - 60_000) {
            return cachedToken
        }
        val config = Tiltify.instance.config
        val url = "https://v5api.tiltify.com/oauth/token"

        val payload = JSONObject().apply {
            put("grant_type", "client_credentials")
            put("client_id", config.clientId)
            put("client_secret", config.clientSecret)
            put("scope", "webhooks:write")
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()

        return try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                val json = JSONObject(response.body())
                val token = json.optString("access_token", null)
                val expiresInSeconds = json.optLong("expires_in", 7200)

                cachedToken = token
                tokenExpiryTime = System.currentTimeMillis() + (expiresInSeconds * 1000)
                token
            } else {
                LOGGER.at(Level.SEVERE).log("OAuth authentication failed! Status: ${response.statusCode()}, Body: ${response.body()}")
                null
            }
        } catch (e: Exception) {
            LOGGER.at(Level.SEVERE).log("Error requesting OAuth token from Tiltify", e)
            null
        }
    }

    fun subscribeToTiltify() {
        val config = Tiltify.instance.config
        val accessToken = fetchAccessToken()

        if (accessToken.isNullOrEmpty()) {
            LOGGER.at(Level.SEVERE).log("Aborting Tiltify subscription: Failed to obtain Access Token.")
            return
        }

        val url = "https://v5api.tiltify.com/api/private/webhook_endpoints/${config.webhookEndpointId}/webhook_subscriptions/${config.eventId}"

        val payload = JSONObject().apply {
            val visibility = if (config.isTeamCampaign) "public" else "private"
            put("event_types", listOf("$visibility:direct:donation_updated", "$visibility:indirect:donation_updated"))
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                LOGGER.at(Level.INFO).log("Successfully registered Tiltify webhook subscription for event ${config.eventId}")
            } else {
                LOGGER.at(Level.WARNING).log("Failed to subscribe to Tiltify webhook! Status: ${response.statusCode()}, Body: ${response.body()}")
            }
        } catch (e: Exception) {
            LOGGER.at(Level.SEVERE).log("Error sending subscription request to Tiltify", e)
        }
    }

    fun unsubscribeFromTiltify() {
        val config = Tiltify.instance.config
        val accessToken = fetchAccessToken()

        if (accessToken.isNullOrEmpty()) {
            LOGGER.at(Level.SEVERE).log("Aborting Tiltify unsubscription: Failed to obtain Access Token.")
            return
        }

        val url = "https://v5api.tiltify.com/api/private/webhook_endpoints/${config.webhookEndpointId}/webhook_subscriptions/${config.eventId}"

        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer $accessToken")
            .DELETE()
            .build()

        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) {
                LOGGER.at(Level.INFO).log("Successfully removed Tiltify webhook subscription for event ${config.eventId}")
            } else {
                LOGGER.at(Level.WARNING).log("Failed to delete Tiltify subscription! Status: ${response.statusCode()}")
            }
        } catch (e: Exception) {
            LOGGER.at(Level.SEVERE).log("Error removing subscription request from Tiltify", e)
        }
    }
}