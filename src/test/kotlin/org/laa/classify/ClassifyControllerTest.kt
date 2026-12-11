package org.laa.classify

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassifyControllerTest(@Value("\${local.server.port}") port: Int) {

    private val url = URI.create("http://127.0.0.1:$port/api/classify")
    private val http = HttpClient.newHttpClient()

    companion object {
        @Volatile private var stubStatus = 200
        @Volatile private var stubBody = ""
        private val receivedBodies = CopyOnWriteArrayList<String>()

        private val ollama: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/chat") { ex ->
                receivedBodies += ex.requestBody.readBytes().toString(Charsets.UTF_8)
                val bytes = stubBody.toByteArray()
                ex.sendResponseHeaders(stubStatus, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun ollamaProperties(registry: DynamicPropertyRegistry) {
            registry.add("ollama.url") { "http://127.0.0.1:${ollama.address.port}" }
            registry.add("ollama.model") { "test" }
        }

        @JvmStatic
        @AfterAll
        fun stopOllama() = ollama.stop(0)
    }

    @BeforeEach
    fun reset() = receivedBodies.clear()

    private fun stub(status: Int, body: String) {
        stubStatus = status
        stubBody = body
    }

    private fun chatReply(content: String) =
        """{"message":{"role":"assistant","content":${JsonMapper.builder().build().writeValueAsString(content)}}}"""

    private fun post(body: String, contentType: String = "application/json"): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(url).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `returns topic from model`() {
        stub(200, chatReply("""{"topic":"billing"}"""))
        val resp = post("""{"text":"I was billed twice"}""")
        assertEquals(200, resp.statusCode())
        assertEquals("""{"topic":"billing"}""", resp.body())
        assertEquals("no-store", resp.headers().firstValue("Cache-Control").orElse(null))
        val sent = receivedBodies.single()
        assertTrue(sent.contains("I was billed twice"))
        assertTrue(sent.contains("\"temperature\":0"))
        assertTrue(sent.contains("needs_review"))
    }

    @Test
    fun `needs_review is a normal answer`() {
        stub(200, chatReply("""{"topic":"needs_review"}"""))
        val resp = post("""{"text":"hello"}""")
        assertEquals(200, resp.statusCode())
        assertEquals("""{"topic":"needs_review"}""", resp.body())
    }

    @Test
    fun `unknown label from model is 502 and does not echo ticket text`() {
        stub(200, chatReply("""{"topic":"shipping"}"""))
        val resp = post("""{"text":"secret ticket text"}""")
        assertEquals(502, resp.statusCode())
        assertFalse(resp.body().contains("secret"))
    }

    @Test
    fun `non-JSON model output is 502`() {
        stub(200, chatReply("billing"))
        assertEquals(502, post("""{"text":"x"}""").statusCode())
    }

    @Test
    fun `model HTTP error is 502`() {
        stub(404, """{"error":"model not found"}""")
        assertEquals(502, post("""{"text":"x"}""").statusCode())
    }

    @Test
    fun `bad requests are 4xx without calling the model`() {
        stub(200, chatReply("""{"topic":"billing"}"""))
        assertEquals(400, post("""{"text":"   "}""").statusCode())
        assertEquals(400, post("""{"txt":"hi"}""").statusCode())
        assertEquals(400, post("""{"text":42}""").statusCode())
        val notJson = post("not json at all, secret")
        assertEquals(400, notJson.statusCode())
        assertFalse(notJson.body().contains("secret"))
        assertEquals(415, post("""{"text":"hi"}""", "text/plain").statusCode())
        assertEquals(413, post("""{"text":"${"a".repeat(ClassifyController.MAX_BODY_BYTES)}"}""").statusCode())
        assertEquals(405, http.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
        assertTrue(receivedBodies.isEmpty())
    }

    @Test
    fun `unreachable model is 503`() {
        val port = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
        val client = OllamaClient("http://127.0.0.1:$port", "test", 5)
        assertEquals(503, assertFailsWith<ModelException> { client.classify("x") }.httpStatus)
    }

    @Test
    fun `refuses non-loopback model endpoint`() {
        assertFailsWith<IllegalArgumentException> { OllamaClient("http://8.8.8.8:11434", "test", 5) }
    }
}
