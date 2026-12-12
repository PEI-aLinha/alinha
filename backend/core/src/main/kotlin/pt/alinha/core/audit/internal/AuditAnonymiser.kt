package pt.alinha.core.audit.internal

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** The same minimum as `audit.anonymise_actors`, so a short pepper stops the startup instead of failing every run. */
private const val MIN_PEPPER_LENGTH = 16

/** Room for a difference between the application's clock and the database's, and for its time zone. */
private val CUTOFF_MARGIN: Duration = Duration.ofDays(1)

/**
 * Entries older than the result may be anonymised: at least [after] old, and safely older than the database's limit,
 * `now() - interval '1 year'`. That is a calendar year (366 days across a 29 February), so 365 days is not enough.
 */
internal fun anonymisationCutoff(now: Instant, after: Duration): Instant =
    minOf(now.minus(after), now.atOffset(ZoneOffset.UTC).minusYears(1).toInstant().minus(CUTOFF_MARGIN))

/**
 * `alinha.audit.anonymisation`. [pepper] is a secret that stays outside the database (OpenBao or an environment
 * variable): without it, the pseudonyms could be matched against a list of subs. Blank = nothing is anonymised.
 * [after] is never under a year: the database function refuses it too (see [anonymisationCutoff]).
 * `poll-interval-ms` (daily by default) is read only by the `@Scheduled` on [AuditAnonymiser.poll].
 */
@ConfigurationProperties("alinha.audit.anonymisation")
data class AuditAnonymisationProperties(
    val enabled: Boolean = true,
    val pepper: String = "",
    val after: Duration = Duration.ofDays(365),
    val batchSize: Int = 1000,
) {
    init {
        require(after >= Duration.ofDays(365)) { "alinha.audit.anonymisation.after must be at least one year (RNF15)" }
        require(pepper.isBlank() || pepper.length >= MIN_PEPPER_LENGTH) {
            "alinha.audit.anonymisation.pepper must have at least $MIN_PEPPER_LENGTH characters (or be blank: off)"
        }
        require(batchSize > 0) { "Invalid alinha.audit.anonymisation settings" }
    }
}

/**
 * Replaces the actor of audit entries older than a year with a stable pseudonym (RNF15, alinha#74), and the two other
 * places a core entry names a person: the `entity_id` of a `member` entry and `details.consultant`. The application
 * role still cannot UPDATE the table: it calls `audit.anonymise_actors`, which changes those and nothing else.
 */
@Component
@EnableConfigurationProperties(AuditAnonymisationProperties::class)
class AuditAnonymiser(private val jdbc: JdbcClient, private val properties: AuditAnonymisationProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var warned = false

    @Scheduled(fixedDelayString = "\${alinha.audit.anonymisation.poll-interval-ms:86400000}", initialDelayString = "PT1M")
    fun poll() {
        if (!properties.enabled) return
        anonymiseOnce()
        anonymisePortfolioOnce()
    }

    /** @return entries anonymised in this run (all batches). 0, with a warning once, while no pepper is set. */
    fun anonymiseOnce(): Int = anonymiseWith("audit.anonymise_actors", "audit")

    /** The same for `core.portfolio_audit_event` (ADR 0029): the same pepper, so a person has one pseudonym in both trails. */
    fun anonymisePortfolioOnce(): Int = anonymiseWith("core.anonymise_portfolio_actors", "portfolio audit")

    private fun anonymiseWith(function: String, what: String): Int {
        if (properties.pepper.isBlank()) {
            if (!warned) {
                warned = true
                log.warn("Audit anonymisation is off: set alinha.audit.anonymisation.pepper (RNF15)")
            }
            return 0
        }
        val cutoff = anonymisationCutoff(Instant.now(), properties.after)
        var total = 0
        do {
            val batch = jdbc.sql("select $function(:cutoff, :pepper, :batch)")
                .param("cutoff", java.sql.Timestamp.from(cutoff))
                .param("pepper", properties.pepper)
                .param("batch", properties.batchSize)
                .query(Int::class.java)
                .single()
            total += batch
        } while (batch == properties.batchSize)
        if (total > 0) log.info("Anonymised the actor of {} {} entries older than {}", total, what, properties.after)
        return total
    }
}
