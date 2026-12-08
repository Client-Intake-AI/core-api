package com.clientintake.coreapi.support

import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk
import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_IMPORT
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures
import org.jooq.DSLContext
import org.jooq.JSONB
import java.time.OffsetDateTime
import java.util.UUID

/** Inserts minimal valid rows. Synthetic data only. Each call to [firm] starts an isolated tenant. */
class Fixtures(
    private val dsl: DSLContext,
) {
    fun firm(): UUID =
        dsl
            .insertInto(FIRM)
            .set(FIRM.NAME, "Test Firm")
            .returningResult(FIRM.ID)
            .fetchSingle()
            .value1()!!

    fun lawyer(
        firmId: UUID,
        firebaseUid: String = UUID.randomUUID().toString(),
    ): UUID = user(firmId, UserRole.LAWYER, firebaseUid)

    fun staff(
        firmId: UUID,
        firebaseUid: String = UUID.randomUUID().toString(),
    ): UUID = user(firmId, UserRole.STAFF, firebaseUid)

    private fun user(
        firmId: UUID,
        role: UserRole,
        firebaseUid: String,
    ): UUID =
        dsl
            .insertInto(APP_USER)
            .set(APP_USER.FIRM_ID, firmId)
            .set(APP_USER.NAME, if (role == UserRole.LAWYER) "Test Lawyer" else "Test Staff")
            .set(APP_USER.EMAIL, "${UUID.randomUUID()}@example.test")
            .set(APP_USER.ROLE, role)
            .set(APP_USER.LSO_NUMBER, if (role == UserRole.LAWYER) "12345A" else null)
            .set(APP_USER.FIREBASE_UID, firebaseUid)
            .returningResult(APP_USER.ID)
            .fetchSingle()
            .value1()!!

    /** A submission in [status]. Tests may set the status directly; production code goes through the state machine. */
    fun submission(
        firmId: UUID,
        status: SubmissionStatus = SubmissionStatus.NEW,
    ): UUID =
        dsl
            .insertInto(SUBMISSION)
            .set(SUBMISSION.FIRM_ID, firmId)
            .set(SUBMISSION.STATUS, status)
            .set(SUBMISSION.DECLINE_REASON, if (status == SubmissionStatus.DECLINED) DeclineReason.OTHER else null)
            .set(SUBMISSION.MATTER_TYPE, MatterType.PI_MOTOR_VEHICLE)
            .set(SUBMISSION.CLIENT_NAME, "Test Client")
            .set(SUBMISSION.CLIENT_EMAIL, "client@example.test")
            .set(SUBMISSION.ANSWERS, JSONB.valueOf("{}"))
            .set(SUBMISSION.ANSWERS_SCHEMA_VERSION, "1")
            .set(SUBMISSION.DISCLAIMER_ACKNOWLEDGED_AT, OffsetDateTime.now())
            .returningResult(SUBMISSION.ID)
            .fetchSingle()
            .value1()!!

    fun attachment(
        firmId: UUID,
        submissionId: UUID? = null,
    ): UUID =
        dsl
            .insertInto(ATTACHMENT)
            .set(ATTACHMENT.FIRM_ID, firmId)
            .set(ATTACHMENT.SUBMISSION_ID, submissionId)
            .set(ATTACHMENT.STORAGE_KEY, UUID.randomUUID().toString())
            .set(ATTACHMENT.FILENAME, "report.pdf")
            .set(ATTACHMENT.MIME, "application/pdf")
            .set(ATTACHMENT.SIZE, 1024L)
            .returningResult(ATTACHMENT.ID)
            .fetchSingle()
            .value1()!!

    fun conflictImport(
        firmId: UUID,
        userId: UUID,
    ): UUID =
        dsl
            .insertInto(CONFLICT_IMPORT)
            .set(CONFLICT_IMPORT.FIRM_ID, firmId)
            .set(CONFLICT_IMPORT.UPLOADED_BY, userId)
            .set(CONFLICT_IMPORT.FILENAME, "conflicts.xlsx")
            .returningResult(CONFLICT_IMPORT.ID)
            .fetchSingle()
            .value1()!!

    fun conflictRecord(
        firmId: UUID,
        userId: UUID,
        normalizedName: String = "jane doe",
        relationship: ConflictRelationship = ConflictRelationship.FORMER_CLIENT,
        fileNumber: String? = "F-1",
    ): UUID =
        dsl
            .insertInto(CONFLICT_RECORD)
            .set(CONFLICT_RECORD.FIRM_ID, firmId)
            .set(CONFLICT_RECORD.NAME, "Jane Doe")
            .set(CONFLICT_RECORD.NORMALIZED_NAME, normalizedName)
            .set(CONFLICT_RECORD.RELATIONSHIP, relationship)
            .set(CONFLICT_RECORD.FILE_NUMBER, fileNumber)
            .set(CONFLICT_RECORD.CREATED_BY, userId)
            .returningResult(CONFLICT_RECORD.ID)
            .fetchSingle()
            .value1()!!

    fun conflictMatch(
        submissionId: UUID,
        recordId: UUID,
    ): UUID =
        dsl
            .insertInto(CONFLICT_MATCH)
            .set(CONFLICT_MATCH.SUBMISSION_ID, submissionId)
            .set(CONFLICT_MATCH.RECORD_ID, recordId)
            .set(CONFLICT_MATCH.ENTERED_NAME, "Jane Doe")
            .set(CONFLICT_MATCH.MATCHED_ON, ConflictMatchedOn.NAME)
            .set(CONFLICT_MATCH.RISK, ConflictRisk.EXACT)
            .returningResult(CONFLICT_MATCH.ID)
            .fetchSingle()
            .value1()!!

    /** A draft version in [status]; a `completed` one gets synthetic output (the schema requires it) that reads back. */
    fun draft(
        submissionId: UUID,
        version: Int = 1,
        status: DraftStatus = DraftStatus.QUEUED,
    ): UUID {
        val completed = status == DraftStatus.COMPLETED
        return dsl
            .insertInto(DRAFT)
            .set(DRAFT.SUBMISSION_ID, submissionId)
            .set(DRAFT.VERSION, version)
            .set(DRAFT.SIMPLIFIED, false)
            .set(DRAFT.STATUS, status)
            .set(DRAFT.ANALYSIS, if (completed) JSONB.valueOf(DraftAnalysisFixtures.toJson(DraftAnalysisFixtures.analysis())) else null)
            .set(DRAFT.BODY, if (completed) "STATEMENT OF CLAIM (synthetic)" else null)
            .set(DRAFT.MODEL, if (completed) "test/model" else null)
            .set(DRAFT.PROMPT_VERSION, if (completed) "test" else null)
            .set(DRAFT.TEMPLATE_VERSION, if (completed) "test" else null)
            .set(DRAFT.ERROR_CODE, if (status == DraftStatus.FAILED) "TIMEOUT" else null)
            .returningResult(DRAFT.ID)
            .fetchSingle()
            .value1()!!
    }

    fun authorization(
        submissionId: UUID,
        lawyerId: UUID,
    ): UUID =
        dsl
            .insertInto(LAWYER_AUTHORIZATION)
            .set(LAWYER_AUTHORIZATION.SUBMISSION_ID, submissionId)
            .set(LAWYER_AUTHORIZATION.LAWYER_ID, lawyerId)
            .set(LAWYER_AUTHORIZATION.LSO_NUMBER, "12345A")
            .returningResult(LAWYER_AUTHORIZATION.ID)
            .fetchSingle()
            .value1()!!

    fun certification(
        draftId: UUID,
        lawyerId: UUID,
    ): UUID =
        dsl
            .insertInto(CERTIFICATION)
            .set(CERTIFICATION.DRAFT_ID, draftId)
            .set(CERTIFICATION.LAWYER_ID, lawyerId)
            .set(CERTIFICATION.LSO_NUMBER, "12345A")
            .set(CERTIFICATION.FACTS_VERIFIED, true)
            .set(CERTIFICATION.LAW_CONFIRMED, true)
            .returningResult(CERTIFICATION.ID)
            .fetchSingle()
            .value1()!!
}
