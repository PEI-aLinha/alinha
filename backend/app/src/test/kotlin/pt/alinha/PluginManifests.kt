package pt.alinha

import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.AssignableTypeFilter
import org.springframework.stereotype.Component
import pt.alinha.pluginapi.AlinhaPlugin
import pt.alinha.pluginapi.PluginManifest

/** The manifests of the plugin beans: concrete `@Component` classes implementing [AlinhaPlugin] (test fixtures are not). */
internal fun pluginManifests(): List<PluginManifest> =
    ClassPathScanningCandidateComponentProvider(false)
        .apply { addIncludeFilter(AssignableTypeFilter(AlinhaPlugin::class.java)) }
        .apply { addExcludeFilter { reader, _ -> !reader.annotationMetadata.isAnnotated(Component::class.java.name) } }
        .findCandidateComponents("pt.alinha")
        .map { instantiate(Class.forName(it.beanClassName)).manifest }

private fun instantiate(type: Class<*>): AlinhaPlugin {
    val constructor = runCatching { type.getDeclaredConstructor() }.getOrElse {
        throw IllegalStateException(
            "${type.name} needs a no-argument constructor: the AlinhaPlugin bean only describes the plugin, " +
                "inject dependencies elsewhere",
            it,
        )
    }
    return constructor.newInstance() as AlinhaPlugin
}
