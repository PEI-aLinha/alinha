package pt.alinha.core.aigateway.internal

/**
 * Finds IBANs in free text. Only countries with a known length are read: the ISO 13616 registry, plus the countries
 * that use IBANs outside it and do business with Portugal. With the length known, whatever follows the IBAN (a word,
 * another IBAN) cannot hide it.
 */
internal object Ibans {

    /**
     * Tries every place where an IBAN can start (two letters, two digits), each with its own bounded candidate, so one
     * glued to other letters (`IBANPT50…`, `XX12PT50…`), far into a long run or right after another IBAN is still
     * found. Exactly the country's number of characters (separators aside) must form a valid IBAN; the rest is kept.
     */
    fun redact(text: String): String {
        val out = StringBuilder(text.length)
        var copied = 0
        for (found in START.findAll(text)) {
            val start = found.range.first
            if (start < copied) continue
            val length = LENGTHS[found.value.take(2).uppercase()] ?: continue
            val candidate = CANDIDATE.matchAt(text, start) ?: continue
            val end = end(candidate.value, length) ?: continue
            out.append(text, copied, start).append("<iban>")
            copied = start + end
        }
        return out.append(text, copied, text.length).toString()
    }

    /** The end (exclusive) of a valid IBAN of [length] characters at the start of [candidate], or null. */
    private fun end(candidate: String, length: Int): Int? {
        var taken = 0
        val last = candidate.indexOfFirst { !isSeparator(it) && ++taken == length }
        if (last < 0) return null
        val iban = candidate.substring(0, last + 1).filterNot(::isSeparator).uppercase()
        return if (ibanChecks(iban)) last + 1 else null
    }

    private fun isSeparator(c: Char) = c == '-' || c.isWhitespace()

    /** "PT25 AE23 ..." read as country to length. */
    private val LENGTHS: Map<String, Int> = (
        // ISO 13616 registry
        "AD24 AE23 AL28 AT20 AZ28 BA20 BE16 BG22 BH22 BI27 BR29 BY28 CH21 CR22 CY28 CZ24 DE22 DJ27 DK18 DO28 " +
            "EE20 EG29 ES24 FI18 FK18 FO18 FR27 GB22 GE22 GI23 GL18 GR27 GT28 HN28 HR21 HU28 IE22 IL23 IQ23 IS26 " +
            "IT27 JO30 KW30 KZ20 LB28 LC32 LI21 LT20 LU20 LV21 LY25 MC27 MD24 ME22 MK19 MN20 MR27 MT31 MU30 NI28 " +
            "NL18 NO15 OM23 PK24 PL28 PS29 PT25 QA29 RO24 RS22 RU33 SA24 SC31 SD18 SE24 SI19 SK24 SM27 SO23 ST25 " +
            "SV28 TL23 TN24 TR26 UA29 VA22 VG24 XK20 YE30 " +
            // Outside the registry: Angola, Cabo Verde, Guinea-Bissau, Mozambique
            "AO25 CV25 GW25 MZ25"
        ).split(" ").associate { it.take(2) to it.drop(2).toInt() }

    // No word boundary before it: an IBAN glued to a word ("IBANPT50…") is still a candidate. Between two characters:
    // a hyphen, or up to three blanks (a tab or a line break from a pasted table).
    private val CANDIDATE = Regex("(?i)[A-Z]{2}\\d{2}(?:(?:-|\\s{1,3})?[A-Z0-9]){11,30}")
    private val START = Regex("(?i)[A-Z]{2}\\d{2}")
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
