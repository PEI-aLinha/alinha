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
