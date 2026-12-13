package pt.alinha.core.compliance

import java.nio.file.Files
import java.nio.file.Path

/**
 * The repository's `frameworks/` and `contracts/` folders, found by walking up from wherever the test runs (a module
 * directory under Gradle, the repository root in an IDE) instead of counting `../..`.
 */
object RepoFrameworks {
    val root: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .firstOrNull { Files.isDirectory(it.resolve("frameworks")) && Files.isDirectory(it.resolve("contracts")) }
        ?: error("The repository root (with frameworks/ and contracts/) is not above ${Path.of("").toAbsolutePath()}")

    val dir: Path = root.resolve("frameworks")

    val catalogueSchema: Path = root.resolve("contracts/frameworks/catalogue.v1.schema.json")

    /** The format of a catalogue that declares its own level scale (`levels:`, ADR 0015). */
    val catalogueSchemaV2: Path = root.resolve("contracts/frameworks/catalogue.v2.schema.json")

    /** The format of `frameworks/<framework>/evidence-v<n>.yaml` (alinha#29). */
    val evidenceMapSchema: Path = root.resolve("contracts/frameworks/evidence-map.v1.schema.json")

    /** The format of `frameworks/<framework>/areas-v<n>.yaml`. */
    val areaMapSchema: Path = root.resolve("contracts/frameworks/areas-map.v1.schema.json")
}
