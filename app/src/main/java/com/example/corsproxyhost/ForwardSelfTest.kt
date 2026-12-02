package com.example.corsproxyhost

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Self test for the forward proxy. It talks to the proxy with plain sockets so that the
 * Proxy-Authorization header is sent exactly as written here (no library retry logic).
 */
object ForwardSelfTest {
    private const val HOST = "ifconfig.me"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 15_000

    class Result(val request: String, val withoutCredentials: String)

    suspend fun run(port: Int, user: String, pass: String): Result = withContext(Dispatchers.IO) {
        val request = try {
            httpsThroughProxy(port, user, pass)
        } catch (e: Exception) {
            "Failed: ${e.javaClass.simpleName}: ${e.message}"
        }
        val withoutCredentials = try {
            checkUnauthenticated(port)
        } catch (e: Exception) {
            "Failed: ${e.javaClass.simpleName}: ${e.message}"
        }
        Result(request, withoutCredentials)
    }

    private fun httpsThroughProxy(port: Int, user: String, pass: String): String {
        return Socket().use { raw ->
            raw.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            raw.soTimeout = READ_TIMEOUT_MS
            val auth = Base64.encodeToString("$user:$pass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val out = raw.getOutputStream()
            out.write(
                ("CONNECT $HOST:443 HTTP/1.1\r\nHost: $HOST:443\r\n" +
                    "Proxy-Authorization: Basic $auth\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            out.flush()

            val head = readHeaders(raw.getInputStream())
            val code = statusCode(head)
            if (code != 200) return "CONNECT failed: ${firstLine(head).ifEmpty { "no response" }}"

            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(raw, HOST, 443, true) as SSLSocket).use { tls ->
                tls.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(HOST, tls.session)) {
                    return "TLS certificate does not match $HOST"
                }
                val tlsOut = tls.outputStream
                tlsOut.write(
                    ("GET /ip HTTP/1.0\r\nHost: $HOST\r\nUser-Agent: curl/8.0\r\n" +
                        "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                tlsOut.flush()

                val buffer = ByteArrayOutputStream()
                try {
                    val chunk = ByteArray(4096)
                    val input = tls.inputStream
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        buffer.write(chunk, 0, n)
                    }
                } catch (e: IOException) {
                    if (buffer.size() == 0) throw e
                }
                describe(buffer.toString("UTF-8"))
            }
        }
    }

    private fun checkUnauthenticated(port: Int): String {
        return Socket().use { raw ->
            raw.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            raw.soTimeout = READ_TIMEOUT_MS
            val out = raw.getOutputStream()
            out.write("CONNECT $HOST:443 HTTP/1.1\r\nHost: $HOST:443\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val head = readHeaders(raw.getInputStream())
            val code = statusCode(head)
            if (code == 407) {
                "HTTP 407 without credentials (as expected)"
            } else {
                "Expected HTTP 407 but got: ${firstLine(head).ifEmpty { "no response" }}"
            }
        }
    }

    /** Reads byte by byte so nothing after the header block is consumed. */
    private fun readHeaders(input: InputStream): String {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n") && sb.length < 16_384) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun firstLine(head: String): String = head.lineSequence().firstOrNull()?.trim().orEmpty()

    private fun statusCode(head: String): Int? = firstLine(head).split(' ').getOrNull(1)?.toIntOrNull()

    private fun describe(response: String): String {
        val split = response.indexOf("\r\n\r\n")
        val head = if (split >= 0) response.substring(0, split) else response
        var body = if (split >= 0) response.substring(split + 4) else ""
        if (head.contains("transfer-encoding: chunked", ignoreCase = true)) body = decodeChunked(body)
        return "${firstLine(head)}: ${body.trim().take(300)}"
    }

    private fun decodeChunked(body: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < body.length) {
            val eol = body.indexOf("\r\n", i)
            if (eol < 0) break
            val size = body.substring(i, eol).substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) break
            val start = eol + 2
            val end = minOf(start + size, body.length)
            sb.append(body, start, end)
            i = end + 2
        }
        return sb.toString()
    }
}
