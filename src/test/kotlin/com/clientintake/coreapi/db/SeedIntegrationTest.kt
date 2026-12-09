package com.clientintake.coreapi.db

import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.queryColumn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SeedIntegrationTest {
    private val database = TestPostgres.migratedDatabase()

    @Test
    fun `seeding twice creates the P0 firm once and keeps its original name`() {
        database.connect().use { connection ->
            assertTrue(seedP0Firm(connection, "Example Law LLP"))
            assertFalse(seedP0Firm(connection, "Renamed LLP"))

            assertEquals(
                listOf("$P0_FIRM_ID Example Law LLP"),
                connection.queryColumn("SELECT id || ' ' || name FROM firm"),
            )
        }
    }
}
