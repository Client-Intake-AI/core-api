package com.clientintake.coreapi.auth

import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.Table
import org.jooq.TableField
import java.util.UUID

/**
 * Loads a firm-owned row by ID for [user]: 404 if it doesn't exist, 403 if it belongs to another firm.
 * For tables without their own `firm_id` (draft, conflict match, ...), load the parent submission with this first.
 */
fun <R : Record> DSLContext.fetchFirmOwned(
    table: Table<R>,
    idField: TableField<R, UUID?>,
    firmIdField: TableField<R, UUID?>,
    id: UUID,
    user: CurrentUser,
): R {
    val row = selectFrom(table).where(idField.eq(id)).fetchOne()
    user.requireSameFirm(row?.get(firmIdField))
    return row!!
}
