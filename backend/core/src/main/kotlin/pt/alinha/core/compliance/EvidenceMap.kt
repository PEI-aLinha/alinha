package pt.alinha.core.compliance

/**
 * Which provider check is technical evidence for which control of one catalogue version (FR37, FR39, alinha#29):
 * `frameworks/<framework>/evidence-v<n>.yaml`, format `contracts/frameworks/evidence-map.v1.schema.json`.
 *
 * Kept outside the immutable version folder (RNF18): the map can change, and [mappingVersion] must go up when it does
 * (`scripts/check-immutable-frameworks.sh`), so a provider can store with its evidence which mapping it was read with.
 * Every control is checked at start-up to exist in the catalogue version and to be `technical: true`.
 */
data class EvidenceMap(
    val framework: String,
    val catalogueVersion: Int,
    val mappingVersion: Int,
    val providers: List<ProviderChecks>,
) {
    /**
     * The controls [check] of [provider] is evidence for; empty for a provider or check this map does not know, so a
     * new check is ignored until it is mapped, never guessed.
     */
    fun controlsFor(provider: String, check: String): Set<String> =
        providers.firstOrNull { it.provider == provider }
            ?.checks?.firstOrNull { it.check == check }
            ?.controls?.toSet()
            .orEmpty()
}

/** The checks of one provider plugin ([provider] is its id, as in `EvidenceCollected.provider`). */
data class ProviderChecks(val provider: String, val checks: List<CheckControls>)

/** One check of a provider and the controls it is evidence for. */
data class CheckControls(val check: String, val controls: List<String>)
