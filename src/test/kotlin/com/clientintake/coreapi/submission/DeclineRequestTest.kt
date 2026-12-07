package com.clientintake.coreapi.submission

import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import io.swagger.v3.oas.annotations.media.Schema
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DeclineRequestTest {
    @Test
    fun `the OpenAPI reason codes match the decline_reason database enum`() {
        val documented =
            DeclineRequest::class.java
                .getDeclaredField("reasonCode")
                .getAnnotation(Schema::class.java)
                .allowableValues
                .toList()

        assertEquals(DeclineReason.entries.map { it.literal }, documented)
    }
}
