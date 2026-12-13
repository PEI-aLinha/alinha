package pt.alinha.core.compliance

/** The three areas a control can count towards, in the order they are shown. [id] is the one in `areas-v<n>.yaml`. */
enum class ScoreArea(val id: String) {
    PEOPLE("people"),
    TECHNOLOGY("technology"),
    PROCESSES("processes"),
    ;

    companion object {
        fun fromId(id: String): ScoreArea? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Which area each control of one catalogue version belongs to: `frameworks/<framework>/areas-v<n>.yaml`, format
 * `contracts/frameworks/areas-map.v1.schema.json`. Like [EvidenceMap] it sits outside the immutable version folder
 * (RNF18) and [mappingVersion] must go up when it changes (`scripts/check-immutable-frameworks.sh`), so a score can say
 * which mapping it was computed with. A control that is not listed belongs to no area.
 */
data class AreaMap(
    val framework: String,
    val catalogueVersion: Int,
    val mappingVersion: Int,
    val areas: List<AreaControls>,
) {
    /** The area of [controlId], or null when the map does not list it. */
    fun areaOf(controlId: String): ScoreArea? =
        areas.firstOrNull { controlId in it.controls }?.let { ScoreArea.fromId(it.area) }
}

/** The controls of one area ([area] is a [ScoreArea.id]). */
data class AreaControls(val area: String, val controls: List<String>)
