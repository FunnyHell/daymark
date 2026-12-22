package io.github.funnyhell.daymark.data.cloud

class CloudException(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason {
        /** The server could not be reached. */
        NETWORK,

        /** The address is not a usable server address (or plain http to a server outside the local network). */
        INVALID_SERVER,

        /** The address answered, but it is not a Daymark server (or speaks another protocol version). */
        NOT_DAYMARK,

        /** The account id or token is not accepted (the account was deleted, or the link is wrong). */
        UNAUTHORIZED,

        /** The server wants a registration key and the given one is missing or wrong. */
        REGISTRATION_DENIED,

        /** The server accepts no more accounts. */
        SERVER_FULL,

        /** Too many requests from this address; try again later. */
        RATE_LIMITED,

        /** The data is larger than the server accepts. */
        TOO_LARGE,

        /** The data in the cloud cannot be decrypted with this key (another account's link was used). */
        WRONG_KEY,

        /** The data in the cloud is not valid Daymark data (for example from a newer version of the app). */
        INVALID_DATA,

        /** Other devices kept changing the data during every attempt. */
        CONFLICT,

        /** Anything else the server answered. */
        SERVER_ERROR,
    }
}

data class ServerInfo(val version: String, val apiVersion: Int, val registrationKeyRequired: Boolean, val maxSnapshotBytes: Long)

data class Registration(val accountId: String, val token: String)

/** The cloud copy as a device sees it: [data] is null until the first upload. */
class Download(val revision: Long, val data: ByteArray?)

sealed interface UploadResult {
    data class Stored(val revision: Long) : UploadResult

    /** Another device uploaded first; [currentRevision] is what the server has now. */
    data class Conflict(val currentRevision: Long) : UploadResult
}

/** The few calls the sync needs from the server. [HttpCloudTransport] is the real one; tests use a fake. */
interface CloudTransport {
    suspend fun info(server: String): ServerInfo
    suspend fun register(server: String, registrationKey: String?): Registration
    suspend fun download(link: CloudLink): Download
    suspend fun upload(link: CloudLink, ifRevision: Long, data: ByteArray): UploadResult
    suspend fun deleteAccount(link: CloudLink)
}
