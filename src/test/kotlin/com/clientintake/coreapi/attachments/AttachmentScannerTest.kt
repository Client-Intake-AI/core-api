package com.clientintake.coreapi.attachments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.time.Duration
import kotlin.concurrent.thread

class AttachmentScannerTest {
    // File type from the first bytes

    @Test
    fun `PDF, JPEG, and PNG are recognised from their first bytes`() {
        assertEquals("application/pdf", detectFileType("%PDF-1.7\n".toByteArray()))
        assertEquals("image/jpeg", detectFileType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("image/png", detectFileType(PNG_HEADER))
    }

    @Test
    fun `anything else, including a too-short or empty file, is no allowed type`() {
        assertNull(detectFileType("MZ\u0090\u0000 executable".toByteArray()))
        assertNull(detectFileType("<html>".toByteArray()))
        assertNull(detectFileType("%PD".toByteArray()))
        assertNull(detectFileType(PNG_HEADER.copyOf(7)))
        assertNull(detectFileType(ByteArray(0)))
    }

    @Test
    fun `every allowed attachment type has a signature`() {
        val samples = listOf("%PDF-".toByteArray(), byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), PNG_HEADER)
        assertEquals(ALLOWED_ATTACHMENT_TYPES.keys, samples.mapNotNull { detectFileType(it) }.toSet())
    }

    // clamd replies

    @Test
    fun `clamd's OK is clean and FOUND is infected`() {
        assertEquals(ScanVerdict.CLEAN, parseClamdReply("stream: OK"))
        assertEquals(ScanVerdict.INFECTED, parseClamdReply("stream: Win.Test.EICAR_HDB-1 FOUND"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["INSTREAM size limit exceeded. ERROR", "", "stream: something odd"])
    fun `any other clamd reply is a scanner error, never clean`(reply: String) {
        assertEquals("SCANNER_ERROR", assertThrows<ScannerException> { parseClamdReply(reply) }.code)
    }

    // clamd protocol, against a stub server

    @Test
    fun `the file goes to clamd as INSTREAM chunks ending with a zero-length chunk`() {
        val file = ByteArray(150_000) { (it % 251).toByte() }
        ServerSocket(0).use { server ->
            var received = ByteArray(0)
            var command = ""
            val stub =
                thread {
                    server.accept().use { socket ->
                        val input = DataInputStream(socket.getInputStream())
                        command = String(input.readNBytes("zINSTREAM\u0000".length), Charsets.US_ASCII)
                        while (true) {
                            val length = input.readInt()
                            if (length == 0) break
                            received += input.readNBytes(length)
                        }
                        socket.getOutputStream().write("stream: OK\u0000".toByteArray())
                    }
                }
            val verdict = scanner(server.localPort).scan(ByteArrayInputStream(file))
            stub.join()

            assertEquals(ScanVerdict.CLEAN, verdict)
            assertEquals("zINSTREAM\u0000", command)
            assertEquals(file.toList(), received.toList())
        }
    }

    @Test
    fun `no scanner listening is SCANNER_UNAVAILABLE`() {
        val port = ServerSocket(0).use { it.localPort }
        val error = assertThrows<ScannerException> { scanner(port).scan(ByteArrayInputStream("%PDF-".toByteArray())) }
        assertEquals("SCANNER_UNAVAILABLE", error.code)
    }

    @Test
    fun `a scanner that never answers times out as SCANNER_UNAVAILABLE`() {
        ServerSocket(0).use { server ->
            val stub = thread { server.accept().use { Thread.sleep(1_500) } }
            val error = assertThrows<ScannerException> { scanner(server.localPort).scan(ByteArrayInputStream("%PDF-".toByteArray())) }
            assertEquals("SCANNER_UNAVAILABLE", error.code)
            stub.join()
        }
    }

    private fun scanner(port: Int) = ClamdScanner(ClamdSettings("127.0.0.1", port, Duration.ofMillis(500)))

    private companion object {
        val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
