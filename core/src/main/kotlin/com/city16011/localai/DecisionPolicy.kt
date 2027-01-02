package com.city16011.localai

enum class NextStep {
    RESPOND,
    ASK_CLARIFICATION,
    PROPOSE_SKILL,
    DECLINE
}

data class Decision(
    val nextStep: NextStep,
    val reason: String
)

/**
 * Conservative, deterministic policy layer.
 * It decides the next conversational step; it never executes a skill.
 */
class DecisionPolicy(
    private val minimumConfidence: Float = 0.55f
) {
    init {
        require(minimumConfidence in 0.0f..1.0f)
    }

    fun decide(reply: AiReply, matchingSkillAvailable: Boolean = false): Decision {
        if (reply.intent == Intent.NEGATION) {
            return Decision(NextStep.RESPOND, "User declined or cancelled.")
        }
        if (reply.intent == Intent.UNKNOWN || reply.confidence < minimumConfidence) {
            return Decision(NextStep.ASK_CLARIFICATION, "Intent confidence is insufficient.")
        }
        if (reply.intent == Intent.COMMAND && matchingSkillAvailable) {
            return Decision(NextStep.PROPOSE_SKILL, "A matching skill may be proposed for approval.")
        }
        if (reply.intent == Intent.COMMAND) {
            return Decision(NextStep.ASK_CLARIFICATION, "No matching skill is available.")
        }
        return Decision(NextStep.RESPOND, "A conversational response is appropriate.")
    }
}
