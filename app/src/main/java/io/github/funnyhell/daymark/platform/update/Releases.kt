package io.github.funnyhell.daymark.platform.update

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONException
import org.json.JSONObject

/** A published version of the app: the APK in a GitHub Release and the file with its SHA-256. */
data class AppRelease(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val apkSize: Long,
    val sha256Url: String,
    val notes: String,
)

class UpdateException(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason { NETWORK, BAD_RELEASE, CHECKSUM, STORAGE, INSTALL }
}

object ReleaseParser {
    /**
     * Release tags are `v<series>.<run number>` (release.yml), and the run number is also the APK's versionCode,
     * so the last number of the tag tells whether a release is newer than the installed app.
     */
    fun versionCode(tag: String): Int? = tag.removePrefix("v").substringAfterLast('.').toIntOrNull()

    /** Reads GitHub's "latest release" answer; null when it has no APK with a checksum (nothing to install). */
    fun parse(json: String): AppRelease? = try {
        val root = JSONObject(json)
        val tag = root.getString("tag_name")
        val code = versionCode(tag)
        val assets = root.optJSONArray("assets")
        var apk: JSONObject? = null
        var sha: JSONObject? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (name.endsWith(".apk")) apk = a
                if (name.endsWith(".apk.sha256")) sha = a
            }
        }
        if (code == null || apk == null || sha == null) {
            null
        } else {
            AppRelease(
                versionName = tag.removePrefix("v"),
                versionCode = code,
                apkUrl = apk.getString("browser_download_url"),
                apkSize = apk.optLong("size"),
                sha256Url = sha.getString("browser_download_url"),
                notes = root.optString("body").take(2000),
            )
        }
    } catch (e: JSONException) {
        null
    }

    /** The first word of a `sha256sum` line, if it is a SHA-256 in hex. */
    fun parseSha256(text: String): String? =
        text.trim().split(Regex("\\s+")).firstOrNull()?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
}

/** The few HTTP calls of the updater. GitHub answers downloads with a redirect to its file storage (https → https). */
class ReleaseClient(private val timeoutMs: Int = 20_000) {
    fun latest(repo: String): AppRelease? {
        val text = getText("https://api.github.com/repos/$repo/releases/latest", "application/vnd.github+json")
        return ReleaseParser.parse(text) ?: throw UpdateException(UpdateException.Reason.BAD_RELEASE, "The latest release has no APK")
    }

    fun sha256(release: AppRelease): String =
        ReleaseParser.parseSha256(getText(release.sha256Url, null))
            ?: throw UpdateException(UpdateException.Reason.BAD_RELEASE, "No SHA-256 next to the APK")

    /**
     * Downloads [url] into [target] and checks it against [expectedSha256]; a mismatch deletes the file.
     * [onProgress] gets a value from 0 to 1 when the size is known.
     */
    fun download(url: String, expectedSha256: String, target: File, onProgress: (Float) -> Unit) {
        target.parentFile?.mkdirs()
        val partial = File(target.path + ".part")
        val connection = open(url, null)
        try {
            val code = connection.responseCode
            if (code != 200) throw UpdateException(UpdateException.Reason.NETWORK, "HTTP $code")
            val total = connection.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                connection.inputStream.use { input ->
                    partial.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            done += n
                            if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            } catch (e: IOException) {
                partial.delete()
                if (e.message?.contains("ENOSPC") == true) throw UpdateException(UpdateException.Reason.STORAGE, "No space", e)
                throw UpdateException(UpdateException.Reason.NETWORK, e.message ?: "Download failed", e)
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expectedSha256.lowercase()) {
                partial.delete()
                throw UpdateException(UpdateException.Reason.CHECKSUM, "SHA-256 mismatch")
            }
            target.delete()
            if (!partial.renameTo(target)) throw UpdateException(UpdateException.Reason.STORAGE, "Cannot save the APK")
        } finally {
            connection.disconnect()
        }
    }

    private fun getText(url: String, accept: String?): String {
        val connection = open(url, accept)
        try {
            val code = connection.responseCode
            if (code != 200) throw UpdateException(UpdateException.Reason.NETWORK, "HTTP $code")
            return connection.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        } catch (e: IOException) {
            throw UpdateException(UpdateException.Reason.NETWORK, e.message ?: "Connection failed", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, accept: String?): HttpURLConnection = try {
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Daymark-updater")
            accept?.let { setRequestProperty("Accept", it) }
        }
    } catch (e: IOException) {
        throw UpdateException(UpdateException.Reason.NETWORK, e.message ?: "Bad address", e)
    }
}
