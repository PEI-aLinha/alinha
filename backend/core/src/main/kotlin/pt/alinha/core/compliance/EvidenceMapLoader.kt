package pt.alinha.core.compliance

import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.type.LogicalType
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.kotlinModule
import tools.jackson.module.kotlin.readValue

/**
 * Reads the evidence maps (`<frameworksDir>/<framework>/evidence-v<n>.yaml`, alinha#29) next to the catalogues they
 * point at. Like [CatalogueLoader], it re-checks the schema's rules (`contracts/frameworks/evidence-map.v1.schema.json`)
 * and adds the ones the schema cannot express: the catalogue version exists, and every control is in it and technical.
 * A broken map stops the load.
 *
 * Internal to the core: plugins read the maps through [CatalogueRegistry].
 */
internal class EvidenceMapLoader(private val frameworksDir: Path) {

    // As strict as the schema: a null list entry (`controls: [~]`) and a quoted number (`mappingVersion: "2"`) are
    // parse errors naming the file, not an NPE later or a value the schema refuses.
    private val mapper = YAMLMapper.builder()
        .addModule(kotlinModule { enable(KotlinFeature.StrictNullChecks) })
        .withCoercionConfig(LogicalType.Integer) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .build()

    /** Every evidence map in the folder, checked against [catalogues] (all loaded versions, offered or not). */
    fun loadAll(catalogues: List<Catalogue>): List<EvidenceMap> {
        if (!frameworksDir.isDirectory()) return emptyList()
        val byKey = catalogues.associateBy { it.framework to it.version }
        return frameworksDir.listDirectoryEntries()
            .filter { it.isDirectory() }
            .sortedBy { it.name }
            .flatMap { frameworkDir ->
                frameworkDir.listDirectoryEntries()
                    // Any `evidence*` file, so a misnamed one (`evidence-v1.yml`) stops the load instead of being
                    // skipped in silence, as a misnamed version folder does in [CatalogueLoader].
                    .filter { it.isRegularFile() && it.name.startsWith(PREFIX) }
                    .sortedBy { it.name }
                    .map { load(it, byKey) }
            }
    }

    private fun load(file: Path, catalogues: Map<Pair<String, Int>, Catalogue>): EvidenceMap {
        val version = FILE_PATTERN.matchEntire(file.name)?.groupValues?.get(1)?.toInt()
            ?: throw InvalidCatalogueException(file, listOf("file name is not evidence-v<n>.yaml"))
        val map: EvidenceMap = try {
            file.inputStream().use { mapper.readValue(it) }
        } catch (e: JacksonException) {
            throw InvalidCatalogueException(file, listOf(e.message ?: "cannot be parsed"), e)
        } catch (e: IOException) {
            throw InvalidCatalogueException(file, listOf(e.message ?: "cannot be read"), e)
        }
        val catalogue = catalogues[map.framework to map.catalogueVersion]
        val problems = checkHeader(map, file, version, catalogue) +
            checkProviders(map) +
            (catalogue?.let { checkControls(map, it) } ?: emptyList())
        if (problems.isNotEmpty()) throw InvalidCatalogueException(file, problems)
        return map
    }

    private fun checkHeader(map: EvidenceMap, file: Path, version: Int, catalogue: Catalogue?): List<String> {
        val problems = mutableListOf<String>()
        val frameworkDir = file.parent.name
        if (map.framework != frameworkDir) problems += "framework '${map.framework}' does not match folder '$frameworkDir'"
        if (map.catalogueVersion != version) {
            problems += "catalogueVersion ${map.catalogueVersion} does not match the file name '${file.name}'"
        }
        if (map.catalogueVersion < 1) problems += "catalogueVersion must be >= 1, got ${map.catalogueVersion}"
        if (map.mappingVersion < 1) problems += "mappingVersion must be >= 1, got ${map.mappingVersion}"
        if (catalogue == null && map.catalogueVersion >= 1) {
            problems += "catalogue ${map.framework}/v${map.catalogueVersion} does not exist"
        }
        if (map.providers.isEmpty()) problems += "providers must not be empty"
        return problems
    }

    private fun checkProviders(map: EvidenceMap): List<String> {
        val problems = mutableListOf<String>()
        duplicates(map.providers.map { it.provider }).forEach { problems += "duplicate provider '$it'" }
        map.providers.forEach { provider ->
            val id = provider.provider
            if (!PROVIDER_PATTERN.matches(id)) problems += "provider '$id' does not match the plugin id pattern"
            if (provider.checks.isEmpty()) problems += "provider '$id' checks must not be empty"
            duplicates(provider.checks.map { it.check }).forEach { problems += "provider '$id' has duplicate check '$it'" }
            provider.checks.forEach { check ->
                val name = "$id/${check.check}"
                if (!CHECK_PATTERN.matches(check.check)) problems += "check '$name' does not match the check id pattern"
                if (check.controls.isEmpty()) problems += "check '$name' controls must not be empty"
                check.controls.filterNot(CONTROL_PATTERN::matches)
                    .forEach { problems += "check '$name' control '$it' does not match the id pattern" }
                duplicates(check.controls).forEach { problems += "check '$name' has duplicate control '$it'" }
            }
        }
        return problems
    }

    /** What the schema cannot say: each control is one of the catalogue version's, and a technical one. */
    private fun checkControls(map: EvidenceMap, catalogue: Catalogue): List<String> {
        val controls = catalogue.controls.associateBy { it.id }
        return map.providers.flatMap { provider ->
            provider.checks.flatMap { check ->
                check.controls.mapNotNull { id ->
                    val name = "${provider.provider}/${check.check}"
                    when (controls[id]?.technical) {
                        null -> "check '$name' points to unknown control '$id' of ${catalogue.framework}/v${catalogue.version}"
                        false -> "check '$name' points to control '$id', which is not technical"
                        true -> null
                    }
                }
            }
        }
    }

    private fun <T> duplicates(values: List<T>): Set<T> =
        values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    companion object {
        const val PREFIX = "evidence"

        // At most 9 digits, as for the version folders, so the number always fits in an Int.
        private val FILE_PATTERN = Regex("evidence-v([1-9]\\d{0,8})\\.yaml")
        private val PROVIDER_PATTERN = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
        private val CHECK_PATTERN = Regex("^[a-z][a-z0-9]*(_[a-z0-9]+)*$")
        private val CONTROL_PATTERN = Regex("^[A-Z0-9]+([.-][A-Za-z0-9]+)*$")
    }
}
