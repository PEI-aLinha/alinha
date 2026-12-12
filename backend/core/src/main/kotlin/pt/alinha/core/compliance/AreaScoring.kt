package pt.alinha.core.compliance

import org.springframework.stereotype.Component

/**
 * Coverage of one area: the share of its evaluated controls that are [ControlStatus.COMPLIANT], the same rule as
 * [Evaluation.coverage]. [coverage] is null, never 0, when no control of the area was evaluated ([evaluatedControls] is 0).
 */
data class AreaScore(
    val area: ScoreArea,
    val coverage: Double?,
    val evaluatedControls: Int,
    val compliantControls: Int,
)

/**
 * The per-area score of one [Evaluation]: always the three areas in [ScoreArea] order. [mappingVersion] says which
 * `areas-v<n>.yaml` it was computed with and [engineVersion] which rules produced the evaluation it comes from.
 * [unmappedControls] counts the evaluated controls the map does not list: they are in no area, only in the overall coverage.
 */
data class AreaScores(
    val mappingVersion: Int,
    val engineVersion: String,
    val areas: List<AreaScore>,
    val unmappedControls: Int,
)

/**
 * The per-area score (Pessoas / Tecnologia / Processos), part of the Compliance Engine: deterministic and read from the
 * same control results as the overall coverage, never from a model (RNF05). Which control counts for which area is the
 * versioned `areas-v<n>.yaml` of the evaluation's catalogue version.
 */
@Component
class AreaScoring(private val catalogues: CatalogueRegistry) {

    /** The areas of [evaluation], or null when its catalogue version has no area map: then no area is scored. */
    fun score(evaluation: Evaluation): AreaScores? =
        catalogues.areaMap(evaluation.framework, evaluation.catalogueVersion)?.let { of(it, evaluation) }

    companion object {
        /** Pure: the same map and evaluation always give the same scores. */
        fun of(map: AreaMap, evaluation: Evaluation): AreaScores {
            val byArea = evaluation.controls.groupBy { map.areaOf(it.controlId) }
            return AreaScores(
                mappingVersion = map.mappingVersion,
                engineVersion = evaluation.engineVersion,
                areas = ScoreArea.entries.map { area ->
                    val controls = byArea[area].orEmpty()
                    val compliant = controls.count { it.status == ControlStatus.COMPLIANT }
                    AreaScore(area, if (controls.isEmpty()) null else compliant.toDouble() / controls.size, controls.size, compliant)
                },
                unmappedControls = byArea[null].orEmpty().size,
            )
        }
    }
}
