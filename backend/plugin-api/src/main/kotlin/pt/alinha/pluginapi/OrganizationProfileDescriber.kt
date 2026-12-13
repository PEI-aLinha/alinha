package pt.alinha.pluginapi

/** Size of an organization by the EU SME thresholds (Recommendation 2003/361/EC): the larger of headcount and turnover. */
enum class OrganizationSizeBand {
    MICRO,
    SMALL,
    MEDIUM,
    LARGE,
    ;

    companion object {
        private const val MICRO_EMPLOYEES = 10
        private const val SMALL_EMPLOYEES = 50
        private const val MEDIUM_EMPLOYEES = 250
        private const val MICRO_TURNOVER = 2_000_000L
        private const val SMALL_TURNOVER = 10_000_000L
        private const val MEDIUM_TURNOVER = 50_000_000L

        /** The band of an organization with [employees] people and [turnover] whole euros a year. */
        fun of(employees: Int, turnover: Long): OrganizationSizeBand {
            val byHeadcount = when {
                employees < MICRO_EMPLOYEES -> MICRO
                employees < SMALL_EMPLOYEES -> SMALL
                employees < MEDIUM_EMPLOYEES -> MEDIUM
                else -> LARGE
            }
            val byTurnover = when {
                turnover <= MICRO_TURNOVER -> MICRO
                turnover <= SMALL_TURNOVER -> SMALL
                turnover <= MEDIUM_TURNOVER -> MEDIUM
                else -> LARGE
            }
            return maxOf(byHeadcount, byTurnover)
        }
    }
}

/**
 * What a consumer may know about an organization to propose things that fit it: the sector, and how big it is. No name,
 * contacts, tax number or free text (the services description is the organization's own words and is not passed on).
 *
 * @property sector sector id of the Regime Jurídico da Cibersegurança (DL 125/2025), e.g. `industria`
 * @property subsector subsector id within [sector], when the organization gave one
 */
data class OrganizationProfileDescription(
    val sector: String,
    val subsector: String?,
    val size: OrganizationSizeBand,
)

/**
 * Implemented by the organization plugin as a Spring bean, so features can read the minimal profile without depending
 * on it (ADR 0012: they react to its `OrganizationRegistered` event, then read here). Reads in the current tenant.
 * A consumer injects it with `ObjectProvider` and does nothing when it is absent.
 */
interface OrganizationProfileDescriber {
    /** The current tenant's profile; null before the organization registers. */
    fun describe(): OrganizationProfileDescription?
}
