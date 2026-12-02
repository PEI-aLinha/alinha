package pt.alinha.core.aigateway.internal

import java.text.Normalizer

internal const val NAME_PLACEHOLDER = "<name>"
internal const val SECRET_PLACEHOLDER = "<secret>"

/**
 * Finds personal data and secrets inside free text (RNF13). The text is normalised first, so other ways of writing
 * the same number match too: Unicode digits (full-width, Arabic-Indic, mathematical, ...) become ASCII, every Unicode
 * space becomes a space, every dash a hyphen, and invisible format characters (zero-width space, soft hyphen, word
 * joiner, ...) are dropped, and decomposed accents are composed (NFC). Only those characters change; the rest of the
 * text is kept as it was.
 *
 * Every pattern runs in linear time over the text: runs are bounded, and no pattern nests repetitions.
 */
internal object TextRedaction {

    fun redact(text: String, names: List<Regex>): String {
        // Known names first: a placeholder such as <email> must not be matched by a short name afterwards.
        var out = names.fold(normalise(text)) { acc, name -> name.replace(acc, NAME_PLACEHOLDER) }
        out = SECRETS.fold(out) { acc, secret -> secret.replace(acc, SECRET_PLACEHOLDER) }
        out = SECRET_ASSIGNMENT.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}$SECRET_PLACEHOLDER" }
        out = redactIbans(out)
        out = EMAIL.replace(out, "<email>")
        out = NIF.replace(out) { if (isNif(digitsOf(it.value))) "<nif>" else it.value }
        return PHONE.replace(out, "<phone>")
    }

    /**
     * ASCII digits, plain spaces and hyphens in place of their Unicode variants, and no format characters. By code
     * point: some digits are outside the BMP. Untouched text is returned as is.
     */
    fun normalise(raw: String): String {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (text.codePoints().allMatch { point -> normalised(point).let { it != null && it == point } }) return text
        val out = StringBuilder(text.length)
        text.codePoints().forEach { point -> normalised(point)?.let { out.appendCodePoint(it) } }
        return out.toString()
    }

    /** What [point] is written as after normalising: itself, an ASCII equivalent, or null when it is dropped. */
    private fun normalised(point: Int): Int? {
        val type = Character.getType(point)
        return when {
            Character.isDigit(point) -> '0'.code + Character.digit(point, 10)
            type == Character.FORMAT.toInt() -> null
            type == Character.SPACE_SEPARATOR.toInt() -> ' '.code
            type == Character.DASH_PUNCTUATION.toInt() || point == '−'.code -> '-'.code
            else -> point
        }
    }

    /**
     * Tries every place where an IBAN can start (two letters, two digits), each with its own bounded candidate, so one
     * glued to other letters (`IBANPT50…`, `XX12PT50…`), far into a long run or right after another IBAN is still
     * found. For a country with a known IBAN length, exactly that many characters (separators aside) must form a valid
     * IBAN; the rest is kept. Other countries: the whole candidate, only where a run of candidates begins.
     */
    private fun redactIbans(text: String): String {
        val out = StringBuilder(text.length)
        var copied = 0
        var runEnd = 0
        for (found in IBAN_START.findAll(text)) {
            val start = found.range.first
            if (start < copied) continue
            val candidate = IBAN_CANDIDATE.matchAt(text, start) ?: continue
            val startsRun = start >= runEnd
            if (startsRun) runEnd = candidate.range.last + 1
            val end = ibanEnd(candidate.value, startsRun) ?: continue
            out.append(text, copied, start).append("<iban>")
            copied = start + end
            runEnd = copied
        }
        return out.append(text, copied, text.length).toString()
    }

    /** The end (exclusive) of a valid IBAN at the start of [candidate], or null. */
    private fun ibanEnd(candidate: String, startsRun: Boolean): Int? {
        val country = candidate.substring(0, 2).uppercase()
        val length = IBAN_LENGTHS[country]
            ?: if (startsRun) candidate.count { it !in IBAN_SEPARATORS } else return null
        if (length !in MIN_IBAN..MAX_IBAN) return null
        var taken = 0
        val last = candidate.indexOfFirst { it !in IBAN_SEPARATORS && ++taken == length }
        if (last < 0) return null
        val iban = candidate.substring(0, last + 1).filter { it !in IBAN_SEPARATORS }.uppercase()
        return if (ibanChecks(iban)) last + 1 else null
    }

    private fun digitsOf(text: String): String = text.filter { it in '0'..'9' }

    private const val MIN_IBAN = 15
    private const val MAX_IBAN = 34
    private const val IBAN_SEPARATORS = " -"

    private val SECRETS = listOf(
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
        Regex("\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+"),
        Regex("(?i)\\bbearer\\s+[\\w.~+/=-]+"),
        // Only what looks like Base64 (a digit, +, /, = or a capital after a small letter): "basic security" stays.
        Regex("(?i:\\bbasic)\\s+(?=[A-Za-z0-9+/]{0,256}?(?:[0-9+/=]|[a-z][A-Z]))[A-Za-z0-9+/]{8,}={0,2}"),
        Regex("\\b(?:sk|pk|rk)-[A-Za-z0-9_-]{16,}"),
        Regex("\\b(?:sk|pk|rk)_(?:live|test)_[A-Za-z0-9]{10,}"),
        Regex("\\bgh[pousr]_[A-Za-z0-9]{36,}"),
        Regex("\\bgithub_pat_[A-Za-z0-9_]{22,}"),
        Regex("\\bglpat-[A-Za-z0-9_-]{20,}"),
        Regex("\\bAIza[0-9A-Za-z_-]{35}"),
        Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        Regex("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
        // user:password in a URL, up to the last "@" before the path: a password may hold one.
        Regex("(?<=://)[^\\s/:@]{1,256}:[^\\s/]{1,256}(?=@)"),
    )
    // A quoted value is taken whole, spaces and commas included; an unquoted one ends at the first of them.
    private val SECRET_ASSIGNMENT = Regex(
        "(?i)\\b(password|passwd|passphrase|palavra-passe|pwd|passe|pass|senha|secret|token|api[_-]?key)(\\s*[:=]\\s*)" +
            "(?:\"[^\"\\n]{1,256}\"|'[^'\\n]{1,256}'|[^\\s,;]+)",
    )

    /** ISO 13616 registry lengths of the countries a Portuguese SME is most likely to deal with. */
    private val IBAN_LENGTHS = mapOf(
        "PT" to 25, "ES" to 24, "FR" to 27, "DE" to 22, "IT" to 27, "GB" to 22, "IE" to 22, "NL" to 18,
        "BE" to 16, "LU" to 20, "CH" to 21, "AT" to 20, "PL" to 28, "SE" to 24, "DK" to 18, "FI" to 18,
        "NO" to 15, "GR" to 27, "CZ" to 24, "RO" to 24, "HU" to 28, "BR" to 29,
    )
    // No word boundary before it: an IBAN glued to a word ("IBANPT50…") is still a candidate.
    private val IBAN_CANDIDATE = Regex("(?i)[A-Z]{2}\\d{2}(?:[ -]?[A-Z0-9]){11,60}")
    private val IBAN_START = Regex("(?i)[A-Z]{2}\\d{2}")

    // Bounded (RFC 5321 limits): an unbounded run before "@" makes a long text without "@" take quadratic time.
    // Letters of any script: "joão@x.pt" is one address, not "jo" plus a leaked "ão@x.pt".
    private val EMAIL = Regex("[\\p{L}\\p{N}._%+-]{1,64}@[\\p{L}\\p{N}.-]{1,253}\\.\\p{L}{2,63}")

    // Digits are read only in the groupings people write, never with a separator between any two of them: that would
    // take "2026-12-02 10:30" for a phone. A dot next to more digits means an IP address or a version, not either.
    private const val NOT_AFTER_DOTTED = "(?<!\\d)(?<!\\d\\.)"
    private const val NOT_BEFORE_DOTTED = "(?!\\d)(?!\\.\\d)"
    private const val SEP = "[ .-]?"

    // 9 digits, together or 3-3-3; the check digit decides.
    private val NIF = Regex("$NOT_AFTER_DOTTED(?<!\\+)[1-9]\\d{2}$SEP\\d{3}$SEP\\d{3}$NOT_BEFORE_DOTTED")

    // 9 digits starting with 2 or 9: together, 3-3-3, 2-3-2-2 or 3-2-2-2, with an optional +351 / 00351.
    private val PHONE = Regex(
        "(?:(?:\\+|\\b00)351$SEP|$NOT_AFTER_DOTTED)[29]" +
            "(?:\\d{2}$SEP\\d{3}$SEP\\d{3}|\\d$SEP\\d{3}$SEP\\d{2}$SEP\\d{2}|\\d{2}$SEP\\d{2}$SEP\\d{2}$SEP\\d{2})" +
            NOT_BEFORE_DOTTED,
    )
}

/** Portuguese NIF check digit (mod 11, weights 9..2). */
internal fun isNif(digits: String): Boolean {
    if (digits.length != 9 || !digits.all { it in '0'..'9' }) return false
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
