package com.clientintake.coreapi.intake

import com.clientintake.coreapi.attachments.Attachments
import com.clientintake.coreapi.conflicts.CONFLICT_CHECK_JOB
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.jobs.JobQueue
import io.micronaut.http.HttpStatus
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton
import jakarta.validation.Validator
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Creates submissions from the public intake form (PRI-17, LLD §8.1). The submission, its attachment links (PRI-23),
 * and its conflict check job are written in one transaction, so a job exists only for a saved submission and a failed
 * write leaves none of them.
 */
@Singleton
class IntakeService(
    private val dsl: DSLContext,
    private val jobQueue: JobQueue,
    private val validator: Validator,
    private val jsonMapper: JsonMapper,
    private val attachments: Attachments,
) {
    private val log = LoggerFactory.getLogger(IntakeService::class.java)

    /**
     * Validates [request] and links its attachments (422 `VALIDATION_FAILED` with every field error), and returns
     * the new submission's ID.
     */
    fun submit(request: IntakeRequest): UUID {
        val (validSchema, errors) = validate(request)
        val attachmentIds = request.attachmentIds.orEmpty()
        val id =
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                // Checked (and locked) in this transaction, so they can't be linked or removed before the link below.
                throwIfInvalid(errors + attachments.linkProblems(tx, attachmentIds))
                val schema = validSchema!!
                val answers = JSONB.valueOf(jsonMapper.writeValueAsString(request.answers!!))
                // status (new) and conflict_status (pending) take their column defaults: a new submission starts
                // there, and every later change goes through SubmissionStateMachine.
                val id =
                    tx
                        .insertInto(SUBMISSION)
                        .set(SUBMISSION.FIRM_ID, P0_FIRM_ID)
                        .set(SUBMISSION.MATTER_TYPE, schema.matterType)
                        .set(SUBMISSION.CLIENT_NAME, request.fullName!!.trim())
                        .set(SUBMISSION.CLIENT_EMAIL, request.email!!.trim())
                        .set(SUBMISSION.CLIENT_PHONE, request.phone?.trim()?.ifEmpty { null })
                        .set(SUBMISSION.ANSWERS, answers)
                        .set(SUBMISSION.ANSWERS_SCHEMA_VERSION, schema.version)
                        .set(SUBMISSION.DISCLAIMER_ACKNOWLEDGED_AT, DSL.currentOffsetDateTime())
                        .returningResult(SUBMISSION.ID)
                        .fetchSingle()
                        .value1()!!
                attachments.link(tx, attachmentIds, id)
                jobQueue.enqueue(tx, CONFLICT_CHECK_JOB, id)
                id
            }
        log
            .atInfo()
            .addKeyValue("submissionId", id)
            .addKeyValue("matterType", validSchema!!.matterType.literal)
            .addKeyValue("attachments", attachmentIds.size)
            .log("Intake submitted")
        return id
    }

    /**
     * Checks the envelope and the answers together, so the client sees every error at once (the attachment errors
     * are added in the transaction). The schema is null when the matter type isn't supported.
     */
    private fun validate(request: IntakeRequest): Pair<IntakeSchema?, List<FieldError>> {
        val errors =
            validator.validate(request).map { FieldError(it.propertyPath.last().name, it.message) }.toMutableList()
        val schema =
            request.matterType?.let { type -> INTAKE_SCHEMAS.entries.firstOrNull { it.key.literal == type }?.value }
        if (schema == null) {
            if (!request.matterType.isNullOrBlank()) errors.add(FieldError("matterType", "must be one of $SUPPORTED_MATTER_TYPES"))
        } else {
            errors += schema.validate(request.answers)
        }
        return schema to errors
    }

    private fun throwIfInvalid(errors: List<FieldError>) {
        if (errors.isNotEmpty()) {
            throw ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "VALIDATION_FAILED",
                "Request validation failed",
                errors.sortedBy { it.field },
            )
        }
    }

    private companion object {
        val SUPPORTED_MATTER_TYPES = INTAKE_SCHEMAS.keys.joinToString(transform = MatterType::literal)
    }
}
