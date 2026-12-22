package io.github.funnyhell.daymark.data.cloud

import java.security.GeneralSecurityException

/** What the engine needs from the local data (see [io.github.funnyhell.daymark.data.sync.SyncRepository]). */
interface CloudLocal {
    suspend fun payload(): ByteArray

    /** Merges the other side's data; returns the number of records that changed here. */
    suspend fun applyRemote(bytes: ByteArray): Int
}

class CloudSyncResult(val changes: Int, val revision: Long)

/**
 * One round of cloud sync: download the encrypted snapshot, merge it into the local data, upload the merged
 * result. The upload is conditional on the revision that was merged, so a second device that uploaded in between
 * is never overwritten: the round simply starts again and merges that device's data too.
 *
 * It is safe to run at any time and from any device: merging is order-independent and repeatable
 * ([io.github.funnyhell.daymark.data.sync.SyncMerger]), and nothing is deleted from the server except by the user.
 */
class CloudSyncEngine(private val transport: CloudTransport, private val local: CloudLocal) {
    suspend fun sync(link: CloudLink): CloudSyncResult {
        var changes = 0
        repeat(MAX_ATTEMPTS) {
            val download = transport.download(link)
            download.data?.let { sealed ->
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
            val sealed = CloudCrypto.seal(link.key, local.payload())
            when (val result = transport.upload(link, download.revision, sealed)) {
                is UploadResult.Stored -> return CloudSyncResult(changes, result.revision)
                is UploadResult.Conflict -> Unit // somebody else uploaded meanwhile: merge theirs and try again
            }
        }
        throw CloudException(CloudException.Reason.CONFLICT, "The cloud data kept changing")
    }

    companion object {
        const val MAX_ATTEMPTS = 5
    }
}
