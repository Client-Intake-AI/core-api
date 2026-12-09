package com.clientintake.coreapi.support

import org.testcontainers.containers.MinIOContainer
import org.testcontainers.utility.DockerImageName

/**
 * One MinIO (the S3-compatible storage emulator) per test JVM, started on first use and removed by Testcontainers when
 * the JVM exits. Each test class uses a bucket of its own and creates it (`s3.createBucket`) before its first test.
 */
object TestStorage {
    /** MinIO no longer publishes images on Docker Hub; Chainguard's build, pinned. */
    private val MINIO_IMAGE: DockerImageName =
        DockerImageName
            .parse("cgr.dev/chainguard/minio@sha256:b76ffa2ab2e8ce1e2616995370c6c512c8acca40643f3c4240be6b1a67ae504c")
            .asCompatibleSubstituteFor("minio/minio")

    private val minio: MinIOContainer by lazy { MinIOContainer(MINIO_IMAGE).apply { start() } }

    /** Points a Micronaut context's attachment storage at [bucket]. */
    fun properties(bucket: String): Map<String, String> =
        mapOf(
            "storage.endpoint" to minio.s3URL,
            "storage.region" to "tor1",
            "storage.bucket" to bucket,
            "storage.access-key-id" to minio.userName,
            "storage.secret-access-key" to minio.password,
            "storage.path-style" to "true",
        )
}
