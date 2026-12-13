package pt.alinha.core.compliance

import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import tools.jackson.core.JacksonException
import tools.jackson.module.kotlin.readValue

/**
 * Reads the area maps (`<frameworksDir>/<framework>/areas-v<n>.yaml`) next to the catalogues they point at. Like
 * [EvidenceMapLoader] it re-checks the schema's rules (`contracts/frameworks/areas-map.v1.schema.json`) and adds what
 * the schema cannot express: the catalogue version exists, every control is in it, and no control is in two areas or
 * twice in one. A broken map stops the load. Internal to the core: read through [CatalogueRegistry].
 */
internal class AreaMapLoader(private val frameworksDir: Path) {

    private val mapper = strictYamlMapper()

    /** Every area map in the folder, checked against [catalogues] (all loaded versions, offered or not). */
    fun loadAll(catalogues: List<Catalogue>): List<AreaMap> {
        if (!frameworksDir.isDirectory()) return emptyList()
        val byKey = catalogues.associateBy { it.framework to it.version }
        return frameworksDir.listDirectoryEntries()
            .filter { it.isDirectory() }
            .sortedBy { it.name }
            .flatMap { frameworkDir ->
                frameworkDir.listDirectoryEntries()
                    // Any `areas*` file, so a misnamed one (`areas-v1.yml`) stops the load instead of being skipped.
                    .filter { it.isRegularFile() && it.name.startsWith(PREFIX) }
                    .sortedBy { it.name }
                    .map { load(it, byKey) }
            }
    }

    private fun load(file: Path, catalogues: Map<Pair<String, Int>, Catalogue>): AreaMap {
        val version = FILE_PATTERN.matchEntire(file.name)?.groupValues?.get(1)?.toInt()
            ?: throw InvalidCatalogueException(file, listOf("file name is not areas-v<n>.yaml"))
        val map: AreaMap = try {
            file.inputStream().use { mapper.readValue(it) }
        } catch (e: JacksonException) {
            throw InvalidCatalogueException(file, listOf(e.message ?: "cannot be parsed"), e)
        } catch (e: IOException) {
            throw InvalidCatalogueException(file, listOf(e.message ?: "cannot be read"), e)
        }
        val catalogue = catalogues[map.framework to map.catalogueVersion]
        val problems = checkHeader(map, file, version, catalogue) + checkAreas(map, catalogue)
        if (problems.isNotEmpty()) throw InvalidCatalogueException(file, problems)
        return map
    }

    private fun checkHeader(map: AreaMap, file: Path, version: Int, catalogue: Catalogue?): List<String> {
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
        return problems
    }

    private fun checkAreas(map: AreaMap, catalogue: Catalogue?): List<String> {
        val problems = mutableListOf<String>()
        if (map.areas.isEmpty()) problems += "areas must not be empty"
        val known = catalogue?.controls?.map { it.id }?.toSet()
        duplicates(map.areas.map { it.area }).forEach { problems += "duplicate area '$it'" }
        map.areas.forEach { area ->
            if (ScoreArea.fromId(area.area) == null) problems += "area '${area.area}' is not one of ${ScoreArea.entries.map { it.id }}"
            if (area.controls.isEmpty()) problems += "area '${area.area}' controls must not be empty"
            area.controls.filterNot(CONTROL_PATTERN::matches)
                .forEach { problems += "area '${area.area}' control '$it' does not match the id pattern" }
            duplicates(area.controls).forEach { problems += "area '${area.area}' has duplicate control '$it'" }
            if (known != null) {
                area.controls.filterNot { it in known }.forEach {
                    problems += "area '${area.area}' points to unknown control '$it' of ${map.framework}/v${map.catalogueVersion}"
                }
            }
        }
        duplicates(map.areas.flatMap { it.controls.distinct() })
            .forEach { problems += "control '$it' is in more than one area" }
        return problems
    }

    private fun <T> duplicates(values: List<T>): Set<T> =
        values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    companion object {
        const val PREFIX = "areas"

        // At most 9 digits, as for the version folders, so the number always fits in an Int.
        private val FILE_PATTERN = Regex("areas-v([1-9]\\d{0,8})\\.yaml")
        private val CONTROL_PATTERN = Regex("^[A-Z0-9]+([.-][A-Za-z0-9]+)*$")
    }
}
