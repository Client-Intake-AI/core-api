package com.clientintake.coreapi.attachments

import io.micronaut.context.annotation.Bean
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import io.micronaut.context.exceptions.ConfigurationException
import jakarta.inject.Singleton
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration

/** File types a client may attach (F3), with the extension used in download filenames. HEIC is an open decision. */
val ALLOWED_ATTACHMENT_TYPES = mapOf("application/pdf" to "pdf", "image/jpeg" to "jpg", "image/png" to "png")

/** Signed URLs live minutes, not hours (LLD §3.2). */
val MAX_SIGNED_URL_TTL: Duration = Duration.ofMinutes(15)

/** A single S3 PUT can't exceed 5 GiB. */
private const val MAX_SINGLE_PUT_BYTES = 5L * 1024 * 1024 * 1024

/** Attachment rules (PRI-23), from config (`ATTACHMENTS_*`). */
data class AttachmentSettings(
    /** Largest file accepted, in bytes. */
    val maxSize: Long,
    val uploadUrlTtl: Duration,
    val downloadUrlTtl: Duration,
    /** How long an upload may wait to be linked to an intake. After it, linking fails and the cleanup job removes it. */
    val linkWindow: Duration,
)

/** Why [settings] can't be used; empty when they can. */
fun attachmentSettingsProblems(settings: AttachmentSettings): List<String> =
    buildList {
        if (settings.maxSize !in 1..MAX_SINGLE_PUT_BYTES) add("ATTACHMENTS_MAX_SIZE must be between 1 byte and 5 GiB")
        for ((name, ttl) in listOf(
            "ATTACHMENTS_UPLOAD_URL_TTL" to settings.uploadUrlTtl,
            "ATTACHMENTS_DOWNLOAD_URL_TTL" to settings.downloadUrlTtl,
        )) {
            if (ttl <= Duration.ZERO || ttl > MAX_SIGNED_URL_TTL) add("$name must be more than 0 and at most $MAX_SIGNED_URL_TTL")
        }
        // An upload URL must expire before its attachment can be cleaned up, or a file could land after the clean-up.
        if (settings.linkWindow <= settings.uploadUrlTtl) add("ATTACHMENTS_LINK_WINDOW must be longer than ATTACHMENTS_UPLOAD_URL_TTL")
    }

/** The S3-compatible bucket holding attachments (`STORAGE_*`). Must be in a Canadian region (CLAUDE.md rule 12). */
data class StorageSettings(
    /** E.g. `https://tor1.digitaloceanspaces.com`, or `http://localhost:9000` for MinIO. */
    val endpoint: URI,
    val region: String,
    val bucket: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    /** Path-style URLs (`endpoint/bucket/key`), needed by MinIO. */
    val pathStyle: Boolean,
) {
    // The secret key must never reach logs or exception messages.
    override fun toString() = "StorageSettings(endpoint=$endpoint, region=$region, bucket=$bucket, pathStyle=$pathStyle)"
}

@Factory
class AttachmentSettingsFactory {
    /** Eager, so a bad configuration stops startup rather than the first upload. */
    @Context
    fun attachmentSettings(
        @Value("\${attachments.max-size}") maxSize: Long,
        @Value("\${attachments.upload-url-ttl}") uploadUrlTtl: Duration,
        @Value("\${attachments.download-url-ttl}") downloadUrlTtl: Duration,
        @Value("\${attachments.link-window}") linkWindow: Duration,
    ): AttachmentSettings {
        val settings = AttachmentSettings(maxSize, uploadUrlTtl, downloadUrlTtl, linkWindow)
        val problems = attachmentSettingsProblems(settings)
        if (problems.isNotEmpty()) throw ConfigurationException("Invalid attachment configuration: ${problems.joinToString("; ")}")
        return settings
    }

    @Singleton
    fun storageSettings(
        @Value("\${storage.endpoint}") endpoint: String,
        @Value("\${storage.region}") region: String,
        @Value("\${storage.bucket}") bucket: String,
        @Value("\${storage.access-key-id}") accessKeyId: String,
        @Value("\${storage.secret-access-key}") secretAccessKey: String,
        @Value("\${storage.path-style}") pathStyle: Boolean,
    ) = StorageSettings(URI(endpoint.trim()), region.trim(), bucket.trim(), accessKeyId.trim(), secretAccessKey.trim(), pathStyle)

    @Singleton
    @Bean(preDestroy = "close")
    fun s3Client(settings: StorageSettings): S3Client =
        S3Client
            .builder()
            .endpointOverride(settings.endpoint)
            .region(Region.of(settings.region))
            .credentialsProvider(settings.credentials())
            .forcePathStyle(settings.pathStyle)
            // S3-compatible stores (Spaces, MinIO) don't all support the SDK's default extra checksums.
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build()

    /** Signs URLs locally: no network call. */
    @Singleton
    @Bean(preDestroy = "close")
    fun s3Presigner(settings: StorageSettings): S3Presigner =
        S3Presigner
            .builder()
            .endpointOverride(settings.endpoint)
            .region(Region.of(settings.region))
            .credentialsProvider(settings.credentials())
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(settings.pathStyle).build())
            .build()

    private fun StorageSettings.credentials() = StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretAccessKey))
}
