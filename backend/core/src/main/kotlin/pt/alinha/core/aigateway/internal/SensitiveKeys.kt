package pt.alinha.core.aigateway.internal

import java.text.Normalizer

/**
 * What a context key says about its value: a person's name, a secret, how many people there are, or nothing in
 * particular.
 */
internal enum class KeyKind { NAME, SECRET, HEADCOUNT, PLAIN }

/**
 * Classifies a map key by its words, whatever the spelling: camelCase, snake_case, kebab-case, upper case, accents
 * and Portuguese synonyms (`responsibleName`, `nome_completo`, `responsável`, `palavra-passe`, `GITHUB_TOKEN`).
 *
 * A bare "name" is a person's unless the key says it names a thing ([THING_WORDS]: `assetName`, `nome_ficheiro`):
 * an unknown qualifier (`clientName`) is still redacted.
 */
internal object SensitiveKeys {
    private val WORD = Regex("[A-Z]?[a-z]+|[A-Z]+(?![a-z])|\\d+")
    private val MARKS = Regex("\\p{M}+")

    /** Words that alone say the value is about a person. */
    private val PERSON_WORDS = setOf(
        "fullname", "firstname", "lastname", "surname", "username", "apelido", "apelidos", "responsible",
        "responsavel", "responsaveis", "owner", "dono", "person", "people", "pessoa", "titular", "author", "autor",
        "autores", "assignee", "gestor", "gestores", "colaborador", "colaboradores", "contact", "contacto",
        "morada", "address", "addresses", "birth", "birthday", "birthdate", "nascimento", "proprietario",
        "proprietaria", "manager", "employee", "funcionario", "funcionaria", "staff", "worker", "trabalhador",
        "trabalhadora", "trabalhadores",
    )
    /** An `ipAddress` or a `mac_address` is a machine's, not a person's. */
    private val MACHINE_WORDS = setOf("ip", "ips", "mac")
    private val ADDRESS_WORDS = setOf("address", "addresses")
    /** A `packageManager` is a tool, not a person. */
    private val MANAGER_WORDS = setOf("manager", "managers")
    /** People as a group: `employees`, `numberOfEmployees` or `totalColaboradores` is the organization's size. */
    private val GROUP_WORDS = setOf(
        "employees", "funcionarios", "colaboradores", "trabalhadores", "workers", "staff", "people", "pessoas",
        "headcount",
    )
    /**
     * One person of [GROUP_WORDS]: a group only beside [SINGULAR_COUNT_WORDS] and no number word (`employeeCount`,
     * `totalColaborador`). Alone (`employee`), with "of"/"de" (`numeroDeFuncionario`: one employee's number) or with a
     * number word (`employeeNumber`) it is still about a person.
     */
    private val SINGULAR_GROUP_WORDS = setOf(
        "employee", "funcionario", "funcionaria", "colaborador", "trabalhador", "trabalhadora", "worker",
    )
    /** The count words that make a singular group word a head count: "of" and "de" do not. */
    private val SINGULAR_COUNT_WORDS = setOf("count", "total")
    /** What may stand next to [GROUP_WORDS] in a head count key, before or after it (`totalStaff`, `employeesCount`). */
    private val COUNT_WORDS = setOf("count", "total", "of", "de")
    /** A count only before the group (`numberOfEmployees`); after it (`staffNumber`, `employeeNumber`) an identifier. */
    private val NUMBER_WORDS = setOf("number", "numero", "num", "n")
    /** The name of something: a person's, unless the key has one of [THING_WORDS] and none of [CONTACT_WORDS]. */
    private val NAME_WORDS = setOf("name", "names", "nome", "nomes")
    private val CONTACT_WORDS = setOf("contact", "contacto", "user", "utilizador")
    /** What the platform and its plugins name that is not a person. */
    private val THING_WORDS = setOf(
        "framework", "catalogue", "control", "domain", "dominio", "asset", "ativo", "file", "ficheiro", "host",
        "repository", "repositorio", "branch", "package", "service", "servico", "system", "sistema",
    )
    private val SECRET_WORDS = setOf(
        "password", "passwd", "pwd", "passphrase", "passe", "senha", "secret", "secrets", "segredo", "token",
        "credential", "credentials", "credencial", "credenciais", "apikey", "pin",
    )
    /** Two words that are a secret together, though neither is alone (`api key`, `private key`). */
    private val SECRET_PAIRS = setOf(
        "api" to "key", "private" to "key", "access" to "key", "secret" to "key", "signing" to "key",
        "encryption" to "key", "client" to "key", "chave" to "api", "chave" to "privada",
    )

    fun kind(key: String): KeyKind {
        val words = words(key)
        return when {
            namesASecret(words) -> KeyKind.SECRET
            countsPeople(words) -> KeyKind.HEADCOUNT
            words.any { isAboutAPerson(it, words) } -> KeyKind.NAME
            words.any { it in NAME_WORDS } && namesAPerson(words) -> KeyKind.NAME
            else -> KeyKind.PLAIN
        }
    }

    /** A word or pair of words for a secret, in the singular or the plural (`tokens`, `senhas`, `apiKeys`). */
    private fun namesASecret(words: List<String>): Boolean {
        return words.any { it in SECRET_WORDS || it.removeSuffix("s") in SECRET_WORDS } ||
            // Only the second word of a pair can be plural: "access" must keep its own "s".
            words.zipWithNext().any { it in SECRET_PAIRS || (it.first to it.second.removeSuffix("s")) in SECRET_PAIRS }
    }

    /**
     * Only group and count words, with at least one group word: `employees`, `employeesCount`, `numeroDeFuncionarios`,
     * and `employeeCount` (the singular counts only beside `count` or `total`). A number word must come before the first
     * group word.
     */
    private fun countsPeople(words: List<String>): Boolean {
        val singularCounts = words.any { it in SINGULAR_COUNT_WORDS } && words.none { it in NUMBER_WORDS }
        fun isGroup(word: String) = word in GROUP_WORDS || (singularCounts && word in SINGULAR_GROUP_WORDS)
        val group = words.indexOfFirst(::isGroup)
        return group >= 0 && words.withIndex().all { (i, word) ->
            isGroup(word) || word in COUNT_WORDS || (word in NUMBER_WORDS && i < group)
        }
    }

    /** A word about a person, in the singular or the plural (`contactos`, `moradas`). */
    private fun isAboutAPerson(word: String, words: List<String>): Boolean = when {
        word in ADDRESS_WORDS && words.any { it in MACHINE_WORDS } -> false
        word in MANAGER_WORDS && words.any { it in THING_WORDS } -> false
        else -> word in PERSON_WORDS || word.removeSuffix("s") in PERSON_WORDS
    }

    private fun namesAPerson(words: List<String>): Boolean =
        words.none { it in THING_WORDS } || words.any { it in CONTACT_WORDS }

    fun words(key: String): List<String> {
        val plain = MARKS.replace(Normalizer.normalize(key, Normalizer.Form.NFD), "")
        return WORD.findAll(plain).map { it.value.lowercase() }.toList()
    }
}
