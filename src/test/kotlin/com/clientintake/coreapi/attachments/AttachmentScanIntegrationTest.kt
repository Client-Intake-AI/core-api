package com.clientintake.coreapi.attachments

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.conflicts.CONFLICT_CHECK_JOB
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobFailedException
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.jobs.JobWorker
import com.clientintake.coreapi.jobs.WorkerSettings
import com.clientintake.coreapi.support.EICAR_TEST_FILE
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.send
import com.clientintake.coreapi.support.withCaptcha
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.testcontainers.containers.MinIOContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import io.micronaut.http.client.HttpClient as ApiClient

/**
 * The malware scan job (PRI-27) against a real database and MinIO bucket, with [com.clientintake.coreapi.support.FakeAttachmentScanner]
 * (EICAR is infected) or a [ClamdScanner] with nothing listening (an outage). `ClamavIntegrationTest` covers real ClamAV.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttachmentScanIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()
    private val minio = MinIOContainer(MINIO_IMAGE)

    @Inject
    @field:Client("/")
    lateinit var client: ApiClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    @Inject
    lateinit var s3: S3Client

    @Inject
    lateinit var storage: AttachmentStorage

    @Inject
    lateinit var auditLog: AuditLog

    @Inject
    lateinit var scan: AttachmentScan

    @Inject
    lateinit var queue: JobQueue

    private val fixtures by lazy { Fixtures(dsl) }

    /** The real client with nothing listening: every scan fails as an outage would. */
    private val unreachableScanner by lazy {
        val port = ServerSocket(0).use { it.localPort }
        AttachmentScan(dsl, storage, ClamdScanner(ClamdSettings("127.0.0.1", port, Duration.ofMillis(500))), auditLog)
    }

    override fun getProperties(): Map<String, String> {
        postgres.start()
        minio.start()
        postgres.connect().use { connection ->
            migrate(connection)
            seedP0Firm(connection, "Test Firm")
        }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "storage.endpoint" to minio.s3URL,
            "storage.region" to "tor1",
            "storage.bucket" to BUCKET,
            "storage.access-key-id" to minio.userName,
            "storage.secret-access-key" to minio.password,
            "storage.path-style" to "true",
        )
    }

    @BeforeAll
    fun createBucket() {
        s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build())
    }

    @AfterAll
    fun stop() {
        minio.stop()
        postgres.stop()
    }

    // Helpers

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    /** An uploaded attachment, declared as [mime], linked to a new submission by the public intake. */
    private data class Linked(
        val attachmentId: UUID,
        val submissionId: UUID,
        val key: String,
    )

    private fun linked(
        content: ByteArray = PDF,
        mime: String = "application/pdf",
        upload: Boolean = true,
    ): Linked {
        val ticket =
            client.send(
                HttpRequest
                    .POST("/public/attachments", mapOf("filename" to FILENAME, "mimeType" to mime, "size" to content.size))
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .withCaptcha(),
            )
        assertEquals(201, ticket.status, ticket.body)
        val attachmentId = UUID.fromString(json(ticket).get("attachmentId")!!.stringValue)
        val key = attachment(attachmentId).storageKey!!
        if (upload) {
            s3.putObject(
                PutObjectRequest
                    .builder()
                    .bucket(BUCKET)
                    .key(key)
                    .contentType(mime)
                    .build(),
                RequestBody.fromBytes(content),
            )
        }
        val body = IntakePayloads.request().apply { put("attachmentIds", listOf(attachmentId)) }
        val intake =
            client.send(
                HttpRequest.POST("/public/intake", IntakePayloads.toJson(body)).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha(),
            )
        assertEquals(201, intake.status, intake.body)
        return Linked(attachmentId, UUID.fromString(json(intake).get("reference")!!.stringValue), key)
    }

    private fun attachment(id: UUID) = dsl.selectFrom(ATTACHMENT).where(ATTACHMENT.ID.eq(id)).fetchSingle()

    private fun scanJob(id: UUID) = Job(UUID.randomUUID(), ATTACHMENT_SCAN_JOB, id, 1)

    private fun objectExists(key: String) =
        try {
            s3.headObject(
                HeadObjectRequest
                    .builder()
                    .bucket(BUCKET)
                    .key(key)
                    .build(),
            )
            true
        } catch (_: NoSuchKeyException) {
            false
        }

    private fun downloadUrl(file: Linked): TestResponse {
        val uid = UUID.randomUUID().toString()
        fixtures.staff(P0_FIRM_ID, uid)
        return client.send(
            HttpRequest.GET<Any>("/submissions/${file.submissionId}/attachments/${file.attachmentId}/url").bearerAuth("valid-$uid"),
        )
    }

    private fun infectedEvents(id: UUID) =
        auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.ATTACHMENT, id).filter { it.action == AuditAction.ATTACHMENT_INFECTED }

    private fun assertSubmissionUntouched(submissionId: UUID) {
        val submission = dsl.selectFrom(SUBMISSION).where(SUBMISSION.ID.eq(submissionId)).fetchSingle()
        assertEquals(SubmissionStatus.NEW, submission.status)
        assertEquals(ConflictStatus.PENDING, submission.conflictStatus)
        assertEquals(1, dsl.fetchCount(JOB, JOB.TYPE.eq(CONFLICT_CHECK_JOB).and(JOB.ENTITY_ID.eq(submissionId))))
    }

    // Queueing

    @Test
    fun `linking an attachment to an intake queues its scan in the same transaction`() {
        val file = linked()

        val job = dsl.selectFrom(JOB).where(JOB.TYPE.eq(ATTACHMENT_SCAN_JOB), JOB.ENTITY_ID.eq(file.attachmentId)).fetchSingle()
        assertEquals(JobStatus.PENDING, job.status)
        assertEquals(ScanStatus.PENDING, attachment(file.attachmentId).scanStatus)
    }

    @Test
    fun `an upload no intake has linked is not scanned`() {
        val ticket =
            client.send(
                HttpRequest
                    .POST("/public/attachments", mapOf("filename" to FILENAME, "mimeType" to "application/pdf", "size" to 10))
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .withCaptcha(),
            )
        val id = UUID.fromString(json(ticket).get("attachmentId")!!.stringValue)

        assertEquals(0, dsl.fetchCount(JOB, JOB.TYPE.eq(ATTACHMENT_SCAN_JOB).and(JOB.ENTITY_ID.eq(id))))
    }

    // Outcomes

    @Test
    fun `a clean file ends as clean and the download URL endpoint starts working for it`() {
        val file = linked()
        assertEquals(409, downloadUrl(file).status)

        scan.handle(scanJob(file.attachmentId))

        assertEquals(ScanStatus.CLEAN, attachment(file.attachmentId).scanStatus)
        assertTrue(objectExists(file.key))
        assertEquals(200, downloadUrl(file).status)
        assertEquals(emptyList<Any>(), infectedEvents(file.attachmentId))
    }

    @Test
    fun `JPEG and PNG files of the declared type are clean`() {
        val jpeg = linked(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3), "image/jpeg")
        val png = linked(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2), "image/png")

        scan.handle(scanJob(jpeg.attachmentId))
        scan.handle(scanJob(png.attachmentId))

        assertEquals(ScanStatus.CLEAN, attachment(jpeg.attachmentId).scanStatus)
        assertEquals(ScanStatus.CLEAN, attachment(png.attachmentId).scanStatus)
    }

    @Test
    fun `an infected file ends as infected, is removed from storage, and writes an audit event`() {
        val file = linked("%PDF-1.4\n$EICAR_TEST_FILE".toByteArray())

        scan.handle(scanJob(file.attachmentId))

        assertEquals(ScanStatus.INFECTED, attachment(file.attachmentId).scanStatus)
        assertFalse(objectExists(file.key))
        val event = infectedEvents(file.attachmentId).single()
        assertEquals(null, event.actorId)
        assertEquals(
            mapOf("submissionId" to file.submissionId.toString(), "scanFinding" to "malware"),
            jsonMapper.readValue(event.metadata.data(), Map::class.java),
        )
        assertEquals(409, downloadUrl(file).status)
        assertSubmissionUntouched(file.submissionId)
    }

    @Test
    fun `a file whose first bytes aren't its declared type is not marked clean`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val disguised = linked(png, "application/pdf")
        val unknown = linked("MZ not really a PDF".toByteArray(), "application/pdf")

        scan.handle(scanJob(disguised.attachmentId))
        scan.handle(scanJob(unknown.attachmentId))

        for (file in listOf(disguised, unknown)) {
            assertEquals(ScanStatus.INFECTED, attachment(file.attachmentId).scanStatus)
            assertFalse(objectExists(file.key))
            val metadata = jsonMapper.readValue(infectedEvents(file.attachmentId).single().metadata.data(), JsonNode::class.java)!!
            assertEquals("type_mismatch", metadata.get("scanFinding")!!.stringValue)
            assertEquals(409, downloadUrl(file).status)
        }
    }

    // Failures

    @Test
    fun `a scanner outage fails the attempt and leaves the file pending, the submission untouched`() {
        val file = linked()

        val error = assertThrows<JobFailedException> { unreachableScanner.handle(scanJob(file.attachmentId)) }

        assertEquals("SCANNER_UNAVAILABLE", error.code)
        assertEquals(ScanStatus.PENDING, attachment(file.attachmentId).scanStatus)
        assertTrue(objectExists(file.key))
        assertEquals(409, downloadUrl(file).status)
        assertSubmissionUntouched(file.submissionId)
    }

    @Test
    fun `when the scanner stays down the queue retries, then the file is failed and never available`() {
        val file = linked()
        val worker =
            JobWorker(
                dsl,
                queue,
                listOf(unreachableScanner),
                WorkerSettings(
                    pollInterval = Duration.ofMillis(50),
                    retryBaseDelay = Duration.ofMillis(10),
                    retryMaxDelay = Duration.ofMillis(50),
                ),
            )
        try {
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (attachment(file.attachmentId).scanStatus == ScanStatus.PENDING && System.nanoTime() < deadline) Thread.sleep(25)
        } finally {
            worker.stop()
        }

        val job = dsl.selectFrom(JOB).where(JOB.TYPE.eq(ATTACHMENT_SCAN_JOB), JOB.ENTITY_ID.eq(file.attachmentId)).fetchSingle()
        assertEquals(JobStatus.FAILED, job.status)
        assertEquals(job.maxAttempts, job.attempts)
        assertEquals("SCANNER_UNAVAILABLE", job.errorCode)
        assertEquals(ScanStatus.FAILED, attachment(file.attachmentId).scanStatus)
        assertTrue(objectExists(file.key))
        assertEquals(409, downloadUrl(file).status)
        assertSubmissionUntouched(file.submissionId)
    }

    @Test
    fun `a file that was never uploaded fails the attempt as FILE_MISSING and is not clean`() {
        val file = linked(upload = false)

        assertEquals("FILE_MISSING", assertThrows<JobFailedException> { scan.handle(scanJob(file.attachmentId)) }.code)

        assertEquals(ScanStatus.PENDING, attachment(file.attachmentId).scanStatus)
        scan.onFailed(scanJob(file.attachmentId))
        assertEquals(ScanStatus.FAILED, attachment(file.attachmentId).scanStatus)
    }

    // Idempotency

    @Test
    fun `scanning again changes nothing once the file has a verdict`() {
        val clean = linked()
        val infected = linked(EICAR_TEST_FILE.toByteArray())
        scan.handle(scanJob(clean.attachmentId))
        scan.handle(scanJob(infected.attachmentId))

        scan.handle(scanJob(clean.attachmentId))
        scan.handle(scanJob(infected.attachmentId))
        scan.onFailed(scanJob(clean.attachmentId))
        unreachableScanner.handle(scanJob(clean.attachmentId)) // a verdict exists: the scanner isn't called

        assertEquals(ScanStatus.CLEAN, attachment(clean.attachmentId).scanStatus)
        assertEquals(ScanStatus.INFECTED, attachment(infected.attachmentId).scanStatus)
        assertEquals(1, infectedEvents(infected.attachmentId).size)
    }

    @Test
    fun `a re-run deletes an infected file a crash left in storage`() {
        val file = linked()
        dsl
            .update(ATTACHMENT)
            .set(ATTACHMENT.SCAN_STATUS, ScanStatus.INFECTED)
            .where(ATTACHMENT.ID.eq(file.attachmentId))
            .execute()

        scan.handle(scanJob(file.attachmentId))

        assertFalse(objectExists(file.key))
    }

    // Logs

    @Test
    fun `no filename or storage key appears in logs`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val clean = linked()
            val infected = linked(EICAR_TEST_FILE.toByteArray())
            scan.handle(scanJob(clean.attachmentId))
            scan.handle(scanJob(infected.attachmentId))

            val text =
                appender.list.map {
                    "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
                }
            assertTrue(text.any { it.contains(infected.attachmentId.toString()) && it.contains("infected") }, "$text")
            for (secret in listOf(FILENAME, clean.key, infected.key, "EICAR")) {
                text.forEach { assertFalse(it.contains(secret), "Client or storage detail ($secret) in log: $it") }
            }
        } finally {
            root.detachAppender(appender)
        }
    }

    private companion object {
        val MINIO_IMAGE: DockerImageName =
            DockerImageName
                .parse("cgr.dev/chainguard/minio@sha256:b76ffa2ab2e8ce1e2616995370c6c512c8acca40643f3c4240be6b1a67ae504c")
                .asCompatibleSubstituteFor("minio/minio")
        const val BUCKET = "scan-test"
        const val FILENAME = "Zebulon Testclient accident report.pdf"
        val PDF = "%PDF-1.4 synthetic test file".toByteArray()
    }
}
