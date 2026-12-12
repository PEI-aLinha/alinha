package pt.alinha.pluginapi

import java.util.UUID

/**
 * What one piece of provider evidence is about, in words a consumer can use without depending on the provider
 * (ADR 0012: ids travel in [EvidenceCollected], the details are read here).
 *
 * @property subject the repository (`org/name`) or the host or domain the check looked at
 * @property isDomain true when [subject] is an organization's domain (email, DNS), false for a repository or a web host
 * @property check the provider's check id, e.g. `branch_protection`
 * @property failed the check found a gap
 * @property what when [failed]: what is wrong, in plain European Portuguese (the provider's remediation guide)
 * @property why when [failed]: why it matters, in plain European Portuguese
 */
data class EvidenceDescription(
    val subject: String,
    val isDomain: Boolean,
    val check: String,
    val failed: Boolean,
    val what: String? = null,
    val why: String? = null,
)

/**
 * Implemented by a provider plugin as a Spring bean, so features can ask what its evidence is about without importing
 * the provider (which would couple them, and can form a cycle). Reads in the current tenant, like the provider's api.
 */
interface EvidenceDescriber {
    /** The plugin id this describes (`EvidenceCollected.provider`). */
    val provider: String

    /** The description of the evidence in the current tenant; null if there is none. */
    fun describe(evidenceId: UUID): EvidenceDescription?
}
