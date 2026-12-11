package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.guard.GuardContext
import com.clientintake.coreapi.guard.Precondition
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

@Serdeable
data class ResolveConflictRequest(
    // A plain string so a wrong value is 422 PRECONDITION_FAILED from the guard (LLD §9.1), not a 400 binding error.
    @field:Schema(type = "string", allowableValues = ["no-conflict", "consent", "decline"])
    val resolution: String?,
)

@Serdeable
data class ConflictResolutionResponse(
    val matchId: UUID,
    /** `no-conflict`, `consent`, or `decline`. */
    @field:Schema(type = "string", allowableValues = ["no-conflict", "consent", "decline"])
    val resolution: String,
    val resolvedBy: UUID,
    val resolvedAt: OffsetDateTime,
    /** The submission's conflict status after this resolution: `resolved` once every current match is resolved. */
    @field:Schema(type = "string", allowableValues = ["pending", "clear", "review_needed", "resolved", "failed"])
    val conflictStatus: String,
)

/**
 * A lawyer's resolution of one conflict match (F7, LLD §8.2, Rule 3.4). Runs through [GatedEndpointGuard]: lawyers
 * only, `conflict_review` only, and never after a `decline` (409 `MATTER_DECLINED`).
 */
@Controller("/submissions")
@Tag(name = "conflicts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class ConflictResolveController(
    private val guard: GatedEndpointGuard,
    private val auditLog: AuditLog,
) {
    @Post("/{id}/conflicts/{matchId}/resolve")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "resolveConflictMatch",
        summary =
            "Record a lawyer's resolution of a conflict match. A resolution may be changed until the submission is " +
                "authorized; `decline` blocks every later gated action.",
    )
    @ApiResponse(responseCode = "200", description = "Resolved")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "Not a lawyer, or the submission belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such submission, or no such match on it",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description =
            "`INVALID_STATE`: the submission isn't in `conflict_review`, or the match was superseded by a later " +
                "check. `MATTER_DECLINED`: a match was resolved as `decline`.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`PRECONDITION_FAILED`: `resolution` missing or not one of the allowed values",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun resolve(
        @PathVariable id: UUID,
        @PathVariable matchId: UUID,
        @Body body: ResolveConflictRequest,
        user: CurrentUser,
    ): ConflictResolutionResponse {
        val resolution = parseResolution(body.resolution)
        return guard.run(user, GatedEndpoint.RESOLVE_CONFLICT, id, listOf(resolutionValid(resolution))) { ctx ->
            resolve(ctx, matchId, resolution!!)
        }
    }

    private fun resolve(
        ctx: GuardContext,
        matchId: UUID,
        resolution: ConflictResolution,
    ): ConflictResolutionResponse {
        val tx = ctx.tx
        val submissionId = ctx.submission.id!!
        val superseded =
            tx
                .select(CONFLICT_MATCH.SUPERSEDED_AT)
                .from(CONFLICT_MATCH)
                .where(CONFLICT_MATCH.ID.eq(matchId), CONFLICT_MATCH.SUBMISSION_ID.eq(submissionId))
                .fetchOptional()
                .orElseThrow { ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found") }
                .value1() != null
        if (superseded) {
            throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "This conflict match was superseded by a later check")
        }

        val resolvedAt =
            tx
                .update(CONFLICT_MATCH)
                .set(CONFLICT_MATCH.RESOLUTION, resolution)
                .set(CONFLICT_MATCH.RESOLVED_BY, ctx.user.id)
                .set(CONFLICT_MATCH.RESOLVED_AT, DSL.currentOffsetDateTime())
                .where(CONFLICT_MATCH.ID.eq(matchId))
                .returningResult(CONFLICT_MATCH.RESOLVED_AT)
                .fetchSingle()
                .value1()!!
        val conflictStatus = updateConflictStatus(ctx)
        auditLog.record(
            tx,
            AuditActor(ctx.user.firmId, ctx.user.id),
            AuditAction.CONFLICT_RESOLVED,
            AuditEntity.CONFLICT_MATCH,
            matchId,
            mapOf("submissionId" to submissionId, "resolution" to resolution),
        )
        return ConflictResolutionResponse(matchId, resolution.literal, ctx.user.id, resolvedAt, conflictStatus.literal)
    }

    /**
     * `review_needed` → `resolved` once every current match is resolved (as the check job computes it). A `pending` or
     * `failed` status is left alone: the check hasn't completed, and authorize must keep refusing until it does.
     */
    private fun updateConflictStatus(ctx: GuardContext): ConflictStatus {
        val current = ctx.submission.conflictStatus!!
        if (current != ConflictStatus.REVIEW_NEEDED && current != ConflictStatus.RESOLVED) return current
        val unresolved =
            ctx.tx.fetchExists(
                CONFLICT_MATCH,
                CONFLICT_MATCH.SUBMISSION_ID
                    .eq(ctx.submission.id)
                    .and(CONFLICT_MATCH.SUPERSEDED_AT.isNull)
                    .and(CONFLICT_MATCH.RESOLUTION.isNull),
            )
        val next = if (unresolved) ConflictStatus.REVIEW_NEEDED else ConflictStatus.RESOLVED
        if (next != current) {
            ctx.tx
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, next)
                .where(SUBMISSION.ID.eq(ctx.submission.id))
                .execute()
        }
        return next
    }

    private fun parseResolution(value: String?): ConflictResolution? = ConflictResolution.entries.firstOrNull { it.literal == value }

    // The submitted value is never echoed back.
    private fun resolutionValid(resolution: ConflictResolution?) =
        Precondition {
            if (resolution != null) {
                emptyList()
            } else {
                listOf(FieldError("resolution", "must be one of ${ConflictResolution.entries.joinToString { it.literal }}"))
            }
        }
}
