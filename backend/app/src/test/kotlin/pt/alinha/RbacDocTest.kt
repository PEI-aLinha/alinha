package pt.alinha

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.core.type.filter.AssignableTypeFilter
import org.springframework.stereotype.Component
import org.springframework.util.ReflectionUtils
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.Roles
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.TenantAgnostic
import pt.alinha.pluginapi.AlinhaPlugin
import java.lang.reflect.Method
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

private const val START = "<!-- rbac:generated:start -->"
private const val END = "<!-- rbac:generated:end -->"

/** Column titles; a role without one is listed under its realm name. */
private val ROLE_TITLES = mapOf(
    "consultant" to "Consultant",
    "responsible" to "Designated Officer",
    "analyst" to "Analyst",
    "registrant" to "Registrant",
)

/**
 * `docs/rbac.md` lists every endpoint of the app with the permission it requires and the roles that have it, generated
 * from `@RequiresPermission`, `@TenantAgnostic` and the plugin manifests (alinha#222). The test fails when the
 * document drifts from the code; run it with `RBAC_WRITE=true` to rewrite the generated part. That run still fails, so
 * a variable left exported cannot turn the check into one that repairs itself.
 */
class RbacDocTest {
    @Test
    fun `docs rbac md matches the endpoints and grants in the code`() {
        val doc = repoRoot().resolve("docs/rbac.md")
        val text = Files.readString(doc)
        val start = text.indexOf(START)
        val end = text.indexOf(END)
        assertThat(start).describedAs("$START … $END markers in docs/rbac.md").isNotNegative().isLessThan(end)

        val generated = "$START\n${generate()}$END"
        val current = text.substring(start, end + END.length)
        if (System.getenv("RBAC_WRITE") == "true" && current != generated) {
            replaceAtomically(doc, text.replace(current, generated))
            fail<Unit>("docs/rbac.md rewritten: review the diff and run the test again")
        }
        assertThat(current)
            .describedAs("docs/rbac.md is out of date: run `RBAC_WRITE=true ./gradlew :app:test --tests '*RbacDocTest*'`")
            .isEqualTo(generated)
    }

    /**
     * Through a temporary file, so an interrupted run cannot leave the tracked document truncated. The temporary file
     * starts as a copy, which keeps the document's mode (a new temporary file is readable by its owner only).
     */
    private fun replaceAtomically(file: Path, text: String) {
        val temp = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
        try {
            Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            Files.writeString(temp, text)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Test
    fun `rewriting the document keeps its mode`(@TempDir dir: Path) {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews())
        val file = Files.writeString(dir.resolve("rbac.md"), "old")
        val mode = PosixFilePermissions.fromString("rw-r--r--")
        Files.setPosixFilePermissions(file, mode)

        replaceAtomically(file, "new")

        assertThat(Files.readString(file)).isEqualTo("new")
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(mode)
    }

    private open class BaseController {
        @GetMapping("/inherited")
        fun inherited() = Unit
    }

    @RequestMapping("/base")
    private class ChildController : BaseController()

    @Test
    fun `an endpoint inherited from a base controller is listed`() {
        assertThat(endpointsOf(ChildController::class.java).map { "${it.method} ${it.path}" })
            .containsExactly("GET /base/inherited")
    }

    @RequestMapping("/contract")
    private interface ContractApi {
        @GetMapping("/declared")
        @RequiresPermission("plugins")
        fun declared()

        @GetMapping("/default")
        fun byDefault() = Unit
    }

    private class ContractController : ContractApi {
        override fun declared() = Unit
    }

    @Test
    fun `a mapping declared on an interface is listed`() {
        assertThat(endpointsOf(ContractController::class.java).map { "${it.method} ${it.path} ${it.permission}" })
            .containsExactlyInAnyOrder("GET /contract/declared plugins:read", "GET /contract/default null")
    }

    private fun generate(): String {
        val registry = RolePermissionRegistry(PluginRegistry(plugins()))
        val roles = Roles.KNOWN.toList()
        val byRole = roles.associateWith { registry.permissionsFor(setOf(it)) }
        val titles = roles.joinToString(" | ") { ROLE_TITLES[it] ?: it }
        val separator = "---|".repeat(roles.size)
        val endpoints = endpoints()
        val permissions = (byRole.values.flatten() + endpoints.mapNotNull { it.permission }).toSortedSet()
        return buildString {
            appendLine("### Permission catalogue")
            appendLine()
            appendLine("`@TenantAgnostic` counts the endpoints that need no organization: the only ones a registrant reaches.")
            appendLine()
            appendLine("| Permission | $titles | Endpoints | `@TenantAgnostic` |")
            appendLine("|---|$separator---|---|")
            for (permission in permissions) {
                val used = endpoints.filter { it.permission == permission }
                append("| `$permission` | ")
                append(roles.joinToString(" | ") { yesNo(permission in byRole.getValue(it)) })
                appendLine(" | ${countOf(used.size)} | ${countOf(used.count { it.tenantAgnostic })} |")
            }
            appendLine()
            appendLine("### Endpoint × role")
            appendLine()
            appendLine("A registrant has no organization yet, so it reaches only `@TenantAgnostic` endpoints. On every other")
            appendLine("endpoint a consultant also names one of their assigned organizations in the `X-Alinha-Tenant` header.")
            appendLine()
            appendLine("| Endpoint | Permission | $titles |")
            appendLine("|---|---|$separator")
            for (e in endpoints) {
                val permission = e.permission ?: "none (refused: deny by default)"
                // `/internal/**` is the BFF's own call with the user's token: the browser cannot reach it.
                val caller = if (e.path.startsWith("/internal/")) " (BFF only)" else ""
                append("| `${e.method} ${e.path}`$caller | ${if (e.permission == null) permission else "`$permission`"} | ")
                append(
                    roles.joinToString(" | ") { role ->
                        val granted = e.permission != null && e.permission in byRole.getValue(role)
                        yesNo(granted && (role != "registrant" || e.tenantAgnostic))
                    },
                )
                appendLine(" |")
            }
        }
    }

    private fun countOf(endpoints: Int) = if (endpoints == 0) "none" else endpoints.toString()

    private fun yesNo(value: Boolean) = if (value) "yes" else "no"

    private data class Endpoint(val method: String, val path: String, val permission: String?, val tenantAgnostic: Boolean)

    private fun endpoints(): List<Endpoint> =
        ClassPathScanningCandidateComponentProvider(false)
            .apply { addIncludeFilter(AnnotationTypeFilter(RestController::class.java)) }
            .findCandidateComponents("pt.alinha")
            .map { Class.forName(it.beanClassName) }
            .flatMap(::endpointsOf)
            .distinct()
            .sortedWith(compareBy({ it.path }, { METHOD_ORDER.indexOf(it.method) }))

    private fun endpointsOf(type: Class<*>): List<Endpoint> {
        val base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping::class.java)?.path?.firstOrNull().orEmpty()
        // Inherited mappings too, as Spring serves them: from a base controller, or declared on an interface.
        return ReflectionUtils.getUniqueDeclaredMethods(type, ReflectionUtils.USER_DECLARED_METHODS).flatMap { method ->
            val mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java)
                ?: return@flatMap emptyList()
            val paths = mapping.path.ifEmpty { arrayOf("") }
            val methods = mapping.method.map { it.name }.ifEmpty { listOf("ANY") }
            paths.flatMap { path -> methods.map { Endpoint(it, base + path, permissionOf(method, type), tenantAgnostic(method, type)) } }
        }
    }

    private fun permissionOf(method: Method, type: Class<*>): String? =
        (
            AnnotatedElementUtils.findMergedAnnotation(method, RequiresPermission::class.java)
                ?: AnnotatedElementUtils.findMergedAnnotation(type, RequiresPermission::class.java)
            )?.let { "${it.resource}:${it.action}" }

    private fun tenantAgnostic(method: Method, type: Class<*>): Boolean =
        AnnotatedElementUtils.hasAnnotation(method, TenantAgnostic::class.java) ||
            AnnotatedElementUtils.hasAnnotation(type, TenantAgnostic::class.java)

    /** The plugin beans, as [PluginYamlConsistencyTest] finds them. */
    private fun plugins(): List<AlinhaPlugin> =
        ClassPathScanningCandidateComponentProvider(false)
            .apply { addIncludeFilter(AssignableTypeFilter(AlinhaPlugin::class.java)) }
            .apply { addExcludeFilter { reader, _ -> !reader.annotationMetadata.isAnnotated(Component::class.java.name) } }
            .findCandidateComponents("pt.alinha")
            .map { Class.forName(it.beanClassName).getDeclaredConstructor().newInstance() as AlinhaPlugin }

    private fun repoRoot(): Path {
        var dir = Paths.get("").toAbsolutePath()
        while (!Files.exists(dir.resolve("settings.gradle.kts"))) dir = requireNotNull(dir.parent) { "repo root not found" }
        return dir
    }

    private companion object {
        val METHOD_ORDER = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "ANY")
    }
}
