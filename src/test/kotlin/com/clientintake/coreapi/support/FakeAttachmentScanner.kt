package com.clientintake.coreapi.support

import com.clientintake.coreapi.attachments.AttachmentScanner
import com.clientintake.coreapi.attachments.ClamdScanner
import com.clientintake.coreapi.attachments.ScanVerdict
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import java.io.InputStream

/** The standard antivirus test file (EICAR). Harmless, but every scanner reports it as infected. */
const val EICAR_TEST_FILE = "X5O!P%@AP[4\\PZX54(P^)7CC)7}\$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!\$H+H*"

/**
 * Stands in for ClamAV in Micronaut tests: a file containing [EICAR_TEST_FILE] is infected, anything else is clean.
 * `ClamavIntegrationTest` covers the real scanner.
 */
@Singleton
@Requires(env = ["test"])
@Replaces(ClamdScanner::class)
class FakeAttachmentScanner : AttachmentScanner {
    override fun scan(content: InputStream): ScanVerdict {
        val text = content.readAllBytes().toString(Charsets.ISO_8859_1)
        return if (text.contains(EICAR_TEST_FILE)) ScanVerdict.INFECTED else ScanVerdict.CLEAN
    }
}
