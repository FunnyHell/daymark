package io.github.funnyhell.daymark.data.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Compresses and encrypts the snapshot (AES-256-GCM) before it leaves the phone: the server only ever holds
 * `version byte + 12-byte IV + ciphertext`. The format version is authenticated together with the data.
 */
object CloudCrypto {
    private const val FORMAT = 1
    private const val IV_BYTES = 12
    private val AAD = "DAYMARK-CLOUD".toByteArray()
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(CloudLink.KEY_BYTES).also(random::nextBytes)

    fun seal(key: ByteArray, plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(AAD + byteArrayOf(FORMAT.toByte()))
        return byteArrayOf(FORMAT.toByte()) + iv + cipher.doFinal(gzip(plain))
    }

    /** @throws GeneralSecurityException when the key is wrong or the data was changed. */
    fun open(key: ByteArray, sealed: ByteArray): ByteArray {
        if (sealed.size <= 1 + IV_BYTES || sealed[0].toInt() != FORMAT) throw GeneralSecurityException("Unknown cloud data format")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOfRange(1, 1 + IV_BYTES)))
        cipher.updateAAD(AAD + byteArrayOf(FORMAT.toByte()))
        return gunzip(cipher.doFinal(sealed, 1 + IV_BYTES, sealed.size - 1 - IV_BYTES))
    }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
}
