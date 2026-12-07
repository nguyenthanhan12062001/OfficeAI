package an.antigem.data.remote.services

import an.antigem.data.preferences.AuthPreferences
import an.antigem.domain.model.McpServerSpec
import an.antigem.domain.model.McpServerState
import an.antigem.domain.model.McpToolInfo
import exa.language_server_pb.EndAudioSessionRequest
import exa.language_server_pb.GetMcpServerStatesRequest
import exa.language_server_pb.RefreshMcpServersRequest
import exa.language_server_pb.SendAudioChunkRequest
import exa.language_server_pb.StartAudioTranscriptionRequest
import exa.language_server_pb.StreamAudioTranscriptionResponse
import exa.language_server_pb.ToggleMcpServerRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.decodeBase64

// Merged from AgyAudioService.kt
/**
 * Dedicated RPC service for speech-to-text audio transcription and audio chunk streaming.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyAudioService {
    companion object {
        private const val TAG = "AgyAudioService"
        val instance by lazy { AgyAudioService() }
    }

    /**
     * Live streaming audio transcription RPC returning full StreamAudioTranscriptionResponse stream.
     */
    fun streamAudioTranscription(
        cascadeId: String = "",
        preCursorText: String = "",
        postCursorText: String = "",
        mimeType: String = "audio/pcm;rate=16000",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Flow<StreamAudioTranscriptionResponse> {
        val req = StartAudioTranscriptionRequest(
            cascade_id = cascadeId,
            pre_cursor_text = preCursorText,
            post_cursor_text = postCursorText,
            mime_type = mimeType
        )
        return AgyLanguageService.StreamAudioTranscription().asFlowSafely(req)
    }

    /**
     * Sends an audio PCM chunk to the active audio transcription session.
     */
    suspend fun sendAudioChunk(
        sessionId: String,
        dataBase64: String,
        sequenceNumber: Long,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val bytes = dataBase64.decodeBase64() ?: ByteString.EMPTY
        val req = SendAudioChunkRequest(
            session_id = sessionId,
            data_ = bytes,
            sequence_number = sequenceNumber.toInt()
        )
        AgyLanguageService.SendAudioChunk().executeSafely(req).map { }
    }

    /**
     * Ends the audio transcription session.
     */
    suspend fun endAudioSession(
        sessionId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val req = EndAudioSessionRequest(session_id = sessionId)
        AgyLanguageService.EndAudioSession().executeSafely(req).map { }
    }
}

// Merged from AgyMcpService.kt
/**
 * Dedicated RPC service for Model Context Protocol (MCP) server states, refreshing, and toggling.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyMcpService {
    companion object {
        private const val TAG = "AgyMcpService"
        val instance by lazy { AgyMcpService() }
    }

    suspend fun getMcpServerStates(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<McpServerState>> = withContext(Dispatchers.IO) {
        val req = GetMcpServerStatesRequest()
        AgyLanguageService.GetMcpServerStates().executeSafely(req).map { res ->
            res.states.map { state ->
                val spec = state.spec
                val name = spec?.server_name?.takeIf { it.isNotBlank() } ?: "mcp_server"
                val envMap = spec?.env ?: emptyMap()
                val headersMap = spec?.headers ?: emptyMap()
                val disabled = spec?.disabled ?: false

                val domainSpec = McpServerSpec(
                    serverName = name,
                    command = spec?.command ?: "",
                    args = spec?.args ?: emptyList(),
                    env = envMap,
                    serverUrl = spec?.server_url ?: "",
                    headers = headersMap,
                    disabled = disabled,
                    cwd = spec?.cwd ?: ""
                )

                val toolsList = state.tools.map { t ->
                    McpToolInfo(
                        name = t.name,
                        description = t.description,
                        inputSchema = t.json_schema_string
                    )
                }

                McpServerState(
                    name = name,
                    spec = domainSpec,
                    status = state.status.name,
                    error = state.error.takeIf { it.isNotBlank() },
                    tools = toolsList,
                    instructions = state.instructions.takeIf { it.isNotBlank() },
                    isEnabled = !disabled
                )
            }
        }
    }

    suspend fun refreshMcpServers(hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withContext(Dispatchers.IO) {
        val req = RefreshMcpServersRequest()
        AgyLanguageService.RefreshMcpServers().executeSafely(req).map { }
    }

    suspend fun toggleMcpServer(serverName: String, enabled: Boolean, hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withContext(Dispatchers.IO) {
        val req = ToggleMcpServerRequest(
            server_name = serverName,
            enabled = enabled
        )
        AgyLanguageService.ToggleMcpServer().executeSafely(req).map { }
    }
}
