package com.clientintake.coreapi

import com.clientintake.coreapi.attachments.ALLOWED_ATTACHMENT_TYPES
import com.clientintake.coreapi.conflicts.ImportOutcome
import com.clientintake.coreapi.db.jooq.enums.AttachmentCategory
import com.clientintake.coreapi.db.jooq.enums.ConflictEntityType
import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.intake.QuestionKind
import org.jooq.EnumType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * The OpenAPI spec is core-web-app's contract (PRI-57): every enum-valued field and query parameter lists exactly the
 * values the code can return or accept, taken from the database enums and code constants they are stored as.
 */
class OpenApiEnumsTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.clientintake.coreapi.OpenApiEnumsTest#fields")
    fun `each enum field in the spec lists exactly the values the code uses`(
        location: String,
        expected: List<String>,
    ) {
        val (schema, property) = location.split(".")
        assertEquals(expected, enumOf(schemas[schema]!!.properties()[property]), location)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.clientintake.coreapi.OpenApiEnumsTest#queryParameters")
    fun `each enum query parameter lists exactly the database values`(
        location: String,
        expected: List<String>,
    ) {
        val (path, name) = location.split(" ")
        val parameter = paths[path]!!.map("get").list<Map<String, Any?>>("parameters").first { it["name"] == name }
        assertEquals(expected, enumOf(parameter.map("schema")), location)
    }

    @Test
    fun `every field named like an enum carries one in the spec`() {
        val enumNames =
            setOf(
                "status",
                "conflictStatus",
                "matterType",
                "declineReason",
                "reasonCode",
                "scanStatus",
                "mime",
                "mimeType",
                "category",
                "risk",
                "matchedOn",
                "resolution",
                "relationship",
                "matterStatus",
                "entityType",
                "outcome",
                "kind",
                "role",
            )
        val missing =
            schemas.flatMap { (schema, body) ->
                body.properties().filter { (name, field) -> name in enumNames && enumOf(field) == null }.keys.map {
                    "$schema.$it"
                }
            }
        assertEquals(emptyList<String>(), missing)
    }

    companion object {
        // The committed copy: what core-web-app reads. `checkOpenApi` keeps it equal to the generated spec. (The
        // classpath copy is the test sources' own spec, from the test-only controllers.)
        private val spec: Map<String, Any?> = File("openapi/core-api.yml").reader().use { Yaml().load(it) }
        private val schemas: Map<String, Map<String, Any?>> = spec.map("components").map("schemas").cast()
        private val paths: Map<String, Map<String, Any?>> = spec.map("paths").cast()

        private inline fun <reified E> literals(): List<String> where E : Enum<E>, E : EnumType = enumValues<E>().map { it.literal }

        private val elementStatuses: List<String> =
            OpenApiEnumsTest::class.java.getResourceAsStream("/drafting/draft-analysis.schema.json")!!.use {
                val json: Map<String, Any?> = Yaml().load(it)
                listOf("causesOfAction", "elements")
                    .fold(json) { node, key ->
                        node.map("properties").map(key).map("items")
                    }.map("properties")
                    .map("status")
                    .list<String>("enum")
            }

        @JvmStatic
        fun fields(): List<Arguments> =
            listOf(
                "SubmissionSummary.status" to literals<SubmissionStatus>(),
                "SubmissionSummary.conflictStatus" to literals<ConflictStatus>(),
                "SubmissionSummary.matterType" to literals<MatterType>(),
                "SubmissionDetail.status" to literals<SubmissionStatus>(),
                "SubmissionDetail.conflictStatus" to literals<ConflictStatus>(),
                "SubmissionDetail.matterType" to literals<MatterType>(),
                "SubmissionDetail.declineReason" to literals<DeclineReason>(),
                "TriageResponse.status" to literals<SubmissionStatus>(),
                "RegisterResponse.status" to listOf(UserStatus.PENDING.literal),
                "TriageResponse.declineReason" to literals<DeclineReason>(),
                "AuthorizeResponse.status" to literals<SubmissionStatus>(),
                "CertifyResponse.status" to literals<SubmissionStatus>(),
                "AttachmentSummary.scanStatus" to literals<ScanStatus>(),
                "AttachmentSummary.mime" to ALLOWED_ATTACHMENT_TYPES.keys.toList(),
                "AttachmentSummary.category" to literals<AttachmentCategory>(),
                "ConflictMatchSummary.risk" to literals<ConflictRisk>(),
                "ConflictMatchSummary.matchedOn" to literals<ConflictMatchedOn>(),
                "ConflictMatchSummary.resolution" to literals<ConflictResolution>(),
                "ConflictResolutionResponse.resolution" to literals<ConflictResolution>(),
                "ConflictResolutionResponse.conflictStatus" to literals<ConflictStatus>(),
                "ConflictRecordSummary.relationship" to literals<ConflictRelationship>(),
                "ConflictRecordSummary.matterStatus" to literals<ConflictMatterStatus>(),
                "ConflictRecordView.relationship" to literals<ConflictRelationship>(),
                "ConflictRecordView.matterStatus" to literals<ConflictMatterStatus>(),
                "ConflictRecordView.entityType" to literals<ConflictEntityType>(),
                "ConflictImportRowView.outcome" to ImportOutcome.entries.map { it.value },
                "DraftSummary.status" to literals<DraftStatus>(),
                "DraftDetail.status" to literals<DraftStatus>(),
                "ElementAssessment.status" to elementStatuses,
                "MeResponse.role" to literals<UserRole>(),
                "FirmUserView.role" to literals<UserRole>(),
                "ApproveRequest.role" to literals<UserRole>(),
                "ApprovedUserView.role" to literals<UserRole>(),
                "RejectedUserView.status" to listOf(UserStatus.REJECTED.literal),
                "HealthResponse.status" to listOf("ok"),
                "ReadyResponse.status" to listOf("ready"),
                // Requests
                "IntakeRequest.matterType" to literals<MatterType>(),
                "IntakeQuestion.kind" to QuestionKind.entries.map { it.literal },
                "AttachmentUploadRequest.mimeType" to ALLOWED_ATTACHMENT_TYPES.keys.toList(),
                "AttachmentUploadRequest.category" to literals<AttachmentCategory>(),
                "DeclineRequest.reasonCode" to literals<DeclineReason>(),
                "ResolveConflictRequest.resolution" to literals<ConflictResolution>(),
                "ConflictRecordRequest.relationship" to literals<ConflictRelationship>(),
                "ConflictRecordRequest.matterStatus" to literals<ConflictMatterStatus>(),
                "ConflictRecordRequest.entityType" to literals<ConflictEntityType>(),
            ).map { (location, values) -> Arguments.of(location, values) }

        @JvmStatic
        fun queryParameters(): List<Arguments> =
            listOf(
                "/submissions status" to literals<SubmissionStatus>(),
                "/submissions conflictStatus" to literals<ConflictStatus>(),
                "/submissions matterType" to literals<MatterType>(),
                "/conflicts relationship" to literals<ConflictRelationship>(),
                "/conflicts matterStatus" to literals<ConflictMatterStatus>(),
            ).map { (location, values) -> Arguments.of(location, values) }

        private fun enumOf(node: Map<String, Any?>?): List<String>? = node?.list<String>("enum")?.takeIf { it.isNotEmpty() }

        private fun Map<String, Any?>.properties(): Map<String, Map<String, Any?>> = map("properties").cast()

        @Suppress("UNCHECKED_CAST")
        private fun Map<String, Any?>.map(key: String): Map<String, Any?> = this[key] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        private fun <T> Map<String, Any?>.list(key: String): List<T> = (this[key] as List<T>?).orEmpty()

        @Suppress("UNCHECKED_CAST")
        private fun <V> Map<String, Any?>.cast(): Map<String, V> = this as Map<String, V>
    }
}
