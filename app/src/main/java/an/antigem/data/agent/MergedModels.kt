package an.antigem.data.agent

import an.antigem.data.agent.claude.CrewSpawnFrame
import an.antigem.data.agent.codex.CodexChatBackend
import an.antigem.domain.model.AgentKind
import an.antigem.domain.model.ChatAttachment
import an.antigem.domain.model.ChatMessage
import an.antigem.domain.model.Conversation
import an.antigem.domain.model.ToolCall
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// Merged from AgentChatBackend.kt
/** Chat lifecycle every agent backend (Antigravity, Claude Code) implements. */
interface AgentChatBackend {
    val kind: AgentKind
    val conversations: StateFlow<List<Conversation>>
    val currentConversation: StateFlow<Conversation?>
    val messages: StateFlow<List<ChatMessage>>
    val isStreaming: StateFlow<Boolean>
    val isLoadingConversation: StateFlow<Boolean>
    val conversationError: StateFlow<String?>

    fun startNewChat()
    fun selectConversation(id: String)
    fun sendMessage(content: String)
    fun stopStreaming()
    fun deleteConversation(id: String)
    fun forkConversation(id: String)
    fun retryConnections()
    fun onAppForegrounded()

    /**
     * The id a project checkpoint of this user [message] was saved under (see ProjectCheckpoints.beforeTurn), or null
     * when the message has none.
     */
    fun checkpointKey(message: ChatMessage): String? = message.checkpointKey
}

// Merged from AgentTeamLinks.kt
/**
 * A Teams member's setup for a chat shown on screen (docs/teams/PROGRESS.md § Phase 1 design notes). The screen's own
 * backends ask here by chat id, so a member's DM opened in the normal chat screen keeps its persona and tools. Set by the
 * Team core; null / null answers = not a member's chat.
 */
object AgentTeamLinks {
    @Volatile
    var claude: ((chatId: String) -> CrewSpawnFrame?)? = null

    @Volatile
    var codex: ((threadId: String) -> CodexChatBackend.TeamThreadSetup?)? = null
}

// Merged from ChatSessionStore.kt
/**
 * State of the chat on screen, shared between ChatViewModel and the agent backend that owns the active conversation.
 */
class ChatSessionStore {
    val conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val currentConversation = MutableStateFlow<Conversation?>(null)
    val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val conversationError = MutableStateFlow<String?>(null)
    val userEmail = MutableStateFlow<String?>(null)
    val attachments = MutableStateFlow<List<ChatAttachment>>(emptyList())
    val terminatedToolDialog = MutableStateFlow<Pair<ToolCall, String>?>(null)
}
