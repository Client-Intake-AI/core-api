package com.clientintake.coreapi.users

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.provisioning.IdentityAdmin
import com.clientintake.coreapi.conflicts.encodeCursor
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.records.AppUserRecord
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID

/** The 502 code for a Firebase account update that failed during approve or reject. */
const val IDENTITY_UPDATE_FAILED = "IDENTITY_UPDATE_FAILED"

/**
 * Lawyers approve or reject self sign-ups (PRI-63). Lawyer role only, with no LSO number check (rule 9). The target
 * user is loaded within the firm: 404 if missing, 403 if in another firm; then 409 `INVALID_STATE` unless `pending`.
 * Logs and audit metadata carry IDs and the role only.
 */
@Singleton
class UserApproval(
    private val dsl: DSLContext,
    private val identity: IdentityAdmin,
    private val auditLog: AuditLog,
) {
    private val log = LoggerFactory.getLogger(UserApproval::class.java)

    /** One page of the firm's pending users, oldest first. */
    fun pending(
        user: CurrentUser,
        query: UserListQuery,
    ): PendingUserPage {
        user.requireLawyer()
        val registeredAt = APP_USER.CREATED_AT
        val conditions =
            listOfNotNull(
                APP_USER.FIRM_ID.eq(user.firmId),
                APP_USER.STATUS.eq(UserStatus.PENDING),
                query.after?.let { after ->
                    // The cursor holds only an ID; its position is read within the firm, whatever its status now.
                    val c = APP_USER.`as`("cursor_user")
                    DSL.row(registeredAt, APP_USER.ID).gt(
                        DSL.select(c.CREATED_AT, c.ID).from(c).where(c.ID.eq(after), c.FIRM_ID.eq(user.firmId)),
                    )
                },
            )
        val rows =
            dsl
                .select(APP_USER.ID, APP_USER.NAME, APP_USER.EMAIL, registeredAt)
                .from(APP_USER)
                .where(conditions)
                .orderBy(registeredAt, APP_USER.ID)
                .limit(query.limit + 1)
                .fetch()
        val items = rows.take(query.limit).map { (id, name, email, at) -> PendingUserView(id!!, name!!, email!!, at!!) }
        val next = if (rows.size > query.limit) encodeCursor(items.last().id) else null
        return PendingUserPage(items, next)
    }

    /**
     * Makes a pending user `active` with [ApproveRequest.role], then marks their Firebase email verified before
     * commit: if Firebase fails, nothing is saved and the answer is 502 [IDENTITY_UPDATE_FAILED].
     */
    fun approve(
        user: CurrentUser,
        id: UUID,
        body: ApproveRequest,
    ): ApprovedUserView {
        user.requireLawyer()
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            val target = lockPending(tx, user, id)
            val (role, lsoNumber) = body.validated()
            tx
                .update(APP_USER)
                .set(APP_USER.STATUS, UserStatus.ACTIVE)
                .set(APP_USER.ROLE, role)
                .set(APP_USER.LSO_NUMBER, lsoNumber)
                .set(APP_USER.APPROVED_AT, DSL.currentOffsetDateTime())
                .set(APP_USER.APPROVED_BY, user.id)
                .where(APP_USER.ID.eq(id))
                .execute()
            auditLog.record(
                tx,
                AuditActor(user.firmId, user.id),
                AuditAction.USER_APPROVED,
                AuditEntity.APP_USER,
                id,
                mapOf("role" to role),
            )
            // Last, so a failure rolls back the update and the event. Approval stands in for email verification (rule 10).
            identityUpdate(id) { identity.markEmailVerified(target.firebaseUid!!, target.name!!) }
            log
                .atInfo()
                .addKeyValue("userId", id)
                .addKeyValue("role", role.literal)
                .log("user approved")
            ApprovedUserView(id, target.name!!, role.literal, lsoNumber)
        }
    }

    /**
     * Makes a pending user `rejected`, commits, then disables their Firebase account and revokes its tokens (local
     * status first, as `UserProvisioning.disable`, so they are refused even if Firebase fails). Rejecting a user who
     * is already rejected only retries the Firebase step.
     */
    fun reject(
        user: CurrentUser,
        id: UUID,
    ): RejectedUserView {
        user.requireLawyer()
        val uid =
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                val target = lockTarget(tx, user, id)
                if (target.status != UserStatus.REJECTED) {
                    requirePending(target)
                    tx
                        .update(APP_USER)
                        .set(APP_USER.STATUS, UserStatus.REJECTED)
                        .where(APP_USER.ID.eq(id))
                        .execute()
                    auditLog.record(tx, AuditActor(user.firmId, user.id), AuditAction.USER_REJECTED, AuditEntity.APP_USER, id)
                    log.atInfo().addKeyValue("userId", id).log("user rejected")
                }
                target.firebaseUid!!
            }
        identityUpdate(id) { identity.disableUser(uid) }
        return RejectedUserView(id, UserStatus.REJECTED.literal)
    }

    private fun lockTarget(
        tx: DSLContext,
        user: CurrentUser,
        id: UUID,
    ): AppUserRecord {
        val row =
            tx
                .selectFrom(APP_USER)
                .where(APP_USER.ID.eq(id))
                .forUpdate()
                .fetchOne()
        user.requireSameFirm(row?.firmId)
        return row!!
    }

    private fun lockPending(
        tx: DSLContext,
        user: CurrentUser,
        id: UUID,
    ): AppUserRecord = lockTarget(tx, user, id).also(::requirePending)

    // Also refuses acting on yourself: the signed-in lawyer is active.
    private fun requirePending(target: AppUserRecord) {
        if (target.status != UserStatus.PENDING) {
            throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "Only a pending sign-up can be approved or rejected")
        }
    }

    private fun identityUpdate(
        userId: UUID,
        call: () -> Unit,
    ) {
        try {
            call()
        } catch (e: Exception) {
            // The exception's message can hold the account's email: log its class only.
            log
                .atWarn()
                .addKeyValue("userId", userId)
                .addKeyValue("exception", e.javaClass.name)
                .log("identity update failed")
            throw ApiException(HttpStatus.BAD_GATEWAY, IDENTITY_UPDATE_FAILED, "The sign-in account couldn't be updated. Try again")
        }
    }
}

/** The approve body after validation: 422 `VALIDATION_FAILED` per field otherwise. The LSO number is null for staff. */
internal fun ApproveRequest.validated(): Pair<UserRole, String?> {
    val parsedRole = UserRole.entries.firstOrNull { it.literal == role }
    val lso = lsoNumber?.trim()?.ifEmpty { null }
    val errors =
        listOfNotNull(
            if (parsedRole == null) FieldError("role", "must be lawyer or staff") else null,
            if (parsedRole == UserRole.LAWYER && lso == null) FieldError("lsoNumber", "is required for a lawyer") else null,
        )
    if (errors.isNotEmpty()) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
    return parsedRole!! to lso.takeIf { parsedRole == UserRole.LAWYER }
}
