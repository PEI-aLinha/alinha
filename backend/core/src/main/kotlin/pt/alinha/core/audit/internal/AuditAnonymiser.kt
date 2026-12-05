package pt.alinha.core.audit.internal

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * `alinha.audit.anonymisation`. [pepper] is a secret that stays outside the database (OpenBao or an environment
 * variable): without it, the pseudonyms could be matched against a list of subs. Blank = nothing is anonymised.
 * [after] is never under a year: the database function refuses it too.
 */
@ConfigurationProperties("alinha.audit.anonymisation")
data class AuditAnonymisationProperties(
    val enabled: Boolean = true,
    val pepper: String = "",
    val after: Duration = Duration.ofDays(365),
    val batchSize: Int = 1000,
    val pollIntervalMs: Long = 86_400_000,
) {
    init {
        require(after >= Duration.ofDays(365)) { "alinha.audit.anonymisation.after must be at least one year (RNF15)" }
        require(batchSize > 0 && pollIntervalMs > 0) { "Invalid alinha.audit.anonymisation settings" }
    }
}

/**
 * Replaces the actor of audit entries older than a year with a stable pseudonym (RNF15, alinha#74). The application
 * role still cannot UPDATE the table: it calls `audit.anonymise_actors`, which changes `actor` and nothing else.
 */
@Component
@EnableConfigurationProperties(AuditAnonymisationProperties::class)
class AuditAnonymiser(private val jdbc: JdbcClient, private val properties: AuditAnonymisationProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var warned = false

    @Scheduled(fixedDelayString = "\${alinha.audit.anonymisation.poll-interval-ms:86400000}", initialDelayString = "PT1M")
    fun poll() {
        if (properties.enabled) anonymiseOnce()
    }

    /** @return entries anonymised in this run (all batches). 0, with a warning once, while no pepper is set. */
    fun anonymiseOnce(): Int {
        if (properties.pepper.isBlank()) {
            if (!warned) {
                warned = true
                log.warn("Audit anonymisation is off: set alinha.audit.anonymisation.pepper (RNF15)")
            }
            return 0
        }
        val cutoff = Instant.now().minus(properties.after)
        var total = 0
        do {
            val batch = jdbc.sql("select audit.anonymise_actors(:cutoff, :pepper, :batch)")
                .param("cutoff", java.sql.Timestamp.from(cutoff))
                .param("pepper", properties.pepper)
                .param("batch", properties.batchSize)
                .query(Int::class.java)
                .single()
            total += batch
        } while (batch == properties.batchSize)
        if (total > 0) log.info("Anonymised the actor of {} audit entries older than {}", total, properties.after)
        return total
    }
}
