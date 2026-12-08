package com.clientintake.coreapi.support

import com.sun.net.httpserver.HttpServer
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A mocked OpenAI-compatible server (CI never calls a live LLM). Queue responses with [respond] or [complete]; each
 * request takes the next one. Records every request's path, Authorization header, and JSON body.
 */
class FakeLlmServer : AutoCloseable {
    class Recorded(
        val path: String,
        val authorization: String?,
        val body: JsonNode,
    )

    private class Canned(
        val status: Int,
        val body: String,
        val delayMs: Long,
    )

    private val json = JsonMapper.createDefault()
    private val queue = ConcurrentLinkedQueue<Canned>()
    val requests = CopyOnWriteArrayList<Recorded>()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val body = json.readValue(it.requestBody.readAllBytes(), JsonNode::class.java)!!
                    requests += Recorded(it.requestURI.path, it.requestHeaders.getFirst("Authorization"), body)
                    val canned = queue.poll() ?: Canned(500, """{"error":{"message":"no canned response"}}""", 0)
                    if (canned.delayMs > 0) Thread.sleep(canned.delayMs)
                    val bytes = canned.body.toByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(canned.status, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun respond(
        status: Int,
        body: String,
        delayMs: Long = 0,
    ) = apply { queue += Canned(status, body, delayMs) }

    /** A 200 Chat Completions response whose message content is [content]. */
    fun complete(
        content: String,
        model: String = "served-model",
        provider: String? = "FakeProvider",
        finishReason: String = "stop",
    ) = respond(200, completionBody(content, model, provider, finishReason))

    fun completionBody(
        content: String,
        model: String = "served-model",
        provider: String? = "FakeProvider",
        finishReason: String = "stop",
    ): String =
        json.writeValueAsString(
            buildMap {
                put("id", "gen-123")
                put("object", "chat.completion")
                put("model", model)
                provider?.let { put("provider", it) }
                put(
                    "choices",
                    listOf(
                        mapOf(
                            "index" to 0,
                            "message" to mapOf("role" to "assistant", "content" to content),
                            "finish_reason" to finishReason,
                        ),
                    ),
                )
                put("usage", mapOf("prompt_tokens" to 1200, "completion_tokens" to 800, "total_tokens" to 2000, "cost" to 0.0042))
            },
        )

    override fun close() = server.stop(0)
}
