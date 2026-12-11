package org.laa.classify

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

enum class Topic(val wire: String) {
    BILLING("billing"),
    ACCOUNT_ACCESS("account_access"),
    TECHNICAL_ISSUE("technical_issue"),
    NEEDS_REVIEW("needs_review");

    companion object {
        fun fromWire(value: String?): Topic? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Failure talking to the model. [httpStatus] is what the API should return.
 * Messages must never contain ticket text.
 */
class ModelException(val httpStatus: Int, message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Classifies ticket text with a local Ollama model. Refuses non-loopback endpoints so text stays on this machine.
 * Configured by the ollama.* properties in application.properties (overridable with OLLAMA_* env vars).
 */
@Component
class OllamaClient(
    @Value("\${ollama.url}") baseUrl: String,
    @param:Value("\${ollama.model}") private val model: String,
    @Value("\${ollama.timeout-seconds}") timeoutSeconds: Long,
) {
    val systemPrompt: String = loadPrompt()
    private val timeout: Duration = Duration.ofSeconds(timeoutSeconds)
    private val chatUri: URI = URI.create(baseUrl.trimEnd('/') + "/api/chat")
    private val mapper = JsonMapper.builder().build()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .proxy(HttpClient.Builder.NO_PROXY)
        .build()

    init {
        val host = chatUri.host ?: throw IllegalArgumentException("OLLAMA_URL has no host")
        require(InetAddress.getAllByName(host).all { it.isLoopbackAddress }) {
            "OLLAMA_URL must point to a loopback address so ticket text stays local"
        }
    }

    fun classify(text: String): Topic {
        val request = HttpRequest.newBuilder(chatUri)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(requestBody(text))))
            .build()

        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: HttpTimeoutException) {
            throw ModelException(504, "Model timed out")
        } catch (e: ConnectException) {
            throw ModelException(503, "Model service unavailable")
        } catch (e: IOException) {
            throw ModelException(502, "Model request failed")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ModelException(503, "Model request interrupted")
        }

        if (response.statusCode() != 200) {
            throw ModelException(502, "Model returned HTTP ${response.statusCode()}")
        }
        val content = try {
            mapper.readTree(response.body()).path("message").path("content").asString("")
        } catch (e: JacksonException) {
            throw ModelException(502, "Model response was not valid JSON")
        }
        val topic = try {
            mapper.readTree(content).path("topic").takeIf { it.isString }?.asString()
        } catch (e: JacksonException) {
            throw ModelException(502, "Model output was not valid JSON")
        }
        return Topic.fromWire(topic) ?: throw ModelException(502, "Model returned an unknown topic")
    }

    private fun requestBody(text: String): JsonNode = mapper.createObjectNode().apply {
        put("model", model)
        put("stream", false)
        set("format", FORMAT_SCHEMA)
        putObject("options").put("temperature", 0)
        putArray("messages").apply {
            addObject().put("role", "system").put("content", systemPrompt)
            addObject().put("role", "user").put("content", "<ticket>\n$text\n</ticket>")
        }
    }

    companion object {
        const val PROMPT_RESOURCE = "/classify-prompt.txt"

        private val FORMAT_SCHEMA: JsonNode = JsonMapper.builder().build().readTree(
            """{"type":"object","properties":{"topic":{"type":"string","enum":[${
                Topic.entries.joinToString(",") { "\"${it.wire}\"" }
            }]}},"required":["topic"]}"""
        )

        fun loadPrompt(): String =
            OllamaClient::class.java.getResourceAsStream(PROMPT_RESOURCE)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalStateException("Missing prompt resource $PROMPT_RESOURCE")
    }
}
