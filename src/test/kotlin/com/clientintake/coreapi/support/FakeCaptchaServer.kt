package com.clientintake.coreapi.support

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stub CAPTCHA `siteverify` endpoint (CI never calls a real provider). The reply depends on the token: [GOOD] passes,
 * [DOWN] gets a 500, [WRONG_SECRET] is refused for a bad secret key, [MALFORMED] gets a body that isn't JSON, and
 * anything else is refused as an invalid token. Records each request's form fields.
 */
class FakeCaptchaServer : AutoCloseable {
    val requests = CopyOnWriteArrayList<Map<String, String>>()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/siteverify") { exchange ->
                exchange.use {
                    val form = parseForm(it.requestBody.readAllBytes().decodeToString())
                    requests += form
                    val (status, body) =
                        when (form["response"]) {
                            GOOD -> 200 to """{"success":true,"hostname":"intake.example"}"""
                            DOWN -> 500 to """{"error":"internal"}"""
                            WRONG_SECRET -> 200 to """{"success":false,"error-codes":["invalid-input-secret"]}"""
                            MALFORMED -> 200 to "<html>maintenance</html>"
                            else -> 200 to """{"success":false,"error-codes":["invalid-input-response"]}"""
                        }
                    val bytes = body.toByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(status, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }

    val verifyUrl: String get() = "http://127.0.0.1:${server.address.port}/siteverify"

    override fun close() = server.stop(0)

    private fun parseForm(body: String): Map<String, String> =
        body
            .split('&')
            .filter { it.isNotEmpty() }
            .associate {
                URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }

    companion object {
        const val GOOD = "good-token"
        const val DOWN = "token-while-down"
        const val WRONG_SECRET = "token-with-wrong-secret"
        const val MALFORMED = "token-malformed-reply"
        const val SECRET = "captcha-secret-key"
    }
}
