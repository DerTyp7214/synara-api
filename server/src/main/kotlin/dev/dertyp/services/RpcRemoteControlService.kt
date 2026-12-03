package dev.dertyp.services

import dev.dertyp.core.UnauthorizedException
import dev.dertyp.data.ClientRequestStatus
import dev.dertyp.data.PlaybackCommand
import dev.dertyp.data.RemotePlaybackStatus
import dev.dertyp.data.User
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import java.util.UUID

class RpcRemoteControlService(
    private val user: User,
    private val sessionId: UUID?,
    private val service: RemoteControlService,
    private val sessionService: SessionService
) : IRemoteControlService {
    private suspend fun requireOwnSession(sessionId: UUID) {
        if (!sessionService.sessionBelongsTo(sessionId, user.id)) {
            throw UnauthorizedException("Session does not belong to the current user")
        }
    }

    private fun session(): UUID = sessionId ?: throw IllegalStateException("Remote control requires a session")

    override suspend fun reportStatus(status: RemotePlaybackStatus) {
        service.reportStatus(session(), status)
    }

    override suspend fun getStatus(sessionId: UUID): RemotePlaybackStatus? {
        requireOwnSession(sessionId)
        return service.getStatus(user.id, sessionId)
    }

    override fun observeStatus(sessionId: UUID): Flow<RemotePlaybackStatus> = flow {
        requireOwnSession(sessionId)
        emitAll(service.observeStatus(user.id, sessionId))
    }

    override suspend fun sendCommand(sessionId: UUID, command: PlaybackCommand): ClientRequestStatus {
        requireOwnSession(sessionId)
        return service.sendCommand(user.id, session(), sessionId, command)
    }
}
