package com.clientintake.coreapi.logging

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

@MicronautTest
class RequestLogTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attach() {
        appender.start()
        root.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        root.detachAppender(appender)
    }

    private fun requestLines() = appender.list.filter { it.loggerName == "http.request" }

    private fun ILoggingEvent.kv() = keyValuePairs.orEmpty().associate { it.key to it.value }

    /** Everything a log event would write: message, key-values, MDC, and any exception. */
    private fun ILoggingEvent.allText() = "$formattedMessage ${keyValuePairs.orEmpty()} $mdcPropertyMap ${throwableProxy?.message}"

    @Test
    fun `request log has method, path, status, latency, and request id`() {
        val response = client.send(HttpRequest.GET<Any>("/health"))

        val line = requestLines().single().kv()
        assertEquals("GET", line["method"])
        assertEquals("/health", line["path"])
        assertEquals(200, line["status"])
        assertTrue((line["latencyMs"] as Long) >= 0)
        assertEquals(response.headers["X-Request-Id"], line["requestId"])
    }

    @Test
    fun `a safe incoming request id is reused and an unsafe one is replaced`() {
        client.send(HttpRequest.GET<Any>("/health").header("X-Request-Id", "abc-123"))
        client.send(HttpRequest.GET<Any>("/health").header("X-Request-Id", "bad id; forged=log"))

        val ids = requestLines().map { it.kv()["requestId"] }
        assertEquals("abc-123", ids[0])
        assertNotEquals("bad id; forged=log", ids[1])
    }

    @Test
    fun `no client data from the body, query, or exceptions reaches the logs`() {
        val body = """{"clientName": "Jane Client", "contactEmail": "jane@example.com"}"""
        client.send(HttpRequest.POST("/test/echo?name=Jane", body).contentType(MediaType.APPLICATION_JSON_TYPE))
        client.send(HttpRequest.POST("/test/echo", """{"clientName": "Jane Client", """).contentType(MediaType.APPLICATION_JSON_TYPE))
        client.send(HttpRequest.GET<Any>("/test/boom"))

        assertEquals(listOf("/test/echo", "/test/echo", "/test/boom"), requestLines().map { it.kv()["path"] })
        appender.list.forEach { event ->
            assertFalse(event.allText().contains("Jane"), "Client data in log: ${event.allText()}")
            assertFalse(event.allText().contains("jane@example.com"), "Client data in log: ${event.allText()}")
        }
    }
}
