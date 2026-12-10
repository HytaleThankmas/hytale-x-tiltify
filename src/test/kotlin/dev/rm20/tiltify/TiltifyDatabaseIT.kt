package dev.rm20.tiltify

import com.melodic.thankmasnet.NetConfig
import com.melodic.thankmasnet.NetCore
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import dev.rm20.tiltify.tiltifyAPI.http.TiltifyHttpClient
import dev.rm20.tiltify.tiltifyAPI.oauth.TiltifyOAuthService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.params.SetParams
import java.net.InetSocketAddress
import java.net.Socket
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class TiltifyDatabaseIT {

    data class TestDonationBroadcast(val id: String = "", val amount: Double = 0.0)
    data class TestAccountLinkBroadcast(
        val hytaleUuid: UUID = UUID(0L, 0L),
        val hytaleUsername: String = "",
        val hasDonated: Boolean = false
    )

    companion object {
        private val DOT_ENV: Map<String, String> by lazy {
            val map = mutableMapOf<String, String>()
            var dir: java.nio.file.Path? = java.nio.file.Path.of("").toAbsolutePath()
            while (dir != null) {
                val envFile = dir.resolve(".env")
                if (java.nio.file.Files.isRegularFile(envFile)) {
                    java.nio.file.Files.readAllLines(envFile).forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                            val eq = trimmed.indexOf('=')
                            if (eq > 0) map[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
                        }
                    }
                    break
                }
                dir = dir.parent
            }
            map
        }

        private fun envOrDefault(key: String, fallback: String): String =
            System.getenv(key)?.takeIf { it.isNotBlank() }
                ?: DOT_ENV[key]?.takeIf { it.isNotBlank() }
                ?: fallback

        private val PG_URL = envOrDefault("THANKMAS_TEST_POSTGRES_URL", "jdbc:postgresql://127.0.0.1:5432/hytale")
        private val PG_USER = envOrDefault("THANKMAS_TEST_POSTGRES_USER", "hytale")
        private val PG_PASS = envOrDefault("THANKMAS_TEST_POSTGRES_PASSWORD", "")
        private val REDIS_URL = envOrDefault("THANKMAS_TEST_REDIS_URL", "redis://127.0.0.1:6379")

        private fun reachable(port: Int): Boolean = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 500)
                true
            }
        } catch (_: Exception) {
            false
        }

        private fun server(id: String, environment: String): NetCore = NetCore(
            NetConfig(id, environment, PG_URL, PG_USER, PG_PASS, 2, REDIS_URL, null, 0)
        )
    }

    @BeforeEach
    fun requireServices() {
        assumeTrue(reachable(5432) && reachable(6379), "Postgres and Redis must be running")
        try {
            DriverManager.getConnection(PG_URL, PG_USER, PG_PASS).use { conn ->
                assumeTrue(conn.isValid(1), "Postgres test database must be accessible")
            }
        } catch (e: Exception) {
            assumeTrue(false, "Postgres test database is not accessible: ${e.message}")
        }
    }

    private fun awaitCondition(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue(condition(), "Condition did not become true within ${timeoutMs}ms")
    }

    @Test
    fun donationsDedupLeaderAndBroadcastAcrossServers() {
        val environment = "test-${UUID.randomUUID()}"
        server("a", environment).use { serverA ->
            server("b", environment).use { serverB ->
                val dbA = TiltifyDonationsDatabase(serverA.db())
                val dbB = TiltifyDonationsDatabase(serverB.db())

                val receivedOnA = CopyOnWriteArrayList<TestDonationBroadcast>()
                val receivedOnB = CopyOnWriteArrayList<TestDonationBroadcast>()
                serverA.bus().subscribe(TiltifyDonationsDatabase.DONATION_BUS_TOPIC, TestDonationBroadcast::class.java) {
                    receivedOnA.add(it)
                }
                serverB.bus().subscribe(TiltifyDonationsDatabase.DONATION_BUS_TOPIC, TestDonationBroadcast::class.java) {
                    receivedOnB.add(it)
                }

                val email = "donor-${UUID.randomUUID()}@example.com"
                val donationId = "don-${UUID.randomUUID()}"
                val donation = DonationData(
                    id = donationId,
                    amount = 25.0,
                    currency = "USD",
                    comment = "Go Thankmas!",
                    reward = null,
                    timestamp = "2026-12-07T17:15:00Z"
                )

                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.SUCCESS,
                    dbA.saveDonation(email, "TestDonor", null, null, donation)
                )
                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.DUPLICATE,
                    dbB.saveDonation(email, "TestDonor", null, null, donation)
                )

                val playerUuid = UUID.randomUUID()
                assertTrue(dbA.linkPlayerToDonor(email, playerUuid, "TestPlayer"))
                assertTrue(dbA.updateDonationComment(donationId, "Updated comment"))

                val profileOnB = dbB.getDonorProfileByUuid(playerUuid)
                assertNotNull(profileOnB)
                assertEquals(64, profileOnB!!.email.length)
                assertFalse(profileOnB.email.contains("@"))
                assertEquals(25.0, profileOnB.totalDonated)
                assertEquals("Updated comment", profileOnB.donations.first().comment)

                val byEmailOnB = dbB.getDonorProfileByEmail(email)
                assertNotNull(byEmailOnB)
                assertEquals(profileOnB.email, byEmailOnB!!.email)

                val guardKeyA = serverA.key("tiltify:donation:$donationId")
                val guardKeyB = serverB.key("tiltify:donation:$donationId")
                assertEquals("OK", serverA.redis().set(guardKeyA, "1", SetParams.setParams().nx().ex(60)))
                assertFalse("OK" == serverB.redis().set(guardKeyB, "1", SetParams.setParams().nx().ex(60)))

                serverA.bus().publish(
                    TiltifyDonationsDatabase.DONATION_BUS_TOPIC,
                    TestDonationBroadcast(donationId, 25.0)
                )

                awaitCondition { receivedOnA.size == 1 && receivedOnB.size == 1 }
                assertEquals(donationId, receivedOnB.first().id)

                serverA.leader("tiltify.webhook").use { leaderA ->
                    serverB.leader("tiltify.webhook").use { leaderB ->
                        awaitCondition { leaderA.isLeader || leaderB.isLeader }
                        assertFalse(leaderA.isLeader && leaderB.isLeader)
                    }
                }
            }
        }
    }

    @Test
    fun accountLinkingPersistsAndTracksDonationState() {
        val environment = "test-${UUID.randomUUID()}"
        server("a", environment).use { serverA ->
            val db = TiltifyDonationsDatabase(serverA.db())
            val settings = TiltifyOAuthService.OAuthSettings(
                clientId = "test-client-id",
                redirectUri = "https://example.com/oauth/tiltify/callback",
                scope = "public"
            )
            val oauthService = TiltifyOAuthService(
                database = db,
                httpClient = TiltifyHttpClient("test-client-id", "test-client-secret"),
                settingsProvider = { settings },
                netCoreProvider = { serverA },
                playerNotifier = { _, _ -> }
            )

            val playerUuid = UUID.randomUUID()
            val playerName = "LinkTester-${playerUuid.toString().substring(0, 6)}"
            val authUrl = oauthService.createAuthorizationUrl(playerUuid, playerName)
            assertTrue(authUrl.startsWith("https://v5api.tiltify.com/oauth/authorize?"))
            assertTrue(authUrl.contains("client_id=test-client-id"))
            assertTrue(authUrl.contains("scope=public"))

            val state = authUrl.substringAfter("state=").substringBefore("&")
            val consumed = oauthService.consumePendingState(state)
            assertNotNull(consumed)
            assertEquals(playerUuid, consumed!!.hytaleUuid)
            assertEquals(playerName, consumed.hytaleUsername)
            // One-time use: second consumption must return null
            assertNull(oauthService.consumePendingState(state))

            val tiltifyId = "tiltify-${UUID.randomUUID()}"
            val email = "linked-${UUID.randomUUID()}@example.com"
            val initialLink = db.saveAccountLink(
                hytaleUuid = playerUuid,
                hytaleUsername = playerName,
                tiltifyUserId = tiltifyId,
                tiltifyUsername = "Stunky",
                email = email
            )
            assertNotNull(initialLink)
            assertFalse(initialLink!!.hasDonated)
            assertEquals(TiltifyDonationsDatabase.hashEmail(email), initialLink.emailHash)
            assertEquals(64, initialLink.emailHash!!.length)
            assertFalse(initialLink.emailHash!!.contains("@"))
            assertEquals(tiltifyId, initialLink.tiltifyUserId)

            val donationId = "don-${UUID.randomUUID()}"
            val saveResult = db.saveDonation(
                email = email,
                name = "Stunky",
                uuid = null,
                username = null,
                donation = DonationData(donationId, 15.0, "USD", "Linked!", null, null)
            )
            assertEquals(TiltifyDonationsDatabase.SaveResult.SUCCESS, saveResult)

            val updatedByUuid = db.getLinkedAccountByUuid(playerUuid)
            assertNotNull(updatedByUuid)
            assertTrue(updatedByUuid!!.hasDonated)
            assertEquals(TiltifyDonationsDatabase.hashEmail(email), updatedByUuid.emailHash)
            assertEquals(tiltifyId, updatedByUuid.tiltifyUserId)

            val updatedByTiltifyId = db.getLinkedAccountByTiltifyId(tiltifyId)
            assertNotNull(updatedByTiltifyId)
            assertEquals(playerUuid, updatedByTiltifyId!!.hytaleUuid)
            assertTrue(updatedByTiltifyId.hasDonated)

            val donorProfile = db.getDonorProfileByUuid(playerUuid)
            assertNotNull(donorProfile)
            assertEquals(15.0, donorProfile!!.totalDonated)

            // Cross-server unlink & bus notification
            server("b", environment).use { serverB ->
                val dbB = TiltifyDonationsDatabase(serverB.db())
                val receivedOnB = CopyOnWriteArrayList<TiltifyOAuthService.AccountLinkNotice>()
                serverB.bus().subscribe(
                    TiltifyOAuthService.LINK_BUS_TOPIC,
                    TiltifyOAuthService.AccountLinkNotice::class.java
                ) { receivedOnB.add(it) }

                val removed = db.unlinkAccount(playerName)
                assertNotNull(removed)
                assertEquals(playerUuid, removed!!.hytaleUuid)
                assertNull(dbB.getLinkedAccountByUuid(playerUuid))
                assertNull(dbB.getDonorProfileByUuid(playerUuid))

                serverA.bus().publish(
                    TiltifyOAuthService.LINK_BUS_TOPIC,
                    TiltifyOAuthService.AccountLinkNotice(playerUuid.toString(), false, "Stunky")
                )
                awaitCondition { receivedOnB.size == 1 }
                assertFalse(receivedOnB.first().linked)
                assertEquals(playerUuid.toString(), receivedOnB.first().hytaleUuid)

                // Pending username claim -> confirm flow via Postgres across servers (supports multiple donations)
                val guestUuid = UUID.randomUUID()
                val guestName = "Lillipup-${guestUuid.toString().substring(0, 6)}"
                val guestEmail1 = "lillipup-1-${UUID.randomUUID()}@example.com"
                val guestEmail2 = "lillipup-2-${UUID.randomUUID()}@example.com"

                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.SUCCESS,
                    db.saveDonation(
                        email = guestEmail1,
                        name = guestName,
                        uuid = null,
                        username = null,
                        donation = DonationData("don-${UUID.randomUUID()}", 10.0, "USD", "Go!", null, null)
                    )
                )
                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.SUCCESS,
                    db.saveDonation(
                        email = guestEmail2,
                        name = guestName,
                        uuid = null,
                        username = null,
                        donation = DonationData("don-${UUID.randomUUID()}", 15.0, "USD", "Go again!", null, null)
                    )
                )

                val unlinkedMatches = dbB.findUnlinkedDonationsByName(guestName.lowercase())
                assertEquals(2, unlinkedMatches.size)

                val confirmed = dbB.confirmAllUnlinkedByName(guestUuid, guestName)
                assertNotNull(confirmed)
                assertTrue(confirmed!!.hasDonated)
                assertNull(confirmed.tiltifyUserId)
                assertEquals(25.0, db.getDonorProfileByUuid(guestUuid)!!.totalDonated)
                assertTrue(dbB.findUnlinkedDonationsByName(guestName).isEmpty())

                // Lookup by Tiltify username + admin recent donations & manual linkDonationById
                val oauthPlayerUuid = UUID.randomUUID()
                val oauthTiltifyName = "TiltifyUser-${oauthPlayerUuid.toString().substring(0, 6)}"
                db.saveAccountLink(oauthPlayerUuid, "OAuthPlayer", "tid-$oauthPlayerUuid", oauthTiltifyName, null)
                val byTiltifyName = dbB.getLinkedAccountByTiltifyUsername(oauthTiltifyName.lowercase())
                assertNotNull(byTiltifyName)
                assertEquals(oauthPlayerUuid, byTiltifyName!!.hytaleUuid)

                val unlinkedDonId = "don-${UUID.randomUUID()}"
                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.SUCCESS,
                    db.saveDonation(
                        email = "unlinked-${UUID.randomUUID()}@example.com",
                        name = "MysteryDonor",
                        uuid = null,
                        username = null,
                        donation = DonationData(unlinkedDonId, 42.5, "USD", "Keep it up!", null, null)
                    )
                )
                val recentBefore = dbB.getRecentDonations(50).firstOrNull { it.id == unlinkedDonId }
                assertNotNull(recentBefore)
                assertNull(recentBefore!!.hytaleUsername)

                val adminTargetUuid = UUID.randomUUID()
                assertTrue(db.linkDonationById(unlinkedDonId, adminTargetUuid, "AdminLinkedPlayer"))
                val recentAfter = dbB.getRecentDonations(50).firstOrNull { it.id == unlinkedDonId }
                assertNotNull(recentAfter)
                assertEquals("AdminLinkedPlayer", recentAfter!!.hytaleUsername)
                assertEquals(42.5, dbB.getDonorProfileByUuid(adminTargetUuid)!!.totalDonated)

                // Donate first, then OAuth-link later -> backfills email_hash, has_donated, and past donations
                val preDonateUuid = UUID.randomUUID()
                val preDonateTiltifyName = "PreDonor-${preDonateUuid.toString().substring(0, 6)}"
                val preDonateEmail = "predonor-${UUID.randomUUID()}@example.com"
                assertEquals(
                    TiltifyDonationsDatabase.SaveResult.SUCCESS,
                    db.saveDonation(
                        email = preDonateEmail,
                        name = preDonateTiltifyName,
                        uuid = null,
                        username = null,
                        donation = DonationData("don-${UUID.randomUUID()}", 30.0, "USD", "Before link!", null, null)
                    )
                )
                val backfilledLink = db.saveAccountLink(
                    hytaleUuid = preDonateUuid,
                    hytaleUsername = "PreDonateHytale",
                    tiltifyUserId = "tid-$preDonateUuid",
                    tiltifyUsername = preDonateTiltifyName,
                    email = null
                )
                assertNotNull(backfilledLink)
                assertTrue(backfilledLink!!.hasDonated)
                assertEquals(TiltifyDonationsDatabase.hashEmail(preDonateEmail), backfilledLink.emailHash)
                assertEquals(30.0, dbB.getDonorProfileByUuid(preDonateUuid)!!.totalDonated)
                val stats = dbB.getDonationStatsByUuid(preDonateUuid)
                assertEquals(1, stats.donationCount)
                assertEquals(30.0, stats.totalDonated)

                // Verify account link event payload serializes cleanly across servers via ThankmasNet bus
                val linkEventsOnB = CopyOnWriteArrayList<TestAccountLinkBroadcast>()
                serverB.bus().subscribe(
                    TiltifyOAuthService.ACCOUNT_LINK_EVENT_BUS_TOPIC,
                    TestAccountLinkBroadcast::class.java
                ) { linkEventsOnB.add(it) }
                serverA.bus().publish(
                    TiltifyOAuthService.ACCOUNT_LINK_EVENT_BUS_TOPIC,
                    TestAccountLinkBroadcast(
                        hytaleUuid = preDonateUuid,
                        hytaleUsername = "PreDonateHytale",
                        hasDonated = true
                    )
                )
                awaitCondition { linkEventsOnB.size == 1 }
                assertEquals(preDonateUuid, linkEventsOnB.first().hytaleUuid)
                assertTrue(linkEventsOnB.first().hasDonated)
            }
        }
    }
}
