package dev.rm20.tiltify.tiltifyAPI.http

import dev.rm20.tiltify.api.models.CampaignData
import dev.rm20.tiltify.api.models.CampaignMilestone
import dev.rm20.tiltify.models.MoneyAmount
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

class TiltifyHttpClient(
    private val clientId: String,
    private val clientSecret: String
) {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    private data class CachedToken(val token: String, val expiresAt: Instant)

    private val tokenCache = ConcurrentHashMap<String, CachedToken>()

    private val activeTokenRefreshes = ConcurrentHashMap<String, CompletableFuture<String>>()

    private val activeGetRequests = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()

    fun getOrRefreshToken(scope: String = "public"): CompletableFuture<String> {
        val cached = tokenCache[scope]
        if (cached != null && Instant.now().isBefore(cached.expiresAt)) {
            return CompletableFuture.completedFuture(cached.token)
        }

        return activeTokenRefreshes.computeIfAbsent(scope) { s ->
            fetchNewAccessToken(s).whenComplete { _, _ ->
                activeTokenRefreshes.remove(s)
            }
        }
    }

    private fun fetchNewAccessToken(scope: String): CompletableFuture<String> {
        val requestBody = JSONObject().apply {
            put("grant_type", "client_credentials")
            put("client_id", clientId)
            put("client_secret", clientSecret)
            put("scope", scope)
        }.toString()

        val request = HttpRequest.newBuilder()
            .uri(URI.create("https://v5api.tiltify.com/oauth/token"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build()

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenApply { response ->
                if (response.statusCode() !in 200..299) {
                    throw IllegalStateException("Failed to retrieve access token ($scope): ${response.body()}")
                }
                val json = JSONObject(response.body())
                val token = json.getString("access_token")
                val expiresIn = json.optLong("expires_in", 7200L)

                val expiresAt = Instant.now().plusSeconds(expiresIn - 60)
                tokenCache[scope] = CachedToken(token, expiresAt)
                token
            }
    }

    /**
     * Executes an authenticated GET request with in-flight deduplication.
     */
    fun get(endpoint: String, scope: String = "public"): CompletableFuture<JSONObject> {
        return activeGetRequests.computeIfAbsent(endpoint) { ep ->
            getOrRefreshToken(scope).thenCompose { token ->
                val request = HttpRequest.newBuilder()
                    .uri(URI.create("https://v5api.tiltify.com/api/public$ep"))
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .GET()
                    .build()

                client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .thenApply { response ->
                        if (response.statusCode() !in 200..299) {
                            throw RuntimeException("Tiltify API request to $ep failed (${response.statusCode()}): ${response.body()}")
                        }
                        JSONObject(response.body())
                    }
            }.whenComplete { _, _ ->
                activeGetRequests.remove(ep)
            }
        }
    }

    /**
     * Executes arbitrary HTTP requests (PUT, POST, DELETE) for webhook management or write operations.
     */
    fun sendRequest(
        url: String,
        method: String,
        body: String? = null,
        scope: String = "public"
    ): CompletableFuture<HttpResponse<String>> {
        return getOrRefreshToken(scope).thenCompose { token ->
            val builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")

            val publisher = if (body != null) {
                HttpRequest.BodyPublishers.ofString(body)
            } else {
                HttpRequest.BodyPublishers.noBody()
            }

            when (method.uppercase()) {
                "GET" -> builder.GET()
                "POST" -> builder.POST(publisher)
                "PUT" -> builder.PUT(publisher)
                "DELETE" -> builder.DELETE()
                else -> builder.method(method.uppercase(), publisher)
            }

            client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    // API METHODS

    data class OAuthTokenResponse(
        val accessToken: String,
        val refreshToken: String?,
        val expiresIn: Long,
        val scope: String?
    )

    data class TiltifyCurrentUser(
        val id: String,
        val username: String?,
        val slug: String?,
        val email: String?
    )


    fun exchangeAuthorizationCode(code: String, redirectUri: String): CompletableFuture<OAuthTokenResponse> {
        val requestBody = JSONObject().apply {
            put("grant_type", "authorization_code")
            put("client_id", clientId)
            put("client_secret", clientSecret)
            put("code", code)
            put("redirect_uri", redirectUri)
        }.toString()

        val request = HttpRequest.newBuilder()
            .uri(URI.create("https://v5api.tiltify.com/oauth/token"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build()

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenApply { response ->
                if (response.statusCode() !in 200..299) {
                    throw IllegalStateException("Failed to exchange OAuth code (${response.statusCode()}): ${response.body()}")
                }
                val json = JSONObject(response.body())
                OAuthTokenResponse(
                    accessToken = json.getString("access_token"),
                    refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() },
                    expiresIn = json.optLong("expires_in", 7200L),
                    scope = json.optString("scope").takeIf { it.isNotBlank() }
                )
            }
    }


    fun getCurrentUser(userAccessToken: String): CompletableFuture<TiltifyCurrentUser> {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("https://v5api.tiltify.com/api/public/current-user"))
            .header("Authorization", "Bearer $userAccessToken")
            .header("Accept", "application/json")
            .GET()
            .build()

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenApply { response ->
                if (response.statusCode() !in 200..299) {
                    throw IllegalStateException("Failed to fetch Tiltify current user (${response.statusCode()}): ${response.body()}")
                }
                val root = JSONObject(response.body())
                val data = root.optJSONObject("data") ?: root
                val id = data.opt("id")?.toString()?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Tiltify current-user response missing 'id': ${response.body()}")
                TiltifyCurrentUser(
                    id = id,
                    username = data.optString("username").takeIf { it.isNotBlank() }
                        ?: data.optString("name").takeIf { it.isNotBlank() },
                    slug = data.optString("slug").takeIf { it.isNotBlank() },
                    email = data.optString("email").takeIf { it.isNotBlank() }
                )
            }
    }
}