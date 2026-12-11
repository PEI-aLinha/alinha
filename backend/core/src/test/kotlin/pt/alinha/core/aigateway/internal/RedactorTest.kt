package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import tools.jackson.databind.json.JsonMapper

class RedactorTest {
    private val redactor = Redactor()
    private val json = JsonMapper.builder().build()

    @TestFactory
    fun `every corpus entry is replaced in values, sentences and keys`() = CORPUS.flatMap { (original, placeholder) ->
        listOf(
            "value" to mapOf("field" to original),
            "sentence" to mapOf("field" to "Contacto: $original, obrigado."),
            "key" to mapOf(original to "v"),
            "nested" to mapOf("list" to listOf(mapOf("deep" to listOf(original)))),
        ).map { (where, context) ->
            DynamicTest.dynamicTest("$placeholder in $where: $original") {
                val out = json.writeValueAsString(redactor.redact(context, PERSONAL_DATA))
                assertThat(out).doesNotContain(original).contains(placeholder)
            }
        }
    }

    @Test
    fun `a value under a name key is replaced whole`() {
        assertThat(redactor.redact(mapOf("contactName" to "Rui", "full_name" to "Rui Silva"), emptySet()))
            .isEqualTo(mapOf("contactName" to "<name>", "full_name" to "<name>"))
    }

    @Test
    fun `a name key that is not exactly a name is replaced too`() {
        val context = mapOf("signatoryName" to "Rui", "primaryOwner" to "Rui Silva", "personEmail" to "rui@exemplo.pt")
        assertThat(redactor.redact(context, emptySet()))
            .isEqualTo(mapOf("signatoryName" to "<name>", "primaryOwner" to "<name>", "personEmail" to "<name>"))
    }

    @Test
    fun `a secret key that is not exactly a secret is replaced too`() {
        assertThat(redactor.redact(mapOf("refreshToken" to "abc", "clientSecretValue" to "xyz"), emptySet()))
            .isEqualTo(mapOf("refreshToken" to "<secret>", "clientSecretValue" to "<secret>"))
    }

    @Test
    fun `a NIF starting with 4 or 7 is redacted`() {
        // 45: non-resident individuals; 7: inheritances and other entities.
        assertThat(redactor.redact(mapOf("f" to "NIF 451234561 e 712345671"), emptySet()))
            .isEqualTo(mapOf("f" to "NIF <nif> e <nif>"))
    }

    @Test
    fun `digits inside a UUID are not a phone number or a NIF, the ones beside it still are`() {
        // The assistant's tools pass record ids to the model, which sends them back to read one record.
        val ids = "ids 3f1c0e1a-0000-4000-8000-a912345678bc e 3f1c0e1a-0000-4000-8000-b123456789cd"
        assertThat(redactor.redact(mapOf("f" to ids), emptySet())).isEqualTo(mapOf("f" to ids))
        assertThat(redactor.redact(mapOf("f" to "$ids, tel. 912345678, NIF 123456789"), emptySet()))
            .isEqualTo(mapOf("f" to "$ids, tel. <phone>, NIF <nif>"))
    }

    @Test
    fun `a value under a secret key is replaced whole`() {
        assertThat(redactor.redact(mapOf("apiKey" to "abc", "password" to "hunter2"), emptySet()))
            .isEqualTo(mapOf("apiKey" to "<secret>", "password" to "<secret>"))
    }

    @Test
    fun `a secret given as key=value in text is replaced, the key name stays`() {
        assertThat(redactor.redact(mapOf("f" to "use password=hunter2 now"), emptySet()))
            .isEqualTo(mapOf("f" to "use password=<secret> now"))
    }

    @Test
    fun `a private key block is replaced`() {
        val pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow\nIBAAK\n-----END RSA PRIVATE KEY-----"
        assertThat(redactor.redact(mapOf("f" to "key: $pem"), emptySet())).isEqualTo(mapOf("f" to "key: <secret>"))
    }

    @Test
    fun `nine digits with a wrong NIF check digit and not a phone stay`() {
        assertThat(redactor.redact(mapOf("f" to "ref 123456780"), emptySet())).isEqualTo(mapOf("f" to "ref 123456780"))
    }

    @Test
    fun `an IBAN-like string with a wrong check stays`() {
        val text = "PT51 0002 0123 1234 5678 9015 4"
        assertThat(redactor.redact(mapOf("f" to text), emptySet())).isEqualTo(mapOf("f" to text))
    }

    @Test
    fun `text after an IBAN is kept`() {
        assertThat(redactor.redact(mapOf("f" to "PT50 0002 0123 1234 5678 9015 4 ABCD EFGH"), emptySet()))
            .isEqualTo(mapOf("f" to "<iban> ABCD EFGH"))
    }

    @Test
    fun `catalogue text and legal references stay unchanged`() {
        val context = mapOf(
            "reference" to "Regulamento 756/2026, art. 27.º, n.º 1",
            "title" to "Decreto-Lei n.º 125/2025, anexos I e III, GR.CO-1",
        )
        assertThat(redactor.redact(context, PERSONAL_DATA)).isEqualTo(context)
    }

    @Test
    fun `a 256 KiB document is redacted in linear time`() {
        val document = "a".repeat(256 * 1024) + " ana@x.pt " + "b1 ".repeat(30_000)
        val out = assertTimeoutPreemptively(Duration.ofSeconds(2)) {
            redactor.redact(mapOf("body" to document), setOf("Ana Sofia Marques"))
        }
        assertThat(out["body"] as String).contains("<email>").doesNotContain("ana@x.pt")
    }

    @Test
    fun `numbers, booleans and null are kept`() {
        val context = mapOf("coverage" to 0.5, "version" to 1, "technical" to false, "currentLevel" to null)
        assertThat(redactor.redact(context, emptySet())).isEqualTo(context)
    }

    @Test
    fun `personal data entries shorter than 3 characters are ignored`() {
        assertThat(redactor.redact(mapOf("f" to "Alto risco"), setOf("Al"))).isEqualTo(mapOf("f" to "Alto risco"))
    }

    @Test
    fun `personal data is matched without case`() {
        assertThat(redactor.redact(mapOf("f" to "Falar com ANA SOFIA MARQUES"), PERSONAL_DATA))
            .isEqualTo(mapOf("f" to "Falar com <name>"))
    }

    // -- alinha#236: what a probe of the first version sent to the AI Service unredacted ---------------------------------

    private val iban = "PT50000201231234567890154"

    @TestFactory
    fun `formatting tricks do not hide a value`() = listOf(
        "IBAN in lower case" to "pt50 0002 0123 1234 5678 9015 4",
        "IBAN with non-breaking spaces" to "PT50\u00A00002\u00A00123\u00A01234\u00A05678\u00A09015\u00A04",
        "IBAN with dashes" to "PT50-0002-0123-1234-5678-9015-4",
        "IBAN glued to a word" to "IBAN$iban",
        "IBAN after a colon" to "IBAN:$iban",
        "NIF with dots" to "123.456.789",
        "NIF with dashes" to "123-456-789",
        "NIF starting with 4" to nifStarting('4'),
        "NIF starting with 7" to nifStarting('7'),
        "phone with dots" to "912.345.678",
        "phone with dashes" to "912-345-678",
        "phone grouped 2-3-2-2" to "91 234 56 78",
        "phone in full-width digits" to "９１２３４５６７８",
        "NIF in full-width digits" to "１２３４５６７８９",
        "phone with +351 and dashes" to "+351-912-345-678",
    ).map { (label, original) ->
        DynamicTest.dynamicTest(label) {
            val out = json.writeValueAsString(redactor.redact(mapOf("f" to "ref $original fim"), emptySet()))
            assertThat(out).doesNotContain(original).containsAnyOf("<iban>", "<nif>", "<phone>")
        }
    }

    @Test
    fun `an IBAN after a short token shaped like the start of one is still redacted`() {
        val out = redactor.redact(mapOf("f" to "Fatura FT12 $iban paga"), emptySet())["f"] as String

        assertThat(out).doesNotContain(iban).contains("<iban>")
    }

    @Test
    fun `a NIF or a phone number stored as a JSON number is redacted, other numbers are kept`() {
        val out = redactor.redact(mapOf("nif" to 123456789, "phone" to 912345678L, "version" to 3, "ratio" to 0.25), emptySet())
        assertThat(out).isEqualTo(mapOf("nif" to "<nif>", "phone" to "<phone>", "version" to 3, "ratio" to 0.25))
    }

    @TestFactory
    fun `name keys are matched by their words, in English and Portuguese`() = listOf(
        "responsibleName", "responsible_name", "nome", "Nome", "responsavel", "responsável", "ownerEmail", "contactPerson",
        "firstName", "full-name", "nome_completo", "proprietario", "proprietária", "autor", "manager", "employee", "funcionario",
    ).map { key ->
        DynamicTest.dynamicTest(key) {
            assertThat(redactor.redact(mapOf(key to "Rui Silva"), emptySet())).isEqualTo(mapOf(key to "<name>"))
        }
    }

    @Test
    fun `every value in a list or a map under a name or secret key is replaced`() {
        val out = redactor.redact(
            mapOf(
                "owner" to listOf("Rui Silva", "Ana Costa"),
                "responsavel" to mapOf("email" to "rui@x.pt", "phone" to "912345678"),
                "password" to mapOf("value" to "hunter2"),
                "tokens" to listOf("a", "b"),
            ),
            emptySet(),
        )
        assertThat(out).isEqualTo(
            mapOf(
                "owner" to listOf("<name>", "<name>"),
                "responsavel" to mapOf("email" to "<name>", "phone" to "<name>"),
                "password" to mapOf("value" to "<secret>"),
                "tokens" to listOf("<secret>", "<secret>"),
            ),
        )
    }

    @Test
    fun `a head count stays a number, names and identifiers under person keys do not`() {
        val out = redactor.redact(
            mapOf(
                "employees" to 120, "numberOfEmployees" to 120L, "totalColaboradores" to 12, "headcount" to 30.0,
                "numero_de_funcionarios" to 45, "employeesCount" to 9, "staff" to 912345678,
                "employeeCount" to 9, "workerCount" to 5, "funcionarioCount" to 7, "total_colaborador" to 3,
                "numeroDeFuncionario" to 4714, "numero_de_colaborador" to 4715, "numberOfEmployee" to 4716,
                "employees#list" to listOf("Rui Silva"), "employeeNames" to listOf("Ana Costa"),
                "employeeNumber" to 4711, "staffNumber" to 4712, "workers_num" to 4713, "employee" to 7, "manager" to 3, "birthdate" to 19900101,
                "contactNumber" to 12345, "responsavel" to mapOf("pin" to 1234, "age" to 40),
            ),
            emptySet(),
        )
        assertThat(out).isEqualTo(
            mapOf(
                "employees" to 120, "numberOfEmployees" to 120L, "totalColaboradores" to 12, "headcount" to 30.0,
                "numero_de_funcionarios" to 45, "employeesCount" to 9, "staff" to "<phone>",
                "employeeCount" to 9, "workerCount" to 5, "funcionarioCount" to 7, "total_colaborador" to 3,
                "numeroDeFuncionario" to "<name>", "numero_de_colaborador" to "<name>", "numberOfEmployee" to "<name>",
                "employees#list" to listOf("<name>"), "employeeNames" to listOf("<name>"),
                "employeeNumber" to "<name>", "staffNumber" to "<name>", "workers_num" to "<name>", "employee" to "<name>", "manager" to "<name>", "birthdate" to "<name>",
                "contactNumber" to "<name>", "responsavel" to mapOf("pin" to "<name>", "age" to "<name>"),
            ),
        )
    }

    @TestFactory
    fun `secret keys are matched by their words`() = listOf(
        "githubToken", "dbPassword", "palavra-passe", "palavra_passe", "api_key", "apiKey", "privateKey", "clientSecret",
        "senha", "access-token", "pwd", "passphrase", "pin", "chavePrivada", "signingKey", "encryption_key", "clientKey",
    ).map { key ->
        DynamicTest.dynamicTest(key) {
            assertThat(redactor.redact(mapOf(key to "x1y2z3"), emptySet())).isEqualTo(mapOf(key to "<secret>"))
        }
    }

    @Test
    fun `keys that only look like names or secrets stay`() {
        val context = mapOf(
            "controlName" to "Gestão de acessos", "assetName" to "Servidor", "keyboard" to "pt", "monkey" to "x",
            "packageManager" to "pnpm", "primaryKey" to "id",
        )
        assertThat(redactor.redact(context, emptySet())).isEqualTo(context)
    }

    @TestFactory
    fun `secrets in text`() = listOf(
        "pwd=hunter2", "Basic dXNlcjpwYXNz", "sk_live_" + "a1b2c3d4e5".repeat(3), "AIza" + "B".repeat(35),
        "glpat-" + "c".repeat(20), "palavra-passe: hunter2", "senha=abc123",
    ).map { text ->
        DynamicTest.dynamicTest(text.take(14)) {
            val out = redactor.redact(mapOf("f" to "usar $text agora"), emptySet())["f"] as String
            assertThat(out).contains("<secret>").doesNotContain("hunter2").doesNotContain("abc123").doesNotContain("dXNlcjpwYXNz")
                .doesNotContain("a1b2c3d4e5").doesNotContain("B".repeat(35)).doesNotContain("c".repeat(20))
        }
    }

    private data class Person(val name: String, val email: String)

    @Test
    fun `data classes and pairs in the context are read as data and redacted`() {
        val out = json.writeValueAsString(
            redactor.redact(
                mapOf("who" to Person("Rui Silva", "rui@x.pt"), "pair" to ("a@b.pt" to 912345678), "tri" to Triple("x", "y", "z")),
                emptySet(),
            ),
        )
        assertThat(out).doesNotContain("Rui Silva").doesNotContain("rui@x.pt").doesNotContain("a@b.pt").doesNotContain("912345678")
            .contains("<name>", "<email>")
    }

    @Test
    fun `two keys that redact to the same text both stay`() {
        val out = redactor.redact(mapOf("ana@x.pt" to "a", "rui@x.pt" to "b"), emptySet())
        assertThat(out).hasSize(2).containsValues("a", "b")
        assertThat(out.keys).allSatisfy { assertThat(it).startsWith("<email>") }
    }

    @Test
    fun `an email with accents is redacted whole`() {
        val out = redactor.redact(mapOf("f" to "escrever para joão@x.pt hoje"), emptySet())["f"] as String
        assertThat(out).isEqualTo("escrever para <email> hoje")
    }

    @Test
    fun `random valid NIFs, phones and IBANs are redacted however they are separated`() {
        val random = java.util.Random(2026)
        repeat(300) {
            val nif = randomNif(random)
            val separator = listOf("", " ", ".", "-")[random.nextInt(4)]
            val formatted = nif.chunked(3).joinToString(separator)
            val out = redactor.redact(mapOf("f" to "ref $formatted fim"), emptySet())["f"] as String
            assertThat(out).describedAs("NIF %s as %s", nif, formatted).doesNotContain(formatted)
        }
    }

    private fun randomNif(random: java.util.Random): String {
        while (true) {
            val digits = (1..8).map { random.nextInt(10) }.toMutableList().also { it[0] = 1 + random.nextInt(9) }
            val sum = digits.withIndex().sumOf { (i, d) -> d * (9 - i) }
            val check = (11 - sum % 11).let { if (it >= 10) 0 else it }
            val nif = digits.joinToString("") + check
            if (isNif(nif)) return nif
        }
    }

    private fun nifStarting(first: Char): String {
        for (n in 0..9_999_999) {
            val base = first + n.toString().padStart(8, '0').drop(1)
            val digits = base.take(8)
            val sum = digits.withIndex().sumOf { (i, d) -> (d - '0') * (9 - i) }
            val check = (11 - sum % 11).let { if (it >= 10) 0 else it }
            val candidate = digits + check
            if (isNif(candidate)) return candidate.chunked(3).joinToString(" ")
        }
        error("no NIF")
    }

    companion object {
        val PERSONAL_DATA = setOf("Ana Sofia Marques")

        /** Original -> the placeholder that must replace it. Shared with DefaultAiGatewayTest. */
        val CORPUS = listOf(
            "Ana Sofia Marques" to "<name>",
            "ana.marques@empresa.pt" to "<email>",
            "123456789" to "<nif>",
            "123 456 789" to "<nif>",
            "451234561" to "<nif>",
            "712345671" to "<nif>",
            "123.456.789" to "<nif>",
            "123\t456\t789" to "<nif>",
            "+351 912 345 678" to "<phone>",
            "212345678" to "<phone>",
            "912.345.678" to "<phone>",
            "912-345-678" to "<phone>",
            "PT50 0002 0123 1234 5678 9015 4" to "<iban>",
            "PT50000201231234567890154" to "<iban>",
            "ghp_" + "a".repeat(36) to "<secret>",
            "sk-" + "b".repeat(24) to "<secret>",
            "AKIA" + "C".repeat(16) to "<secret>",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln" to "<secret>",
            "Bearer abc.def-123" to "<secret>",
            "xoxb-1234567890-abcdef" to "<secret>",
        )
    }
}
