package io.github.funnyhell.daymark.data.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudLinkTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test
    fun linkSurvivesTheRoundTripThroughText() {
        val key = CloudCrypto.newKey()
        val link = CloudLink("https://sync.example.com:8443", id, "tok_en-1", key)
        val parsed = CloudLink.parse("  " + link.toText() + "\n")
        assertNotNull(parsed)
        assertEquals("https://sync.example.com:8443", parsed!!.server)
        assertEquals(id, parsed.accountId)
        assertEquals("tok_en-1", parsed.token)
        assertArrayEquals(key, parsed.key)
    }

    @Test
    fun brokenLinksAreRejected() {
        val good = CloudLink("https://a.example", id, "t", CloudCrypto.newKey()).toText()
        assertNull(CloudLink.parse("hello"))
        assertNull(CloudLink.parse(good.replace("daymark-sync", "other")))
        assertNull(CloudLink.parse(good.replace("id=$id", "id=../../x")))
        assertNull(CloudLink.parse(good.substringBefore("&key=") + "&key=AAAA")) // key of the wrong length
        assertNull(CloudLink.parse(good.replace("server=https%3A%2F%2Fa.example", "server=ftp%3A%2F%2Fa.example")))
    }

    @Test
    fun toStringNeverShowsSecrets() {
        val link = CloudLink("https://a.example", id, "supersecrettoken", CloudCrypto.newKey())
        assertFalse(link.toString().contains("supersecrettoken"))
    }

    @Test
    fun serverAddressIsNormalized() {
        assertEquals("https://sync.example.com", CloudLink.normalizeServer("sync.example.com"))
        assertEquals("https://sync.example.com", CloudLink.normalizeServer("  HTTPS://Sync.Example.com/ "))
        assertEquals("https://sync.example.com:8443", CloudLink.normalizeServer("https://sync.example.com:8443"))
        assertEquals("http://192.168.1.20:8080", CloudLink.normalizeServer("http://192.168.1.20:8080"))
    }

    @Test
    fun plainHttpIsOnlyAllowedInsideTheLocalNetwork() {
        for (ok in listOf("http://localhost:8080", "http://10.0.0.5", "http://172.20.1.1", "http://192.168.0.2:8080",
            "http://100.101.102.103:8080", "http://nas.local:8080", "http://nas:8080", "http://127.0.0.1:8080")) {
            assertNotNull(ok, CloudLink.normalizeServer(ok))
        }
        for (bad in listOf("http://sync.example.com", "http://8.8.8.8", "http://172.32.0.1", "http://100.128.0.1")) {
            assertNull(bad, CloudLink.normalizeServer(bad))
        }
    }

    @Test
    fun addressesWithPathsOrCredentialsAreRejected() {
        for (bad in listOf("", "   ", "https://user:pw@sync.example.com", "https://sync.example.com/api", "ftp://x.example",
            "https://sync.example.com?x=1", "https://")) {
            assertNull(bad, CloudLink.normalizeServer(bad))
        }
        assertTrue(CloudLink.isLocalHost("[::1]"))
    }
}
