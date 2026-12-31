package io.github.psd2live.project

import io.github.psd2live.AppVersion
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
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * Formal 3-layer version governance for PSD2Live Project Format v3+.
 *
 * Layer 1: [containerVersion] / [minReaderVersion] — bumped only on incompatible container/packfile layout changes.
 * Layer 2: [requiredCapabilities] (strict reject on unknown) & [optionalCapabilities] (safe ignore on unknown).
 * Layer 3: [schemaRegistry] — independent monotonically increasing integer schema version per logical subtree.
 */
internal object ProjectCapabilities {
	const val PACK_ZSTD_V1 = "pack.zstd.v1"
	const val PACK_DEFLATE_V1 = "pack.deflate.v1"
	const val TREE_RIG_SPLIT_V1 = "tree.rig-split.v1"
	const val JOURNAL_CHUNKED_V1 = "journal.chunked.v1"
	const val BINARY_FLOAT_V1 = "encoding.binary-float.v1"

	const val CACHE_HEAD_V1 = "cache.head.v1"
	const val INDEX_HISTORY_V1 = "index.history.v1"
	const val REFS_GIT_V1 = "refs.git.v1"
	const val EMBEDDED_PLUGINS_V1 = "embedded_plugins_v1"

	val SUPPORTED_REQUIRED: Set<String> = setOf(
		PACK_ZSTD_V1,
		PACK_DEFLATE_V1,
		TREE_RIG_SPLIT_V1,
		JOURNAL_CHUNKED_V1,
		BINARY_FLOAT_V1,
	)

	val SUPPORTED_OPTIONAL: Set<String> = setOf(
		CACHE_HEAD_V1,
		INDEX_HISTORY_V1,
		REFS_GIT_V1,
		EMBEDDED_PLUGINS_V1,
	)
}

internal object ProjectSchemaRegistry {
	const val DOCUMENT = "document"
	const val SOURCE = "source"
	const val LAYERS = "layers"
	const val SETTINGS = "settings"
	const val LAYOUT = "layout"
	const val ASSETS = "assets"
	const val SCENE = "scene"
	const val ATLAS = "atlas"
	const val RIG_CORE = "rig.core"
	const val RIG_MODIFIERS = "rig.modifiers"
	const val RIG_LANDMARKS = "rig.landmarks"
	const val RIG_PHYSICS = "rig.physics"
	const val RIG_SWINGS = "rig.swings"
	const val RIG_INTERIOR_EFFECTS = "rig.interiorEffects"
	const val RIG_HIT_AREAS = "rig.hitAreas"
	const val RIG_CLIPS = "rig.clips"
	const val RIG_SIMULATIONS = "rig.simulations"

	val MAX_SUPPORTED: Map<String, Int> = mapOf(
		DOCUMENT to 1,
		SOURCE to 1,
		LAYERS to 1,
		SETTINGS to 1,
		LAYOUT to 1,
		ASSETS to 1,
		SCENE to 1,
		ATLAS to 1,
		RIG_CORE to 1,
		RIG_MODIFIERS to 1,
		RIG_LANDMARKS to 1,
		RIG_PHYSICS to 1,
		RIG_SWINGS to 1,
		RIG_INTERIOR_EFFECTS to 1,
		RIG_HIT_AREAS to 1,
		RIG_CLIPS to 1,
		RIG_SIMULATIONS to 1,
	)

	/**
	 * Subtree schemas produced by pre-refactor v3 writers that were retired when the format moved
	 * to Single Source of Truth `(AssetPool, SceneState, AtlasState)`.
	 *
	 * Archives declaring these keys at version `<= max` require explicit offline legacy conversion
	 * ([LegacyProjectConversionRequiredException]), never an "upgrade PSD2Live" error.
	 */
	val RETIRED_V3_SCHEMAS: Map<String, Int> = mapOf(
		"materials" to 1,
		"rig.importedCmo3" to 1,
		"rig.meshSeeds" to 1,
		"rig.warps" to 1,
		"rig.keyforms" to 1,
		"rig.journal" to 1,
		"rig.overrides" to 1,
	)

	fun retiredLegacySchemasIn(schemaRegistry: Map<String, Int>): Map<String, Int> =
		schemaRegistry.filter { (subtree, version) ->
			val retiredMax = RETIRED_V3_SCHEMAS[subtree]
			retiredMax != null && version in 1..retiredMax
		}
}

internal class UnsupportedProjectFormatException(
	message: String,
	val containerVersion: Int? = null,
	val missingCapabilities: Set<String> = emptySet(),
	val unsupportedSchemas: Map<String, Int> = emptyMap(),
) : IllegalArgumentException(message)

internal data class ProjectManifestV3(
	val format: String = FORMAT_NAME,
	val containerVersion: Int = CURRENT_CONTAINER_VERSION,
	val minReaderVersion: Int = CURRENT_CONTAINER_VERSION,
	val writerAppVersion: String = AppVersion.value,
	val projectId: String,
	val requiredCapabilities: Set<String>,
	val optionalCapabilities: Set<String>,
	val schemaRegistry: Map<String, Int>,
	val pluginReferences: List<JsonObject> = emptyList(),
	val files: Map<String, String> = emptyMap(),
) {
	fun toJson(): JsonObject = buildJsonObject {
		put("format", format)
		put("version", containerVersion)
		put("containerVersion", containerVersion)
		put("minReaderVersion", minReaderVersion)
		put("writerAppVersion", writerAppVersion)
		put("projectId", projectId)
		putJsonArray("requiredCapabilities") { requiredCapabilities.sorted().forEach { add(JsonPrimitive(it)) } }
		putJsonArray("optionalCapabilities") { optionalCapabilities.sorted().forEach { add(JsonPrimitive(it)) } }
		putJsonObject("schemaRegistry") { schemaRegistry.toSortedMap().forEach { (k, v) -> put(k, v) } }
		if (pluginReferences.isNotEmpty()) {
			putJsonArray("pluginReferences") { pluginReferences.forEach { add(it) } }
		}
		putJsonObject("files") { files.forEach { (name, sha) -> put(name, sha) } }
	}

	companion object {
		const val FORMAT_NAME = "PSD2Live"
		const val CURRENT_CONTAINER_VERSION = 3

		fun fromJson(json: JsonObject): ProjectManifestV3 {
			val format = json["format"]?.jsonPrimitive?.contentOrNull
				?: throw UnsupportedProjectFormatException("Missing project format field")
			val containerVersion = json["containerVersion"]?.jsonPrimitive?.intOrNull
				?: json["version"]?.jsonPrimitive?.intOrNull
				?: throw UnsupportedProjectFormatException("Missing project containerVersion")
			val minReaderVersion = json["minReaderVersion"]?.jsonPrimitive?.intOrNull ?: containerVersion
			val writerAppVersion = json["writerAppVersion"]?.jsonPrimitive?.contentOrNull ?: "unknown"
			val projectId = json["projectId"]?.jsonPrimitive?.contentOrNull
				?: throw UnsupportedProjectFormatException("Missing projectId in manifest")
			val required = json["requiredCapabilities"]?.jsonArray
				?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
			val optional = json["optionalCapabilities"]?.jsonArray
				?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
			val schemas = (json["schemaRegistry"] as? JsonObject)
				?.mapValues { (k, v) ->
					v.jsonPrimitive.intOrNull
						?: throw UnsupportedProjectFormatException("Invalid schema version for $k")
				}.orEmpty()
			val pluginRefs = (json["pluginReferences"] as? JsonArray)
				?.mapNotNull { it as? JsonObject }.orEmpty()
			val files = (json["files"] as? JsonObject)
				?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
			return ProjectManifestV3(
				format = format,
				containerVersion = containerVersion,
				minReaderVersion = minReaderVersion,
				writerAppVersion = writerAppVersion,
				projectId = projectId,
				requiredCapabilities = required,
				optionalCapabilities = optional,
				schemaRegistry = schemas,
				pluginReferences = pluginRefs,
				files = files,
			)
		}
	}
}

internal object ProjectVersionGovernance {
	fun validate(
		manifest: ProjectManifestV3,
		supportedCapabilities: Set<String> = ProjectCapabilities.SUPPORTED_REQUIRED,
		maxSchemas: Map<String, Int> = ProjectSchemaRegistry.MAX_SUPPORTED,
		retiredLegacySchemas: Map<String, Int> = ProjectSchemaRegistry.RETIRED_V3_SCHEMAS,
		allowRetiredLegacySchemas: Boolean = false,
		archivePath: Path? = null,
	) {
		if (manifest.format != ProjectManifestV3.FORMAT_NAME) {
			throw UnsupportedProjectFormatException("Unsupported project format: ${manifest.format}")
		}
		if (manifest.containerVersion > ProjectManifestV3.CURRENT_CONTAINER_VERSION ||
			manifest.minReaderVersion > ProjectManifestV3.CURRENT_CONTAINER_VERSION
		) {
			throw UnsupportedProjectFormatException(
				"Project requires reader version ${manifest.minReaderVersion} (container v${manifest.containerVersion}), " +
					"but this build supports up to v${ProjectManifestV3.CURRENT_CONTAINER_VERSION}. Please upgrade PSD2Live.",
				containerVersion = manifest.containerVersion,
			)
		}
		val missing = manifest.requiredCapabilities - supportedCapabilities
		if (missing.isNotEmpty()) {
			throw UnsupportedProjectFormatException(
				"Project requires unsupported capabilities: ${missing.sorted().joinToString(", ")}. Please upgrade PSD2Live.",
				containerVersion = manifest.containerVersion,
				missingCapabilities = missing,
			)
		}
		val unsupportedSchemas = LinkedHashMap<String, Int>()
		val foundRetiredLegacy = LinkedHashMap<String, Int>()
		for ((subtree, version) in manifest.schemaRegistry) {
			val max = maxSchemas[subtree]
			if (max != null) {
				if (version <= 0 || version > max) {
					unsupportedSchemas[subtree] = version
				}
			} else {
				val retiredMax = retiredLegacySchemas[subtree]
				if (retiredMax != null && version in 1..retiredMax) {
					foundRetiredLegacy[subtree] = version
				} else {
					unsupportedSchemas[subtree] = version
				}
			}
		}
		if (unsupportedSchemas.isNotEmpty()) {
			throw UnsupportedProjectFormatException(
				"Project requires newer subtree schemas: ${unsupportedSchemas.entries.joinToString { "${it.key}=v${it.value}" }}. Please upgrade PSD2Live.",
				containerVersion = manifest.containerVersion,
				unsupportedSchemas = unsupportedSchemas,
			)
		}
		if (!allowRetiredLegacySchemas && foundRetiredLegacy.isNotEmpty()) {
			throw LegacyProjectConversionRequiredException(
				archivePath = archivePath,
				containerVersion = manifest.containerVersion,
				reasons = listOf("legacy_v3_schemas:${foundRetiredLegacy.keys.sorted().joinToString(",")}"),
			)
		}
		// optionalCapabilities are intentionally ignored when unknown (forward compatibility).
	}
}

internal data class DetectedProjectFormat(
	val containerVersion: Int,
	val projectId: String?,
	val isLegacy: Boolean,
	val minReaderVersion: Int?,
	val writerAppVersion: String?,
	val requiredCapabilities: Set<String>,
	val optionalCapabilities: Set<String>,
	val schemaRegistry: Map<String, Int> = emptyMap(),
) {
	val hasRetiredLegacySchemas: Boolean
		get() = ProjectSchemaRegistry.retiredLegacySchemasIn(schemaRegistry).isNotEmpty()
}

internal object ProjectFormatDetector {
	private val json = Json { ignoreUnknownKeys = true }

	fun detect(file: Path): DetectedProjectFormat? = runCatching {
		if (!Files.isRegularFile(file)) return null
		ProjectFormatV3.recoverInterruptedAppendIfNeeded(file)
		ZipFile(file.toFile()).use { zip ->
			val entry = zip.getEntry(ProjectArchive.MANIFEST) ?: return null
			val manifest = zip.getInputStream(entry).use {
				json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
			}
			if (manifest["format"]?.jsonPrimitive?.contentOrNull != ProjectManifestV3.FORMAT_NAME) return null
			val version = manifest["containerVersion"]?.jsonPrimitive?.intOrNull
				?: manifest["version"]?.jsonPrimitive?.intOrNull
				?: return null
			val schemas = (manifest["schemaRegistry"] as? JsonObject)
				?.mapNotNull { (k, v) -> v.jsonPrimitive.intOrNull?.let { k to it } }
				?.toMap()
				.orEmpty()
			DetectedProjectFormat(
				containerVersion = version,
				projectId = manifest["projectId"]?.jsonPrimitive?.contentOrNull,
				isLegacy = version < ProjectManifestV3.CURRENT_CONTAINER_VERSION,
				minReaderVersion = manifest["minReaderVersion"]?.jsonPrimitive?.intOrNull ?: version,
				writerAppVersion = manifest["writerAppVersion"]?.jsonPrimitive?.contentOrNull,
				requiredCapabilities = manifest["requiredCapabilities"]?.jsonArray
					?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
				optionalCapabilities = manifest["optionalCapabilities"]?.jsonArray
					?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
				schemaRegistry = schemas,
			)
		}
	}.getOrNull()
}

// --- Shared API contracts for @mcp-git and @ui-migration ---

internal data class ProjectReflogEntry(
	val timestamp: String,
	val ref: String,
	val oldNodeId: String?,
	val newNodeId: String,
	val reason: String,
)

internal data class ProjectRefsState(
	val headNodeId: String,
	val currentBranch: String? = null,
	val branches: Map<String, String> = emptyMap(),
	val tags: Map<String, String> = emptyMap(),
	val reflog: List<ProjectReflogEntry> = emptyList(),
)

internal data class ProjectStorageStats(
	val formatVersion: Int,
	val archiveSizeBytes: Long,
	val historyNodeCount: Int,
	val packCount: Int,
	val looseObjectCount: Int,
	val looseRatio: Double,
	val totalObjectBytes: Long,
	val estimatedHistoryBytes: Long,
	val branchCount: Int,
	val tagCount: Int,
	/** Ledger 1: Current HEAD state (source, workspace, HEAD-reachable assets & rig objects, auxiliary). */
	val headStateBytes: Long = 0L,
	/** Ledger 2: Embedded plugin packages (`plugins/`). */
	val embeddedPluginBytes: Long = 0L,
	val embeddedPluginCount: Int = 0,
	/** Ledger 3: Persisted history & snapshots (`objects/`, `history/`, `refs/`, plus deleted historical rasters/rig objects). */
	val persistedHistoryBytes: Long = 0L,
	val historicalRasterCount: Int = 0,
	val historicalRasterBytes: Long = 0L,
	val milestoneCount: Int = 1,
	/** Ledger 4: Disposable acceleration caches (`cache/`). */
	val cacheBytes: Long = 0L,
	val cacheEntryCount: Int = 0,
)

internal data class ProjectGcResult(
	val removedObjects: Int,
	val reclaimedBytes: Long,
	val beforeBytes: Long,
	val afterBytes: Long,
)

internal data class MerkleTreeDiff(
	val addedPaths: List<String>,
	val removedPaths: List<String>,
	val modifiedPaths: List<String>,
	val unchangedSubtreeCount: Int,
)

internal sealed interface LegacyMigrationPolicy {
	data object COMPATIBILITY_ONLY : LegacyMigrationPolicy
	data object REQUIRE_EXPLICIT_CONVERSION : LegacyMigrationPolicy
	data class MIGRATE_TO_V3(val keepBackup: Boolean = true) : LegacyMigrationPolicy
}

/**
 * Thrown by [ProjectRepository.open] when [LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION] is active and the
 * archive is a legacy v1/v2 container or a pre-refactor v3 archive carrying legacy state that must pass through
 * `ProjectMigrationGateway.convertLegacyArchive(...)` first.
 */
internal class LegacyProjectConversionRequiredException(
	val archivePath: Path?,
	val containerVersion: Int,
	val reasons: List<String>,
	message: String = "Project archive requires explicit legacy conversion (container v$containerVersion: ${reasons.joinToString(", ")})",
) : IllegalStateException(message)

internal data class LegacyMigrationOptions(
	val keepBackup: Boolean = true,
)

internal data class LegacyMigrationResult(
	val sourceVersion: Int,
	val targetFile: Path,
	val backupFile: Path?,
	val headNodeId: String,
	val migratedRevisionCount: Int,
	val oldSizeBytes: Long,
	val newSizeBytes: Long,
)
