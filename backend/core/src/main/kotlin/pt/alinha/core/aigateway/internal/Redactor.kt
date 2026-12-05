package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.math.BigDecimal
import java.math.BigInteger
import java.text.Normalizer

/**
 * Removes personal data and secrets from an AI context before it leaves the core (RNF13). Applies to every string,
 * map keys included, at any depth.
 *
 * Text is normalised first (full-width forms and other scripts' digits, non-breaking spaces, one kind of dash), so a formatting trick does
 * not hide a value. Patterns find secrets, IBANs (mod-97 checked, any case, glued to a word), emails, NIFs (check digit
 * checked, with spaces, dots or dashes) and Portuguese phone numbers. Names cannot be found by a pattern: whatever sits
 * under a key that names a person is replaced whole, and so is whatever sits under a key that names a secret, at any
 * depth. Keys are matched by their words (`responsibleName`, `dbPassword`, `palavra-passe`), in English and
 * Portuguese. A number is read as text: a NIF or a phone number stored as a JSON number is redacted, other numbers
 * are kept. Objects that are not plain data (data classes, pairs) are read as the map or list Jackson makes of them,
 * so nothing escapes just because of its type.
 */
@Component
class Redactor {
    private val mapper = JsonMapper.builder().addModule(kotlinModule()).build()

    fun redact(context: Map<String, Any?>, personalData: Set<String>): Map<String, Any?> {
        val names = personalData.map(::normalise).filter { it.length >= MIN_PERSONAL_DATA }.sortedByDescending { it.length }
            .map { Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }
        @Suppress("UNCHECKED_CAST")
        return redactValue(context, names) as Map<String, Any?>
    }

    private fun redactValue(value: Any?, names: List<Regex>): Any? = when (value) {
        null, is Boolean -> value
        is String -> redactText(value, names)
        is Number -> redactNumber(value, names)
        is Map<*, *> -> redactMap(value, names)
        is Iterable<*> -> value.map { redactValue(it, names) }
        is Array<*> -> value.map { redactValue(it, names) }
        is Pair<*, *> -> listOf(redactValue(value.first, names), redactValue(value.second, names))
        is Triple<*, *, *> -> listOf(redactValue(value.first, names), redactValue(value.second, names), redactValue(value.third, names))
        is Enum<*> -> redactText(value.name, names)
        is CharSequence, is Char -> redactText(value.toString(), names)
        else -> redactValue(plainData(value), names)
    }

    /** A number is kept unless its digits read as personal data (a NIF or a phone number sent as a JSON number). */
    private fun redactNumber(number: Number, names: List<Regex>): Any {
        val text = when (number) {
            is BigDecimal -> number.toPlainString()
            is BigInteger, is Long, is Int, is Short, is Byte -> number.toString()
            else -> return number
        }
        val redacted = redactText(text, names)
        return if (redacted == text) number else redacted
    }

    /** The map or list Jackson makes of an object that is not plain data; its text when it cannot. */
    private fun plainData(value: Any): Any = try {
        mapper.convertValue(value, Any::class.java) ?: value.toString()
    } catch (_: RuntimeException) {
        value.toString()
    }

    private fun redactMap(map: Map<*, *>, names: List<Regex>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, child) in map) {
            val keyText = key.toString()
            val replacement = when {
                child == null -> null
                isNameKey(keyText) -> NAME
                isSecretKey(keyText) && child !is Boolean -> SECRET
                else -> redactValue(child, names)
            }
            out[uniqueKey(out, redactText(keyText, names))] = replacement
        }
        return out
    }

    /** Two keys that redact to the same text (two emails) must not collapse into one entry: data would vanish. */
    private fun uniqueKey(existing: Map<String, Any?>, key: String): String {
        if (key !in existing) return key
        return generateSequence(2) { it + 1 }.map { "$key ($it)" }.first { it !in existing }
    }

    private fun redactText(raw: String, names: List<Regex>): String {
        val text = normalise(raw)
        // Known names first: a placeholder such as <email> must not be matched by a short name afterwards.
        var out = names.fold(text) { acc, name -> name.replace(acc, NAME) }
        out = SECRETS.fold(out) { acc, secret -> secret.replace(acc, SECRET) }
        out = SECRET_ASSIGNMENT.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}$SECRET" }
        out = IBAN_CANDIDATE.replace(out, ::redactIban)
        out = EMAIL.replace(out, "<email>")
        out = NIF.replace(out) { if (isNif(it.value.filter(Char::isDigit))) "<nif>" else it.value }
        return PHONE.replace(out, "<phone>")
    }

    /**
     * For a country with a known IBAN length, exactly that many characters (spaces and dashes aside) must form a valid
     * IBAN; the rest of the candidate (e.g. a following word) is kept. Trying every shorter prefix instead would find
     * a "valid" one in about 1 of 97 random strings. Other countries: the whole candidate.
     */
    private fun redactIban(match: MatchResult): String {
        val candidate = match.value
        val isSeparator = { c: Char -> c == ' ' || c == '-' }
        val length = IBAN_LENGTHS[candidate.substring(0, 2).uppercase()] ?: candidate.count { !isSeparator(it) }
        var taken = 0
        val end = candidate.indexOfFirst { !isSeparator(it) && ++taken == length }
        if (end < 0 || length !in MIN_IBAN..MAX_IBAN) return candidate
        return if (ibanChecks(candidate.substring(0, end + 1).filterNot(isSeparator).uppercase())) {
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

        /**
         * One character in, one out, so the text is only changed where a trick needs undoing: full-width forms and other
         * scripts' digits become ASCII, every kind of space a plain space, every dash a hyphen. (NFKC would also turn
         * "n.º" into "n.o" in the legal text the drafts quote.)
         */
        fun normalise(text: String): String = buildString(text.length) {
            for (c in text) {
                append(
                    when {
                        c in '\uFF01'..'\uFF5E' -> c - 0xFEE0
                        c.isDigit() && c !in '0'..'9' -> '0' + c.digitToInt()
                        c != ' ' && Character.isSpaceChar(c) -> ' '
                        c in '\u2010'..'\u2015' || c == '\u2212' -> '-'
                        else -> c
                    },
                )
            }
        }

        /** The words of a key: camelCase, snake_case, kebab-case or spaces, without accents, in lower case. */
        fun words(key: String): List<String> =
            Normalizer.normalize(key, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
                .replace(Regex("([a-z\\d])([A-Z])"), "$1 $2").lowercase()
                .split(Regex("[^a-z\\d]+")).filter(String::isNotEmpty)

        /** Words that make a key name a person, in English and Portuguese (pt-PT). */
        val PERSON_WORDS = setOf(
            "responsible", "responsavel", "owner", "proprietario", "dono", "person", "pessoa", "contact", "contacto",
            "author", "autor", "employee", "funcionario", "colaborador", "manager", "gestor", "assignee", "atribuido",
        )
        val NAME_WORDS = setOf("name", "nome")
        val NAME_MODIFIERS = setOf("full", "first", "last", "middle", "user", "display", "complete", "completo", "primeiro", "ultimo", "apelido")

        fun isNameKey(key: String): Boolean {
            val words = words(key)
            if (words.any { it in PERSON_WORDS }) return true
            return words.any { it in NAME_WORDS } && words.all { it in NAME_WORDS || it in NAME_MODIFIERS }
        }

        val SECRET_WORDS = setOf(
            "password", "passwd", "pwd", "passphrase", "passe", "senha", "secret", "segredo", "token", "credential",
            "credentials", "credencial", "credenciais", "apikey", "pin",
        )
        val KEY_QUALIFIERS = setOf("api", "private", "secret", "access", "signing", "encryption", "client", "chave", "privada")

        fun isSecretKey(key: String): Boolean {
            val words = words(key)
            if (words.any { it in SECRET_WORDS }) return true
            val keyAt = words.indexOfFirst { it == "key" }
            return keyAt > 0 && words[keyAt - 1] in KEY_QUALIFIERS || words.zipWithNext().any { (a, b) -> a == "chave" && b == "privada" }
        }

        val SECRETS = listOf(
            Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
            Regex("\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+"),
            Regex("(?i)\\b(?:bearer|basic)\\s+[\\w.~+/=-]+"),
            Regex("\\b(?:sk|pk|rk)-[A-Za-z0-9_-]{16,}"),
            Regex("\\b(?:sk|pk|rk)_(?:live|test)_[A-Za-z0-9]{10,}"),
            Regex("\\bgh[pousr]_[A-Za-z0-9]{36,}"),
            Regex("\\bglpat-[A-Za-z0-9_-]{20,}"),
            Regex("\\bAIza[0-9A-Za-z_-]{35}"),
            Regex("\\bAKIA[0-9A-Z]{16}\\b"),
            Regex("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
        )
        val SECRET_ASSIGNMENT = Regex(
            "(?i)\\b(password|passwd|pwd|passphrase|senha|palavra[- ]passe|secret|segredo|token|api[_-]?key)(\\s*[:=]\\s*)[^\\s,;]+",
        )

        /** ISO 13616 registry lengths of the countries a Portuguese SME is most likely to deal with. */
        val IBAN_LENGTHS = mapOf(
            "PT" to 25, "ES" to 24, "FR" to 27, "DE" to 22, "IT" to 27, "GB" to 22, "IE" to 22, "NL" to 18,
            "BE" to 16, "LU" to 20, "CH" to 21, "AT" to 20, "PL" to 28, "SE" to 24, "DK" to 18, "FI" to 18,
            "NO" to 15, "GR" to 27, "CZ" to 24, "RO" to 24, "HU" to 28, "BR" to 29,
        )
        // Any case, spaces or dashes between characters, and no word boundary before it: "IBANPT50..." is an IBAN too.
        // The mod-97 check keeps the false positives out.
        val IBAN_CANDIDATE = Regex("[A-Za-z]{2}\\d{2}(?:[ -]?[A-Za-z0-9]){11,30}")
        // Bounded (RFC 5321 limits): an unbounded run before "@" makes a long text without "@" take quadratic time.
        // Letters of any script, so "joão@x.pt" is not cut at the "ã".
        val EMAIL = Regex("[\\p{L}\\p{N}._%+-]{1,64}@[\\p{L}\\p{N}.-]{1,253}\\.\\p{L}{2,63}")
        // 9 digits, with a space, dot or dash between any two; the check digit decides (NIFs start with 1 to 9).
        val NIF = Regex("(?<![\\d+])[1-9](?:[ .-]?\\d){8}(?!\\d)")
        val PHONE = Regex("(?:(?:\\+|\\b00)351[ .-]?)?(?<!\\d)[29](?:[ .-]?\\d){8}(?!\\d)")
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
