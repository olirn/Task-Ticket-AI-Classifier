package org.laa.classify

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.stereotype.Component
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.filter.OncePerRequestFilter

/**
 * POST /api/classify  {"text":"..."}  ->  {"topic":"billing|account_access|technical_issue|needs_review"}
 *
 * Ticket text is only held in memory for the request and passed to the local model;
 * it is never stored, logged, or echoed back in error messages.
 */
@RestController
class ClassifyController(private val client: OllamaClient) {

    // `text` is Any? so a non-string value (e.g. 42) is rejected instead of being coerced to "42".
    data class ClassifyRequest(val text: Any? = null)

    @PostMapping(
        "/api/classify",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    fun classify(@RequestBody request: ClassifyRequest): ResponseEntity<Map<String, String>> {
        val text = request.text as? String
        if (text.isNullOrBlank()) {
            return error(HttpStatus.BAD_REQUEST, "Field \"text\" must be a non-empty string")
        }
        return json(HttpStatus.OK, mapOf("topic" to client.classify(text).wire))
    }

    companion object {
        const val MAX_BODY_BYTES = 16 * 1024

        fun error(status: HttpStatus, message: String) = json(status, mapOf("error" to message))

        private fun json(status: HttpStatus, body: Map<String, String>) =
            ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
    }
}

/**
 * Maps failures to {"error":"..."} responses. Handling them here also keeps Spring's default resolver
 * from logging parser messages, which can contain fragments of the request body.
 */
@RestControllerAdvice
class ClassifyErrorHandler {
    @ExceptionHandler
    fun model(e: ModelException) =
        ClassifyController.error(HttpStatus.valueOf(e.httpStatus), e.message ?: "Model error")

    @ExceptionHandler
    fun unreadable(e: HttpMessageNotReadableException) =
        ClassifyController.error(HttpStatus.BAD_REQUEST, "Body must be JSON")

    @ExceptionHandler
    fun mediaType(e: HttpMediaTypeNotSupportedException) =
        ClassifyController.error(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type must be application/json")

    @ExceptionHandler
    fun method(e: HttpRequestMethodNotSupportedException) =
        ClassifyController.error(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed")
}

/** Rejects oversized or unsized bodies before Jackson reads them into memory. */
@Component
class BodySizeLimitFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.method == "POST") {
            val length = request.contentLengthLong
            val rejection = when {
                length > ClassifyController.MAX_BODY_BYTES -> HttpStatus.CONTENT_TOO_LARGE to "Request body too large"
                length < 0 -> HttpStatus.LENGTH_REQUIRED to "Content-Length is required"
                else -> null
            }
            if (rejection != null) {
                response.status = rejection.first.value()
                response.contentType = MediaType.APPLICATION_JSON_VALUE
                response.setHeader("Cache-Control", "no-store")
                response.writer.write("""{"error":"${rejection.second}"}""")
                return
            }
        }
        chain.doFilter(request, response)
    }
}
