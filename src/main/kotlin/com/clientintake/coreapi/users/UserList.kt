package com.clientintake.coreapi.users

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.conflicts.decodeCursor
import com.clientintake.coreapi.conflicts.encodeCursor
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record3
import org.jooq.ResultQuery
import org.jooq.impl.DSL
import java.util.UUID

/**
 * The users a submission can be assigned to: the firm's active users (approved, not disabled; never `pending` or
 * `rejected` sign-ups). Both `GET /users` and the assign transition
 * (`SubmissionStateMachine.assign`) use this condition, so every user listed can be assigned and no other.
 */
fun assignableUser(firmId: UUID): Condition =
    APP_USER.FIRM_ID
        .eq(firmId)
        .and(APP_USER.STATUS.eq(UserStatus.ACTIVE))
        .and(APP_USER.DISABLED_AT.isNull)

/** Validated `GET /users` parameters. Bad values are 422 `VALIDATION_FAILED` per parameter, never echoing the value. */
data class UserListQuery(
    val limit: Int = DEFAULT_PAGE_SIZE,
    /** The last user of the previous page. */
    val after: UUID? = null,
) {
    companion object {
        fun parse(
            limit: String?,
            cursor: String?,
        ): UserListQuery {
            val errors = mutableListOf<FieldError>()
            val parsedLimit =
                limit?.let { raw ->
                    raw.toIntOrNull()?.takeIf { it in 1..MAX_PAGE_SIZE }
                        ?: null.also { errors += FieldError("limit", "must be a whole number from 1 to $MAX_PAGE_SIZE") }
                }
            val after =
                cursor?.let { raw ->
                    decodeCursor(raw) ?: null.also { errors += FieldError("cursor", "must be a nextCursor returned by this endpoint") }
                }
            if (errors.isNotEmpty()) {
                throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
            }
            return UserListQuery(parsedLimit ?: DEFAULT_PAGE_SIZE, after)
        }
    }
}

/** The signed-in user's firm's users, for the assignment picker (PRI-52). */
@Singleton
class UserList(
    private val dsl: DSLContext,
) {
    /** One page of [assignableUser]s, by name (case-insensitive), then ID. */
    fun list(
        user: CurrentUser,
        query: UserListQuery,
    ): FirmUserPage {
        val rows = userListQuery(dsl, user.firmId, query).fetch()
        val items = rows.take(query.limit).map { (id, name, role) -> FirmUserView(id!!, name!!, role!!.literal) }
        // One extra row was fetched to learn whether another page exists. The cursor holds only the ID: names stay
        // out of URLs, as in GET /conflicts.
        val next = if (rows.size > query.limit) encodeCursor(items.last().id) else null
        return FirmUserPage(items, next)
    }
}

/**
 * The list query, by `lower(name), id`. Fetches `limit + 1` rows. The cursor user's position is read within the
 * firm but whatever their status, so a user disabled between two page requests doesn't break the next page; another
 * firm's ID yields an empty page.
 */
private fun userListQuery(
    dsl: DSLContext,
    firmId: UUID,
    query: UserListQuery,
): ResultQuery<Record3<UUID?, String?, UserRole?>> {
    val sortName = DSL.lower(APP_USER.NAME)
    val conditions =
        listOfNotNull(
            assignableUser(firmId),
            query.after?.let { after ->
                val c = APP_USER.`as`("cursor_user")
                DSL.row(sortName, APP_USER.ID).gt(
                    DSL.select(DSL.lower(c.NAME), c.ID).from(c).where(c.ID.eq(after), c.FIRM_ID.eq(firmId)),
                )
            },
        )
    return dsl
        .select(APP_USER.ID, APP_USER.NAME, APP_USER.ROLE)
        .from(APP_USER)
        .where(conditions)
        .orderBy(sortName, APP_USER.ID)
        .limit(query.limit + 1)
}
