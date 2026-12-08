package com.clientintake.coreapi.attachments

import com.clientintake.coreapi.support.EICAR_TEST_FILE
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.io.ByteArrayInputStream
import java.time.Duration

/** [ClamdScanner] against a real ClamAV daemon (Testcontainers), with the signatures the image ships with. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClamavIntegrationTest {
    private val clamav =
        GenericContainer(CLAMAV_IMAGE)
            .withExposedPorts(3310)
            .withEnv("CLAMAV_NO_FRESHCLAMD", "true") // use the bundled signatures: no network, same result every run
            .waitingFor(Wait.forLogMessage(".*socket found, clamd started.*", 1).withStartupTimeout(Duration.ofMinutes(5)))
            .also { it.start() }

    private val scanner = ClamdScanner(ClamdSettings(clamav.host, clamav.getMappedPort(3310), Duration.ofSeconds(30)))

    @AfterAll
    fun stop() = clamav.stop()

    @Test
    fun `ClamAV finds the standard antivirus test file`() {
        assertEquals(ScanVerdict.INFECTED, scanner.scan(ByteArrayInputStream(EICAR_TEST_FILE.toByteArray())))
    }

    @Test
    fun `ClamAV passes an ordinary file`() {
        assertEquals(ScanVerdict.CLEAN, scanner.scan(ByteArrayInputStream("%PDF-1.4 synthetic test file".toByteArray())))
    }

    @Test
    fun `ClamAV passes a file larger than one chunk`() {
        val file = "%PDF-1.4\n".toByteArray() + ByteArray(1_000_000) { (it % 97).toByte() }
        assertEquals(ScanVerdict.CLEAN, scanner.scan(ByteArrayInputStream(file)))
    }

    private companion object {
        /** Multi-arch (`clamav/clamav` is amd64 only), with signatures; pinned. */
        val CLAMAV_IMAGE: DockerImageName =
            DockerImageName.parse("clamav/clamav-debian:1.4@sha256:56c14eaafe5570279199412c08f5ad91ebcf611f858bf7ad6db681ba14193d80")
    }
}
