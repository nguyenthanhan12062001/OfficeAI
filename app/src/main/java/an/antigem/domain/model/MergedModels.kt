package an.antigem.domain.model

import an.antigem.i18n.L
import exa.language_server_pb.AskQuestionEntry
import java.util.UUID
import kotlinx.serialization.Serializable

// Merged from AgentKind.kt
/** Which coding agent owns a conversation. Fixed when the conversation is created. */
enum class AgentKind {
    AGY,
    CLAUDE,
    OPENCODE,
    CODEX,
    /** DeepSeek Harness (npm @deepseek-ai/dsh), run by the bridge: any provider, custom ones included (data/agent/dsh). */
    DSH,
    /** On-device models run by the app itself (LiteRT-LM): plain chat, no tools (data/agent/local). Last in every list. */
    LOCAL
}

// Merged from ChoiceQuestionModels.kt
@Serializable
data class ChoiceOption(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val description: String? = null,
    val icon: String? = null,
    val isCustomInput: Boolean = false,
    val nestedQuestions: List<ChoiceQuestion> = emptyList()
)

@Serializable
data class ChoiceQuestion(
    val id: String = UUID.randomUUID().toString(),
    val prompt: String,
    val description: String? = null,
    val isMultiSelect: Boolean = false,
    val options: List<ChoiceOption> = emptyList(),
    val allowCustomAnswer: Boolean = true
)

@Serializable
data class ChoiceQuestionnaire(
    val title: String = L.model.choiceQuestionModels.clarificationOptions,
    val description: String? = null,
    val questions: List<ChoiceQuestion> = emptyList(),
    val allowCustomNote: Boolean = true
) {
    companion object {
        /**
         * Constructs a ChoiceQuestionnaire directly from typed Wire Protobuf AskQuestionEntry objects.
         */
        fun fromProto(title: String, questions: List<AskQuestionEntry>, description: String? = null): ChoiceQuestionnaire {
            return ChoiceQuestionnaire(
                title = title.ifBlank { L.model.choiceQuestionModels.clarificationOptions },
                description = description,
                questions = questions.mapIndexed { idx, q ->
                    ChoiceQuestion(
                        id = (idx + 1).toString(),
                        prompt = q.question,
                        isMultiSelect = q.is_multi_select,
                        options = q.options.mapIndexed { optIdx, opt ->
                            ChoiceOption(
                                id = opt.id.ifBlank { (optIdx + 1).toString() },
                                label = opt.text
                            )
                        }
                    )
                }
            )
        }
    }
}
