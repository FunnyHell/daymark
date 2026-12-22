package io.github.funnyhell.daymark.data.cloud

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The server's HTTP API (server/ in this repository, docs/DEPLOY.md). Plain [HttpURLConnection]: no extra dependency. */
class HttpCloudTransport(private val timeoutMs: Int = 30_000) : CloudTransport {
    private class Response(val code: Int, val etag: Long?, val body: ByteArray)

    override suspend fun info(server: String): ServerInfo {
        val r = call("GET", "$server/v1/info", null, null, null)
        if (r.code != 200) throw CloudException(CloudException.Reason.NOT_DAYMARK, "HTTP ${r.code}")
        return try {
            val json = JSONObject(String(r.body))
            if (json.optString("name") != "daymark-server" || json.optInt("apiVersion") != API_VERSION) {
                throw CloudException(CloudException.Reason.NOT_DAYMARK, "Not a Daymark server of this version")
            }
            ServerInfo(
                json.optString("version"),
                json.optInt("apiVersion"),
                json.optBoolean("registrationKeyRequired"),
                json.optLong("maxSnapshotBytes"),
            )
        } catch (e: org.json.JSONException) {
            throw CloudException(CloudException.Reason.NOT_DAYMARK, "Not a Daymark server", e)
        }
    }

    override suspend fun register(server: String, registrationKey: String?): Registration {
        val headers = registrationKey?.takeIf { it.isNotBlank() }?.let { mapOf("X-Registration-Key" to it.trim()) }
        val r = call("POST", "$server/v1/accounts", null, null, headers)
        when (r.code) {
            201 -> Unit
            403 -> throw CloudException(
                if (errorCode(r) == "account_limit") CloudException.Reason.SERVER_FULL else CloudException.Reason.REGISTRATION_DENIED,
                "HTTP 403",
            )
            else -> throw failure(r)
        }
        return try {
            val json = JSONObject(String(r.body))
            Registration(json.getString("accountId"), json.getString("token"))
        } catch (e: org.json.JSONException) {
            throw CloudException(CloudException.Reason.NOT_DAYMARK, "Unexpected answer to registration", e)
        }
    }

    override suspend fun download(link: CloudLink): Download {
        val r = call("GET", "${link.server}/v1/snapshot", link, null, null)
        return when (r.code) {
            200 -> Download(r.etag ?: throw CloudException(CloudException.Reason.NOT_DAYMARK, "No revision"), r.body)
            204 -> Download(r.etag ?: 0, null)
            else -> throw failure(r)
        }
    }

    override suspend fun upload(link: CloudLink, ifRevision: Long, data: ByteArray): UploadResult {
        val r = call("PUT", "${link.server}/v1/snapshot", link, data, mapOf("If-Match" to "\"$ifRevision\""))
        return when (r.code) {
            200 -> UploadResult.Stored(r.etag ?: (ifRevision + 1))
            412 -> UploadResult.Conflict(r.etag ?: throw CloudException(CloudException.Reason.NOT_DAYMARK, "No revision"))
            else -> throw failure(r)
        }
    }

    override suspend fun deleteAccount(link: CloudLink) {
        val r = call("DELETE", "${link.server}/v1/account", link, null, null)
        // An account that is already gone (401) is what the user wanted anyway.
        if (r.code != 204 && r.code != 401) throw failure(r)
    }

    private fun errorCode(r: Response): String? =
        runCatching { JSONObject(String(r.body)).optString("error") }.getOrNull()

    private fun failure(r: Response): CloudException = when (r.code) {
        401 -> CloudException(CloudException.Reason.UNAUTHORIZED, "HTTP 401")
        413 -> CloudException(CloudException.Reason.TOO_LARGE, "HTTP 413")
        429 -> CloudException(CloudException.Reason.RATE_LIMITED, "HTTP 429")
        else -> CloudException(CloudException.Reason.SERVER_ERROR, "HTTP ${r.code}")
    }

    private suspend fun call(method: String, url: String, link: CloudLink?, body: ByteArray?, headers: Map<String, String>?): Response =
        withContext(Dispatchers.IO) {
            val connection = try {
                URL(url).openConnection() as HttpURLConnection
            } catch (e: IOException) {
                throw CloudException(CloudException.Reason.INVALID_SERVER, "Bad address", e)
            }
            try {
                connection.requestMethod = method
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = false // a redirect could carry the token somewhere else
                connection.setRequestProperty("User-Agent", "Daymark")
                if (link != null) connection.setRequestProperty("Authorization", "Bearer ${link.accountId}.${link.token}")
                headers?.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/octet-stream")
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                }
                val code = connection.responseCode
                val stream = if (code >= 400) connection.errorStream else connection.inputStream
                val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                val etag = connection.getHeaderField("ETag")?.trim('"')?.toLongOrNull()
                Response(code, etag, bytes)
            } catch (e: IOException) {
                throw CloudException(CloudException.Reason.NETWORK, e.message ?: "Connection failed", e)
            } finally {
                connection.disconnect()
            }
        }

    companion object {
        const val API_VERSION = 1
    }
}
