/** Shared plugin management service, schemas, and operation registration for GUI and MCP. */
package io.github.psd2live.application

import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.InstalledModifierPlugin
import io.github.psd2live.core.modifier.ModifierPluginDependencies
import io.github.psd2live.core.modifier.ModifierPluginManifest
import io.github.psd2live.core.modifier.ModifierPluginResolution
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Shared GUI/MCP service. Package installation is process state, not an edit of the current document. */
object WorkspacePluginManagement {
    fun execute(operation: String, request: JsonObject, store: ModifierPluginStore = ModifierPluginStore.shared): JsonObject {
        if (operation == "plugin_inspect") return buildJsonObject { put("plugins", JsonArray(listOf(describe(store.inspect(request.reqString("source"), request.optString("ref")), store, inspecting = true)))); put("problems", JsonArray(store.problems().map(::JsonPrimitive))) }
        when (operation) {
            "plugin_install" -> store.install(request.reqString("source"), request.optString("ref"))
            "plugin_enable", "plugin_disable", "plugin_uninstall" -> {
                val id = request.reqString("id")
                if (id == "builtin") {
                    require(operation != "plugin_uninstall") { "Bundled plugins can be disabled but cannot be deleted" }
                    store.setBuiltinsEnabled(operation == "plugin_enable")
                } else if (BuiltinModifierPlugins.entry(id)?.reference?.digest == request.reqString("digest")) {
                    require(operation != "plugin_uninstall") { "Bundled plugins can be disabled but cannot be deleted" }
                    val reference = BuiltinModifierPlugins.entry(id)!!.reference
                    require(request.reqString("digest") == reference.digest) { "Bundled plugin version changed" }
                    store.setBuiltinEnabled(reference, operation == "plugin_enable")
                } else {
                    val reference = store.snapshot().singleOrNull { it.reference.id == id && it.reference.digest == request.reqString("digest") }?.reference
                        ?: error("Installed plugin was not found")
                    if (operation == "plugin_uninstall") store.uninstall(reference) else store.setEnabled(reference, operation == "plugin_enable")
                }
            }
            "plugin_list" -> Unit
            else -> error("Unknown plugin operation: $operation")
        }
        return buildJsonObject {
            put("problems", JsonArray(store.problems().map(::JsonPrimitive)))
            putJsonArray("plugins") {
            BuiltinModifierPlugins.entries.forEach { entry -> addJsonObject {
                val reference = entry.reference
                val definition = entry.definition
                val manifest = entry.artifact?.manifest
                val algorithm = manifest?.algorithms?.singleOrNull { definition.type in it.aliases && definition.version == it.version }
                put("id", reference.id); put("version", reference.version); put("digest", reference.digest); put("name", definition.type)
                putResolution(store.resolution(reference), manifest)
                put("enabled", store.builtinEnabled(reference.id)); put("builtin", true); put("git_commit", JsonNull)
                putJsonArray("algorithms") { addJsonObject {
                    put("type", definition.type); put("version", definition.version); put("name", definition.type)
                    val builtinContext = if (definition.upstreamInputs || definition.plugin is ReadingModifierAlgorithmPlugin) 2 else 1
                    put("context_version", algorithm?.contextVersion ?: builtinContext)
                    put("config_schema", WorkspaceModifierSchemas.configuration(definition.type))
                    put("defaults", algorithm?.defaults ?: JsonObject(emptyMap()))
                    put("requires", JsonArray(definition.requires.sorted().map(::JsonPrimitive)))
                    put("provides", JsonArray(definition.provides.sorted().map(::JsonPrimitive)))
                    val targets = algorithm?.targets ?: if (definition.type == "swing") setOf("mesh", "deformer") else setOf("mesh")
                    put("targets", JsonArray(targets.sorted().map(::JsonPrimitive)))
                    put("reads", JsonArray((algorithm?.reads ?: setOf("*")).sorted().map(::JsonPrimitive)))
                    put("writes", JsonArray((algorithm?.writes ?: setOf("*")).sorted().map(::JsonPrimitive)))
                    put("exclusive_family", definition.exclusiveFamily?.let(::JsonPrimitive) ?: JsonNull)
                } }
            } }
            store.snapshot().filterNot { entry -> BuiltinModifierPlugins.entries.any { it.reference == entry.reference } }.forEach { add(describe(it, store)) }
        } }
    }

    private fun JsonObjectBuilder.putResolution(resolution: ModifierPluginResolution, manifest: ModifierPluginManifest?) {
        put("available", resolution.available)
        put("issues", JsonArray(resolution.issues.map(::JsonPrimitive)))
        put("dependencies", Json.encodeToJsonElement(manifest?.dependencies.orEmpty()))
        put("conflicts", Json.encodeToJsonElement(manifest?.conflicts.orEmpty()))
        put("resolved_dependencies", Json.encodeToJsonElement(resolution.dependencies))
    }

    private fun describe(entry: InstalledModifierPlugin, store: ModifierPluginStore, inspecting: Boolean = false) = buildJsonObject {
        val resolution = if (inspecting) ModifierPluginDependencies.resolve(entry.reference, store.packages().filterNot { it.reference == entry.reference } + entry) else store.resolution(entry.reference)
        putResolution(resolution, entry.manifest)
        put("id", entry.reference.id); put("version", entry.reference.version); put("digest", entry.reference.digest)
        put("name", entry.manifest.name); put("enabled", entry.enabled); put("builtin", false)
        put("git_commit", entry.gitCommit?.let(::JsonPrimitive) ?: JsonNull)
        putJsonArray("algorithms") { entry.manifest.algorithms.forEach { addJsonObject {
            put("type", it.type); put("version", it.version); put("name", it.name)
            put("context_version", it.contextVersion)
            put("config_schema", it.configSchema); put("defaults", it.defaults)
            put("requires", JsonArray(it.requires.sorted().map(::JsonPrimitive)))
            put("provides", JsonArray(it.provides.sorted().map(::JsonPrimitive)))
            put("targets", JsonArray(it.targets.sorted().map(::JsonPrimitive)))
            put("reads", JsonArray(it.reads.sorted().map(::JsonPrimitive))); put("writes", JsonArray(it.writes.sorted().map(::JsonPrimitive)))
            put("exclusive_family", it.exclusiveFamily?.let(::JsonPrimitive) ?: JsonNull)
        } } }
    }
}

object WorkspacePluginSchemas {
    private val s = WorkspaceResultSchema
    val jobs = setOf("plugin_inspect", "plugin_install", "plugin_enable", "plugin_disable", "plugin_uninstall")
    private val algorithm = s.obj(mapOf(
        "type" to s.handle(), "version" to s.integer(1), "name" to s.handle(), "context_version" to s.integer(1),
        "config_schema" to s.dictionary(JsonObject(emptyMap())), "defaults" to s.dictionary(JsonObject(emptyMap())),
        "provides" to s.array(s.handle()), "requires" to s.array(s.handle()), "targets" to s.array(s.handle()), "reads" to s.array(s.handle()), "writes" to s.array(s.handle()),
        "exclusive_family" to s.nullable(s.handle())))
    private val range = s.obj(mapOf("exact" to s.nullable(s.handle()), "minimum" to s.nullable(s.handle()), "maximum" to s.nullable(s.handle())), emptySet())
    private val relation = s.obj(mapOf("id" to s.handle(), "version" to range), setOf("id"))
    private val reference = s.obj(mapOf("id" to s.handle(), "version" to s.handle(), "digest" to s.handle(), "dependencyDigests" to s.dictionary(s.handle())), setOf("id", "version", "digest"))
    private val plugin = s.obj(mapOf(
        "available" to s.boolean(), "issues" to s.array(s.string()), "dependencies" to s.array(relation), "conflicts" to s.array(relation), "resolved_dependencies" to s.array(reference),
        "id" to s.handle(), "version" to s.handle(), "digest" to s.handle(), "name" to s.handle(),
        "enabled" to s.boolean(), "builtin" to s.boolean(), "git_commit" to s.nullable(s.handle()), "algorithms" to s.array(algorithm)))
    val result = s.obj(mapOf("plugins" to s.array(plugin), "problems" to s.array(s.string())))
    fun request(id: String) = when (id) {
        "plugin_list" -> s.obj(emptyMap())
        "plugin_inspect", "plugin_install" -> s.obj(
            mapOf(
                "source" to schemaNonEmptyString("Local directory, .zip archive path, or HTTPS/SSH/git:// repository URL."),
                "ref" to schemaNonEmptyString("Optional Git branch, tag, or commit when source is a Git URL."),
            ),
            setOf("source"),
        )
        else -> s.obj(
            mapOf(
                "id" to schemaNonEmptyString("Plugin package ID (or legacy 'builtin' for all bundled algorithms)."),
                "digest" to schemaNonEmptyString("Content SHA-256 digest returned by plugin_list."),
            ),
        )
    }
}

fun registerPluginOperations(registry: WorkspaceOperationRegistry, jobs: WorkspaceJobs) {
    for (id in WorkspacePluginSchemas.jobs + "plugin_list") {
        val background = id != "plugin_list"
        registry.register(WorkspaceOperationDefinition(id,
            "Manage local algorithm plugins. Install a local directory/ZIP or an HTTPS, SSH or git:// URL containing a built package; optional ref selects a Git branch, tag or commit. " +
                "Packages are executable local code, not sandboxed. No installation script or source build is run. Uninstall preserves document instances. " +
                "Bundled algorithms have individual package identities and can be enabled/disabled using the digest returned by plugin_list; they cannot be deleted. Legacy id=builtin,digest=builtin controls all bundled entries.",
            WorkspacePluginSchemas.request(id), if (background) WorkspaceOperationKind.SESSION else WorkspaceOperationKind.QUERY,
            workspaceBound = false, jobBacked = background, destructive = id == "plugin_uninstall",
            resultSchema = if (background) requireNotNull(WorkspaceJobResultSchemas.operationOutput(id)) else WorkspacePluginSchemas.result,
            jobResultSchema = if (background) WorkspacePluginSchemas.result else null,
            summary = when (id) {
                "plugin_list" -> "List installed and bundled algorithm plugins with digests, status, and algorithms."
                "plugin_inspect" -> "Validate a local directory, ZIP, or Git plugin package without installing or executing it."
                "plugin_install" -> "Install a pre-built algorithm plugin package from a local path, ZIP, or Git URL."
                "plugin_enable" -> "Enable an installed or bundled algorithm plugin by id/digest."
                "plugin_disable" -> "Disable an installed or bundled algorithm plugin by id/digest."
                "plugin_uninstall" -> "Uninstall a non-bundled algorithm plugin while preserving document instances."
                else -> "Manage local algorithm plugins."
            })) { request, _ ->
            if (!background) WorkspaceOperationOutput(WorkspacePluginManagement.execute(id, request)) else {
                val job = jobs.start(id, null, "plugins", WorkspacePluginSchemas.result) {
                    val completion = kotlin.coroutines.coroutineContext[WorkspaceJobCompletion]
                    runInterruptible(Dispatchers.IO) {
                        val result = WorkspaceOperationOutput(WorkspacePluginManagement.execute(id, request))
                        completion?.committed(result)
                        result
                    }
                }
                WorkspaceOperationOutput(job.toJson())
            }
        }
    }
}
