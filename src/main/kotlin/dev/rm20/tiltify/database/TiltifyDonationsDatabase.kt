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

data class LinkedTiltifyAccount(
    val hytaleUuid: UUID,
    val hytaleUsername: String,
    val tiltifyUserId: String?,
    val tiltifyUsername: String?,
    val emailHash: String?,
    val hasDonated: Boolean,
    val linkedAt: String?,
    val updatedAt: String?
)

data class DonationRecord(
    val id: String,
    val donorEmailHash: String,
    val donorName: String,
    val amount: Double,
    val currency: String,
    val comment: String?,
    val hytaleUuid: UUID?,
    val hytaleUsername: String?,
    val createdAt: String?
)

data class LinkDonationStats(
    val donationCount: Int,
    val totalDonated: Double
)

data class UnlinkedDonorSummary(
    val emailHash: String,
    val donorName: String,
    val donationCount: Int,
    val totalAmount: Double
)

class TiltifyDonationsDatabase(
    private val db: Db = ThankmasNet.get().core().db()
) {
    companion object {
        private val LOGGER = Logger.getLogger(TiltifyDonationsDatabase::class.java.name)
        const val MODULE = "tiltify"
        val MIGRATIONS = arrayOf(
            "db/tiltify/V1__tiltify_tables.sql",
            "db/tiltify/V2__tiltify_account_links.sql",
            "db/tiltify/V3__drop_plaintext_email_from_account_links.sql",
            "db/tiltify/V4__nullable_tiltify_user_id.sql"
        )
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
                var resolvedUuid = uuid
                var resolvedUsername = username
                if ((resolvedUuid == null || resolvedUsername == null) && !email.isNullOrBlank()) {
                    conn.prepareStatement(
                        "SELECT hytale_uuid, hytale_username FROM tiltify_account_links WHERE email_hash = ? LIMIT 1"
                    ).use { ps ->
                        ps.setString(1, keyEmail)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                if (resolvedUuid == null) resolvedUuid = parseUuid(rs.getObject("hytale_uuid"))
                                if (resolvedUsername == null) resolvedUsername = rs.getString("hytale_username")
                            }
                        }
                    }
                }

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
                    ps.setObject(3, resolvedUuid)
                    ps.setString(4, resolvedUsername)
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

                if (resolvedUuid != null) {
                    val backfilledEmailHash = if (!email.isNullOrBlank()) keyEmail else null
                    conn.prepareStatement(
                        """
                        UPDATE tiltify_account_links
                        SET has_donated = true,
                            email_hash = COALESCE(email_hash, ?),
                            updated_at = now()
                        WHERE hytale_uuid = ?
                        """.trimIndent()
                    ).use { ps ->
                        ps.setString(1, backfilledEmailHash)
                        ps.setObject(2, resolvedUuid)
                        ps.executeUpdate()
                    }
                } else if (!email.isNullOrBlank()) {
                    conn.prepareStatement(
                        "UPDATE tiltify_account_links SET has_donated = true, updated_at = now() WHERE email_hash = ?"
                    ).use { ps ->
                        ps.setString(1, keyEmail)
                        ps.executeUpdate()
                    }
                }

                SaveResult.SUCCESS
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to save donation ${donation.id} for $keyEmail", e)
            SaveResult.ERROR
        }
    }

    fun donationExists(donationId: String): Boolean {
        return try {
            db.query { conn ->
                conn.prepareStatement("SELECT 1 FROM tiltify_donations WHERE id = ? LIMIT 1").use { ps ->
                    ps.setString(1, donationId)
                    ps.executeQuery().use { it.next() }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.WARNING, "Failed to check existence of donation $donationId", e)
            false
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
                var primaryEmail: String? = null
                var primaryName: String? = null
                var primaryUsername: String? = null
                var combinedTotal = 0.0

                conn.prepareStatement(
                    """
                    SELECT email, name, hytale_username, total_donated
                    FROM tiltify_donors
                    WHERE hytale_uuid = ?
                    ORDER BY total_donated DESC
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, uuid)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            if (primaryEmail == null) {
                                primaryEmail = rs.getString("email")
                                primaryName = rs.getString("name")
                                primaryUsername = rs.getString("hytale_username")
                            }
                            combinedTotal += rs.getDouble("total_donated")
                        }
                    }
                }

                val resolvedEmail = primaryEmail ?: return@query null
                val donationsList = mutableListOf<DonationData>()
                conn.prepareStatement(
                    """
                    SELECT dn.id, dn.amount, dn.currency, dn.comment, dn.reward_json, dn.created_at
                    FROM tiltify_donations dn
                    JOIN tiltify_donors d ON d.email = dn.donor_email
                    WHERE d.hytale_uuid = ?
                    ORDER BY dn.created_at DESC
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, uuid)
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

                DonorProfile(
                    email = resolvedEmail,
                    name = primaryName ?: "",
                    hytaleUuid = uuid,
                    hytaleUsername = primaryUsername,
                    totalDonated = combinedTotal,
                    donations = donationsList
                )
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load donor profile for UUID: $uuid", e)
            null
        }
    }

    fun saveAccountLink(
        hytaleUuid: UUID,
        hytaleUsername: String,
        tiltifyUserId: String,
        tiltifyUsername: String?,
        email: String?
    ): LinkedTiltifyAccount? {
        val normalizedEmail = email?.trim()?.takeIf { it.isNotBlank() }
        var resolvedEmailHash = normalizedEmail?.let { hashEmail(it) }

        return try {
            db.transaction { conn ->
                if (resolvedEmailHash == null && !tiltifyUsername.isNullOrBlank()) {
                    conn.prepareStatement(
                        """
                        SELECT email
                        FROM tiltify_donors
                        WHERE lower(name) = lower(?) AND hytale_uuid IS NULL
                        ORDER BY total_donated DESC
                        LIMIT 1
                        """.trimIndent()
                    ).use { ps ->
                        ps.setString(1, tiltifyUsername.trim())
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                resolvedEmailHash = rs.getString("email")
                            }
                        }
                    }
                }

                var hasDonated = false
                if (resolvedEmailHash != null) {
                    conn.prepareStatement(
                        """
                        UPDATE tiltify_donors
                        SET hytale_uuid = ?, hytale_username = ?
                        WHERE email = ?
                        """.trimIndent()
                    ).use { ps ->
                        ps.setObject(1, hytaleUuid)
                        ps.setString(2, hytaleUsername)
                        ps.setString(3, resolvedEmailHash)
                        ps.executeUpdate()
                    }
                }

                conn.prepareStatement(
                    """
                    SELECT 1
                    FROM tiltify_donors d
                    JOIN tiltify_donations dn ON dn.donor_email = d.email
                    WHERE d.hytale_uuid = ? OR (? IS NOT NULL AND d.email = ?)
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, resolvedEmailHash)
                    ps.setString(3, resolvedEmailHash)
                    ps.executeQuery().use { rs ->
                        hasDonated = rs.next()
                    }
                }

                // Clear any stale link for the same tiltify_user_id on a different Hytale UUID
                conn.prepareStatement(
                    "DELETE FROM tiltify_account_links WHERE tiltify_user_id = ? AND hytale_uuid <> ?"
                ).use { ps ->
                    ps.setString(1, tiltifyUserId)
                    ps.setObject(2, hytaleUuid)
                    ps.executeUpdate()
                }

                val anonPlaceholderHash = hashEmail(null, tiltifyUsername ?: "")
                val linkEmailHash = resolvedEmailHash?.takeIf { it != anonPlaceholderHash }

                conn.prepareStatement(
                    """
                    INSERT INTO tiltify_account_links (
                        hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (hytale_uuid) DO UPDATE
                    SET hytale_username = EXCLUDED.hytale_username,
                        tiltify_user_id = EXCLUDED.tiltify_user_id,
                        tiltify_username = COALESCE(EXCLUDED.tiltify_username, tiltify_account_links.tiltify_username),
                        email_hash = COALESCE(EXCLUDED.email_hash, tiltify_account_links.email_hash),
                        has_donated = tiltify_account_links.has_donated OR EXCLUDED.has_donated,
                        updated_at = now()
                    RETURNING hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, hytaleUsername)
                    ps.setString(3, tiltifyUserId)
                    ps.setString(4, tiltifyUsername)
                    ps.setString(5, linkEmailHash)
                    ps.setBoolean(6, hasDonated)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to save Tiltify account link for $hytaleUsername ($hytaleUuid)", e)
            null
        }
    }

    fun getLinkedAccountByUuid(uuid: UUID): LinkedTiltifyAccount? {
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    FROM tiltify_account_links
                    WHERE hytale_uuid = ?
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, uuid)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load linked Tiltify account for UUID: $uuid", e)
            null
        }
    }

    fun getLinkedAccountByTiltifyId(tiltifyUserId: String): LinkedTiltifyAccount? {
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    FROM tiltify_account_links
                    WHERE tiltify_user_id = ?
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, tiltifyUserId)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load linked Tiltify account for Tiltify ID: $tiltifyUserId", e)
            null
        }
    }

    fun getLinkedAccountByEmail(email: String): LinkedTiltifyAccount? {
        val emailHash = hashEmail(email)
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    FROM tiltify_account_links
                    WHERE email_hash = ?
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, emailHash)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load linked Tiltify account by email hash", e)
            null
        }
    }

    fun getLinkedAccountByTiltifyUsername(tiltifyUsername: String): LinkedTiltifyAccount? {
        val trimmed = tiltifyUsername.trim()
        if (trimmed.isEmpty()) return null
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    FROM tiltify_account_links
                    WHERE lower(tiltify_username) = lower(?)
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, trimmed)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load linked Tiltify account by Tiltify username: $tiltifyUsername", e)
            null
        }
    }

    fun getLinkedAccountByHytaleUsername(hytaleUsername: String): LinkedTiltifyAccount? {
        val trimmed = hytaleUsername.trim()
        if (trimmed.isEmpty()) return null
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    FROM tiltify_account_links
                    WHERE lower(hytale_username) = lower(?)
                    LIMIT 1
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, trimmed)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load linked Tiltify account by Hytale username: $hytaleUsername", e)
            null
        }
    }


    fun getRecentDonations(limit: Int = 100): List<DonationRecord> {
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT DISTINCT ON (dn.id)
                           dn.id, dn.donor_email, d.name, dn.amount, dn.currency, dn.comment,
                           COALESCE(l.hytale_uuid, d.hytale_uuid) AS hytale_uuid,
                           COALESCE(l.hytale_username, d.hytale_username) AS hytale_username,
                           dn.created_at
                    FROM tiltify_donations dn
                    JOIN tiltify_donors d ON d.email = dn.donor_email
                    LEFT JOIN tiltify_account_links l ON l.email_hash = dn.donor_email
                    ORDER BY dn.id, l.updated_at DESC NULLS LAST
                    """.trimIndent().let { inner ->
                        "SELECT * FROM ($inner) sub ORDER BY created_at DESC LIMIT ?"
                    }
                ).use { ps ->
                    ps.setInt(1, limit.coerceIn(1, 500))
                    ps.executeQuery().use { rs ->
                        val list = mutableListOf<DonationRecord>()
                        while (rs.next()) {
                            list.add(
                                DonationRecord(
                                    id = rs.getString("id"),
                                    donorEmailHash = rs.getString("donor_email"),
                                    donorName = rs.getString("name"),
                                    amount = rs.getDouble("amount"),
                                    currency = rs.getString("currency"),
                                    comment = rs.getString("comment"),
                                    hytaleUuid = parseUuid(rs.getObject("hytale_uuid")),
                                    hytaleUsername = rs.getString("hytale_username"),
                                    createdAt = rs.getTimestamp("created_at")?.toInstant()?.toString()
                                )
                            )
                        }
                        list
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to load recent donations", e)
            emptyList()
        }
    }

    fun getDonationStatsByUuid(uuid: UUID): LinkDonationStats {
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT COUNT(dn.id) AS donation_count, COALESCE(SUM(dn.amount), 0.0) AS total_donated
                    FROM tiltify_donors d
                    JOIN tiltify_donations dn ON dn.donor_email = d.email
                    WHERE d.hytale_uuid = ?
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, uuid)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            LinkDonationStats(
                                donationCount = rs.getInt("donation_count"),
                                totalDonated = rs.getDouble("total_donated")
                            )
                        } else {
                            LinkDonationStats(0, 0.0)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.WARNING, "Failed to load donation stats for UUID: $uuid", e)
            LinkDonationStats(0, 0.0)
        }
    }


    fun linkDonationById(donationId: String, hytaleUuid: UUID, hytaleUsername: String): Boolean {
        return try {
            db.transaction { conn ->
                val donorEmail = conn.prepareStatement(
                    "SELECT donor_email FROM tiltify_donations WHERE id = ? LIMIT 1"
                ).use { ps ->
                    ps.setString(1, donationId)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) rs.getString("donor_email") else null
                    }
                } ?: return@transaction false

                conn.prepareStatement(
                    "UPDATE tiltify_donors SET hytale_uuid = ?, hytale_username = ? WHERE email = ?"
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, hytaleUsername)
                    ps.setString(3, donorEmail)
                    ps.executeUpdate()
                }

                conn.prepareStatement(
                    """
                    INSERT INTO tiltify_account_links (
                        hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    )
                    VALUES (?, ?, NULL, NULL, ?, true, now(), now())
                    ON CONFLICT (hytale_uuid) DO UPDATE
                    SET hytale_username = EXCLUDED.hytale_username,
                        email_hash = COALESCE(tiltify_account_links.email_hash, EXCLUDED.email_hash),
                        has_donated = true,
                        updated_at = now()
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, hytaleUsername)
                    ps.setString(3, donorEmail)
                    ps.executeUpdate()
                }

                true
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to link donation $donationId to $hytaleUsername ($hytaleUuid)", e)
            false
        }
    }


    fun extractBackupUsername(reward: RewardInfo?, backupRewardId: String = ""): String? {
        if (reward == null) return null
        val requiredId = backupRewardId.trim()
        if (requiredId.isEmpty()) return null

        val claimMatch = reward.claims.firstOrNull {
            it.rewardId == requiredId && !it.customQuestion.isNullOrBlank()
        }?.customQuestion?.trim()
        if (claimMatch != null) return claimMatch

        if (reward.rewardId == requiredId && !reward.rewardCustomQuestion.isNullOrBlank()) {
            return reward.rewardCustomQuestion.trim()
        }
        return null
    }


    fun confirmUsernameLink(
        hytaleUuid: UUID,
        hytaleUsername: String,
        emailHash: String
    ): LinkedTiltifyAccount? {
        return try {
            db.transaction { conn ->
                conn.prepareStatement(
                    """
                    UPDATE tiltify_donors
                    SET hytale_uuid = ?, hytale_username = ?
                    WHERE email = ?
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, hytaleUsername)
                    ps.setString(3, emailHash)
                    ps.executeUpdate()
                }

                val anonPlaceholderHash = hashEmail(null, hytaleUsername)
                val linkEmailHash = emailHash.takeIf { it != anonPlaceholderHash }

                conn.prepareStatement(
                    """
                    INSERT INTO tiltify_account_links (
                        hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    )
                    VALUES (?, ?, NULL, NULL, ?, true, now(), now())
                    ON CONFLICT (hytale_uuid) DO UPDATE
                    SET hytale_username = EXCLUDED.hytale_username,
                        email_hash = COALESCE(tiltify_account_links.email_hash, EXCLUDED.email_hash),
                        has_donated = true,
                        updated_at = now()
                    RETURNING hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, hytaleUsername)
                    ps.setString(3, linkEmailHash)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to confirm username donation link for $hytaleUsername ($hytaleUuid)", e)
            null
        }
    }


    fun findUnlinkedDonationsByName(username: String): List<UnlinkedDonorSummary> {
        val trimmed = username.trim()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            db.query { conn ->
                conn.prepareStatement(
                    """
                    SELECT d.email, d.name, COUNT(dn.id) AS donation_count, COALESCE(SUM(dn.amount), 0.0) AS total_amount
                    FROM tiltify_donors d
                    JOIN tiltify_donations dn ON dn.donor_email = d.email
                    WHERE lower(d.name) = lower(?) AND d.hytale_uuid IS NULL
                    GROUP BY d.email, d.name
                    ORDER BY total_amount DESC
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, trimmed)
                    ps.executeQuery().use { rs ->
                        val results = mutableListOf<UnlinkedDonorSummary>()
                        while (rs.next()) {
                            results.add(
                                UnlinkedDonorSummary(
                                    emailHash = rs.getString("email"),
                                    donorName = rs.getString("name"),
                                    donationCount = rs.getInt("donation_count"),
                                    totalAmount = rs.getDouble("total_amount")
                                )
                            )
                        }
                        results
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.WARNING, "Failed to query unlinked donations for $username", e)
            emptyList()
        }
    }


    fun confirmAllUnlinkedByName(hytaleUuid: UUID, hytaleUsername: String): LinkedTiltifyAccount? {
        val trimmed = hytaleUsername.trim()
        if (trimmed.isEmpty()) return null
        return try {
            db.transaction { conn ->
                val matchedEmails = mutableListOf<String>()
                conn.prepareStatement(
                    """
                    SELECT d.email
                    FROM tiltify_donors d
                    JOIN tiltify_donations dn ON dn.donor_email = d.email
                    WHERE lower(d.name) = lower(?) AND d.hytale_uuid IS NULL
                    GROUP BY d.email
                    ORDER BY SUM(dn.amount) DESC
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, trimmed)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            matchedEmails.add(rs.getString("email"))
                        }
                    }
                }
                if (matchedEmails.isEmpty()) return@transaction null

                conn.prepareStatement(
                    """
                    UPDATE tiltify_donors
                    SET hytale_uuid = ?, hytale_username = ?
                    WHERE lower(name) = lower(?) AND hytale_uuid IS NULL
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, trimmed)
                    ps.setString(3, trimmed)
                    ps.executeUpdate()
                }

                val anonPlaceholderHash = hashEmail(null, trimmed)
                val primaryRealEmailHash = matchedEmails.firstOrNull { it != anonPlaceholderHash }

                conn.prepareStatement(
                    """
                    INSERT INTO tiltify_account_links (
                        hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    )
                    VALUES (?, ?, NULL, NULL, ?, true, now(), now())
                    ON CONFLICT (hytale_uuid) DO UPDATE
                    SET hytale_username = EXCLUDED.hytale_username,
                        email_hash = COALESCE(tiltify_account_links.email_hash, EXCLUDED.email_hash),
                        has_donated = true,
                        updated_at = now()
                    RETURNING hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                    """.trimIndent()
                ).use { ps ->
                    ps.setObject(1, hytaleUuid)
                    ps.setString(2, trimmed)
                    ps.setString(3, primaryRealEmailHash)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) mapLinkedAccount(rs) else null
                    }
                }
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to confirm unlinked donations for $hytaleUsername ($hytaleUuid)", e)
            null
        }
    }


    fun unlinkAccount(target: String): LinkedTiltifyAccount? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()

        return try {
            db.transaction { conn ->
                val removed = if (parsedUuid != null) {
                    conn.prepareStatement(
                        """
                        DELETE FROM tiltify_account_links
                        WHERE hytale_uuid = ?
                        RETURNING hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                        """.trimIndent()
                    ).use { ps ->
                        ps.setObject(1, parsedUuid)
                        ps.executeQuery().use { rs -> if (rs.next()) mapLinkedAccount(rs) else null }
                    }
                } else {
                    conn.prepareStatement(
                        """
                        DELETE FROM tiltify_account_links
                        WHERE lower(hytale_username) = lower(?) OR tiltify_user_id = ?
                        RETURNING hytale_uuid, hytale_username, tiltify_user_id, tiltify_username, email_hash, has_donated, linked_at, updated_at
                        """.trimIndent()
                    ).use { ps ->
                        ps.setString(1, trimmed)
                        ps.setString(2, trimmed)
                        ps.executeQuery().use { rs -> if (rs.next()) mapLinkedAccount(rs) else null }
                    }
                } ?: return@transaction null

                conn.prepareStatement(
                    "UPDATE tiltify_donors SET hytale_uuid = NULL, hytale_username = NULL WHERE hytale_uuid = ?"
                ).use { ps ->
                    ps.setObject(1, removed.hytaleUuid)
                    ps.executeUpdate()
                }

                removed
            }
        } catch (e: Exception) {
            LOGGER.log(Level.SEVERE, "Failed to unlink Tiltify account for target: $target", e)
            null
        }
    }

    private fun mapLinkedAccount(rs: ResultSet): LinkedTiltifyAccount {
        val uuid = parseUuid(rs.getObject("hytale_uuid"))
            ?: throw IllegalStateException("Missing hytale_uuid in tiltify_account_links")
        return LinkedTiltifyAccount(
            hytaleUuid = uuid,
            hytaleUsername = rs.getString("hytale_username"),
            tiltifyUserId = rs.getString("tiltify_user_id"),
            tiltifyUsername = rs.getString("tiltify_username"),
            emailHash = rs.getString("email_hash"),
            hasDonated = rs.getBoolean("has_donated"),
            linkedAt = rs.getTimestamp("linked_at")?.toInstant()?.toString(),
            updatedAt = rs.getTimestamp("updated_at")?.toInstant()?.toString()
        )
    }

    private fun parseUuid(uuidObj: Any?): UUID? = when (uuidObj) {
        is UUID -> uuidObj
        is String -> uuidObj.takeIf { it.isNotBlank() }?.let(UUID::fromString)
        else -> null
    }

    private fun buildDonorProfile(conn: java.sql.Connection, donorRs: ResultSet): DonorProfile {
        val donorEmail = donorRs.getString("email")
        val parsedUuid = parseUuid(donorRs.getObject("hytale_uuid"))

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
