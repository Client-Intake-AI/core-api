package com.clientintake.coreapi.auth

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID

/** Longest accepted display name at sign-up, after trimming. */
const val REGISTER_NAME_MAX_LENGTH = 200

/** What [UserRegistration.register] did: [created] is false when the uid was already pending (nothing written). */
data class RegistrationResult(
    val userId: UUID,
    val created: Boolean,
)

/**
 * Self sign-up (PRI-62): turns a Firebase account into a `pending` `app_user` in the P0 firm. A pending user has no
 * role and no access until a lawyer approves them (PRI-63). The email comes from the token, never from the request.
 */
@Singleton
class UserRegistration(
    private val dsl: DSLContext,
    private val auditLog: AuditLog,
) {
    private val log = LoggerFactory.getLogger(UserRegistration::class.java)

    /**
     * Registers the token's account, or returns the existing pending registration for its uid. Throws 401 for a token
     * with no email, 422 `VALIDATION_FAILED` for a bad [name], 409 `ALREADY_REGISTERED` when the uid is already active
     * or the email belongs to another uid, and 403 `FORBIDDEN` for a rejected or disabled user.
     */
    fun register(
        identity: TokenCheck.Valid,
        name: String?,
    ): RegistrationResult {
        val email = identity.email?.trim()?.ifEmpty { null } ?: throw unauthenticated()
        val trimmedName = name?.trim().orEmpty()
        if (trimmedName.isEmpty() || trimmedName.length > REGISTER_NAME_MAX_LENGTH) {
            throw ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "VALIDATION_FAILED",
                "Request validation failed",
                listOf(FieldError("name", "must be 1 to $REGISTER_NAME_MAX_LENGTH characters")),
            )
        }
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            existing(tx, identity.uid)?.let { return@transactionResult it }
            if (tx.fetchExists(APP_USER, DSL.lower(APP_USER.EMAIL).eq(email.lowercase()))) throw alreadyRegistered()
            // A concurrent registration of the same uid or email wins the unique index; this one then reports what it made.
            val id =
                tx
                    .insertInto(APP_USER)
                    .set(APP_USER.FIRM_ID, P0_FIRM_ID)
                    .set(APP_USER.NAME, trimmedName)
                    .set(APP_USER.EMAIL, email)
                    .set(APP_USER.FIREBASE_UID, identity.uid)
                    .set(APP_USER.STATUS, UserStatus.PENDING)
                    .onConflictDoNothing()
                    .returningResult(APP_USER.ID)
                    .fetchOne()
                    ?.value1()
                    ?: return@transactionResult existing(tx, identity.uid) ?: throw alreadyRegistered()
            auditLog.record(tx, AuditActor(P0_FIRM_ID, id), AuditAction.USER_REGISTERED, AuditEntity.APP_USER, id)
            log.atInfo().addKeyValue("userId", id).log("user registered")
            RegistrationResult(id, created = true)
        }
    }

    /** The outcome for a uid that already has an `app_user`, or null if it has none. */
    private fun existing(
        tx: DSLContext,
        uid: String,
    ): RegistrationResult? {
        val row =
            tx
                .select(APP_USER.ID, APP_USER.STATUS, APP_USER.DISABLED_AT)
                .from(APP_USER)
                .where(APP_USER.FIREBASE_UID.eq(uid))
                .fetchOne() ?: return null
        val (id, status, disabledAt) = row
        return when {
            disabledAt != null || status == UserStatus.REJECTED ->
                throw ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This account can't register")
            status == UserStatus.PENDING -> RegistrationResult(id!!, created = false)
            else -> throw alreadyRegistered()
        }
    }

    private fun alreadyRegistered() = ApiException(HttpStatus.CONFLICT, "ALREADY_REGISTERED", "This account is already registered")
}

internal fun unauthenticated() = ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "A valid sign-in token is required")
