package com.clientintake.coreapi.attachments

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.jobs.JobWorker
import com.clientintake.coreapi.jobs.WorkerSettings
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
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.testcontainers.containers.MinIOContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import io.micronaut.http.client.HttpClient as ApiClient
import java.net.http.HttpClient as StorageClient
import java.net.http.HttpRequest as StorageRequest
import java.net.http.HttpResponse as StorageResponse

/**
 * Attachments (PRI-23) over HTTP against a real database and a MinIO bucket: upload URL, upload, link through the
 * intake, download URL, download, and the clean-up of unlinked uploads, plus each rejection.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttachmentIntegrationTest : TestPropertyProvider {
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
    lateinit var cleanup: AttachmentCleanup

    @Inject
    lateinit var queue: JobQueue

    private val fixtures by lazy { Fixtures(dsl) }
    private val http = StorageClient.newHttpClient()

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
            "attachments.max-size" to MAX_SIZE.toString(),
            "attachments.upload-url-ttl" to "5m",
            "attachments.download-url-ttl" to "2m",
            "attachments.link-window" to "1h",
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

    private fun requestUpload(
        filename: String? = FILENAME,
        mimeType: String? = "application/pdf",
        size: Long? = FILE.size.toLong(),
    ): TestResponse {
        val body = mapOf("filename" to filename, "mimeType" to mimeType, "size" to size).filterValues { it != null }
        return client.send(HttpRequest.POST("/public/attachments", body).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha())
    }

    /** An issued upload: the attachment ID and the signed URL. */
    private data class Upload(
        val id: UUID,
        val url: String,
        val contentType: String,
    )

    private fun issueUpload(mimeType: String = "application/pdf"): Upload {
        val response = requestUpload(mimeType = mimeType)
        assertEquals(201, response.status, response.body)
        val body = json(response)
        return Upload(
            UUID.fromString(body.get("attachmentId")!!.stringValue),
            body.get("uploadUrl")!!.stringValue,
            body.get("uploadHeaders")!!.get("Content-Type")!!.stringValue,
        )
    }

    private fun put(
        url: String,
        contentType: String,
        bytes: ByteArray = FILE,
    ): StorageResponse<String> =
        http.send(
            StorageRequest
                .newBuilder(URI(url))
                .header("Content-Type", contentType)
                .PUT(StorageRequest.BodyPublishers.ofByteArray(bytes))
                .build(),
            StorageResponse.BodyHandlers.ofString(),
        )

    private fun uploaded(): Upload =
        issueUpload().also { upload ->
            val response = put(upload.url, upload.contentType)
            assertEquals(200, response.statusCode(), response.body())
        }

    private fun submitIntake(vararg attachmentIds: Any): TestResponse {
        val body = IntakePayloads.request().apply { put("attachmentIds", attachmentIds.toList()) }
        return client.send(
            HttpRequest.POST("/public/intake", IntakePayloads.toJson(body)).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha(),
        )
    }

    private fun reference(response: TestResponse): UUID {
        assertEquals(201, response.status, response.body)
        return UUID.fromString(json(response).get("reference")!!.stringValue)
    }

    private fun attachment(id: UUID) = dsl.selectFrom(ATTACHMENT).where(ATTACHMENT.ID.eq(id)).fetchOne()

    private fun setScanStatus(
        id: UUID,
        status: ScanStatus,
    ) = dsl
        .update(ATTACHMENT)
        .set(ATTACHMENT.SCAN_STATUS, status)
        .where(ATTACHMENT.ID.eq(id))
        .execute()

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

    private fun downloadUrl(
        submissionId: UUID,
        attachmentId: UUID,
        token: String?,
    ): TestResponse {
        val request = HttpRequest.GET<Any>("/submissions/$submissionId/attachments/$attachmentId/url")
        return client.send(if (token == null) request else request.bearerAuth(token))
    }

    /** A P0 firm user's token. Intake submissions belong to the P0 firm. */
    private fun firmUserToken(): String {
        val uid = UUID.randomUUID().toString()
        fixtures.staff(P0_FIRM_ID, uid)
        return "valid-$uid"
    }

    private fun fieldErrors(response: TestResponse): List<Pair<String, String>> {
        assertEquals(422, response.status, response.body)
        assertEquals("VALIDATION_FAILED", json(response).get("error")!!.get("code")!!.stringValue)
        return json(response)
            .get("error")!!
            .get("fields")!!
            .values()
            .map { it.get("field")!!.stringValue to it.get("message")!!.stringValue }
    }

    private fun counts() = Triple(dsl.fetchCount(ATTACHMENT), dsl.fetchCount(SUBMISSION), dsl.fetchCount(JOB))

    // Full flow

    @Test
    fun `a client uploads a file, links it with the intake, and a firm user downloads it once it is clean`() {
        val upload = uploaded()
        val submission = reference(submitIntake(upload.id))

        val row = attachment(upload.id)!!
        assertEquals(submission, row.submissionId)
        assertEquals(P0_FIRM_ID, row.firmId)
        assertEquals(FILENAME, row.filename)
        assertEquals("application/pdf", row.mime)
        assertEquals(FILE.size.toLong(), row.size)
        assertEquals(ScanStatus.PENDING, row.scanStatus)

        setScanStatus(upload.id, ScanStatus.CLEAN) // the malware scan's job (PRI-27)
        val response = downloadUrl(submission, upload.id, firmUserToken())
        assertEquals(200, response.status, response.body)

        val download =
            http.send(
                StorageRequest.newBuilder(URI(json(response).get("url")!!.stringValue)).GET().build(),
                StorageResponse.BodyHandlers.ofByteArray(),
            )
        assertEquals(200, download.statusCode())
        assertTrue(FILE.contentEquals(download.body()))
        assertEquals("application/pdf", download.headers().firstValue("Content-Type").orElse(null))
        // Named by the attachment ID, never the client's filename.
        assertEquals("attachment; filename=\"${upload.id}.pdf\"", download.headers().firstValue("Content-Disposition").orElse(null))
    }

    @Test
    fun `the upload response has the URL, method, headers, and expiry, and the storage key is random`() {
        val response = requestUpload()
        assertEquals(201, response.status, response.body)
        val body = json(response)

        assertEquals("PUT", body.get("uploadMethod")!!.stringValue)
        assertEquals("application/pdf", body.get("uploadHeaders")!!.get("Content-Type")!!.stringValue)
        val key = attachment(UUID.fromString(body.get("attachmentId")!!.stringValue))!!.storageKey!!
        assertTrue(Regex("^attachments/[0-9a-f-]{36}$").matches(key), key)
        assertFalse(key.contains(body.get("attachmentId")!!.stringValue))
        assertFalse(body.get("uploadUrl")!!.stringValue.contains("report", ignoreCase = true))
    }

    @ParameterizedTest
    @ValueSource(strings = ["image/jpeg", "image/png"])
    fun `images can be uploaded as well as PDFs`(mime: String) {
        val upload = issueUpload(mime)
        assertEquals(200, put(upload.url, upload.contentType).statusCode())
    }

    @Test
    fun `each upload gets a clean-up job due at the end of the link window`() {
        val upload = issueUpload()

        val job = dsl.selectFrom(JOB).where(JOB.TYPE.eq(ATTACHMENT_CLEANUP_JOB), JOB.ENTITY_ID.eq(upload.id)).fetchSingle()
        val createdAt = attachment(upload.id)!!.createdAt!!
        assertEquals(JobStatus.PENDING, job.status)
        assertEquals(createdAt.plusHours(1).toInstant(), job.runAt!!.toInstant())
    }

    // Rejections before any URL is issued

    @Test
    fun `an unsupported type is rejected before an upload URL is issued`() {
        val before = counts()
        val response = requestUpload(mimeType = "image/heic")

        assertEquals(listOf("mimeType" to "must be one of application/pdf, image/jpeg, image/png"), fieldErrors(response))
        assertFalse(response.body.contains("uploadUrl"))
        assertEquals(before, counts())
    }

    @Test
    fun `an oversized file is rejected before an upload URL is issued`() {
        val before = counts()
        val response = requestUpload(size = MAX_SIZE + 1)

        assertEquals(listOf("size" to "must be at most $MAX_SIZE bytes"), fieldErrors(response))
        assertEquals(before, counts())
    }

    @Test
    fun `a file of exactly the size limit is accepted`() {
        assertEquals(201, requestUpload(size = MAX_SIZE).status)
    }

    @Test
    fun `a missing filename, type, or size is rejected with every error at once`() {
        val before = counts()
        val fields = fieldErrors(requestUpload(filename = " ", mimeType = null, size = 0)).map { it.first }

        assertEquals(listOf("filename", "mimeType", "size"), fields)
        assertEquals(before, counts())
    }

    @Test
    fun `the type is matched case-insensitively and stored in lower case`() {
        val response = requestUpload(mimeType = "Application/PDF")
        assertEquals(201, response.status, response.body)
        assertEquals("application/pdf", attachment(UUID.fromString(json(response).get("attachmentId")!!.stringValue))!!.mime)
    }

    // The store enforces the signed upload

    @Test
    fun `the store refuses an upload of another size or type than requested`() {
        val upload = issueUpload()

        assertEquals(403, put(upload.url, upload.contentType, FILE + 1).statusCode())
        assertEquals(403, put(upload.url, "image/png").statusCode())
        assertFalse(objectExists(attachment(upload.id)!!.storageKey!!))
    }

    @Test
    fun `upload and download URLs expire after the configured time`() {
        val before = Instant.now()
        val upload = json(requestUpload())
        val uploadExpiry = Instant.parse(upload.get("expiresAt")!!.stringValue)
        assertTrue(uploadExpiry <= Instant.now().plus(Duration.ofMinutes(5)), "$uploadExpiry")
        assertTrue(uploadExpiry >= before.plus(Duration.ofMinutes(5)).minusSeconds(1), "$uploadExpiry")
        assertTrue(upload.get("uploadUrl")!!.stringValue.contains("X-Amz-Expires=300"))

        val submission = reference(submitIntake(UUID.fromString(upload.get("attachmentId")!!.stringValue)))
        val attachmentId = UUID.fromString(upload.get("attachmentId")!!.stringValue)
        setScanStatus(attachmentId, ScanStatus.CLEAN)
        val download = json(downloadUrl(submission, attachmentId, firmUserToken()))
        val downloadExpiry = Instant.parse(download.get("expiresAt")!!.stringValue)
        assertTrue(downloadExpiry <= Instant.now().plus(Duration.ofMinutes(2)), "$downloadExpiry")
        assertTrue(download.get("url")!!.stringValue.contains("X-Amz-Expires=120"))
    }

    @Test
    fun `the store refuses a signed URL once it has expired`() {
        val upload = issueUpload()
        val key = attachment(upload.id)!!.storageKey!!
        val shortLived = storage.uploadUrl(key, "application/pdf", FILE.size.toLong(), Duration.ofSeconds(1))
        Thread.sleep(2_000)

        assertEquals(403, put(shortLived.url, "application/pdf").statusCode())
        assertFalse(objectExists(key))
    }

    // Linking

    @Test
    fun `an unknown attachment ID is refused with 422 and nothing is saved`() {
        val before = counts()
        assertEquals(listOf("attachmentIds[0]" to "is not a known attachment"), fieldErrors(submitIntake(UUID.randomUUID())))
        assertEquals(before, counts())
    }

    @Test
    fun `an attachment already linked to a submission is refused with 422`() {
        val upload = uploaded()
        val first = reference(submitIntake(upload.id))
        val submissions = dsl.fetchCount(SUBMISSION)

        assertEquals(listOf("attachmentIds[0]" to "is already linked to a submission"), fieldErrors(submitIntake(upload.id)))
        assertEquals(first, attachment(upload.id)!!.submissionId)
        assertEquals(submissions, dsl.fetchCount(SUBMISSION))
    }

    @Test
    fun `an attachment older than the link window is refused with 422`() {
        val upload = uploaded()
        dsl
            .update(ATTACHMENT)
            .set(ATTACHMENT.CREATED_AT, OffsetDateTime.now().minusHours(1).minusMinutes(1))
            .where(ATTACHMENT.ID.eq(upload.id))
            .execute()

        assertEquals(listOf("attachmentIds[0]" to "has expired; upload the file again"), fieldErrors(submitIntake(upload.id)))
        assertNull(attachment(upload.id)!!.submissionId)
    }

    @Test
    fun `another firm's attachment is unknown to the public intake`() {
        val otherFirmAttachment = fixtures.attachment(fixtures.firm())
        assertEquals(listOf("attachmentIds[0]" to "is not a known attachment"), fieldErrors(submitIntake(otherFirmAttachment)))
    }

    @Test
    fun `an ID listed twice is refused, and a bad ID links none of the others`() {
        val good = uploaded()
        val errors = fieldErrors(submitIntake(good.id, good.id, UUID.randomUUID()))

        assertEquals(
            listOf("attachmentIds[1]" to "is listed more than once", "attachmentIds[2]" to "is not a known attachment"),
            errors,
        )
        assertNull(attachment(good.id)!!.submissionId)
    }

    @Test
    fun `attachment errors come together with the form's own errors`() {
        val body = IntakePayloads.request().apply { remove("fullName") }.apply { put("attachmentIds", listOf(UUID.randomUUID())) }
        val response =
            client.send(
                HttpRequest.POST("/public/intake", IntakePayloads.toJson(body)).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha(),
            )

        assertEquals(listOf("attachmentIds[0]", "fullName"), fieldErrors(response).map { it.first })
    }

    @Test
    fun `several attachments are linked to one submission`() {
        val first = uploaded()
        val second = uploaded()
        val submission = reference(submitIntake(first.id, second.id))

        assertEquals(submission, attachment(first.id)!!.submissionId)
        assertEquals(submission, attachment(second.id)!!.submissionId)
    }

    // Download URL

    @Test
    fun `a download URL needs a signed-in user`() {
        val upload = uploaded()
        val submission = reference(submitIntake(upload.id))
        setScanStatus(upload.id, ScanStatus.CLEAN)

        assertEquals(401, downloadUrl(submission, upload.id, null).status)
    }

    @Test
    fun `another firm's user gets 403`() {
        val upload = uploaded()
        val submission = reference(submitIntake(upload.id))
        setScanStatus(upload.id, ScanStatus.CLEAN)
        val uid = UUID.randomUUID().toString()
        fixtures.lawyer(fixtures.firm(), uid)

        val response = downloadUrl(submission, upload.id, "valid-$uid")
        assertEquals(403, response.status)
        assertFalse(response.body.contains("X-Amz"))
    }

    @Test
    fun `an attachment that isn't on the submission is 404`() {
        val upload = uploaded()
        reference(submitIntake(upload.id))
        setScanStatus(upload.id, ScanStatus.CLEAN)
        val otherSubmission = fixtures.submission(P0_FIRM_ID)
        val token = firmUserToken()

        assertEquals(404, downloadUrl(otherSubmission, upload.id, token).status)
        assertEquals(404, downloadUrl(otherSubmission, UUID.randomUUID(), token).status)
        assertEquals(404, downloadUrl(UUID.randomUUID(), upload.id, token).status)
    }

    @ParameterizedTest
    @EnumSource(names = ["PENDING", "INFECTED", "FAILED"])
    fun `no download URL unless the scan status is clean`(status: ScanStatus) {
        val upload = uploaded()
        val submission = reference(submitIntake(upload.id))
        setScanStatus(upload.id, status)

        val response = downloadUrl(submission, upload.id, firmUserToken())
        assertEquals(409, response.status, response.body)
        assertEquals("INVALID_STATE", json(response).get("error")!!.get("code")!!.stringValue)
        assertFalse(response.body.contains("X-Amz"))
    }

    // Clean-up of unlinked uploads

    @Test
    fun `the clean-up job deletes an unlinked upload from storage and the database`() {
        val upload = uploaded()
        val key = attachment(upload.id)!!.storageKey!!
        assertTrue(objectExists(key))

        cleanup.handle(Job(UUID.randomUUID(), ATTACHMENT_CLEANUP_JOB, upload.id, 1))

        assertNull(attachment(upload.id))
        assertFalse(objectExists(key))
    }

    @Test
    fun `the clean-up job leaves a linked attachment alone`() {
        val upload = uploaded()
        reference(submitIntake(upload.id))

        cleanup.handle(Job(UUID.randomUUID(), ATTACHMENT_CLEANUP_JOB, upload.id, 1))

        assertNotNull(attachment(upload.id))
        assertTrue(objectExists(attachment(upload.id)!!.storageKey!!))
    }

    @Test
    fun `the clean-up job succeeds when the file was never uploaded or the row is already gone`() {
        val upload = issueUpload()
        cleanup.handle(Job(UUID.randomUUID(), ATTACHMENT_CLEANUP_JOB, upload.id, 1))
        assertNull(attachment(upload.id))

        cleanup.handle(Job(UUID.randomUUID(), ATTACHMENT_CLEANUP_JOB, upload.id, 2))
    }

    @Test
    fun `the worker removes an unlinked upload once its clean-up job is due`() {
        val upload = uploaded()
        val key = attachment(upload.id)!!.storageKey!!
        // Make the job due now, as if the link window had passed.
        dsl
            .update(JOB)
            .set(JOB.RUN_AT, DSL.currentOffsetDateTime())
            .where(JOB.TYPE.eq(ATTACHMENT_CLEANUP_JOB), JOB.ENTITY_ID.eq(upload.id))
            .execute()
        val worker = JobWorker(dsl, queue, listOf(cleanup), WorkerSettings(pollInterval = Duration.ofMillis(50)))
        try {
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (attachment(upload.id) != null && System.nanoTime() < deadline) Thread.sleep(25)
        } finally {
            worker.stop()
        }

        assertNull(attachment(upload.id))
        assertFalse(objectExists(key))
    }

    // Logs

    @Test
    fun `no storage key, signed URL, or filename appears in logs`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        val secrets = mutableListOf(FILENAME, "X-Amz-Signature", "X-Amz-Credential", BUCKET)
        try {
            val upload = uploaded()
            val submission = reference(submitIntake(upload.id))
            setScanStatus(upload.id, ScanStatus.CLEAN)
            downloadUrl(submission, upload.id, firmUserToken())
            requestUpload(mimeType = "image/heic")
            val unlinked = uploaded()
            secrets += attachment(upload.id)!!.storageKey!!
            secrets += attachment(unlinked.id)!!.storageKey!!
            cleanup.handle(Job(UUID.randomUUID(), ATTACHMENT_CLEANUP_JOB, unlinked.id, 1))

            val text =
                appender.list.map {
                    "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
                }
            assertTrue(text.any { it.contains(upload.id.toString()) }, "Expected the attachment ID to be logged: $text")
            for (secret in secrets) {
                text.forEach { assertFalse(it.contains(secret), "Storage detail ($secret) in log: $it") }
            }
        } finally {
            root.detachAppender(appender)
        }
    }

    private companion object {
        /** MinIO no longer publishes images on Docker Hub; Chainguard's build, pinned. */
        val MINIO_IMAGE: DockerImageName =
            DockerImageName
                .parse("cgr.dev/chainguard/minio@sha256:b76ffa2ab2e8ce1e2616995370c6c512c8acca40643f3c4240be6b1a67ae504c")
                .asCompatibleSubstituteFor("minio/minio")
        const val BUCKET = "attachments-test"
        const val MAX_SIZE = 1_048_576L
        const val FILENAME = "Zebulon Testclient accident report.pdf"
        val FILE = "%PDF-1.4 synthetic test file".toByteArray()
    }
}
