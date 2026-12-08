package com.clientintake.coreapi.attachments

import jakarta.inject.Singleton
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest
import java.io.InputStream
import java.time.Duration
import java.time.Instant

/** A short-lived signed URL. It grants access to a client's file: never log it. */
class SignedUrl(
    val url: String,
    val expiresAt: Instant,
) {
    override fun toString() = "SignedUrl(expiresAt=$expiresAt)"
}

/**
 * Attachment files in the S3-compatible bucket (LLD §6.5), through the AWS S3 SDK. Files go between the browser and
 * the bucket directly through signed URLs; the API never handles their bytes. Storage keys are as sensitive as the
 * URLs: never log them.
 */
@Singleton
class AttachmentStorage(
    private val s3: S3Client,
    private val presigner: S3Presigner,
    private val settings: StorageSettings,
) {
    /**
     * A PUT URL for exactly one file at [key]. The content type and length are signed, so the upload must send the
     * same `Content-Type` and exactly [size] bytes, or the store refuses it.
     */
    fun uploadUrl(
        key: String,
        mime: String,
        size: Long,
        ttl: Duration,
    ): SignedUrl {
        val put =
            PutObjectRequest
                .builder()
                .bucket(settings.bucket)
                .key(key)
                .contentType(mime)
                .contentLength(size)
                .build()
        val signed =
            presigner.presignPutObject(
                PutObjectPresignRequest
                    .builder()
                    .signatureDuration(ttl)
                    .putObjectRequest(put)
                    .build(),
            )
        return SignedUrl(signed.url().toString(), signed.expiration())
    }

    /** A GET URL that serves the file as a download named [downloadName], with the type recorded at upload. */
    fun downloadUrl(
        key: String,
        mime: String,
        downloadName: String,
        ttl: Duration,
    ): SignedUrl {
        val get =
            GetObjectRequest
                .builder()
                .bucket(settings.bucket)
                .key(key)
                .responseContentType(mime)
                .responseContentDisposition("attachment; filename=\"$downloadName\"")
                .build()
        val signed =
            presigner.presignGetObject(
                GetObjectPresignRequest
                    .builder()
                    .signatureDuration(ttl)
                    .getObjectRequest(get)
                    .build(),
            )
        return SignedUrl(signed.url().toString(), signed.expiration())
    }

    /** The file at [key], streamed from the bucket, or null when there is none. The caller closes it. */
    fun open(key: String): InputStream? =
        try {
            s3.getObject(
                GetObjectRequest
                    .builder()
                    .bucket(settings.bucket)
                    .key(key)
                    .build(),
            )
        } catch (_: NoSuchKeyException) {
            null
        }

    /** Deletes the file at [key]. Succeeds when there is none (never uploaded, or already deleted). */
    fun delete(key: String) {
        s3.deleteObject(
            DeleteObjectRequest
                .builder()
                .bucket(settings.bucket)
                .key(key)
                .build(),
        )
    }
}
