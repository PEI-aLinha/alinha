package pt.alinha

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** A frameworks folder with `nis2-qnrcs/v1` released and `soc-cmm/v1` still a draft. */
internal fun writeFrameworksWithADraft(frameworksDir: Path) {
    writeCatalogue(frameworksDir, "nis2-qnrcs")
    writeCatalogue(frameworksDir, "soc-cmm")
    frameworksDir.resolve("RELEASES").writeText("nis2-qnrcs/v1\n")
}

private fun writeCatalogue(frameworksDir: Path, framework: String) {
    val dir = frameworksDir.resolve(framework).resolve("v1").createDirectories()
    dir.resolve("catalogue.yaml").writeText(
        """
        framework: $framework
        version: 1
        title: "$framework"
        sources:
          - "Fonte"
        levels:
          - id: basic
            label: "Básico"
        requirements:
          - id: REQ-1
            reference: "Ref"
            text: "Texto"
            controls: [CTRL-MFA]
        controls:
          - id: CTRL-MFA
            title: "Autenticação com dois fatores"
            level: basic
            technical: true
            evidence:
              - "Evidência"
            questions:
              - id: CTRL-MFA-Q1
                text: "Pergunta"
                explanation: "Explicação"
                example: "Exemplo"
                answers: ["yes", "no"]
        """.trimIndent(),
    )
}
