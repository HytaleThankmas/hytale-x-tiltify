package dev.rm20.tiltify

import com.melodic.thankmasnet.NetConfig
import com.melodic.thankmasnet.NetCore
import dev.rm20.tiltify.database.DonationData
import dev.rm20.tiltify.database.TiltifyDonationsDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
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
}
