package pt.alinha.core.aigateway.internal

import org.springframework.core.io.ClassPathResource
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.util.Locale

/**
 * The legislation references a draft may cite: those of the AI Service's knowledge index, written by
 * ai-service/scripts/ingest.py and shipped in the jar by core's processResources. Compared normalised, as the AI
 * Service compares them ([normaliseReference]).
 */
class KnownSources(references: Set<String>) {
    private val normalised = references.map(::normaliseReference).toSet()

    init {
        require(normalised.isNotEmpty()) { "no known sources" }
    }

    fun contains(source: String): Boolean = normaliseReference(source) in normalised

    companion object {
        const val RESOURCE = "ai/known-sources.json"

        /** Fails at start-up when the list is missing or empty: without it every draft would be refused. */
        fun fromClasspath(): KnownSources {
            val resource = ClassPathResource(RESOURCE)
            check(resource.exists()) { "No $RESOURCE in the jar" }
            val references: List<String> = resource.inputStream.use { JsonMapper.builder().build().readValue(it) }
            return KnownSources(references.toSet())
        }
    }
}

private val SPACES = Regex("\\s+")

/** Runs of whitespace become one space, trimmed, lower case: the same as `_normalise` in the AI Service. */
internal fun normaliseReference(text: String): String = text.replace(SPACES, " ").trim().lowercase(Locale.ROOT)
