package io.github.funnyhell.daymark.data.cloud

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The HTTP client against a small fake of the real server (server/internal/api), checked for the same wire rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HttpCloudTransportTest {
    /** What the fake server was asked, and how it answers. */
    private class Exchange(val method: String, val path: String, val headers: Map<String, String>) {
        var code = 200
        var body = ""
        val responseHeaders = mutableMapOf<String, String>()
    }

    private lateinit var socket: ServerSocket
    private val seen = mutableListOf<Triple<String, String, Map<String, String>>>()
    private var handler: (Exchange) -> Unit = {}
    private val base get() = "http://127.0.0.1:${socket.localPort}"
    private val link get() = CloudLink(base, "0".repeat(32), "secret", CloudCrypto.newKey())

    @Before
    fun start() {
        socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: java.io.IOException) { return@thread }
                client.use {
                    val input = it.getInputStream().buffered()
                    fun line(): String {
                        val sb = StringBuilder()
                        while (true) {
                            val c = input.read()
                            if (c < 0 || c == '\n'.code) break
                            if (c != '\r'.code) sb.append(c.toChar())
                        }
                        return sb.toString()
                    }
                    val (method, path) = line().split(" ").let { p -> p[0] to p[1] }
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val h = line()
                        if (h.isEmpty()) break
                        headers[h.substringBefore(':').lowercase()] = h.substringAfter(':').trim()
                    }
                    repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read() }
                    val ex = Exchange(method, path, headers)
                    synchronized(seen) { seen += Triple(method, path, headers) }
                    handler(ex)
                    val body = ex.body.toByteArray()
                    val out = it.getOutputStream()
                    val head = StringBuilder("HTTP/1.1 ${ex.code} X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n")
                    ex.responseHeaders.forEach { (k, v) -> head.append("$k: $v\r\n") }
                    out.write((head.toString() + "\r\n").toByteArray())
                    out.write(body)
                    out.flush()
                }
            }
        }
    }

    @After
    fun stop() = socket.close()

    private fun Exchange.reply(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        this.code = code
        this.body = body
        responseHeaders += headers
    }

    @Test
    fun infoIsParsedAndForeignServersAreRefused() = runTest {
        handler = { it.reply(200, """{"name":"daymark-server","version":"1.0","apiVersion":1,"maxSnapshotBytes":99}""") }
        val info = HttpCloudTransport().info(base)
        assertEquals("1.0", info.version)
        assertEquals(99L, info.maxSnapshotBytes)

        handler = { it.reply(200, """{"name":"nginx"}""") }
        assertEquals(CloudException.Reason.NOT_DAYMARK, assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { HttpCloudTransport().info(base) } }.reason)
    }

    @Test
    fun registrationSendsNoKeyAndMapsRefusals() = runTest {
        handler = { it.reply(201, """{"accountId":"${"a".repeat(32)}","token":"tok"}""") }
        val reg = HttpCloudTransport().register(base)
        assertEquals("tok", reg.token)
        assertFalse(seen.last().third.containsKey("x-registration-key"))

        handler = { it.reply(403, """{"error":"account_limit"}""") }
        assertEquals(CloudException.Reason.SERVER_FULL, assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { HttpCloudTransport().register(base) } }.reason)
    }

    @Test
    fun downloadReadsRevisionAndBody() = runTest {
        val l = link
        handler = { it.reply(200, "blob", mapOf("ETag" to "\"7\"")) }
        val d = HttpCloudTransport().download(l)
        assertEquals(7L, d.revision)
        assertArrayEquals("blob".toByteArray(), d.data)
        assertEquals("Bearer ${l.accountId}.${l.token}", seen.last().third["authorization"])

        handler = { it.reply(204, "", mapOf("ETag" to "\"0\"")) }
        val empty = HttpCloudTransport().download(l)
        assertEquals(0L, empty.revision)
        assertNull(empty.data)
    }

    @Test
    fun downloadAsksIfNoneMatchAndReadsNotModified() = runTest {
        val l = link
        handler = { it.reply(304, "", mapOf("ETag" to "\"7\"")) }
        val d = HttpCloudTransport().download(l, knownRevision = 7)
        assertEquals("\"7\"", seen.last().third["if-none-match"])
        assertTrue(d.notModified)
        assertEquals(7L, d.revision)
        assertNull(d.data)

        handler = { it.reply(200, "blob", mapOf("ETag" to "\"8\"")) }
        HttpCloudTransport().download(l)
        assertFalse(seen.last().third.containsKey("if-none-match"))
    }

    @Test
    fun uploadSendsIfMatchAndSeparatesConflictFromErrors() = runTest {
        val l = link
        handler = { it.reply(200, """{"revision":4}""", mapOf("ETag" to "\"4\"")) }
        assertEquals(UploadResult.Stored(4), HttpCloudTransport().upload(l, 3, byteArrayOf(1, 2, 3)))
        assertEquals("\"3\"", seen.last().third["if-match"])

        handler = { it.reply(412, """{"error":"revision_mismatch"}""", mapOf("ETag" to "\"9\"")) }
        assertEquals(UploadResult.Conflict(9), HttpCloudTransport().upload(l, 3, byteArrayOf(1)))

        for ((code, reason) in mapOf(401 to CloudException.Reason.UNAUTHORIZED, 413 to CloudException.Reason.TOO_LARGE,
            429 to CloudException.Reason.RATE_LIMITED, 500 to CloudException.Reason.SERVER_ERROR)) {
            handler = { it.reply(code, """{"error":"x"}""") }
            assertEquals(reason, assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { HttpCloudTransport().upload(l, 0, byteArrayOf(1)) } }.reason)
        }
    }

    @Test
    fun redirectsAreNotFollowedBecauseTheyCouldCarryTheToken() = runTest {
        handler = { it.reply(302, "", mapOf("Location" to "http://evil.example/")) }
        assertEquals(CloudException.Reason.SERVER_ERROR, assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { HttpCloudTransport().download(link) } }.reason)
        assertEquals(1, seen.size)
    }

    @Test
    fun anUnreachableServerIsANetworkError() = runTest {
        val dead = CloudLink("http://127.0.0.1:1", "0".repeat(32), "t", CloudCrypto.newKey())
        assertEquals(CloudException.Reason.NETWORK, assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { HttpCloudTransport(2_000).download(dead) } }.reason)
    }

    @Test
    fun deletingAnAlreadyDeletedAccountIsFine() = runTest {
        handler = { it.reply(401, """{"error":"unauthorized"}""") }
        HttpCloudTransport().deleteAccount(link)
        handler = { it.reply(204) }
        HttpCloudTransport().deleteAccount(link)
    }
}
