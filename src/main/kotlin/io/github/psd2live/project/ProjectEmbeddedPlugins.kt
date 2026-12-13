package io.github.psd2live.project

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Path

/**
 * Policy controlling whether a plugin package's binary blob may be embedded inside a `.psd2live` v3 archive.
 */
internal enum class ProjectPluginEmbedPolicy(val wireValue: String) {
	/** Embed the `.p2lplugin` blob when its size is within the lightweight cap (default 10 MB). */
	EMBED_IF_LIGHTWEIGHT("embed-if-lightweight"),

	/** Never embed the binary blob; record only lightweight declarative metadata and [ExternalPluginArtifactRef]s. */
	EXTERNAL_ONLY("external-only");

	companion object {
		fun fromWireValue(value: String?): ProjectPluginEmbedPolicy = when (value?.trim()?.lowercase()) {
			EXTERNAL_ONLY.wireValue -> EXTERNAL_ONLY
			else -> EMBED_IF_LIGHTWEIGHT
		}
	}
}

/**
 * Declarative reference to a large or externally hosted plugin artifact (e.g., neural weights, native runtime)
 * that is intentionally never bundled into `.psd2live`.
 */
internal data class ExternalPluginArtifactRef(
	val artifactId: String,
	val sha256: String,
	val sourceRef: String,
	val sizeBytes: Long,
	val kind: String,
) {
	fun toJson(): JsonObject = buildJsonObject {
		put("artifactId", artifactId)
		put("sha256", sha256.lowercase())
		put("sourceRef", sourceRef)
		put("sizeBytes", sizeBytes)
		put("kind", kind)
	}

	companion object {
		fun fromJson(obj: JsonObject): ExternalPluginArtifactRef = ExternalPluginArtifactRef(
			artifactId = obj.getValue("artifactId").jsonPrimitive.content,
			sha256 = obj.getValue("sha256").jsonPrimitive.content.lowercase(),
			sourceRef = obj.getValue("sourceRef").jsonPrimitive.content,
			sizeBytes = obj.getValue("sizeBytes").jsonPrimitive.long,
			kind = obj.getValue("kind").jsonPrimitive.content,
		)
	}
}

/**
 * Entry in `plugins/index.json` describing a plugin referenced by a v3 project archive.
 * When [entryPath] is non-null, the deduplicated `.p2lplugin` blob is stored in the archive at [entryPath].
 * When [entryPath] is null (e.g., `external-only` or oversized > 10 MB), only declarative metadata is recorded.
 */
internal data class EmbeddedPluginDescriptor(
	val pluginId: String,
	val version: String,
	val sha256: String,
	val entryPath: String?,
	val sizeBytes: Long,
	val embedPolicy: String,
	val externalArtifacts: List<ExternalPluginArtifactRef> = emptyList(),
) {
	val isEmbedded: Boolean get() = !entryPath.isNullOrBlank()

	fun toJson(): JsonObject = buildJsonObject {
		put("pluginId", pluginId)
		put("version", version)
		put("sha256", sha256.lowercase())
		entryPath?.let { put("entryPath", it) }
		put("sizeBytes", sizeBytes)
		put("embedPolicy", embedPolicy)
		if (externalArtifacts.isNotEmpty()) {
			putJsonArray("externalArtifacts") {
				externalArtifacts
					.sortedWith(compareBy<ExternalPluginArtifactRef> { it.artifactId }.thenBy { it.sha256 })
					.forEach { add(it.toJson()) }
			}
		}
	}

	companion object {
		fun fromJson(obj: JsonObject): EmbeddedPluginDescriptor = EmbeddedPluginDescriptor(
			pluginId = obj.getValue("pluginId").jsonPrimitive.content,
			version = obj.getValue("version").jsonPrimitive.content,
			sha256 = obj.getValue("sha256").jsonPrimitive.content.lowercase(),
			entryPath = obj["entryPath"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
			sizeBytes = obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
			embedPolicy = obj["embedPolicy"]?.jsonPrimitive?.contentOrNull
				?: ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT.wireValue,
			externalArtifacts = (obj["externalArtifacts"] as? JsonArray)
				?.map { ExternalPluginArtifactRef.fromJson(it.jsonObject) }
				.orEmpty(),
		)
	}
}

/**
 * Resolved plugin package returned by [PluginPackageResolver] during v3 archive save.
 * [packageBytes] is lazy and is never invoked when [embedPolicy] is [ProjectPluginEmbedPolicy.EXTERNAL_ONLY]
 * or [sizeBytes] exceeds the configured embedding cap.
 */
internal data class ResolvedPluginPackage(
	val pluginId: String,
	val version: String,
	val sha256: String,
	val sizeBytes: Long,
	val embedPolicy: ProjectPluginEmbedPolicy = ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT,
	val externalArtifacts: List<ExternalPluginArtifactRef> = emptyList(),
	val packagePath: Path? = null,
	val packageBytes: (() -> ByteArray)? = null,
)

/**
 * Callback interface decoupling the `project` persistence layer from application/runtime plugin stores.
 */
internal fun interface PluginPackageResolver {
	fun resolve(pluginReference: JsonObject): ResolvedPluginPackage?

	companion object {
		val NONE = PluginPackageResolver { null }
	}
}

/**
 * Helpers for v3 project-bundled lightweight plugins (`plugins/index.json` + `plugins/<sha256>.p2lplugin`).
 */
internal object ProjectEmbeddedPlugins {
	const val PLUGINS_PREFIX = "plugins/"
	const val PLUGINS_INDEX = "plugins/index.json"
	const val PLUGIN_BLOB_EXTENSION = ".p2lplugin"
	const val DEFAULT_MAX_EMBED_BYTES: Long = 10L * 1024L * 1024L
	const val INDEX_VERSION = 1

	private val sha256Regex = Regex("[0-9a-f]{64}")
	private val json = Json { ignoreUnknownKeys = true }

	fun isValidSha256(value: String): Boolean = sha256Regex.matches(value.lowercase())

	fun entryPathForSha256(sha256: String): String {
		val normalized = sha256.lowercase()
		require(isValidSha256(normalized)) { "Invalid plugin SHA-256: $sha256" }
		return "$PLUGINS_PREFIX$normalized$PLUGIN_BLOB_EXTENSION"
	}

	fun sha256FromEntryPath(entryName: String): String? {
		if (!entryName.startsWith(PLUGINS_PREFIX) || !entryName.endsWith(PLUGIN_BLOB_EXTENSION)) return null
		val hash = entryName.removePrefix(PLUGINS_PREFIX).removeSuffix(PLUGIN_BLOB_EXTENSION).lowercase()
		return hash.takeIf { isValidSha256(it) }
	}

	fun shouldEmbedBlob(
		sizeBytes: Long,
		embedPolicy: ProjectPluginEmbedPolicy,
		maxEmbedBytes: Long = DEFAULT_MAX_EMBED_BYTES,
	): Boolean = embedPolicy != ProjectPluginEmbedPolicy.EXTERNAL_ONLY &&
		sizeBytes >= 0L &&
		sizeBytes <= maxEmbedBytes

	fun encodeIndex(descriptors: Collection<EmbeddedPluginDescriptor>): ByteArray {
		val sorted = descriptors.sortedWith(
			compareBy<EmbeddedPluginDescriptor> { it.pluginId }
				.thenBy { it.version }
				.thenBy { it.sha256.lowercase() }
		)
		return buildJsonObject {
			put("version", INDEX_VERSION)
			putJsonArray("plugins") { sorted.forEach { add(it.toJson()) } }
		}.toString().encodeToByteArray()
	}

	fun decodeIndex(bytes: ByteArray): List<EmbeddedPluginDescriptor> {
		val obj = json.parseToJsonElement(bytes.decodeToString()).jsonObject
		val version = obj["version"]?.jsonPrimitive?.intOrNull ?: INDEX_VERSION
		require(version == INDEX_VERSION) { "Unsupported embedded plugin index version: $version" }
		return (obj["plugins"] as? JsonArray)
			?.map { EmbeddedPluginDescriptor.fromJson(it.jsonObject) }
			.orEmpty()
	}

	fun extractReferenceId(ref: JsonObject): String? =
		ref["id"]?.jsonPrimitive?.contentOrNull ?: ref["pluginId"]?.jsonPrimitive?.contentOrNull

	fun extractReferenceVersion(ref: JsonObject): String? =
		ref["version"]?.jsonPrimitive?.contentOrNull

	fun extractReferenceSha256(ref: JsonObject): String? =
		(ref["sha256"] ?: ref["digest"])?.jsonPrimitive?.contentOrNull?.lowercase()
}
