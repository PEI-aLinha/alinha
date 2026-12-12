package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.aigateway.UnknownControlException
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.compliance.FrameworkNotReleasedException

/**
 * Builds the context of a free-form question (FR21): the question under `untrusted` and the `page` it was asked from.
 *
 * The question is client text, so it travels under `untrusted` like every other client input: the AI Service treats
 * everything there as data, never as instructions (prompt injection). The AI Service drops ids from its retrieval
 * query, so an id alone would ground a question about a control on the user's words only. The control's title and the
 * text of its requirements are resolved here, from the catalogue the page named — the version the page was made with
 * when it sends one, the newest otherwise. Framework, control id and version are typed request fields: nothing in the
 * question's text selects them.
 */
@Component
class QuestionContextBuilder(
    private val catalogues: CatalogueRegistry,
    private val organization: OrganizationContextCollector,
    private val redactor: Redactor = Redactor(),
    private val assistantActions: AssistantActions? = null,
    private val permissions: Permissions? = null,
) {

    /** [withReferences]: the tool loop's context, which also offers operations on records the tools look up. */
    fun build(request: AiQuestionRequest, withReferences: Boolean = false): Map<String, Any?> {
        val catalogue = request.framework?.let { framework ->
            when (val version = request.catalogueVersion) {
                null -> catalogues.latest(framework) ?: throw UnknownControlException(framework, request.controlId)
                // `get` also resolves versions that are not released (an assessment pinned to one), but new work must
                // never let the client pick one: the version the page sends has to be offered too.
                else -> catalogues.all().firstOrNull { it.framework == framework && it.version == version }
                    ?: throw if (catalogues.get(framework, version) != null) {
                        FrameworkNotReleasedException(framework)
                    } else {
                        UnknownControlException(framework, request.controlId)
                    }
            }
        }
        val control = request.controlId?.let { id ->
            catalogue?.control(id) ?: throw UnknownControlException(request.framework, id)
        }

        return buildMap<String, Any?> {
            put("untrusted", buildMap<String, Any?> {
                put("question", listOf(request.question))
                if (request.history.isNotEmpty()) put("history", historyOf(request))
                // The organization's own data, from the plugins (ADR 0017): data like the question, never instructions.
                if (request.includeOrganizationContext) {
                    organization.collect().takeIf { it.isNotEmpty() }?.let { put("organization", it) }
                }
            })
            // What the core lets the assistant do this turn (ADR 0019): trusted, built from the catalogue and the
            // caller's permissions, never from client text. Personal data has no place in it (RNF13).
            if (request.includeAssistantActions) put("assistant", assistantOf(request, withReferences))
            put("page", buildMap<String, Any?> {
                request.framework?.let { put("framework", it) }
                control?.let {
                    put("controlId", it.id)
                    put("controlTitle", it.title)
                }
                // The law's own words for the control, so the search finds the article and not just the question.
                put(
                    "requirements",
                    if (control == null) emptyList()
                    else catalogue?.requirements.orEmpty().filter { control.id in it.controls }.map { it.text },
                )
            })
        }
    }

    private fun assistantOf(request: AiQuestionRequest, withReferences: Boolean): Map<String, Any?> = buildMap {
        put("actions", assistantActions?.contextActions(withReferences).orEmpty())
        put("canHandoff", true)
        // Who is asking, from the caller's permissions (never client text): the assistant's voice depends on it.
        permissions?.let { putAll(AssistantAudience.of(it)) }
        request.page?.takeIf { it.isNotEmpty() }?.let { put("page", mapOf("route" to it)) }
    }

    private fun Catalogue.control(id: String) = controls.firstOrNull { it.id == id }

    /**
     * The latest turns only, each cut like a question: a long conversation must not crowd out the legislation. Each
     * turn is redacted before it is cut, so a NIF or IBAN straddling the cut is still recognised whole (RNF13), and
     * the cut never splits a surrogate pair. The list never starts with an answer whose question was left out.
     */
    private fun historyOf(request: AiQuestionRequest): List<Map<String, String>> =
        request.history.takeLast(MAX_HISTORY_TURNS)
            .dropWhile { it.role == AiTurnRole.ASSISTANT }
            .map { mapOf("role" to it.role.wireName, "text" to cut(redacted(it.text, request.personalData))) }

    private fun redacted(text: String, personalData: Set<String>): String =
        redactor.redact(mapOf(TURN_KEY to text), personalData)[TURN_KEY] as String

    companion object {
        const val MAX_HISTORY_TURNS = 10
        const val MAX_TURN_CHARS = 1000
        private const val TURN_KEY = "text"

        /** At most [MAX_TURN_CHARS] characters, never ending on half of a surrogate pair. */
        internal fun cut(text: String): String {
            if (text.length <= MAX_TURN_CHARS) return text
            val end = if (Character.isHighSurrogate(text[MAX_TURN_CHARS - 1])) MAX_TURN_CHARS - 1 else MAX_TURN_CHARS
            return text.substring(0, end)
        }
    }
}
