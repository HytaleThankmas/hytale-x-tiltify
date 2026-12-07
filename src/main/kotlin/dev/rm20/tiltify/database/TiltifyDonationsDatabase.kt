package dev.rm20.tiltify.database

import com.google.gson.Gson
import com.melodic.thankmasnet.Db
import com.melodic.thankmasnet.ThankmasNet
import dev.rm20.tiltify.models.RewardInfo
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.ResultSet
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger


/**
 * Saved DonationData
 * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
 *
 * @constructor Creates a new Donation
 * @property id
 * @property amount
 * @property currency
 * @property comment
 * @property reward
 * @property timestamp
 */
data class DonationData(
    val id: String,
    val amount: Double,
    val currency: String,
    val comment: String?,
    val reward: RewardInfo?,
    val timestamp: String?
)

/**
 * Donor profile
 * Data class — a value holder; `equals`, `hashCode`, `toString` and `copy` are generated.
 *
 * @constructor Creates a new DonorProfile
 * @property email
 * @property name
 * @property hytaleUuid the hytale uuid
 * @property hytaleUsername the hytale username
 * @property totalDonated the total donated
 * @property donations the list of saved dontations
 */
data class DonorProfile(
    val email: String,
    val name: String,
    val hytaleUuid: UUID?,
    val hytaleUsername: String?,
    val totalDonated: Double,
    val donations: List<DonationData>
)

class TiltifyDonationsDatabase(
    private val db: Db = ThankmasNet.get().core().db()
) {
    companion object {
        private val LOGGER = Logger.getLogger(TiltifyDonationsDatabase::class.java.name)
        const val MODULE = "tiltify"
        val MIGRATIONS = arrayOf("db/tiltify/V1__tiltify_tables.sql")
        const val DONATION_BUS_TOPIC = "tiltify.donation"

        fun hashEmail(email: String?, fallbackName: String = ""): String {
            val normalized = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
                ?: "anon:${fallbackName.trim().lowercase()}"
            return sha256Hex(normalized)
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private val gson = Gson()

    init {
        db.migrate(MODULE, TiltifyDonationsDatabase::class.java.classLoader, *MIGRATIONS)
    }


    /**
     * Saves a donation and creates/updates the associated donor profile atomically.
     *
     * @param email
     * @param name
     * @param uuid
     * @param username
     * @param donation
     * @return `true` if the condition holds, `false` otherwise
     */
    fun saveDonation(
        email: String?,
        name: String,
        uuid: UUID?,
        username: String?,
        donation: DonationData
    ): SaveResult {
        val keyEmail = hashEmail(email, name)

        return try {
            db.transaction { conn ->
                conn.prepareStatement(
                    """
                    INSERT INTO tiltify_donors (email, name, hytale_uuid, hytale_username, total_donated)
                    VALUES (?, ?, ?, ?, 0.0)
                    ON CONFLICT (email) DO UPDATE
                    SET name = EXCLUDED.name,
                        hytale_uuid = COALESCE(EXCLUDED.hytale_uuid, tiltify_donors.hytale_uuid),
                        hytale_username = COALESCE(EXCLUDED.hytale_username, tiltify_donors.hytale_username)
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, keyEmail)
                    ps.setString(2, name)
                    ps.setObject(3, uuid)
                    ps.setString(4, username)
                    ps.executeUpdate()
                }

                val inserted = conn.prepareStatement(
                    """
                    INSERT INTO tiltify_donations (id, donor_email, amount, currency, comment, reward_json)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, donation.id)
                    ps.setString(2, keyEmail)
                    ps.setDouble(3, donation.amount)
                    ps.setString(4, donation.currency)
                    ps.setString(5, donation.comment)
                    ps.setString(6, donation.reward?.let { gson.toJson(it) })
                    ps.executeUpdate()
                }

                if (inserted == 0) {
                    return@transaction SaveResult.DUPLICATE
                }

                conn.prepareStatement(
                    "UPDATE tiltify_donors SET total_donated = total_donated + ? WHERE email = ?"
                ).use { ps ->
                    ps.setDouble(1, donation.amount)
                    ps.setString(2, keyEmail)
                    ps.executeUpdate()
                }

                SaveResult.SUCCESS
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to save donation ${donation.id} for $keyEmail", e)
            SaveResult.ERROR
        }
    }

    /**
     * Retrieves full donor profile including all historical donations.
     *
     * @param emailOrName the email or name
     * @return the donor profile
     */
    fun getDonorProfileByEmail(emailOrName: String): DonorProfile? {
        val normalized = emailOrName.trim().lowercase()
        val hashedEmail = sha256Hex(normalized)
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT email, name, hytale_uuid, hytale_username, total_donated
                    FROM tiltify_donors
                    WHERE email = ? OR lower(name) = ?
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, hashedEmail)
                    ps.setString(2, normalized)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return@query null
                        buildDonorProfile(conn, rs)
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load donor profile for: $emailOrName", e)
            null
        }
    }

    /**
     * Updates an existing donation's comment.
     *
     * @param donationId the donation id
     * @param newComment the new comment
     * @return `true` if the condition holds, `false` otherwise
     */
    fun updateDonationComment(donationId: String, newComment: String): Boolean {
        return try {
            db.query { conn ->
                conn.prepareStatement("UPDATE tiltify_donations SET comment = ? WHERE id = ?").use { ps ->
                    ps.setString(1, newComment)
                    ps.setString(2, donationId)
                    ps.executeUpdate() > 0
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to update comment for donation $donationId", e)
            false
        }
    }

    /**
     * Manually links a Hytale UUID and username to a donor profile by email.
     *
     * @param email
     * @param uuid
     * @param username
     * @return `true` if the condition holds, `false` otherwise
     */
    fun linkPlayerToDonor(email: String, uuid: UUID, username: String): Boolean {
        val keyEmail = hashEmail(email)
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    "UPDATE tiltify_donors SET hytale_uuid = ?, hytale_username = ? WHERE email = ?"
                ).use { ps ->
                    ps.setObject(1, uuid)
                    ps.setString(2, username)
                    ps.setString(3, keyEmail)
                    ps.executeUpdate() > 0
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to link player $username to email $email", e)
            false
        }
    }

    /**
     * Retrieves full donor profile by Hytale UUID.
     *
     * @param uuid Hytale UUID
     * @return the donor profile
     */
    fun getDonorProfileByUuid(uuid: UUID): DonorProfile? {
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT email, name, hytale_uuid, hytale_username, total_donated
                    FROM tiltify_donors
                    WHERE hytale_uuid = ?
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, uuid)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return@query null
                        buildDonorProfile(conn, rs)
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load donor profile for UUID: $uuid", e)
            null
        }
    }

    private fun buildDonorProfile(conn: java.sql.Connection, donorRs: ResultSet): DonorProfile {
        val donorEmail = donorRs.getString("email")
        val uuidObj = donorRs.getObject("hytale_uuid")
        val parsedUuid = when (uuidObj) {
            is UUID -> uuidObj
            is String -> uuidObj.takeIf { it.isNotBlank() }?.let(UUID::fromString)
            else -> null
        }

        val donationsList = mutableListOf<DonationData>()
        conn.prepareStatement(
            """
            SELECT id, amount, currency, comment, reward_json, created_at
            FROM tiltify_donations
            WHERE donor_email = ?
            ORDER BY created_at DESC
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, donorEmail)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val rewardRaw = rs.getString("reward_json")
                    val parsedReward = rewardRaw?.let { gson.fromJson(it, RewardInfo::class.java) }
                    donationsList.add(
                        DonationData(
                            id = rs.getString("id"),
                            amount = rs.getDouble("amount"),
                            currency = rs.getString("currency"),
                            comment = rs.getString("comment"),
                            reward = parsedReward,
                            timestamp = rs.getTimestamp("created_at")?.toInstant()?.toString()
                        )
                    )
                }
            }
        }

        return DonorProfile(
            email = donorEmail,
            name = donorRs.getString("name"),
            hytaleUuid = parsedUuid,
            hytaleUsername = donorRs.getString("hytale_username"),
            totalDonated = donorRs.getDouble("total_donated"),
            donations = donationsList
        )
    }

    enum class SaveResult {
        SUCCESS,
        DUPLICATE,
        ERROR
    }
}
