package pt.alinha.core.compliance

import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.type.LogicalType
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.kotlinModule

/**
 * The YAML reader of the maps next to the catalogues, as strict as their schemas: a null list entry
 * (`controls: [~]`) and a quoted number (`mappingVersion: "2"`) are parse errors naming the file, not an NPE later or
 * a value the schema refuses.
 */
internal fun strictYamlMapper(): YAMLMapper = YAMLMapper.builder()
    .addModule(kotlinModule { enable(KotlinFeature.StrictNullChecks) })
    .withCoercionConfig(LogicalType.Integer) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
    .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    .build()
