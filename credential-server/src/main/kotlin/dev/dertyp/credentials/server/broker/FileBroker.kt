package dev.dertyp.credentials.server.broker

import dev.dertyp.credentials.CredentialErrorCode
import dev.dertyp.credentials.CredentialStatus
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.credentials.WriteBackRequest

class FileBroker : CredentialBroker<FileSecret> {
    override suspend fun resolve(name: String, secret: FileSecret): BrokerResolution<FileSecret> {
        val state = stateOf(secret)
        val credential = ResolvedCredential.Files(
            name = name,
            files = secret.files,
            fingerprint = state.fingerprint,
            expiresAt = state.expiresAt,
        )
        return BrokerResolution(credential, null, state)
    }

    fun writeBack(secret: FileSecret, request: WriteBackRequest): Pair<FileSecret, CredentialStateUpdate> {
        if (request.expectedFingerprint != Fingerprints.ofFiles(secret.files)) {
            throw CredentialException(CredentialErrorCode.CONFLICT, "The stored files changed since they were fetched")
        }
        request.files.forEach { FileContents.decode(it) }
        val uploaded = request.files.associateBy { it.role }
        val merged = secret.files.map { uploaded[it.role] ?: it } +
            request.files.filter { file -> secret.files.none { it.role == file.role } }
        val updated = FileSecret(merged)
        return updated to stateOf(updated)
    }

    companion object {
        fun stateOf(secret: FileSecret): CredentialStateUpdate =
            CredentialStateUpdate(CredentialStatus.OK, null, null, Fingerprints.ofFiles(secret.files))
    }
}
