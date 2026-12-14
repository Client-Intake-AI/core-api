package com.clientintake.coreapi.auth.provisioning

import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.security.SecureRandom
import java.util.UUID

data class NewUser(
    val firmId: UUID,
    val email: String,
    val name: String,
    val role: UserRole,
    val lsoNumber: String?,
)

data class ProvisionedUser(
    val id: UUID,
    val firebaseUid: String,
    /**
     * Shown once to the admin, who hands it to the user. Never stored or logged. Null when an existing Firebase
     * account was linked: its user keeps signing in as before (password or Google).
     */
    val temporaryPassword: String?,
)

/** A provisioning request that can't be carried out. The message names the problem, not secrets. */
class ProvisioningException(
    message: String,
) : RuntimeException(message)

/**
 * Creates and disables firm users (LLD §2.2). Sends no email: the admin hands over the temporary password.
 * An email that already has a Firebase account (made in the console, or by Google sign-in) is linked instead.
 * A user exists in both Firebase and `app_user`, or in neither.
 */
class UserProvisioning(
    private val dsl: DSLContext,
    private val identity: IdentityAdmin,
    private val random: SecureRandom = SecureRandom(),
) {
    fun create(user: NewUser): ProvisionedUser {
        val email = user.email.trim()
        val name = user.name.trim()
        val lsoNumber = user.lsoNumber?.trim()?.ifEmpty { null }
        if (!email.contains('@')) throw ProvisioningException("A valid email is required")
        if (name.isEmpty()) throw ProvisioningException("A name is required")
        // Authorize and certify compare the LSO number a lawyer sends against this one.
        if (user.role == UserRole.LAWYER && lsoNumber == null) throw ProvisioningException("A lawyer needs an LSO number")
        if (!dsl.fetchExists(FIRM, FIRM.ID.eq(user.firmId))) throw ProvisioningException("Firm ${user.firmId} does not exist")
        if (dsl.fetchExists(APP_USER, DSL.lower(APP_USER.EMAIL).eq(email.lowercase()))) {
            throw ProvisioningException("A user with that email already exists")
        }

        val existing = identity.findUserByEmail(email)
        if (existing?.disabled == true) {
            throw ProvisioningException(
                "The Firebase account for that email is disabled. Enable or delete it in the Firebase console, then try again",
            )
        }
        val password = if (existing == null) temporaryPassword() else null
        val uid =
            if (existing == null) {
                identity.createUser(email, name, password!!)
            } else {
                // The token check requires a verified email; console-created accounts aren't.
                identity.markEmailVerified(existing.uid, name)
                existing.uid
            }
        val id =
            try {
                dsl
                    .insertInto(APP_USER)
                    .set(APP_USER.FIRM_ID, user.firmId)
                    .set(APP_USER.NAME, name)
                    .set(APP_USER.EMAIL, email)
                    .set(APP_USER.ROLE, user.role)
                    .set(APP_USER.STATUS, UserStatus.ACTIVE)
                    .set(APP_USER.LSO_NUMBER, lsoNumber)
                    .set(APP_USER.FIREBASE_UID, uid)
                    .returningResult(APP_USER.ID)
                    .fetchSingle()
                    .value1()!!
            } catch (e: Exception) {
                // Don't leave a Firebase account with no local user behind; one we linked was there before us.
                if (existing == null) runCatching { identity.deleteUser(uid) }.onFailure { e.addSuppressed(it) }
                throw e
            }
        return ProvisionedUser(id, uid, password)
    }

    /**
     * Disables a user by email. The local `disabled_at` is set first, so their next request is refused even if
     * the Firebase step fails or their ID token hasn't expired. Returns false if there is no such user.
     */
    fun disable(email: String): Boolean {
        val uid =
            dsl
                .update(APP_USER)
                .set(APP_USER.DISABLED_AT, DSL.coalesce(APP_USER.DISABLED_AT, DSL.currentOffsetDateTime()))
                .where(DSL.lower(APP_USER.EMAIL).eq(email.trim().lowercase()))
                .returningResult(APP_USER.FIREBASE_UID)
                .fetchOne()
                ?.value1() ?: return false
        identity.disableUser(uid)
        return true
    }

    private fun temporaryPassword(): String = (1..20).map { PASSWORD_ALPHABET[random.nextInt(PASSWORD_ALPHABET.length)] }.joinToString("")

    private companion object {
        // No look-alike characters (0/O, 1/l/I): the password is read out or typed by hand.
        const val PASSWORD_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    }
}
