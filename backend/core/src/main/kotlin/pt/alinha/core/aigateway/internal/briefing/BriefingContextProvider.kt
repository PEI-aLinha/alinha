package pt.alinha.core.aigateway.internal.briefing

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection

/**
 * The briefing as one more section of the organization's context (ADR 0024, `org:briefing`), for a caller who holds
 * `conversation:review` in a tenant, so a consultant's questions are grounded in the dossier. The core's collector cuts
 * and redacts it like every section. The service is looked up lazily: it needs the organization's name, which comes from
 * the providers this bean is one of.
 */
@Component
class BriefingContextProvider(private val briefing: ObjectProvider<BriefingService>) : AssistantContextProvider {
    override val id = "briefing"
    override val label = "Ficha do cliente"

    private val log = LoggerFactory.getLogger(javaClass)

    override fun contextFor(caller: AssistantCaller): AssistantContextSection? {
        if (!caller.can(BriefingService.REVIEW_RESOURCE, BriefingService.REVIEW_ACTION)) return null
        val service = briefing.getIfAvailable() ?: return null
        val current = try {
            service.current()
        } catch (error: RuntimeException) {
            log.warn("Briefing for the assistant's context failed ({}): left out", error.javaClass.simpleName)
            null
        } ?: return null
        val facts = BriefingFacts.summary(current)
        return facts.takeIf { it.isNotEmpty() }?.let(::AssistantContextSection)
    }
}
