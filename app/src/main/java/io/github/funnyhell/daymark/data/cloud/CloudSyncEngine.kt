package io.github.funnyhell.daymark.data.cloud

import java.security.GeneralSecurityException

/** What the engine needs from the local data (see [io.github.funnyhell.daymark.data.sync.SyncRepository]). */
interface CloudLocal {
    suspend fun payload(): ByteArray

    /** Changes whenever the data in [payload] changes (but not with the time of export): tells "nothing new here". */
    suspend fun fingerprint(): String

    /** Merges the other side's data; returns the number of records that changed here. */
    suspend fun applyRemote(bytes: ByteArray): Int
}

/** [fingerprint] is the local data's fingerprint when the server last had all of it; [uploaded] is false when nothing was sent. */
class CloudSyncResult(val changes: Int, val revision: Long, val fingerprint: String, val uploaded: Boolean = true)

/** What the last successful sync left: the server's revision and the local data's fingerprint at that moment. */
class CloudSyncMark(val revision: Long, val fingerprint: String)

/**
 * One round of cloud sync: download the encrypted snapshot, merge it into the local data, upload the merged
 * result. The upload is conditional on the revision that was merged, so a second device that uploaded in between
 * is never overwritten: the round simply starts again and merges that device's data too.
 *
 * It is safe to run at any time and from any device: merging is order-independent and repeatable
 * ([io.github.funnyhell.daymark.data.sync.SyncMerger]), and nothing is deleted from the server except by the user.
 *
 * With the [CloudSyncMark] of the last round an idle sync is one tiny request: the server answers "not modified"
 * for its revision, and when the local fingerprint did not change either, nothing is downloaded or uploaded.
 * The server then holds exactly what was merged here last time, so local changes alone need only an upload.
 */
class CloudSyncEngine(private val transport: CloudTransport, private val local: CloudLocal) {
    suspend fun sync(link: CloudLink, previous: CloudSyncMark? = null): CloudSyncResult {
        var changes = 0
        repeat(MAX_ATTEMPTS) { attempt ->
            // Only the first attempt may skip the download: after a conflict the server has new data for sure.
            val known = previous?.revision?.takeIf { attempt == 0 }
            val download = transport.download(link, known)
            // An older server ignores If-None-Match and sends the same revision again: treat it the same way.
            val unchanged = known != null && (download.notModified || download.revision == known)
            if (unchanged) {
                val now = local.fingerprint()
                if (now == previous?.fingerprint) return CloudSyncResult(changes, download.revision, now, uploaded = false)
            }
            if (!unchanged) download.data?.let { sealed ->
                val plain = try {
                    CloudCrypto.open(link.key, sealed)
                } catch (e: GeneralSecurityException) {
                    throw CloudException(CloudException.Reason.WRONG_KEY, "Cannot decrypt the cloud data", e)
                } catch (e: java.io.IOException) {
                    throw CloudException(CloudException.Reason.WRONG_KEY, "Cannot decrypt the cloud data", e)
                }
                changes += try {
                    local.applyRemote(plain)
                } catch (e: io.github.funnyhell.daymark.data.sync.SyncException) {
                    throw CloudException(CloudException.Reason.INVALID_DATA, e.message ?: "Invalid data in the cloud", e)
                }
            }
            // The fingerprint is taken before the payload: an edit in between is uploaded by the next sync, never lost.
            val fingerprint = local.fingerprint()
            val sealed = CloudCrypto.seal(link.key, local.payload())
            when (val result = transport.upload(link, download.revision, sealed)) {
                is UploadResult.Stored -> return CloudSyncResult(changes, result.revision, fingerprint)
                is UploadResult.Conflict -> Unit // somebody else uploaded meanwhile: merge theirs and try again
            }
        }
        throw CloudException(CloudException.Reason.CONFLICT, "The cloud data kept changing")
    }

    companion object {
        const val MAX_ATTEMPTS = 5
    }
}
