package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import pt.alinha.core.aigateway.ClientDataKind
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.Base64

/** Every leak found by the probe in alinha#236 (RNF13): none of these may reach the AI Service. */
class RedactorLeakTest {
    private val redactor = Redactor()
    private val json = JsonMapper.builder().build()

    private fun sent(context: Map<String, Any?>): String = json.writeValueAsString(redactor.redact(context, emptySet()))

    @ParameterizedTest(name = "{0}")
    @MethodSource("textLeaks")
    fun `personal data and secrets written in other ways are redacted`(original: String, placeholder: String) {
        val out = sent(mapOf("notes" to "Dados: $original, fim."))

        assertThat(out).doesNotContain(original).contains(placeholder)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("numberLeaks")
    fun `a NIF or phone stored as a JSON number is redacted`(value: Number, placeholder: String) {
        assertThat(redactor.redact(mapOf("value" to value), emptySet())).isEqualTo(mapOf("value" to placeholder))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nameKeys")
    fun `a value under a name key in other spellings is replaced whole`(key: String) {
        assertThat(redactor.redact(mapOf(key to "Rui Silva"), emptySet())).isEqualTo(mapOf(key to "<name>"))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("secretKeys")
    fun `a value under a secret key in other spellings is replaced whole`(key: String) {
        assertThat(redactor.redact(mapOf(key to "s3cr3t-value"), emptySet())).isEqualTo(mapOf(key to "<secret>"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // Mathematical bold digits, outside the BMP (surrogate pairs).
            "\uD835\uDFD7\uD835\uDFCF\uD835\uDFD0 \uD835\uDFD1\uD835\uDFD2\uD835\uDFD3 \uD835\uDFD4\uD835\uDFD5\uD835\uDFD6",
            // Zero-width space, soft hyphen and word joiner inside the number.
            "912\u200B345\u200B678", "912\u00AD345\u00AD678", "9\u206012 345 678",
        ],
    )
    fun `a phone written with non-BMP digits or invisible characters is still replaced`(phone: String) {
        assertThat(redactor.redact(mapOf("note" to "ligar $phone hoje"), emptySet()))
            .isEqualTo(mapOf("note" to "ligar <phone> hoje"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // No-break space, en dash, zero-width space, decomposed accent.
            "Ana\u00A0Maria Silva", "Ana\u2013Maria Silva", "Ana\u200B Maria Silva", "Joa\u0303o Silva",
        ],
    )
    fun `a known name written with characters that are normalised is still replaced`(name: String) {
        assertThat(redactor.redact(mapOf("note" to "falar com $name hoje"), setOf(name)))
            .isEqualTo(mapOf("note" to "falar com <name> hoje"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["apply basic security controls", "Basic configuration and basic information", "BASIC HYGIENE"])
    fun `the word basic in prose is not taken for a Basic credential`(text: String) {
        assertThat(redactor.redact(mapOf("note" to text), emptySet())).isEqualTo(mapOf("note" to text))
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"correct horse, battery\"", "'correct horse; battery'"])
    fun `a quoted secret is replaced whole`(quoted: String) {
        assertThat(redactor.redact(mapOf("note" to "password=$quoted then"), emptySet()))
            .isEqualTo(mapOf("note" to "password=<secret> then"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["JOÃO ÁVILA", "joão ávila"])
    fun `a known name with accented letters is replaced in any case`(written: String) {
        assertThat(redactor.redact(mapOf("note" to "falar com $written hoje"), setOf("João Ávila")))
            .isEqualTo(mapOf("note" to "falar com <name> hoje"))
    }

    @Test
    fun `a URL password holding an at sign is replaced whole`() {
        assertThat(redactor.redact(mapOf("note" to "git https://user:p@ss@host.test/repo"), emptySet()))
            .isEqualTo(mapOf("note" to "git https://<secret>@host.test/repo"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "frameworkName", "controlName", "assetName", "fileName", "hostName", "domain_name", "nomeDoAtivo",
            "nome_ficheiro", "repositoryNames",
        ],
    )
    fun `the name of a thing stays`(key: String) {
        assertThat(redactor.redact(mapOf(key to "srv-backup"), emptySet())).isEqualTo(mapOf(key to "srv-backup"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "name", "clientName", "employee_name", "nomeDoGestor", "assetOwnerName", "hostContactName",
            "fileAuthorName", "responsavelDoAtivo",
        ],
    )
    fun `any other name key, or one that mentions a person, is still replaced`(key: String) {
        assertThat(redactor.redact(mapOf(key to "Rui Silva"), emptySet())).isEqualTo(mapOf(key to "<name>"))
    }

    @Test
    fun `lists and maps under a name or secret key are replaced throughout`() {
        val context = mapOf(
            "owner" to listOf("Rui Silva", mapOf("first" to "Ana", "phone" to 912345678)),
            "password" to mapOf("old" to "hunter2", "new" to listOf("correct horse")),
        )

        val out = sent(context)

        assertThat(out).doesNotContain("Rui", "Ana", "912345678", "hunter2", "correct horse")
    }

    @Test
    fun `data classes and pairs inside the context are redacted`() {
        val context = mapOf(
            "contact" to Contact("Rui Silva", "rui@empresa.pt", "123456789"),
            "pair" to ("nif" to "123456789"),
            "triple" to Triple("a", "ana@x.pt", 1),
        )

        val out = sent(context)

        assertThat(out).doesNotContain("Rui Silva", "rui@empresa.pt", "123456789", "ana@x.pt")
    }

    @Test
    fun `two keys redacted to the same placeholder are both kept`() {
        val out = redactor.redact(mapOf("ana@x.pt" to "a", "rui@y.pt" to "b"), emptySet())

        assertThat(out).hasSize(2).doesNotContainKeys("ana@x.pt", "rui@y.pt")
        assertThat(out.values).containsExactlyInAnyOrder("a", "b")
    }

    @Test
    fun `an email with accented letters is replaced whole`() {
        val out = sent(mapOf("f" to "joão@x.pt e mónica.s@empresa.pt"))

        assertThat(out).doesNotContain("jo", "nica").contains("<email> e <email>")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "2026-12-02 10:30",
            "2026-12-02 09:15:00",
            "02-12-2026 10:30",
            "IP 212.113.174.9",
            "IP 10.212.113.174",
            "IP 192.168.100.200",
            "versão 2.912.345.678",
        ],
    )
    fun `dates with times, IP addresses and versions are not read as phones or NIFs`(text: String) {
        assertThat(redactor.redact(mapOf("f" to text), emptySet())).isEqualTo(mapOf("f" to text))
    }

    @Test
    fun `two phones side by side are both redacted`() {
        assertThat(redactor.redact(mapOf("f" to "912 345 678 934 567 890."), emptySet()))
            .isEqualTo(mapOf("f" to "<phone> <phone>."))
    }

    @ParameterizedTest
    @ValueSource(ints = [2, 3, 6])
    fun `every IBAN of a list is redacted, compact or in groups`(count: Int) {
        listOf(IBAN, SPACED_IBAN).forEach { iban ->
            val list = List(count) { iban }.joinToString(" ")

            assertThat(redactor.redact(mapOf("f" to "Contas: $list fim"), emptySet()))
                .isEqualTo(mapOf("f" to "Contas: " + List(count) { "<iban>" }.joinToString(" ") + " fim"))
        }
    }

    @Test
    fun `an IBAN that starts late in a long run of letters and digits is found`() {
        val text = "AB12" + "x".repeat(55) + IBAN

        assertThat(redactor.redact(mapOf("f" to text), emptySet())).isEqualTo(mapOf("f" to "AB12" + "x".repeat(55) + "<iban>"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["AE", "SA", "TR", "MT", "AO", "CV", "MZ"])
    fun `a foreign IBAN followed by a word is replaced and the word stays`(country: String) {
        val iban = iban(country)

        assertThat(redactor.redact(mapOf("f" to "IBAN: $iban\nfim"), emptySet()))
            .isEqualTo(mapOf("f" to "IBAN: <iban>\nfim"))
        assertThat(redactor.redact(mapOf("f" to "IBAN: ${iban.chunked(4).joinToString(" ")} fim"), emptySet()))
            .isEqualTo(mapOf("f" to "IBAN: <iban> fim"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["\t", "  ", "\n", "\r\n", " \t "])
    fun `a NIF, phone or IBAN split by tabs or line breaks is replaced`(separator: String) {
        mapOf(
            listOf("123", "456", "789") to "<nif>",
            listOf("912", "345", "678") to "<phone>",
            SPACED_IBAN.split(" ") to "<iban>",
        ).forEach { (parts, placeholder) ->
            assertThat(redactor.redact(mapOf("f" to "tel ${parts.joinToString(separator)} fim"), emptySet()))
                .isEqualTo(mapOf("f" to "tel $placeholder fim"))
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("assignments")
    fun `a secret in an env file or JSON text is replaced, the key stays`(before: String, after: String) {
        val text = before + FAKE + after

        assertThat(redactor.redact(mapOf("f" to text), emptySet()))
            .isEqualTo(mapOf("f" to before + "<secret>" + after))
    }

    @ParameterizedTest
    @ValueSource(strings = ["json", "escaped"])
    fun `a quoted secret in JSON text is replaced with its quotes`(form: String) {
        val quote = if (form == "json") "\"" else "\\\""
        val text = "{${quote}password$quote: $quote$FAKE$quote, ${quote}user$quote: ${quote}app$quote}"

        assertThat(redactor.redact(mapOf("f" to text), emptySet()))
            .isEqualTo(mapOf("f" to "{${quote}password$quote: <secret>, ${quote}user$quote: ${quote}app$quote}"))
    }

    @Test
    fun `a long run of key characters is read in linear time`() {
        val text = "a.".repeat(128 * 1024) + " DB_PASSWORD=$FAKE"

        val out = assertTimeoutPreemptively(Duration.ofSeconds(2)) { redactor.redact(mapOf("f" to text), emptySet()) }

        assertThat(out["f"] as String).endsWith("DB_PASSWORD=<secret>")
    }

    @ParameterizedTest
    @ValueSource(strings = ["ipAddress", "ip_addresses", "macAddress"])
    fun `the address of a machine stays`(key: String) {
        assertThat(redactor.redact(mapOf(key to "10.0.0.1"), emptySet())).isEqualTo(mapOf(key to "10.0.0.1"))
    }

    @Test
    fun `no key of the context the gateway builds is masked`() {
        val keys = listOf(
            "assessment", "framework", "catalogueVersion", "engineVersion", "currentLevel", "targetLevel", "coverage",
            "gaps", "controlId", "level", "status", "title", "requirements", "reference", "text", "untrusted",
        ) + ClientDataKind.entries.map { it.key }

        assertThat(keys).allMatch { SensitiveKeys.kind(it) == KeyKind.PLAIN }
    }

    @ParameterizedTest
    @CsvSource(
        "'git https://', '@host.test/repo'",
        "'db ', '@db.example.pt:5432/app'",
        "'db ', '@localhost/app'",
    )
    fun `a user and password before a host are replaced, with or without a scheme`(before: String, after: String) {
        listOf("plain", "with/slash", "with@at/slash").forEach { password ->
            val text = before + listOf("user", password).joinToString(":") + after

            assertThat(redactor.redact(mapOf("f" to text), emptySet()))
                .isEqualTo(mapOf("f" to "$before<secret>$after"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://host.test:8080/users/@me", "ver http://host.test:443/a", "git@github.com:org/repo"])
    fun `a port or a path with an at sign is not read as a password`(text: String) {
        assertThat(redactor.redact(mapOf("f" to text), emptySet()).getValue("f") as String).doesNotContain("<secret>")
    }

    @Test
    fun `an object that cannot be turned into plain data is not sent as text`() {
        val cyclic = Node("Rui Silva").apply { next = this }

        assertThat(redactor.redact(mapOf("node" to cyclic), emptySet())).isEqualTo(mapOf("node" to "<unreadable>"))
    }

    class Node(val fullName: String) {
        var next: Node? = null

        override fun toString() = "Node($fullName)"
    }

    @Test
    fun `ordinary text, dates and amounts stay`() {
        val context = mapOf(
            "date" to "2026-12-02",
            "amount" to "1 234,56 €",
            "reference" to "Regulamento 756/2026, art. 27.º",
            "count" to 42,
            "ratio" to 0.75,
        )

        assertThat(redactor.redact(context, emptySet())).isEqualTo(context)
    }

    /** A made-up IBAN of [country] with a valid check number. */
    private fun iban(country: String): String {
        val bban = "1234567890".repeat(3).take(IBAN_LENGTH.getValue(country) - 4)
        return (2..98).map { country + it.toString().padStart(2, '0') + bban }.first(::ibanChecks)
    }

    data class Contact(val fullName: String, val email: String, val taxId: String)

    companion object {
        private val IBAN_LENGTH = mapOf("AE" to 23, "SA" to 24, "TR" to 26, "MT" to 31, "AO" to 25, "CV" to 25, "MZ" to 25)
        private const val IBAN = "PT50000201231234567890154"
        private const val SPACED_IBAN = "PT50 0002 0123 1234 5678 9015 4"

        // Fake credentials, put together at run time so that secret scanners do not read the fixtures as real ones.
        private val BASIC_CREDENTIALS = Base64.getEncoder().encodeToString("user:not-a-password".toByteArray())
        private val URL_USER_INFO = listOf("user", "not-a-password").joinToString(":")

        @JvmStatic
        fun textLeaks() = listOf(
            // IBAN: case, separators, glued to a word
            SPACED_IBAN.lowercase() to "<iban>",
            SPACED_IBAN.replace(' ', ' ') to "<iban>",
            SPACED_IBAN.replace(' ', '-') to "<iban>",
            "IBAN$IBAN" to "<iban>",
            // NIF: separators, other first digits
            "123.456.789" to "<nif>",
            "123-456-789" to "<nif>",
            "451234561" to "<nif>",
            "712345671" to "<nif>",
            // Phone: separators, full-width digits, 2-3-2-2 grouping
            "912.345.678" to "<phone>",
            "912-345-678" to "<phone>",
            "９１２３４５６７８" to "<phone>",
            "91 234 56 78" to "<phone>",
            "+351 91 234 56 78" to "<phone>",
            "+351.912.345.678" to "<phone>",
            "00351912345678" to "<phone>",
            "234 12 34 56" to "<phone>",
            "(912) 345 678" to "<phone>",
            "(212)345678" to "<phone>",
            "+351 (912) 345-678" to "<phone>",
            // Secrets in text
            "pwd=hunter2" to "<secret>",
            "palavra-passe: hunter2" to "<secret>",
            "Authorization: Basic $BASIC_CREDENTIALS" to "<secret>",
            "sk_live_" + "a1".repeat(12) to "<secret>",
            "AIza" + "B".repeat(35) to "<secret>",
            "glpat-" + "c".repeat(20) to "<secret>",
            "github_pat_" + "D".repeat(30) to "<secret>",
            "https://$URL_USER_INFO@db.example.pt" to "<secret>",
        ).map { (original, placeholder) -> Arguments.of(original, placeholder) }

        private val FAKE = listOf("not", "a", "real", "value").joinToString("-")

        @JvmStatic
        fun assignments() = listOf(
            "DB_PASSWORD=" to "",
            "access_token=" to "",
            "AWS_SECRET_ACCESS_KEY=" to "\nAWS_REGION=eu-west-1",
            "SECRET_KEY=" to "\nDEBUG=false",
            "export SMTP_PASS=" to "",
            "spring.datasource.password: " to "",
            "url=https://x.test/cb?client_secret=" to "",
        ).map { (before, after) -> Arguments.of(before, after) }

        @JvmStatic
        fun numberLeaks() = listOf(
            123456789 to "<nif>",
            123456789L to "<nif>",
            912345678 to "<phone>",
            java.math.BigDecimal("912345678") to "<phone>",
        ).map { (value, placeholder) -> Arguments.of(value, placeholder) }

        @JvmStatic
        fun nameKeys() = listOf(
            "responsibleName", "nome", "responsavel", "responsável", "nome_completo", "ownerName", "contactPerson",
            "apelido", "titular",
            "morada", "moradas", "address", "homeAddress", "birthDate", "dataNascimento", "gestor", "gestores",
            "colaborador", "colaboradores", "contactos", "contacts", "owners", "responsaveis",
        )

        @JvmStatic
        fun secretKeys() = listOf(
            "githubToken", "dbPassword", "palavra-passe", "palavraPasse", "pwd", "senha", "client_secret",
            "privateKey", "accessKey", "credentials", "tokens", "passwords", "senhas", "segredos", "passphrases",
            "apiKeys", "access_keys", "privateKeys", "GITHUB_TOKENS",
        )
    }
}
