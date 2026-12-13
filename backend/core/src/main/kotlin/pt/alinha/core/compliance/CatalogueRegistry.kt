package pt.alinha.core.compliance

import jakarta.annotation.PostConstruct
import java.nio.file.Path
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations
import org.springframework.web.ErrorResponseException

/**
 * Announces that a catalogue version is available. Not tenant-specific: a catalogue applies to every
 * tenant. Consumers must be idempotent, since every version is announced again on each startup.
 *
 * Consumers run without a tenant, because the event belongs to no organization: a listener that writes data of an
 * organization must open its scope itself (`TenantContext.runAs`). A `@ApplicationModuleListener` is recorded by the
 * event publication registry, one row per version and listener on every start, so a restart adds a few rows.
 */
data class CatalogueVersionPublished(
    val framework: String,
    val version: Int,
    val title: String,
    val occurredAt: Instant,
)

/**
 * New work asked for a framework whose catalogue is in the folder but has no released version yet (#233). Answered as
 * a `404` of its own, so the user can tell "not out yet" from a framework that does not exist.
 */
class FrameworkNotReleasedException(val framework: String) : ErrorResponseException(
    HttpStatus.NOT_FOUND,
    ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Este regulamento ainda não está disponível.")
        .apply { setProperty("code", "FRAMEWORK_NOT_RELEASED") },
    null,
)

/**
 * Keeps the loaded catalogues in memory. A loaded version never changes (RNF18):
 * assessments store (framework, version) and read their questions with [get].
 * Catalogues are read once, at start-up: a new version is picked up by restarting the application.
 *
 * With released-only (#233), new work is offered only the versions in `frameworks/RELEASES` ([latest], [all],
 * [frameworksWithControl], [CatalogueVersionPublished]). [get] still resolves every version in the folder, so an
 * assessment pinned to a version keeps working even if that version is no longer listed. When the property is unset,
 * released-only is on whenever the folder has a RELEASES file.
 */
@Component
class CatalogueRegistry(
    @Value("\${alinha.frameworks.dir}") frameworksDir: String,
    private val events: ApplicationEventPublisher,
    private val transactions: TransactionOperations,
    // Unset (null) follows the folder: plugin test fixtures have no RELEASES file and are offered everything.
    @Value("\${alinha.frameworks.released-only:#{null}}") private val releasedOnly: Boolean? = null,
) {
    private val frameworksPath = Path.of(frameworksDir).toAbsolutePath().normalize()
    private val loader = CatalogueLoader(Path.of(frameworksDir))
    private val evidenceMaps = EvidenceMapLoader(Path.of(frameworksDir))
    private val areaMaps = AreaMapLoader(Path.of(frameworksDir))

    @Volatile
    private var catalogues = Catalogues()

    /**
     * Loads and validates catalogues during bean initialisation so a bad catalogue aborts
     * startup before the port opens. Events are NOT published here: listeners are not yet
     * registered. They are notified in [onReady].
     */
    @PostConstruct
    fun onStartup() {
        val loaded = loader.loadAll()
        if (loaded.isEmpty()) {
            // The folder exists but holds no catalogue (a wrong FRAMEWORKS_DIR, an empty volume): every assessment would
            // fail later with "no catalogue", so say it at the start, with the folder that was read.
            log.warn("No catalogue found in {}: no framework can be offered (check FRAMEWORKS_DIR)", frameworksPath)
        }
        val offered = if (releasedOnly ?: loader.hasReleasesFile()) loader.released(loaded) else loaded
        (loaded - offered.toSet()).forEach {
            log.info("Catalogue {}/v{} is not in RELEASES: not offered to new assessments", it.framework, it.version)
        }
        // After the catalogues: a map is checked against the version it points at, offered or not.
        val maps = evidenceMaps.loadAll(loaded)
        catalogues = Catalogues(
            loaded.associateBy { CatalogueKey(it.framework, it.version) },
            offered,
            maps.associateBy { CatalogueKey(it.framework, it.catalogueVersion) },
            areaMaps.loadAll(loaded).associateBy { CatalogueKey(it.framework, it.catalogueVersion) },
        )
    }

    /**
     * Publishes [CatalogueVersionPublished] for every version loaded at startup, once all listeners
     * are registered. It publishes inside a transaction because `@ApplicationModuleListener` only
     * runs after a commit: without one, those listeners would be skipped in silence.
     *
     * A plain `@EventListener` runs here, inside that transaction and after the port is open: if it throws, the
     * application stops. A consumer that can fail must be an `@ApplicationModuleListener`, whose failure is kept for a
     * retry instead.
     */
    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        val now = Instant.now()
        transactions.executeWithoutResult {
            all().forEach { events.publishEvent(CatalogueVersionPublished(it.framework, it.version, it.title, now)) }
        }
    }

    /**
     * A specific version, offered or not: for what an existing assessment already pinned. New work takes its version
     * from [latest] or [all], never from the client through this, or a draft could be started (#233).
     */
    fun get(framework: String, version: Int): Catalogue? = catalogues.byKey[CatalogueKey(framework, version)]

    /**
     * The newest offered version of a framework: what a new assessment starts with. Null for a framework with no
     * catalogue; [FrameworkNotReleasedException] for one that only has unreleased versions.
     */
    fun latest(framework: String): Catalogue? {
        val loaded = catalogues
        val offered = loaded.offered.filter { it.framework == framework }.maxByOrNull { it.version }
        if (offered == null && loaded.byKey.keys.any { it.framework == framework }) {
            throw FrameworkNotReleasedException(framework)
        }
        return offered
    }

    /** Every offered version. */
    fun all(): List<Catalogue> = catalogues.offered.sortedWith(compareBy({ it.framework }, { it.version }))

    /**
     * Canonical controls: the same control id in several frameworks is the same measure, so one answer
     * counts for all of them. Returns the frameworks (latest versions) that use the control.
     */
    fun frameworksWithControl(controlId: String): List<String> =
        catalogues.offered
            .groupBy { it.framework }
            .mapValues { (_, versions) -> versions.maxBy { it.version } }
            .filterValues { catalogue -> catalogue.controls.any { it.id == controlId } }
            .keys
            .sorted()

    /**
     * Which provider check is evidence for which control of this catalogue version (alinha#29), or null when the
     * version has no `evidence-v<n>.yaml`: then no check counts as evidence for it.
     */
    fun evidenceMap(framework: String, version: Int): EvidenceMap? =
        catalogues.evidenceMaps[CatalogueKey(framework, version)]

    /**
     * The controls [check] of [provider] is evidence for, over every offered catalogue version that has an evidence
     * map: the union, so one result feeds the same measure in each framework (alinha#29). Empty for a check no map
     * lists. A provider reads this at runtime instead of keeping its own copy of the mapping.
     */
    fun evidenceControlsFor(provider: String, check: String): Set<String> {
        val loaded = catalogues
        return loaded.offered
            .mapNotNull { loaded.evidenceMaps[CatalogueKey(it.framework, it.version)] }
            .flatMapTo(sortedSetOf()) { it.controlsFor(provider, check) }
    }

    /**
     * The mapping version a provider stores with its evidence: the sum of the `mappingVersion` of every offered map.
     * Each one only goes up (`scripts/check-immutable-frameworks.sh`) and a new map adds to it, so the number rises
     * whenever what [evidenceControlsFor] can answer changes, and stays the same while it cannot. 0 without any map.
     */
    fun evidenceMappingVersion(): Int {
        val loaded = catalogues
        return loaded.offered.sumOf { loaded.evidenceMaps[CatalogueKey(it.framework, it.version)]?.mappingVersion ?: 0 }
    }

    /**
     * Which area (people, technology, processes) each control of this catalogue version belongs to, or null when the
     * version has no `areas-v<n>.yaml`: then [AreaScoring] scores no area for it.
     */
    fun areaMap(framework: String, version: Int): AreaMap? = catalogues.areaMaps[CatalogueKey(framework, version)]

    private data class CatalogueKey(val framework: String, val version: Int)

    /** Replaced as a whole, so a reader never sees half of a load. */
    private data class Catalogues(
        val byKey: Map<CatalogueKey, Catalogue> = emptyMap(),
        val offered: List<Catalogue> = emptyList(),
        val evidenceMaps: Map<CatalogueKey, EvidenceMap> = emptyMap(),
        val areaMaps: Map<CatalogueKey, AreaMap> = emptyMap(),
    )

    private companion object {
        val log = LoggerFactory.getLogger(CatalogueRegistry::class.java)
    }
}
