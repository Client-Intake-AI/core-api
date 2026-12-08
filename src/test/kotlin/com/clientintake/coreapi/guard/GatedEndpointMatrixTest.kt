package com.clientintake.coreapi.guard

import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** The LLD §9.2 status-to-endpoint matrix, written out independently of [GatedEndpoint], cell by cell. */
class GatedEndpointMatrixTest {
    @ParameterizedTest(name = "{0} in {1}: allowed = {2}")
    @MethodSource("com.clientintake.coreapi.guard.GatedEndpointMatrixTest#cells")
    fun `each endpoint allows exactly the statuses in the LLD matrix`(
        endpoint: GatedEndpoint,
        status: SubmissionStatus,
        allowed: Boolean,
    ) {
        assertEquals(allowed, status in endpoint.allowedStatuses)
    }

    @Test
    fun `resolve, authorize, and certify are lawyer only`() {
        assertEquals(
            setOf(GatedEndpoint.RESOLVE_CONFLICT, GatedEndpoint.AUTHORIZE, GatedEndpoint.CERTIFY),
            GatedEndpoint.entries.filter { it.lawyerOnly }.toSet(),
        )
    }

    @Test
    fun `certify and download take a draft ID, the others a submission ID`() {
        assertEquals(
            setOf(GatedEndpoint.CERTIFY, GatedEndpoint.DOWNLOAD),
            GatedEndpoint.entries.filter { it.targetsDraft }.toSet(),
        )
    }

    @Test
    fun `only certify needs the submission's latest completed draft`() {
        assertEquals(
            setOf(GatedEndpoint.CERTIFY),
            GatedEndpoint.entries.filter { it.latestCompletedDraftOnly }.toSet(),
        )
    }

    companion object {
        /** Rows are endpoints; columns are statuses in [STATUSES] order. `new` and `triage` allow nothing. */
        private val MATRIX =
            """
            endpoint          new  triage  conflict_review  authorized  drafted  certified  declined
            RESOLVE_CONFLICT  no   no      yes              no          no       no         no
            AUTHORIZE         no   no      yes              no          no       no         no
            DRAFT             no   no      no               yes         yes      no         no
            CERTIFY           no   no      no               no          yes      no         no
            DOWNLOAD          no   no      no               no          no       yes        no
            """.trimIndent().lines()

        private val STATUSES =
            MATRIX.first().split(Regex("\\s+")).drop(1).map { literal ->
                SubmissionStatus.entries.single { it.literal == literal }
            }

        /** Every (endpoint, status, allowed) cell; 35 in all. The HTTP test reuses them. */
        @JvmStatic
        fun cells(): List<Arguments> {
            val cells =
                MATRIX.drop(1).flatMap { line ->
                    val columns = line.split(Regex("\\s+"))
                    val endpoint = GatedEndpoint.valueOf(columns.first())
                    STATUSES.zip(columns.drop(1)).map { (status, cell) -> Arguments.of(endpoint, status, cell == "yes") }
                }
            check(cells.size == GatedEndpoint.entries.size * SubmissionStatus.entries.size) { "The matrix must cover every cell" }
            return cells
        }
    }
}
