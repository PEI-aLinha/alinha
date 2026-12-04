package pt.alinha.core.web.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.HttpStatusCode
import pt.alinha.core.contracts.ContractExamples
import kotlin.io.path.readText

/** One sentence per status for the backend and the frontend: the table in docs/ui-text.md (§Errors). */
class GenericDetailTest {
    private val uiText = ContractExamples.root.resolveSibling("docs/ui-text.md").readText()

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 404, 405, 409, 410, 412, 413, 422, 429, 500, 503])
    fun `a generic detail is a sentence of the UI text table`(status: Int) {
        assertThat(uiText).contains("| ${genericDetail(HttpStatusCode.valueOf(status))} |")
    }
}
