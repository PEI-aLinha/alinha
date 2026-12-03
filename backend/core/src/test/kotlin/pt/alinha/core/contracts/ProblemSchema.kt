package pt.alinha.core.contracts

import com.networknt.schema.Schema
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import tools.jackson.dataformat.yaml.YAMLMapper

/** `components.schemas.Problem` of contracts/openapi/alinha.yaml: every error body of the public API must match it. */
object ProblemSchema {
    private val json = JsonMapper.builder().build()

    private val schema: Schema by lazy {
        val contract = YAMLMapper.builder().build()
            .readTree(ContractExamples.root.resolve("openapi/alinha.yaml").toFile())
        val problem = (contract.at("/components/schemas/Problem").deepCopy() as ObjectNode).apply {
            put("\$schema", "https://json-schema.org/draft/2020-12/schema")
        }
        // Formats are assertions here, so a `type` that is not a URI fails the test.
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) {
            it.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
        }.getSchema(SchemaLocation.of("https://alinha.pt/contracts/openapi/alinha.yaml#/components/schemas/Problem"), problem)
    }

    /** The violations of [body] (a JSON document), as `location: keyword`; empty when it matches. */
    fun violations(body: String): List<String> =
        schema.validate(json.readTree(body) as JsonNode).map { "${it.instanceLocation}: ${it.keyword}" }
}
