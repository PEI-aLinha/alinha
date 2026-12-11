package pt.alinha.core.aigateway.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * The assistant's tool loop (ADR 0023), off unless [enabled]. [maxSteps] counts model calls, the last one always an
 * answer; [maxCallsPerStep] and [maxCallsPerTurn] bound the tools run; [deadline] is for the whole turn, from the
 * question to the answer. [maxSteps] and [maxCallsPerStep] cannot pass the AI contract's limits.
 */
@ConfigurationProperties("alinha.assistant.agent")
data class AssistantAgentProperties(
    val enabled: Boolean = false,
    val maxSteps: Int = 4,
    val maxCallsPerStep: Int = 4,
    val maxCallsPerTurn: Int = 8,
    val deadline: Duration = Duration.ofSeconds(100),
) {
    init {
        require(maxSteps in 1..CONTRACT_MAX) { "alinha.assistant.agent.max-steps must be 1 to $CONTRACT_MAX" }
        require(maxCallsPerStep in 1..CONTRACT_MAX) { "alinha.assistant.agent.max-calls-per-step must be 1 to $CONTRACT_MAX" }
        require(maxCallsPerTurn >= 1) { "alinha.assistant.agent.max-calls-per-turn must be at least 1" }
        require(!deadline.isNegative && !deadline.isZero) { "alinha.assistant.agent.deadline must be positive" }
    }

    private companion object {
        /** `AgentTurnRequest`: at most 3 past steps (so 4 model calls) and 4 calls in a step. */
        const val CONTRACT_MAX = 4
    }
}
