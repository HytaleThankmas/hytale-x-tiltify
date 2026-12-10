package dev.rm20.tiltify.tiltifyAPI.oauth

import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.universe.Universe
import com.melodic.thankmasnet.NetCore
import com.melodic.thankmasnet.ThankmasNet
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import dev.rm20.tiltify.Tiltify
import dev.rm20.tiltify.Tiltify.Companion.LOGGER
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient
import org.json.JSONObject
import redis.clients.jedis.params.SetParams
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.logging.Level

class TiltifyOAuthService(
    private val database: TiltifyDonationsDatabase,
    private val httpClient: TiltifyHttpClient,
    private val settingsProvider: () -> OAuthSettings = {
        val cfg = Tiltify.instance.config
        OAuthSettings(cfg.clientId, cfg.oauthRedirectUri, cfg.oauthScope)
    },
    private val netCoreProvider: () -> NetCore = { ThankmasNet.get().core() },
    private val playerNotifier: (UUID, String) -> Unit = ::defaultNotifyPlayerIfOnline
) {
    companion object {
        const val LINK_BUS_TOPIC = "tiltify.account_link"
        const val ACCOUNT_LINK_EVENT_BUS_TOPIC = "tiltify.account_link_event"
        const val NAME_CLAIM_BUS_TOPIC = "tiltify.pending_name_claim"
        private const val STATE_TTL_SECONDS = 600L
        private const val STATE_KEY_PREFIX = "tiltify:oauth:state:"
        private val SECURE_RANDOM = SecureRandom()

        private fun defaultNotifyPlayerIfOnline(hytaleUuid: UUID, tiltifyDisplay: String) {
            try {
                ThankmasNet.get().core().bus().publish(
                    LINK_BUS_TOPIC,
                    AccountLinkNotice(
                        hytaleUuid = hytaleUuid.toString(),
                        linked = true,
                        tiltifyDisplay = tiltifyDisplay
                    )
                )
            } catch (_: Exception) {
                try {
                    val player = Universe.get().getPlayer(hytaleUuid) ?: return
                    player.sendMessage(
                        Message.raw("[Tiltify] Your Hytale account is now linked to Tiltify ($tiltifyDisplay)!")
                            .color("#55FF55")
                    )
                } catch (_: Exception) {
                    // Player may be offline; ignore
                }
            }
        }
    }

    /**
     * Account link notice
     * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
     *
     * @constructor Creates a new AccountLinkNotice
     * @property hytaleUuid the hytale uuid
     * @property linked
     * @property tiltifyDisplay the tiltify display
     * @property donationCount the donation count
     * @property totalDonated the total donated
     */
    data class AccountLinkNotice(
        val hytaleUuid: String = "",
        val linked: Boolean = true,
        val tiltifyDisplay: String = "",
        val donationCount: Int = 0,
        val totalDonated: Double = 0.0
    )

    /**
     * Pending name claim
     * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
     *
     * @constructor Creates a new PendingNameClaim
     * @property donorName the donor name
     * @property emailHash the email hash
     * @property amount
     * @property currency
     */
    data class PendingNameClaim(
        val donorName: String = "",
        val emailHash: String = "",
        val amount: Double = 0.0,
        val currency: String = "USD"
    )

    /**
     * O auth settings
     * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
     *
     * @constructor Creates a new OAuthSettings
     * @property clientId the client id
     * @property redirectUri the redirect uri
     * @property scope
     */
    data class OAuthSettings(
        val clientId: String,
        val redirectUri: String,
        val scope: String = "public"
    )

    /**
     * Pending link state
     * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
     *
     * @constructor Creates a new PendingLinkState
     * @property hytaleUuid the hytale uuid
     * @property hytaleUsername the hytale username
     */
    data class PendingLinkState(
        val hytaleUuid: UUID,
        val hytaleUsername: String
    )

    /**
     * Generates a one-time OAuth state token, stores the player's Hytale identity in Redis
     * for 10 minutes, and returns the Tiltify authorization URL.
     *
     * @param hytaleUuid the hytale uuid
     * @param hytaleUsername the hytale username
     * @return the string
     */
    fun createAuthorizationUrl(hytaleUuid: UUID, hytaleUsername: String): String {
        val settings = settingsProvider()
        require(settings.clientId.isNotBlank() && settings.clientId != "YOUR_CLIENT_ID") {
            "Tiltify ClientId is not configured"
        }

        val state = generateStateToken()
        val payload = JSONObject().apply {
            put("hytale_uuid", hytaleUuid.toString())
            put("hytale_username", hytaleUsername)
        }.toString()

        val netCore = netCoreProvider()
        val redisKey = netCore.key("$STATE_KEY_PREFIX$state")
        netCore.redis().set(redisKey, payload, SetParams.setParams().ex(STATE_TTL_SECONDS))

        return buildString {
            append("https://v5api.tiltify.com/oauth/authorize")
            append("?response_type=code")
            append("&client_id=").append(urlEncode(settings.clientId))
            append("&redirect_uri=").append(urlEncode(settings.redirectUri))
            append("&scope=").append(urlEncode(settings.scope))
            append("&state=").append(urlEncode(state))
        }
    }

    /**
     * Atomically consumes (reads and deletes) a pending OAuth state token from Redis.
     *
     * @param state
     * @return the pending link state
     */
    fun consumePendingState(state: String): PendingLinkState? {
        if (state.isBlank()) return null
        val netCore = netCoreProvider()
        val redisKey = netCore.key("$STATE_KEY_PREFIX$state")
        val raw = netCore.redis().getDel(redisKey) ?: return null
        return try {
            val json = JSONObject(raw)
            val uuid = UUID.fromString(json.getString("hytale_uuid"))
            val username = json.getString("hytale_username")
            PendingLinkState(hytaleUuid = uuid, hytaleUsername = username)
        } catch (e: Exception) {
            LOGGER.at(Level.WARNING).log("Invalid OAuth state payload in Redis", e)
            null
        }
    }

    private fun generateStateToken(): String {
        val bytes = ByteArray(24)
        SECURE_RANDOM.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    /**
     * Callback handler
     *
     * @constructor Creates a new CallbackHandler
     */
    inner class CallbackHandler : HttpHandler {
        override fun handle(exchange: HttpExchange) {
            if (!"GET".equals(exchange.requestMethod, ignoreCase = true)) {
                exchange.sendResponseHeaders(405, -1)
                return
            }

            try {
                val params = parseQueryParams(exchange.requestURI.rawQuery)
                val oauthError = params["error"]
                if (!oauthError.isNullOrBlank()) {
                    val description = params["error_description"] ?: oauthError
                    sendHtml(
                        exchange,
                        400,
                        "Tiltify Link Cancelled",
                        "Tiltify authorization failed: ${escapeHtml(description)}"
                    )
                    return
                }

                val code = params["code"]
                val state = params["state"]
                if (code.isNullOrBlank() || state.isNullOrBlank()) {
                    sendHtml(
                        exchange,
                        400,
                        "Invalid Request",
                        "Missing OAuth code or state parameter. Please run /link in-game again."
                    )
                    return
                }

                val pending = consumePendingState(state)
                if (pending == null) {
                    sendHtml(
                        exchange,
                        400,
                        "Link Expired",
                        "This link session has expired or was already used. Please run /link in-game again."
                    )
                    return
                }

                val settings = settingsProvider()
                val tokenResponse = httpClient.exchangeAuthorizationCode(code, settings.redirectUri).join()
                val tiltifyUser = httpClient.getCurrentUser(tokenResponse.accessToken).join()

                val linked = database.saveAccountLink(
                    hytaleUuid = pending.hytaleUuid,
                    hytaleUsername = pending.hytaleUsername,
                    tiltifyUserId = tiltifyUser.id,
                    tiltifyUsername = tiltifyUser.username,
                    email = tiltifyUser.email
                )

                if (linked == null) {
                    sendHtml(
                        exchange,
                        500,
                        "Link Failed",
                        "We verified your Tiltify account, but failed to save the link. Please try again later."
                    )
                    return
                }

                val stats = database.getDonationStatsByUuid(linked.hytaleUuid)
                runCatching {
                    netCoreProvider().bus().publish(
                        ACCOUNT_LINK_EVENT_BUS_TOPIC,
                        dev.rm20.tiltify.iEvent.TiltifyAccountLinkEvent(
                            hytaleUuid = linked.hytaleUuid,
                            hytaleUsername = linked.hytaleUsername,
                            tiltifyUserId = linked.tiltifyUserId,
                            tiltifyUsername = linked.tiltifyUsername,
                            hasDonated = linked.hasDonated || stats.donationCount > 0,
                            donationCount = stats.donationCount,
                            totalDonated = stats.totalDonated
                        )
                    )
                }
                runCatching {
                    netCoreProvider().bus().publish(
                        LINK_BUS_TOPIC,
                        AccountLinkNotice(
                            hytaleUuid = linked.hytaleUuid.toString(),
                            linked = true,
                            tiltifyDisplay = tiltifyUser.username ?: tiltifyUser.id,
                            donationCount = stats.donationCount,
                            totalDonated = stats.totalDonated
                        )
                    )
                }.onFailure {
                    playerNotifier(pending.hytaleUuid, tiltifyUser.username ?: tiltifyUser.id)
                }

                val displayTiltify = escapeHtml(tiltifyUser.username ?: tiltifyUser.id)
                val displayHytale = escapeHtml(pending.hytaleUsername)
                val linkedSummary = if (stats.donationCount > 0) {
                    String.format(
                        "<br/>Found %d donation%s totaling $%.2f and linked to your account.",
                        stats.donationCount,
                        if (stats.donationCount == 1) "" else "s",
                        stats.totalDonated
                    )
                } else {
                    ""
                }
                sendHtml(
                    exchange,
                    200,
                    "Account Linked",
                    "Your Hytale account ($displayHytale) is now linked to Tiltify ($displayTiltify). You may close this tab.$linkedSummary"
                )
            } catch (e: Exception) {
                LOGGER.at(Level.SEVERE).log("Error handling Tiltify OAuth callback", e)
                sendHtml(
                    exchange,
                    500,
                    "Link Failed",
                    "An unexpected error occurred while linking your Tiltify account. Please try again."
                )
            }
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in rawQuery.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            result[URLDecoder.decode(key, StandardCharsets.UTF_8)] =
                URLDecoder.decode(value, StandardCharsets.UTF_8)
        }
        return result
    }

    private fun sendHtml(exchange: HttpExchange, status: Int, title: String, message: String) {
        val html = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <title>${escapeHtml(title)}</title>
              <style>
                html, body {
                  min-height: 100vh;
                  margin: 0;
                }
                body {
                  font-family: system-ui, -apple-system, sans-serif;
                  background-color: #0b0e11;
                  background:
                    radial-gradient(ellipse 90% 55% at 50% 118%, rgba(255,200,100,0.18), transparent 60%),
                    radial-gradient(ellipse 60% 40% at 82% -8%, rgba(163,199,171,0.12), transparent 65%),
                    radial-gradient(ellipse 40% 30% at 8% 20%, rgba(163,199,171,0.06), transparent 70%),
                    #0b0e11;
                  display: grid;
                  place-items: center;
                  text-align: center;
                  padding: 2rem;
                  box-sizing: border-box;
                }
                .text-cream-300 { color: #f3e8d2; }
                .text-gold-300 { color: #fcd34d; }
                h1 { margin: 0 0 0.75rem; font-size: 2rem; font-weight: 700; }
                p { margin: 0; font-size: 1.1rem; line-height: 1.6; max-width: 520px; }
              </style>
            </head>
            <body>
              <main>
                <h1 class="text-gold-300">${escapeHtml(title)}</h1>
                <p class="text-cream-300">$message</p>
              </main>
            </body>
            </html>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(status, html.size.toLong())
        exchange.responseBody.use { it.write(html) }
    }

    private fun escapeHtml(input: String): String =
        input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
}
