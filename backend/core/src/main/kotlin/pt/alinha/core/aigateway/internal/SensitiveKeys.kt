package pt.alinha.core.aigateway.internal

import java.text.Normalizer

/** What a context key says about its value: a person's name, a secret, or nothing in particular. */
internal enum class KeyKind { NAME, SECRET, PLAIN }

/**
 * Classifies a map key by its words, whatever the spelling: camelCase, snake_case, kebab-case, upper case, accents
 * and Portuguese synonyms (`responsibleName`, `nome_completo`, `responsável`, `palavra-passe`, `GITHUB_TOKEN`).
 */
internal object SensitiveKeys {
    private val WORD = Regex("[A-Z]?[a-z]+|[A-Z]+(?![a-z])|\\d+")
    private val MARKS = Regex("\\p{M}+")

    private val NAME_WORDS = setOf(
        "name", "names", "fullname", "firstname", "lastname", "surname", "username", "nome", "nomes", "apelido",
        "apelidos", "responsible", "responsavel", "owner", "dono", "person", "pessoa", "titular", "author", "autor",
        "assignee",
    )
    private val SECRET_WORDS = setOf(
        "password", "passwd", "pwd", "passphrase", "passe", "senha", "secret", "secrets", "segredo", "token",
        "credential", "credentials", "credencial", "credenciais", "apikey",
    )
    /** Two words that are a secret together, though neither is alone (`api key`, `private key`). */
    private val SECRET_PAIRS = setOf("api" to "key", "private" to "key", "access" to "key", "secret" to "key", "chave" to "api")

    fun kind(key: String): KeyKind {
        val words = words(key)
        return when {
            words.any { it in SECRET_WORDS } || words.zipWithNext().any { it in SECRET_PAIRS } -> KeyKind.SECRET
            words.any { it in NAME_WORDS } -> KeyKind.NAME
            else -> KeyKind.PLAIN
        }
    }

    private fun words(key: String): List<String> {
        val plain = MARKS.replace(Normalizer.normalize(key, Normalizer.Form.NFD), "")
        return WORD.findAll(plain).map { it.value.lowercase() }.toList()
    }
}
