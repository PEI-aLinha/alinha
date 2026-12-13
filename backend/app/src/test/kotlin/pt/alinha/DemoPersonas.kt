package pt.alinha

import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyString
import org.mockito.BDDMockito.willAnswer
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContact
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMember
import pt.alinha.core.tenant.TenantMembership
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The demo users of the dev realm. Their ids are fixed there, so the seed can give them tasks and notices. */
class DemoPersonas(
    val officer: String,
    val analyst: String,
    val consultant: String,
    val secondConsultant: String,
    val names: Map<String, String>,
) {
    val subjects get() = setOf(officer, analyst, consultant, secondConsultant)

    /**
     * Stands in for Keycloak. Bearer tokens: `officer` and `analyst` (the factory's), `metal-officer` (the metalworks
     * has no client persona, only its seed needs one) and `consultant`.
     */
    fun signIn(
        decoder: JwtDecoder,
        membership: TenantMembership,
        contacts: ConsultantContacts,
        directory: UserDirectory,
        tenants: TenantContext,
    ) {
        willAnswer { call ->
            val token = call.getArgument<String>(0)
            val factory = "tenant_id" to FACTORY.toString()
            when (token) {
                "officer" -> jwt(token, officer, "responsible", factory)
                "analyst" -> jwt(token, analyst, "analyst", factory)
                "metal-officer" -> jwt(token, "demo-seed:$METAL", "responsible", "tenant_id" to METAL.toString())
                else -> jwt(token, consultant, "consultant", "tenants" to listOf("$FACTORY", "$METAL"))
            }
        }.given(decoder).decode(anyString())
        willAnswer {
            if (tenants.current().value != FACTORY) emptyList<TenantMember>()
            else listOf(
                TenantMember(officer, "rui.santos@compagueda.pt", names[officer], "responsible"),
                TenantMember(analyst, "pedro.almeida@tiagueda.pt", names[analyst], "analyst"),
            )
        }.given(membership).members()
        val consultants = {
            listOf(ConsultantContact(consultant, "marta.ferreira@alinha.pt", null)) +
                if (tenants.current().value != METAL) emptyList()
                else listOf(ConsultantContact(secondConsultant, "joao.pereira@alinha.pt", null))
        }
        willAnswer { consultants() }.given(contacts).consultants()
        willAnswer { consultants().associate { it.subject to it.email!! } }.given(contacts).consultantEmails()
        willAnswer { call ->
            call.getArgument<Collection<String>>(0).associateWith {
                DisplayName(names[it] ?: "Utilizador removido", DisplayNameKind.PERSON)
            }
        }.given(directory).names(anyCollection())
    }

    private fun jwt(token: String, subject: String, role: String, claim: Pair<String, Any>): Jwt =
        Jwt.withTokenValue(token).header("alg", "none").subject(subject)
            .claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf(role)))
            .claim(claim.first, claim.second)
            .build()

    companion object {
        val FACTORY: UUID = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val METAL: UUID = UUID.fromString("22222222-2222-4222-8222-222222222222")

        fun read(repoRoot: Path): DemoPersonas {
            val users = JsonMapper().readTree(Files.readString(repoRoot.resolve("deploy/keycloak/alinha-realm.json")))["users"]
            fun user(username: String) = users.first { it["username"].asString() == username }
            val officer = user("rui.santos@compagueda.pt")
            val analyst = user("pedro.almeida@tiagueda.pt")
            val consultant = user("marta.ferreira@alinha.pt")
            val second = user("joao.pereira@alinha.pt")
            val people = listOf(officer, analyst, consultant, second)
            return DemoPersonas(
                officer["id"].asString(), analyst["id"].asString(), consultant["id"].asString(), second["id"].asString(),
                people.associate { it["id"].asString() to "${it["firstName"].asString()} ${it["lastName"].asString()}" },
            )
        }
    }
}
