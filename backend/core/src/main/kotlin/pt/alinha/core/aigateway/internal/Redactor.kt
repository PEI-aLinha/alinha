package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component

/**
 * Removes personal data and secrets from an AI context before it leaves the core (RNF13). Applies to every string,
 * map keys included, at any depth; numbers, booleans and null are kept.
 *
 * Patterns find secrets, IBANs (mod-97 checked), emails, NIFs (check digit checked) and Portuguese phone numbers.
 * Names cannot be found by a pattern: a value under a name key is replaced whole, and so is every entry of
 * `personalData` the caller knows belongs to a person.
 */
@Component
class Redactor {

    fun redact(context: Map<String, Any?>, personalData: Set<String>): Map<String, Any?> {
        val names = personalData.filter { it.length >= MIN_PERSONAL_DATA }.sortedByDescending { it.length }
            .map { Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }
        @Suppress("UNCHECKED_CAST")
        return redactValue(context, names) as Map<String, Any?>
    }

    private fun redactValue(value: Any?, names: List<Regex>): Any? = when (value) {
        is String -> redactText(value, names)
        is Map<*, *> -> value.entries.associate { (key, child) ->
            val name = key.toString()
            redactText(name, names) to when {
                child == null -> null
                NAME_KEY.containsMatchIn(name) && child is String -> NAME
                SECRET_KEY.containsMatchIn(name) && child is String -> SECRET
                else -> redactValue(child, names)
            }
        }
        is Iterable<*> -> value.map { redactValue(it, names) }
        is Array<*> -> value.map { redactValue(it, names) }
        else -> value
    }

    private fun redactText(text: String, names: List<Regex>): String {
        // Known names first: a placeholder such as <email> must not be matched by a short name afterwards.
        var out = names.fold(text) { acc, name -> name.replace(acc, NAME) }
        out = SECRETS.fold(out) { acc, secret -> secret.replace(acc, SECRET) }
        out = SECRET_ASSIGNMENT.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}$SECRET" }
        out = IBAN_CANDIDATE.replace(out, ::redactIban)
        out = EMAIL.replace(out, "<email>")
        out = NIF.replace(out) { if (isNif(it.groupValues.drop(1).joinToString(""))) "<nif>" else it.value }
        return PHONE.replace(out, "<phone>")
    }

    /**
     * For a country with a known IBAN length, exactly that many characters (spaces aside) must form a valid IBAN; the
     * rest of the candidate (e.g. a following word) is kept. Trying every shorter prefix instead would find a "valid"
     * one in about 1 of 97 random strings. Other countries: the whole candidate.
     */
    private fun redactIban(match: MatchResult): String {
        val candidate = match.value
        val length = IBAN_LENGTHS[candidate.substring(0, 2)] ?: candidate.count { it != ' ' }
        var taken = 0
        val end = candidate.indexOfFirst { it != ' ' && ++taken == length }
        if (end < 0 || length !in MIN_IBAN..MAX_IBAN) return candidate
        return if (ibanChecks(candidate.substring(0, end + 1).replace(" ", ""))) {
            "<iban>" + candidate.substring(end + 1)
        } else {
            candidate
        }
    }

    private companion object {
        const val NAME = "<name>"
        const val SECRET = "<secret>"
        const val MIN_PERSONAL_DATA = 3
        const val MIN_IBAN = 15
        const val MAX_IBAN = 34

        val NAME_KEY = Regex("(?i)(full_?|first_?|last_?|contact_?)?name|responsible|owner|person")
        val SECRET_KEY = Regex("(?i)password|passwd|secret|token|api_?key|access_?token|client_?secret")

        val SECRETS = listOf(
            Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
            Regex("\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+"),
            Regex("(?i)\\bbearer\\s+[\\w.~+/=-]+"),
            Regex("\\b(?:sk|pk|rk)-[A-Za-z0-9_-]{16,}"),
            Regex("\\bgh[pousr]_[A-Za-z0-9]{36,}"),
            Regex("\\bAKIA[0-9A-Z]{16}\\b"),
            Regex("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
        )
        val SECRET_ASSIGNMENT = Regex("(?i)\\b(password|passwd|secret|token|api[_-]?key)(\\s*[:=]\\s*)[^\\s,;]+")

        /** ISO 13616 registry lengths of the countries a Portuguese SME is most likely to deal with. */
        val IBAN_LENGTHS = mapOf(
            "PT" to 25, "ES" to 24, "FR" to 27, "DE" to 22, "IT" to 27, "GB" to 22, "IE" to 22, "NL" to 18,
            "BE" to 16, "LU" to 20, "CH" to 21, "AT" to 20, "PL" to 28, "SE" to 24, "DK" to 18, "FI" to 18,
            "NO" to 15, "GR" to 27, "CZ" to 24, "RO" to 24, "HU" to 28, "BR" to 29,
        )
        val IBAN_CANDIDATE =Regex("\\b[A-Z]{2}\\d{2}(?: ?[A-Z0-9]){11,30}")
        // Bounded (RFC 5321 limits): an unbounded run before "@" makes a long text without "@" take quadratic time.
        val EMAIL = Regex("[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,253}\\.[A-Za-z]{2,63}")
        // 9 digits, optionally in groups of 3; the first digit is one a NIF can start with (4: non-residents,
        // 7: inheritances and other entities). The check digit decides whether it is a NIF at all.
        // The groups may be separated by a space, a dot, a tab or a hyphen: people write `912 345 678` and
        // `912.345.678` alike, and a separator left out let the number through unredacted.
        val NIF = Regex("(?<![\\d+])([1-9]\\d{2})[ .\\t-]?(\\d{3})[ .\\t-]?(\\d{3})(?!\\d)")
        val PHONE = Regex("(?:(?:\\+|\\b00)351 ?)?(?<!\\d)[29]\\d{2}[ .\\t-]?\\d{3}[ .\\t-]?\\d{3}(?!\\d)")
    }
}

/** Portuguese NIF check digit (mod 11, weights 9..2). */
internal fun isNif(digits: String): Boolean {
    if (digits.length != 9 || !digits.all(Char::isDigit)) return false
    val sum = (0 until 8).sumOf { (digits[it] - '0') * (9 - it) }
    val remainder = sum % 11
    val check = if (remainder < 2) 0 else 11 - remainder
    return check == digits[8] - '0'
}

/** ISO 13616: move the first 4 characters to the end, letters to 10..35, and the number mod 97 must be 1. */
internal fun ibanChecks(iban: String): Boolean {
    val rearranged = iban.substring(4) + iban.substring(0, 4)
    var mod = 0
    for (c in rearranged) {
        val value = when (c) {
            in '0'..'9' -> c - '0'
            in 'A'..'Z' -> c - 'A' + 10
            else -> return false
        }
        mod = if (value >= 10) (mod * 100 + value) % 97 else (mod * 10 + value) % 97
    }
    return mod == 1
}
