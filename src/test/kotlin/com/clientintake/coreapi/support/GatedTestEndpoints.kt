package com.clientintake.coreapi.support

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.guard.Preconditions
import com.clientintake.coreapi.submission.SubmissionEvent
import com.clientintake.coreapi.submission.SubmissionStateMachine
import io.micronaut.context.annotation.Requires
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@Serdeable
data class GatedTestRequest(
    /** When set, the LSO number precondition runs with this value. */
    val lsoNumber: String? = null,
    /** How long the handler holds the transaction (and the submission lock), to test concurrent requests. */
    val holdMs: Long = 0,
    /** `handler`: throw after writing; `audit`: make the audit write fail. */
    val fail: String? = null,
)

/**
 * A stand-in for the real gated endpoints (PRI-28 to PRI-31): `POST /test/gated/{endpoint}/{id}` runs
 * [GatedEndpointGuard] for that [GatedEndpoint] with a handler that writes a row and its audit event, the way the real
 * handlers will. `authorize` moves the submission through the state machine; the others record an event directly.
 */
@Requires(env = ["test"])
@Controller("/test/gated")
@Secured(SecurityRule.IS_AUTHENTICATED)
open class GatedTestEndpoints(
    private val guard: GatedEndpointGuard,
    private val auditLog: AuditLog,
    private val stateMachine: SubmissionStateMachine,
) {
    /** How many times the handler started, per submission. */
    val handlerRuns = ConcurrentHashMap<UUID, AtomicInteger>()

    @Post("/{endpoint}/{id}")
    @ExecuteOn(TaskExecutors.BLOCKING)
    open fun gated(
        @PathVariable endpoint: String,
        @PathVariable id: UUID,
        @Body body: GatedTestRequest,
        user: CurrentUser,
    ): Map<String, String> {
        val gated = GatedEndpoint.valueOf(endpoint.uppercase())
        val extra = listOfNotNull(body.lsoNumber?.let { Preconditions.lsoNumberMatches(it) })
        return guard.run(user, gated, id, extra) { ctx ->
            val submissionId = ctx.submission.id!!
            handlerRuns.computeIfAbsent(submissionId) { AtomicInteger() }.incrementAndGet()
            Thread.sleep(body.holdMs)
            val authorizationId =
                ctx.tx
                    .insertInto(LAWYER_AUTHORIZATION)
                    .set(LAWYER_AUTHORIZATION.SUBMISSION_ID, submissionId)
                    .set(LAWYER_AUTHORIZATION.LAWYER_ID, user.id)
                    .set(LAWYER_AUTHORIZATION.LSO_NUMBER, user.lsoNumber ?: "none")
                    .returningResult(LAWYER_AUTHORIZATION.ID)
                    .fetchSingle()
                    .value1()!!
            val actor = AuditActor(user.firmId, user.id)
            val metadata = mapOf((if (body.fail == "audit") "notAnAllowedKey" else "authorizationId") to authorizationId)
            if (gated == GatedEndpoint.AUTHORIZE) {
                stateMachine.apply(ctx.tx, actor, submissionId, SubmissionEvent.AUTHORIZE, metadata)
            } else {
                auditLog.record(ctx.tx, actor, AuditAction.DRAFT_REQUESTED, AuditEntity.SUBMISSION, submissionId, metadata)
            }
            check(body.fail != "handler") { "handler failed" }
            mapOf("authorizationId" to authorizationId.toString())
        }
    }
}
