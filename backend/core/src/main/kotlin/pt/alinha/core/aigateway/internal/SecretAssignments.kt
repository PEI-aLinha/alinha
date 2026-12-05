package pt.alinha.core.aigateway.internal

/**
 * Finds secrets given as `key=value` or `key: value` in free text: `.env` lines (`DB_PASSWORD=…`), JSON
 * (`"password": "…"`, escaped or not), YAML, properties and prose. The key is read like a map key ([SensitiveKeys]);
 * only the value is replaced.
 */
internal object SecretAssignments {

    // The key alone, never the value: in `url=https://x?token=abc` the second key is found inside the first value.
    // It starts where a run of key characters starts, so a long run is read only once.
    private val KEY = Regex(
        "(?<![\\p{L}\\p{N}_.-])([\\p{L}\\p{N}_.-]{1,128})(?:\\\\?[\"'])?\\s{0,8}[:=]\\s{0,8}",
    )
    // A quoted value is taken whole, spaces and commas included; an unquoted one ends at the first of them.
    private val VALUE = Regex("\\\\\"[^\"\\n]{1,1024}?\\\\\"|\"[^\"\\n]{1,1024}\"|'[^'\\n]{1,1024}'|[^\\s,;]+")

    fun redact(text: String): String {
        val out = StringBuilder(text.length)
        var copied = 0
        for (found in KEY.findAll(text)) {
            val start = found.range.last + 1
            if (start < copied || !namesASecret(found.groupValues[1])) continue
            val value = VALUE.matchAt(text, start) ?: continue
            out.append(text, copied, start).append(SECRET_PLACEHOLDER)
            copied = value.range.last + 1
        }
        return out.append(text, copied, text.length).toString()
    }

    /** `pass` is a secret only as the last word of a key (`SMTP_PASS`), and only in text. */
    private fun namesASecret(key: String): Boolean =
        SensitiveKeys.kind(key) == KeyKind.SECRET || SensitiveKeys.words(key).lastOrNull() == "pass"
}
