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
 * Every pattern runs in linear time over the text: every repetition is bounded.
 */
internal object TextRedaction {

    fun redact(text: String, names: List<Regex>): String {
        // Known names first: a placeholder such as <email> must not be matched by a short name afterwards.
        var out = names.fold(normalise(text)) { acc, name -> name.replace(acc, NAME_PLACEHOLDER) }
        out = SECRETS.fold(out) { acc, secret -> secret.replace(acc, SECRET_PLACEHOLDER) }
        out = SecretAssignments.redact(out)
        out = Ibans.redact(out)
        out = EMAIL.replace(out, "<email>")
        out = outsideUuids(out, NIF) { if (isNif(digitsOf(it))) "<nif>" else it }
        return outsideUuids(out, PHONE) { "<phone>" }
    }

    /** [pattern] replaced by [replacement], except inside a UUID: a run of its digits is not a number of a person. */
    private fun outsideUuids(text: String, pattern: Regex, replacement: (String) -> String): String {
        val ids = UUIDS.findAll(text).map { it.range }.toList()
        return pattern.replace(text) { match ->
            val inside = ids.any { match.range.first >= it.first && match.range.last <= it.last }
            if (inside) match.value else replacement(match.value)
        }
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

    private fun digitsOf(text: String): String = text.filter { it in '0'..'9' }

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
        // user:password in a URL, up to the last "@": a password may hold one, and "/" too. A number followed by "/"
        // after the colon is a port, so "host:8080/a@b" is left to the first pattern, which stops at the path.
        Regex("(?<=://)[^\\s/:@]{1,256}:(?!\\d{1,5}/)[^\\s\"<>]{1,256}(?=@)"),
        Regex("(?<=://)[^\\s/:@]{1,256}:[^\\s/]{1,256}(?=@)"),
        // The same without a scheme (`user:password@host:5432/db`): only before a host with a port or a path, so that
        // "para:ana@x.pt" stays an email.
        Regex(
            "(?<![\\p{L}\\p{N}._%+/:@-])[\\w.-]{1,64}:[^\\s\"<>]{1,128}(?=@[\\p{L}\\p{N}.-]{1,253}(?::\\d{1,5}(?!\\d)|/))",
        ),
    )
    private val UUIDS = Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b")
    // Bounded (RFC 5321 limits): an unbounded run before "@" makes a long text without "@" take quadratic time.
    // Letters of any script: "joão@x.pt" is one address, not "jo" plus a leaked "ão@x.pt".
    private val EMAIL = Regex("[\\p{L}\\p{N}._%+-]{1,64}@[\\p{L}\\p{N}.-]{1,253}\\.\\p{L}{2,63}")

    // Digits are read only in the groupings people write, never with a separator between any two of them: that would
    // take "2026-12-02 10:30" for a phone. A dot next to more digits means an IP address or a version, not either.
    private const val NOT_AFTER_DOTTED = "(?<!\\d)(?<!\\d\\.)"
    private const val NOT_BEFORE_DOTTED = "(?!\\d)(?!\\.\\d)"
    // A dot, a hyphen, or up to three blanks: tabs and line breaks are what a paste from a table gives.
    private const val SEP = "(?:[.-]|\\s{1,3})?"

    // 9 digits, together or 3-3-3; the check digit decides.
    private val NIF = Regex("$NOT_AFTER_DOTTED(?<!\\+)[1-9]\\d{2}$SEP\\d{3}$SEP\\d{3}$NOT_BEFORE_DOTTED")

    // 9 digits starting with 2 or 9: together, 3-3-3, 2-3-2-2 or 3-2-2-2, with an optional +351 / 00351. The first
    // three may be in brackets: "(912) 345 678".
    private const val FIRST_GROUPED = "[29]\\d{2}$SEP\\d{3}$SEP\\d{3}"
    private const val FIRST_BRACKETED = "\\([29]\\d{2}\\)$SEP\\d{3}$SEP\\d{3}"
    private const val OTHER_GROUPS = "[29](?:\\d$SEP\\d{3}$SEP\\d{2}$SEP\\d{2}|\\d{2}$SEP\\d{2}$SEP\\d{2}$SEP\\d{2})"
    private val PHONE = Regex(
        "(?:(?:\\+|\\b00)351$SEP|$NOT_AFTER_DOTTED)(?:$FIRST_GROUPED|$FIRST_BRACKETED|$OTHER_GROUPS)$NOT_BEFORE_DOTTED",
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
