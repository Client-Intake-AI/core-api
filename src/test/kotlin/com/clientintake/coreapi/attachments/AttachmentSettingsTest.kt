package com.clientintake.coreapi.attachments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration

class AttachmentSettingsTest {
    private val defaults =
        AttachmentSettings(
            maxSize = 20L * 1024 * 1024,
            uploadUrlTtl = Duration.ofMinutes(5),
            downloadUrlTtl = Duration.ofMinutes(5),
            linkWindow = Duration.ofHours(24),
        )

    @Test
    fun `the defaults are valid`() {
        assertEquals(emptyList<String>(), attachmentSettingsProblems(defaults))
    }

    @Test
    fun `signed URLs may live at most 15 minutes`() {
        val settings = defaults.copy(uploadUrlTtl = Duration.ofMinutes(16), downloadUrlTtl = Duration.ofHours(1))

        assertEquals(
            listOf(
                "ATTACHMENTS_UPLOAD_URL_TTL must be more than 0 and at most PT15M",
                "ATTACHMENTS_DOWNLOAD_URL_TTL must be more than 0 and at most PT15M",
            ),
            attachmentSettingsProblems(settings),
        )
        assertEquals(emptyList<String>(), attachmentSettingsProblems(defaults.copy(uploadUrlTtl = Duration.ofMinutes(15))))
    }

    @Test
    fun `signed URLs must have a lifetime`() {
        assertEquals(1, attachmentSettingsProblems(defaults.copy(downloadUrlTtl = Duration.ZERO)).size)
    }

    @Test
    fun `the link window must outlast the upload URL`() {
        assertEquals(
            listOf("ATTACHMENTS_LINK_WINDOW must be longer than ATTACHMENTS_UPLOAD_URL_TTL"),
            attachmentSettingsProblems(defaults.copy(linkWindow = Duration.ofMinutes(5))),
        )
    }

    @Test
    fun `the size limit must be positive and fit one upload`() {
        assertEquals(1, attachmentSettingsProblems(defaults.copy(maxSize = 0)).size)
        assertEquals(1, attachmentSettingsProblems(defaults.copy(maxSize = 6L * 1024 * 1024 * 1024)).size)
    }
}
