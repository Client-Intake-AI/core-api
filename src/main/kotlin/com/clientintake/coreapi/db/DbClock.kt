package com.clientintake.coreapi.db

import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Duration
import java.time.OffsetDateTime

/** The database's `now()` plus [duration] (negative for the past), so every host compares against one clock. */
fun dbNowPlus(duration: Duration): Field<OffsetDateTime?> =
    DSL.field(
        "now() + {0} * interval '1 millisecond'",
        SQLDataType.TIMESTAMPWITHTIMEZONE(6),
        DSL.inline(duration.toMillis()),
    )
