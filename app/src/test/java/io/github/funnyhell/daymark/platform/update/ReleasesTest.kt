package io.github.funnyhell.daymark.platform.update

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Parsing of GitHub's release answer and the checked download (org.json needs Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReleasesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var socket: ServerSocket
    private var body: ByteArray = ByteArray(0)
    private val base get() = "http://127.0.0.1:${socket.localPort}"

    @Before
    fun start() {
        socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: java.io.IOException) { return@thread }
                client.use {
                    val input = it.getInputStream().bufferedReader()
                    while (input.readLine()?.isNotEmpty() == true) Unit // request line and headers
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(body)
                    out.flush()
                }
            }
        }
    }

    @After
    fun stop() = socket.close()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val latest = """
        {"tag_name":"v0.2.7","body":"- fix","assets":[
          {"name":"daymark-0.2.7.apk","size":1234,"browser_download_url":"https://github.com/o/r/releases/download/v0.2.7/daymark-0.2.7.apk"},
          {"name":"daymark-0.2.7.apk.sha256","size":90,"browser_download_url":"https://github.com/o/r/releases/download/v0.2.7/daymark-0.2.7.apk.sha256"},
          {"name":"daymark-server-0.2.7.tar.gz","size":4000,"browser_download_url":"https://x/kit"}]}
    """.trimIndent()

    @Test
    fun latestReleaseIsParsed() {
        val r = ReleaseParser.parse(latest)!!
        assertEquals("0.2.7", r.versionName)
        assertEquals(7, r.versionCode)
        assertTrue(r.apkUrl.endsWith("daymark-0.2.7.apk"))
        assertTrue(r.sha256Url.endsWith(".apk.sha256"))
        assertEquals(1234L, r.apkSize)
    }

    @Test
    fun releasesWithoutApkOrChecksumOrNumberAreIgnored() {
        assertNull(ReleaseParser.parse("""{"tag_name":"v0.2.7","assets":[]}"""))
        assertNull(ReleaseParser.parse("""{"tag_name":"v0.2.7","assets":[{"name":"a.apk","browser_download_url":"u"}]}"""))
        assertNull(ReleaseParser.parse("""{"tag_name":"nightly","assets":[{"name":"a.apk","browser_download_url":"u"},{"name":"a.apk.sha256","browser_download_url":"s"}]}"""))
        assertNull(ReleaseParser.parse("not json"))
    }

    @Test
    fun versionCodeIsTheRunNumberAtTheEndOfTheTag() {
        assertEquals(37, ReleaseParser.versionCode("v0.2.37"))
        assertEquals(40, ReleaseParser.versionCode("v0.3.40")) // a new series keeps counting runs
        assertNull(ReleaseParser.versionCode("latest"))
    }

    @Test
    fun checksumLineIsRead() {
        val hex = "ab".repeat(32)
        assertEquals(hex, ReleaseParser.parseSha256("$hex  daymark-0.2.7.apk\n"))
        assertEquals(hex, ReleaseParser.parseSha256(hex.uppercase()))
        assertNull(ReleaseParser.parseSha256("nothing here"))
    }

    @Test
    fun downloadKeepsTheFileOnlyWhenTheChecksumMatches() {
        body = ByteArray(200_000) { (it % 251).toByte() }
        val target = File(tmp.root, "updates/daymark-7.apk")
        val progress = mutableListOf<Float>()
        ReleaseClient().download("$base/apk", sha(body), target) { progress += it }
        assertArrayEquals(body, target.readBytes())
        assertEquals(1f, progress.last())

        val bad = File(tmp.root, "updates/daymark-8.apk")
        val e = assertThrows(UpdateException::class.java) { ReleaseClient().download("$base/apk", "00".repeat(32), bad) {} }
        assertEquals(UpdateException.Reason.CHECKSUM, e.reason)
        assertFalse(bad.exists())
        assertFalse(File(bad.path + ".part").exists())
    }

    @Test
    fun checksumFileIsFetchedNextToTheApk() {
        val hex = "cd".repeat(32)
        body = "$hex  daymark.apk\n".toByteArray()
        val release = AppRelease("0.2.7", 7, "$base/apk", 1, "$base/sha", "")
        assertEquals(hex, ReleaseClient().sha256(release))
    }
}
