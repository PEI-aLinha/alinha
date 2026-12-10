package pt.alinha.core.aigateway.internal.conversation

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.internal.OrganizationContextCollector

/**
 * The label of each organization section a stored reply cites (`org:<provider id>`, ADR 0017), from the providers
 * running now: a reply stores only the id. A section whose provider is gone shows the generic label.
 */
@Component
class OrganizationSourceLabels(providers: List<AssistantContextProvider>) {
    private val labels = providers.associate { PREFIX + it.id to it.label }

    fun labelOf(id: String): String = labels[id] ?: GENERIC_LABEL

    companion object {
        const val PREFIX = OrganizationContextCollector.SOURCE_PREFIX
        const val GENERIC_LABEL = "Dados da organização"
        val NONE = OrganizationSourceLabels(emptyList())
    }
}
