package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The timeout chain on the AI suggestions route must stay in increasing order: the AI Service's LLM timeout, then the
 * core's read timeout, then Nginx's. A roadmap in parallel batches still has to fit one read timeout. Someone changing
 * one of them alone breaks this test. Gradle runs tests with `backend/core` as the working directory.
 */
class AiTimeoutChainTest {
    private val configPy = "../../ai-service/src/ai_service/config.py"
    private val applicationYml = "../app/src/main/resources/application.yml"
    private val nginxTemplate = "../../deploy/nginx/alinha.conf.template"

    @Test
    fun `the core waits longer than the AI Service's LLM timeout`() {
        val llm = firstGroup(configPy, Regex("""llm_timeout_seconds: float = Field\(default=(\d+(?:\.\d+)?)""")).toDouble()
        val read = readTimeoutSeconds().toDouble()

        assertThat(read).`as`("core read-timeout vs LLM_TIMEOUT_SECONDS").isGreaterThan(llm)
        assertThat(AiServiceProperties().readTimeout.seconds.toDouble()).`as`("AiServiceProperties default vs LLM").isGreaterThan(llm)
    }

    @Test
    fun `Nginx waits longer than the core on the AI suggestions route`() {
        val read = readTimeoutSeconds()
        val text = text(nginxTemplate)
        val start = text.indexOf("ai-suggestions")
        check(start >= 0) { "no ai-suggestions location in $nginxTemplate" }
        val nginx = Regex("""proxy_read_timeout\s+(\d+)s;""").find(text, start)?.groupValues?.get(1)?.toInt()
            ?: error("no proxy_read_timeout after the ai-suggestions location in $nginxTemplate")

        assertThat(nginx).`as`("Nginx proxy_read_timeout vs core read-timeout").isGreaterThan(read)
    }

    private fun readTimeoutSeconds(): Int {
        val yml = text(applicationYml)
        val section = yml.indexOf("ai-service:")
        check(section >= 0) { "no alinha.ai-service section in $applicationYml" }
        return Regex("""read-timeout:\s*(\d+)s""").find(yml, section)?.groupValues?.get(1)?.toInt()
            ?: error("no read-timeout: <n>s under ai-service in $applicationYml")
    }

    private fun firstGroup(path: String, regex: Regex): String =
        regex.find(text(path))?.groupValues?.get(1) ?: error("pattern ${regex.pattern} not found in $path")

    private fun text(path: String): String {
        val file = File(path)
        check(file.isFile) { "cannot read $path (working directory ${File(".").canonicalPath})" }
        return file.readText()
    }
}
