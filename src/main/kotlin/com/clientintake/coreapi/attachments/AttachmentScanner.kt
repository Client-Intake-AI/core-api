package com.clientintake.coreapi.attachments

import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration

/** What a malware scan found. */
enum class ScanVerdict { CLEAN, INFECTED }

/**
 * The scanner couldn't give a verdict. [code] (UPPER_SNAKE_CASE) is safe to log and is used as the job's error code:
 * `SCANNER_UNAVAILABLE` (no connection, timeout) or `SCANNER_ERROR` (the scanner reported an error).
 */
class ScannerException(
    val code: String,
    cause: Throwable? = null,
) : RuntimeException(code, cause)

/** Scans an attachment's bytes for malware (PRI-27, LLD §10). Throws [ScannerException] when it can't decide. */
interface AttachmentScanner {
    fun scan(content: InputStream): ScanVerdict
}

/** Where clamd listens (`CLAMD_*`, worker only). Its `StreamMaxLength` must be at least `ATTACHMENTS_MAX_SIZE`. */
data class ClamdSettings(
    val host: String,
    val port: Int,
    /** Connect and read timeout. A large file can take a while to scan. */
    val timeout: Duration,
)

@Factory
class ClamdSettingsFactory {
    @Singleton
    fun clamdSettings(
        @Value("\${scanner.clamd.host}") host: String,
        @Value("\${scanner.clamd.port}") port: Int,
        @Value("\${scanner.clamd.timeout}") timeout: Duration,
    ) = ClamdSettings(host.trim(), port, timeout)
}

/**
 * ClamAV's daemon over TCP, using its `INSTREAM` command: the file goes in length-prefixed chunks, then clamd answers
 * `stream: OK` or `stream: <signature> FOUND`. One connection per scan. The signature name is not kept.
 */
@Singleton
class ClamdScanner(
    private val settings: ClamdSettings,
) : AttachmentScanner {
    override fun scan(content: InputStream): ScanVerdict {
        val reply =
            try {
                Socket().use { socket ->
                    val timeout = settings.timeout.toMillis().toInt()
                    socket.connect(InetSocketAddress(settings.host, settings.port), timeout)
                    socket.soTimeout = timeout
                    val out = DataOutputStream(socket.getOutputStream().buffered())
                    out.write("zINSTREAM\u0000".toByteArray(Charsets.US_ASCII))
                    val buffer = ByteArray(CHUNK_SIZE)
                    while (true) {
                        val read = content.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        out.writeInt(read)
                        out.write(buffer, 0, read)
                    }
                    out.writeInt(0)
                    out.flush()
                    readReply(socket.getInputStream())
                }
            } catch (e: IOException) {
                // Connection refused, timeout, or clamd closed the connection (e.g. over its size limit).
                throw ScannerException("SCANNER_UNAVAILABLE", e)
            }
        return parseClamdReply(reply)
    }

    /** Reads up to clamd's NUL terminator (the `z` prefix asked for it) or the end of the stream. */
    private fun readReply(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < MAX_REPLY) {
            val b = input.read()
            if (b <= 0) break
            bytes.write(b)
        }
        return bytes.toString(Charsets.US_ASCII).trim()
    }

    private companion object {
        const val CHUNK_SIZE = 64 * 1024
        const val MAX_REPLY = 1024
    }
}

/** Reads clamd's answer to `INSTREAM`. Anything but `OK` or `FOUND` (e.g. `... ERROR`) is a [ScannerException]. */
internal fun parseClamdReply(reply: String): ScanVerdict =
    when {
        reply == "stream: OK" -> ScanVerdict.CLEAN
        reply.startsWith("stream: ") && reply.endsWith(" FOUND") -> ScanVerdict.INFECTED
        else -> throw ScannerException("SCANNER_ERROR")
    }

/** The longest file signature [detectFileType] reads. */
const val FILE_SIGNATURE_LENGTH = 8

/**
 * The allowed type (a key of [ALLOWED_ATTACHMENT_TYPES]) that the file's first bytes show, or null for none of them.
 * The declared type comes from the browser; this is what the file really is.
 */
fun detectFileType(header: ByteArray): String? =
    FILE_SIGNATURES.entries
        .firstOrNull { (_, signature) ->
            header.size >= signature.size &&
                signature.indices.all { header[it] == signature[it] }
        }?.key

private val FILE_SIGNATURES: Map<String, ByteArray> =
    mapOf(
        "application/pdf" to "%PDF-".toByteArray(Charsets.US_ASCII),
        "image/jpeg" to bytes(0xFF, 0xD8, 0xFF),
        "image/png" to bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
    )

private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
