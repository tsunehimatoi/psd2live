/** Plugin contracts, manifest schema, embedding policy, and metadata types for modifier algorithms. */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Immutable identity captured by a document, never resolved to a newer package at replay time. */
@Serializable
data class ModifierPluginReference(val id: String, val version: String, val digest: String,
    val dependencyDigests: Map<String, String> = emptyMap())

/** Bounds are inclusive at minimum and exclusive at maximum; exact cannot be combined with bounds. */
@Serializable
data class ModifierPluginVersionRange(val exact: String? = null, val minimum: String? = null, val maximum: String? = null)

@Serializable
data class ModifierPluginDependency(val id: String, val version: ModifierPluginVersionRange = ModifierPluginVersionRange())

/** Execution is independent of packaging: bundled algorithms do not pay an IPC or serialization cost. */
fun interface ModifierAlgorithmPlugin {
    fun evaluate(input: RigIR, instance: RigModifierInstance, checkpoint: () -> Unit): RigIR
}

@Serializable
data class ModifierPluginParameter(
    val id: String,
    val name: String,
    val min: Float,
    val max: Float,
    val default: Float,
    val group: String? = null,
    val blend: Boolean = false,
    val repeat: Boolean = false,
) {
    fun definition(i18n: ModifierParameterI18n = ModifierParameterI18n.Empty) =
        io.github.psd2live.format.model.Parameter(
            id = id,
            name = i18n.resolveName(id, name),
            min = min,
            max = max,
            default = default,
            blend = blend,
            repeat = repeat,
        )

    fun resolvedGroup(i18n: ModifierParameterI18n = ModifierParameterI18n.Empty): String? =
        group?.let { i18n.resolveGroup(it) }
}

@Serializable
data class ModifierPluginAlgorithm(
    val type: String,
    val version: Int = 1,
    val name: String,
    val category: String = "plugins",
    val targets: Set<String> = setOf("mesh"),
    val requires: Set<String> = emptySet(),
    val exclusiveFamily: String? = null,
    val reads: Set<String> = setOf("*"),
    val writes: Set<String> = setOf("mesh"),
    /** Explicit owned object kinds created by this algorithm (e.g. parameters, warpDeformers, physicsGroups, derivedMeshes). */
    val creates: Set<String> = emptySet(),
    /** Explicit target channels modified by this algorithm (e.g. mesh.offsets, mesh.opacity, deformer.keyforms). */
    val modifies: Set<String> = emptySet(),
    val composableKinds: Set<String> = emptySet(),
    val configSchema: JsonObject,
    val defaults: JsonObject,
    val parameters: List<ModifierPluginParameter> = emptyList(),
    /** Stable document types retained by a bundled algorithm after moving into a package. */
    val aliases: Set<String> = emptySet(),
    /** Deterministic legacy names derived from an instance-owned output token. */
    val derivedOutputs: List<ModifierPluginDerivedOutput> = emptyList(),
    /** 2 opts into explicit upstream capability snapshots; existing packages retain context version 1. */
    val contextVersion: Int = 1,
    val provides: Set<String> = emptySet(),
    /** Optional host-captured author context contract (e.g. "face.skin-clip") for standalone plugins. */
    val authorContext: String? = null,
)

@Serializable
data class ModifierPluginDerivedOutput(
    val kind: String,
    val localName: String,
    val prefix: String,
    val suffixes: Set<String> = setOf(""),
    /** Also allow canonical numbered siblings _2 through _10000. */
    val numbered: Boolean = false,
) {
    init {
        require(localName.isNotBlank() && prefix.length <= 128 && suffixes.size in 1..32)
        require((listOf(localName, prefix) + suffixes).all { it.length <= 256 && it.none(Char::isISOControl) })
    }

    fun matches(instance: RigModifierInstance, outputKind: String, id: String): Boolean {
        if (kind != outputKind) return false
        val base = prefix + instance.outputId(localName)
        if (!id.startsWith(base)) return false
        val suffix = id.removePrefix(base)
        if (suffix in suffixes) return true
        if (!numbered || !suffix.startsWith("_")) return false
        val index = suffix.drop(1).toIntOrNull() ?: return false
        return index in 2..10000 && suffix == "_$index"
    }
}

object PluginEmbedPolicy {
    const val AUTO = "auto"
    const val EMBED = "embed"
    const val EXTERNAL_ONLY = "external-only"
    const val DEFAULT_MAX_AUTO_EMBED_BYTES: Long = 10L * 1024L * 1024L

    val supported: Set<String> = setOf(AUTO, EMBED, EXTERNAL_ONLY)

    fun shouldEmbed(
        embedPolicy: String,
        totalPackageBytes: Long,
        maxAutoEmbedBytes: Long = DEFAULT_MAX_AUTO_EMBED_BYTES,
    ): Boolean {
        require(embedPolicy in supported) { "Unsupported embedPolicy: $embedPolicy" }
        require(totalPackageBytes >= 0L) { "Package size must be non-negative" }
        require(maxAutoEmbedBytes >= 0L) { "Max auto embed size must be non-negative" }
        return when (embedPolicy) {
            EXTERNAL_ONLY -> false
            EMBED -> true
            AUTO -> totalPackageBytes <= maxAutoEmbedBytes
            else -> false
        }
    }
}

@Serializable
data class ExternalArtifactRef(
    val artifactId: String,
    val sha256: String,
    val sourceRef: String,
    val sizeBytes: Long,
    val kind: String,
) {
    init {
        require(artifactId.isNotBlank() && artifactId.length <= 256 && artifactId.none(Char::isISOControl)) {
            "Invalid external artifactId"
        }
        require(sha256.matches(Regex("[a-f0-9]{64}"))) {
            "Invalid external artifact sha256: $sha256"
        }
        require(sourceRef.isNotBlank() && sourceRef.length <= 2048 && sourceRef.none(Char::isISOControl)) {
            "Invalid external artifact sourceRef"
        }
        require(sizeBytes >= 0L) { "External artifact sizeBytes must be non-negative" }
        require(kind.isNotBlank() && kind.length <= 64 && kind.none(Char::isISOControl)) {
            "Invalid external artifact kind"
        }
    }
}

@Serializable
data class ModifierPluginManifest(
    val protocol: Int = 1,
    val id: String,
    val version: String,
    val name: String,
    /** Platform keys are windows-x86_64, linux-x86_64, macos-aarch64, etc. Optional for `jvm-inprocess-v1`. */
    val commands: Map<String, List<String>> = emptyMap(),
    /** SHA-256 of every payload file; the manifest itself is hashed as part of the package identity. */
    val files: Map<String, String>,
    val algorithms: List<ModifierPluginAlgorithm>,
    val dependencies: List<ModifierPluginDependency> = emptyList(),
    val conflicts: List<ModifierPluginDependency> = emptyList(),
    /**
     * Execution runtime mode:
     * - `"jvm-inprocess-v1"`: unified thin-JAR in-process plugins
     * - `"wasm-inprocess-v1"`: sandboxed pure-JVM WebAssembly plugins
     * - `"external-service-v1"`: process/service-isolated heavy AI / Python / GPU plugins
     * - `null` or `"jvm-worker"`: legacy worker processes
     */
    val runtimeMode: String? = null,
    /** Fully-qualified [InProcessModifierModule] class name for `runtimeMode == "jvm-inprocess-v1"`. */
    val entrypointClass: String? = null,
    /** Relative path to the `.wasm` module inside the package for `runtimeMode == "wasm-inprocess-v1"`. */
    val wasmModule: String? = null,
    /** Project embedding policy: `"auto"` (embed if <= 10 MB), `"embed"`, or `"external-only"` (never embed in `.psd2live`). */
    val embedPolicy: String = PluginEmbedPolicy.AUTO,
    /** Relative paths to extra pure-JVM JARs inside the plugin package (e.g. `libs/foo.jar`). */
    val libs: List<String> = emptyList(),
    /** Declarative references to heavy external models/runtimes (never embedded in `.psd2live`). */
    val externalArtifacts: List<ExternalArtifactRef> = emptyList(),
) {
    fun shouldEmbedInProject(
        totalPackageBytes: Long,
        maxAutoEmbedBytes: Long = PluginEmbedPolicy.DEFAULT_MAX_AUTO_EMBED_BYTES,
    ): Boolean = PluginEmbedPolicy.shouldEmbed(embedPolicy, totalPackageBytes, maxAutoEmbedBytes)
}
