package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.math.BigDecimal
import java.math.BigInteger
import java.time.temporal.TemporalAccessor
import java.util.UUID
import java.util.regex.Pattern

/**
 * Removes personal data and secrets from an AI context before it leaves the core (RNF13). Applies to every string,
 * map keys included, at any depth, and to numbers that are written like a NIF or a phone number.
 *
 * [TextRedaction] finds secrets, IBANs (mod-97 checked), emails, NIFs (check digit checked) and Portuguese phone
 * numbers. Names cannot be found by a pattern: everything under a name key is replaced, and so is every entry of
 * `personalData` the caller knows belongs to a person. Everything under a secret key is replaced too ([SensitiveKeys]).
 *
 * Objects that are not maps, lists or plain values (data classes, `Pair`, ...) are turned into maps first, so their
 * fields are redacted like any other; one that cannot be turned into plain data is replaced by [UNREADABLE]: its
 * text would carry values without the keys that say what they are.
 */
@Component
class Redactor {
    private val mapper = JsonMapper.builder().addModule(kotlinModule()).build()

    fun redact(context: Map<String, Any?>, personalData: Set<String>): Map<String, Any?> {
        // Normalised like the text they are looked for in, or a name with a no-break space or a long dash never matches.
        val names = personalData.map(TextRedaction::normalise)
            .filter { it.length >= MIN_PERSONAL_DATA }.sortedByDescending { it.length }
            // UNICODE_CASE: without it only ASCII letters ignore case, and "JOÃO" is not "João".
            .map { Pattern.compile(Pattern.quote(it), Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE).toRegex() }
        return redactMap(context, names)
    }

    private fun redactValue(value: Any?, names: List<Regex>): Any? = when (value) {
        null, is Boolean, is Enum<*>, is UUID, is TemporalAccessor -> value
        is CharSequence -> TextRedaction.redact(value.toString(), names)
        is Number -> redactNumber(value, names)
        is Map<*, *> -> redactMap(value, names)
        is Iterable<*> -> value.map { redactValue(it, names) }
        is Array<*> -> value.map { redactValue(it, names) }
        is Pair<*, *> -> listOf(redactValue(value.first, names), redactValue(value.second, names))
        is Triple<*, *, *> -> listOf(value.first, value.second, value.third).map { redactValue(it, names) }
        else -> redactValue(asPlainData(value), names)
    }

    private fun redactMap(map: Map<*, *>, names: List<Regex>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(map.size)
        for ((key, child) in map) {
            val name = key.toString()
            val value = when (SensitiveKeys.kind(name)) {
                KeyKind.NAME -> mask(child, NAME_PLACEHOLDER, names)
                // The organization's size (`employees: 120`) is kept; anything else there may be names.
                KeyKind.HEADCOUNT -> if (child is Number) redactNumber(child, names) else mask(child, NAME_PLACEHOLDER, names)
                KeyKind.SECRET -> mask(child, SECRET_PLACEHOLDER, names)
                KeyKind.PLAIN -> redactValue(child, names)
            }
            out[uniqueKey(out, TextRedaction.redact(name, names))] = value
        }
        return out
    }

    /** Everything under a name or secret key: every value becomes [placeholder], whatever the container. */
    private fun mask(value: Any?, placeholder: String, names: List<Regex>): Any? = when (value) {
        null, is Boolean -> value
        is Map<*, *> -> LinkedHashMap<String, Any?>().also { out ->
            for ((key, child) in value) {
                out[uniqueKey(out, TextRedaction.redact(key.toString(), names))] = mask(child, placeholder, names)
            }
        }
        is Iterable<*> -> value.map { mask(it, placeholder, names) }
        is Array<*> -> value.map { mask(it, placeholder, names) }
        is Pair<*, *>, is Triple<*, *, *> -> mask(redactValue(value, names), placeholder, names)
        is CharSequence, is Number, is Enum<*>, is UUID, is TemporalAccessor -> placeholder
        else -> mask(asPlainData(value), placeholder, names)
    }

    /** A number stays a number unless it is written like a NIF or a phone number. */
    private fun redactNumber(value: Number, names: List<Regex>): Any {
        val digits = when (value) {
            is Int, is Long, is Short, is Byte, is BigInteger -> value.toString()
            is BigDecimal -> value.stripTrailingZeros().toPlainString()
            is Double, is Float -> value.toDouble().takeIf { it % 1.0 == 0.0 && kotlin.math.abs(it) < MAX_EXACT }
                ?.toLong()?.toString() ?: return value
            else -> value.toString()
        }
        val redacted = TextRedaction.redact(digits, names)
        return if (redacted == digits) value else redacted
    }

    /** Maps, lists and plain values for an object of another type; [UNREADABLE] when Jackson cannot convert it. */
    private fun asPlainData(value: Any): Any? =
        runCatching { mapper.convertValue(value, Any::class.java) }.getOrNull()
            ?.takeUnless { it::class == value::class }
            ?: UNREADABLE

    /** Two keys redacted to the same text (two emails as keys) must not overwrite each other. */
    private fun uniqueKey(map: Map<String, Any?>, key: String): String {
        if (key !in map) return key
        var n = 2
        while ("$key#$n" in map) n++
        return "$key#$n"
    }

    private companion object {
        const val UNREADABLE = "<unreadable>"
        const val MIN_PERSONAL_DATA = 3
        /** Doubles above this are not exact integers, so they cannot be a NIF or phone number written as a number. */
        const val MAX_EXACT = 1e15
    }
}
