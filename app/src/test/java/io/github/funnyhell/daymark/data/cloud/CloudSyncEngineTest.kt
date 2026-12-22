package io.github.funnyhell.daymark.data.cloud

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The server as the engine sees it, with the same compare-and-swap rule as the real one. */
private class FakeServer : CloudTransport {
    var data: ByteArray? = null
    var revision = 0L
    var uploads = 0
    var bodiesSent = 0

    /** Called after a download, to simulate another device uploading in between. */
    var beforeUpload: (() -> Unit)? = null

    override suspend fun info(server: String) = ServerInfo("test", 1, 1_000_000)
    override suspend fun register(server: String) = Registration("0".repeat(32), "t")
    override suspend fun download(link: CloudLink, knownRevision: Long?): Download {
        if (knownRevision == revision) return Download(revision, null, notModified = true)
        if (data != null) bodiesSent++
        return Download(revision, data)
    }
    override suspend fun upload(link: CloudLink, ifRevision: Long, data: ByteArray): UploadResult {
        beforeUpload?.also { beforeUpload = null }?.invoke()
        if (ifRevision != revision) return UploadResult.Conflict(revision)
        this.data = data
        revision++
        uploads++
        return UploadResult.Stored(revision)
    }

    override suspend fun deleteAccount(link: CloudLink) = Unit
}

/** A device whose "data" is a set of lines; merging is the union, like the real merger is order-independent. */
private class FakeDevice(vararg start: String) : CloudLocal {
    val items = start.toMutableSet()
    override suspend fun payload() = items.sorted().joinToString("\n").toByteArray()
    override suspend fun fingerprint() = items.sorted().joinToString(",")
    override suspend fun applyRemote(bytes: ByteArray): Int {
        val remote = String(bytes).split("\n").filter { it.isNotEmpty() }
        val added = remote.count { items.add(it) }
        return added
    }
}

class CloudSyncEngineTest {
    private val key = CloudCrypto.newKey()
    private val link = CloudLink("https://x.example", "0".repeat(32), "t", key)

    @Test
    fun firstSyncUploadsLocalData() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a", "b")
        val result = CloudSyncEngine(server, phone).sync(link)
        assertEquals(0, result.changes)
        assertEquals(1L, result.revision)
        assertEquals("a\nb", String(CloudCrypto.open(key, server.data!!)))
    }

    @Test
    fun serverNeverHoldsPlainData() = runTest {
        val server = FakeServer()
        CloudSyncEngine(server, FakeDevice("medication: aspirin")).sync(link)
        assertFalse(String(server.data!!, Charsets.ISO_8859_1).contains("aspirin"))
    }

    @Test
    fun twoDevicesEndWithTheSameData() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a", "b")
        val tablet = FakeDevice("c")
        CloudSyncEngine(server, phone).sync(link)
        val tabletResult = CloudSyncEngine(server, tablet).sync(link)
        assertEquals(2, tabletResult.changes)
        val phoneResult = CloudSyncEngine(server, phone).sync(link)
        assertEquals(1, phoneResult.changes)
        assertEquals(setOf("a", "b", "c"), phone.items)
        assertEquals(phone.items, tablet.items)
    }

    @Test
    fun anUploadFromAnotherDeviceInBetweenIsMergedNotOverwritten() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a")
        val tablet = FakeDevice("t")
        CloudSyncEngine(server, phone).sync(link)
        // While the phone is syncing, the tablet uploads first.
        server.beforeUpload = { kotlinx.coroutines.runBlocking { CloudSyncEngine(server, tablet).sync(link) } }
        phone.items += "p"
        val result = CloudSyncEngine(server, phone).sync(link)
        assertTrue(result.changes >= 1) // the tablet's data arrived on the second round
        val final = String(CloudCrypto.open(key, server.data!!)).split("\n").toSet()
        assertEquals(setOf("a", "p", "t"), final)
    }

    @Test
    fun aWrongKeyIsReportedAndNothingIsOverwritten() = runTest {
        val server = FakeServer()
        CloudSyncEngine(server, FakeDevice("a")).sync(link)
        val before = server.data!!.copyOf()
        val other = CloudLink("https://x.example", "0".repeat(32), "t", CloudCrypto.newKey())
        val e = assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { CloudSyncEngine(server, FakeDevice("z")).sync(other) } }
        assertEquals(CloudException.Reason.WRONG_KEY, e.reason)
        assertArrayEquals(before, server.data)
    }

    @Test
    fun givesUpWhenTheDataKeepsChanging() = runTest {
        val server = object : CloudTransport by FakeServer() {
            override suspend fun upload(link: CloudLink, ifRevision: Long, data: ByteArray) = UploadResult.Conflict(ifRevision + 1)
        }
        val e = assertThrows(CloudException::class.java) { kotlinx.coroutines.runBlocking { CloudSyncEngine(server, FakeDevice("a")).sync(link) } }
        assertEquals(CloudException.Reason.CONFLICT, e.reason)
    }

    @Test
    fun cryptoRejectsTamperingAndWrongKeys() {
        val sealed = CloudCrypto.seal(key, "hello".toByteArray())
        assertEquals("hello", String(CloudCrypto.open(key, sealed)))
        assertThrows(java.security.GeneralSecurityException::class.java) { CloudCrypto.open(CloudCrypto.newKey(), sealed) }
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows(java.security.GeneralSecurityException::class.java) { CloudCrypto.open(key, tampered) }
        assertThrows(java.security.GeneralSecurityException::class.java) { CloudCrypto.open(key, byteArrayOf(9, 1, 2)) }
    }

    @Test
    fun sealingTwiceGivesDifferentBytes() {
        assertFalse(CloudCrypto.seal(key, "same".toByteArray()).contentEquals(CloudCrypto.seal(key, "same".toByteArray())))
    }

    @Test
    fun idleSyncSendsNothing() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a")
        val engine = CloudSyncEngine(server, phone)
        val first = engine.sync(link)
        val again = engine.sync(link, CloudSyncMark(first.revision, first.fingerprint))
        assertFalse(again.uploaded)
        assertEquals(1, server.uploads)
        assertEquals(0, server.bodiesSent)
        assertEquals(first.revision, again.revision)
    }

    @Test
    fun localChangeOnlyIsUploadedWithoutDownloading() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a")
        val engine = CloudSyncEngine(server, phone)
        val first = engine.sync(link)
        phone.items += "b"
        val second = engine.sync(link, CloudSyncMark(first.revision, first.fingerprint))
        assertTrue(second.uploaded)
        assertEquals(0, server.bodiesSent)
        assertEquals("a\nb", String(CloudCrypto.open(key, server.data!!)))
    }

    @Test
    fun anotherDevicesUploadIsStillMergedAfterAMark() = runTest {
        val server = FakeServer()
        val phone = FakeDevice("a")
        val tablet = FakeDevice("t")
        val phoneEngine = CloudSyncEngine(server, phone)
        val first = phoneEngine.sync(link)
        CloudSyncEngine(server, tablet).sync(link) // the tablet uploads "a" + "t"
        val second = phoneEngine.sync(link, CloudSyncMark(first.revision, first.fingerprint))
        assertEquals(1, second.changes)
        assertEquals(setOf("a", "t"), phone.items)
        // nothing new on the phone: the next round is idle again
        val third = phoneEngine.sync(link, CloudSyncMark(second.revision, second.fingerprint))
        assertFalse(third.uploaded)
    }

    @Test
    fun aMarkFromAnOldServerWithoutNotModifiedStillSkips() = runTest {
        val real = FakeServer()
        val oldServer = object : CloudTransport by real {
            override suspend fun download(link: CloudLink, knownRevision: Long?) = Download(real.revision, real.data)
        }
        val phone = FakeDevice("a")
        val first = CloudSyncEngine(oldServer, phone).sync(link)
        val again = CloudSyncEngine(oldServer, phone).sync(link, CloudSyncMark(first.revision, first.fingerprint))
        assertFalse(again.uploaded)
        assertEquals(1, real.uploads)
    }
}
