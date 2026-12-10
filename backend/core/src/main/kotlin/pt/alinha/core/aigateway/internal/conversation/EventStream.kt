package pt.alinha.core.aigateway.internal.conversation

import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintWriter
import java.lang.reflect.Proxy

/**
 * Writes Server-Sent Events to the response of the request thread and flushes after each one. A client that went away
 * (the write fails) only stops the writing: the work that was started still finishes and stays stored.
 */
internal class EventStream(private val response: HttpServletResponse, private val json: JsonMapper) {
    private var open = true

    fun send(event: String, data: Any) {
        if (!open) return
        try {
            // JSON on a single line: a newline would end the `data` field.
            val body = "event: $event\ndata: ${json.writeValueAsString(data)}\n\n"
            response.outputStream.write(body.toByteArray(Charsets.UTF_8))
            response.flushBuffer()
        } catch (gone: IOException) {
            open = false
        }
    }
}

/**
 * A response that lives in memory, only to read what an exception handler writes (its status and problem JSON). Not a
 * wrapper of the real response: that one already carries `text/event-stream`, which a problem cannot be written as.
 */
internal class CapturedResponse {
    private val buffer = ByteArrayOutputStream()
    private val headers = LinkedHashMap<String, MutableList<String>>()
    private var encoding = "ISO-8859-1"
    var status: Int = 200
        private set

    fun bytes(): ByteArray = buffer.toByteArray()

    val response: HttpServletResponse = Proxy.newProxyInstance(
        HttpServletResponse::class.java.classLoader, arrayOf(HttpServletResponse::class.java),
    ) { _, method, args ->
        val a = args ?: emptyArray()
        when (method.name) {
            "setStatus", "sendError" -> { status = a[0] as Int; null }
            "getStatus" -> status
            "setContentType" -> { headers["content-type"] = mutableListOf(a[0] as String); null }
            "getContentType" -> headers["content-type"]?.first()
            "setCharacterEncoding" -> { encoding = a[0] as String; null }
            "getCharacterEncoding" -> encoding
            "setHeader" -> { headers[(a[0] as String).lowercase()] = mutableListOf(a[1].toString()); null }
            "addHeader" -> { headers.getOrPut((a[0] as String).lowercase()) { mutableListOf() } += a[1].toString(); null }
            "getHeader" -> headers[(a[0] as String).lowercase()]?.first()
            "getHeaders" -> headers[(a[0] as String).lowercase()].orEmpty()
            "getHeaderNames" -> headers.keys
            "containsHeader" -> headers.containsKey((a[0] as String).lowercase())
            "getOutputStream" -> object : ServletOutputStream() {
                override fun write(b: Int) = buffer.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = buffer.write(b, off, len)
                override fun isReady() = true
                override fun setWriteListener(listener: WriteListener?) = Unit
            }
            "getWriter" -> PrintWriter(buffer.writer(Charsets.UTF_8), true)
            "isCommitted" -> false
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        }
    } as HttpServletResponse
}

/** The request as the exception handlers see it: the client accepts JSON problems, whatever the stream's `Accept` says. */
internal class ProblemRequest(request: HttpServletRequest) : HttpServletRequestWrapper(request) {
    override fun getHeader(name: String?): String? =
        if (name.equals("Accept", ignoreCase = true)) ACCEPT else super.getHeader(name)

    override fun getHeaders(name: String?): java.util.Enumeration<String> =
        if (name.equals("Accept", ignoreCase = true)) java.util.Collections.enumeration(listOf(ACCEPT)) else super.getHeaders(name)

    private companion object {
        const val ACCEPT = "application/problem+json, application/json"
    }
}
