package io.github.psd2live.application

import io.github.psd2live.document.HistoryCompactionSettings
import io.github.psd2live.document.HistoryCompactionStatus
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSettingsCodec
import io.github.psd2live.history.HistoryBranch
import io.github.psd2live.history.HistoryDiffResult
import io.github.psd2live.history.HistoryLogEntry
import io.github.psd2live.history.HistoryReflogEntry
import io.github.psd2live.history.HistoryRefsState
import io.github.psd2live.history.HistoryTag
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectReflogEntry
import io.github.psd2live.project.ProjectRefsState
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceStore
import java.nio.file.Files
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Instant

/** Storage/pack statistics reported by [WorkspaceHistoryStorageHook] for `history_status` and compaction UI. */
data class WorkspaceHistoryPackStats(
	val formatVersion: Int = 2,
	val archiveSizeBytes: Long = 0L,
	val packCount: Int = 0,
	val looseObjectCount: Int = 0,
	val looseRatio: Double = 0.0,
	val estimatedHistoryBytes: Long = 0L,
)

/** Result returned by [WorkspaceHistoryStorageHook.runGcAndRepack]. */
data class WorkspaceHistoryStorageGcOutcome(
	val reclaimedBytes: Long = 0L,
	val repacked: Boolean = false,
)

/**
 * Storage-layer hook allowing v3 packfile/GC/repack stats and operations to plug into the application layer
 * without coupling `application/` directly to concrete archive internals.
 */
interface WorkspaceHistoryStorageHook {
	fun inspectStats(projectFile: Path?, nodeCount: Int): WorkspaceHistoryPackStats =
		WorkspaceHistoryPackStats(estimatedHistoryBytes = nodeCount.toLong().coerceAtLeast(0L) * DEFAULT_NODE_ESTIMATE_BYTES)

	fun runGcAndRepack(
		projectFile: Path?,
		reachableNodeIds: Set<String>,
		repack: Boolean,
		dryRun: Boolean,
	): WorkspaceHistoryStorageGcOutcome = WorkspaceHistoryStorageGcOutcome(reclaimedBytes = 0L, repacked = false)

	companion object {
		const val DEFAULT_NODE_ESTIMATE_BYTES = 64L * 1024L
		val Default: WorkspaceHistoryStorageHook = object : WorkspaceHistoryStorageHook {}
	}
}

/**
 * Storage hook adapter backed by [ProjectRepository] / [ProjectFormatV3] for real v3 packfile
 * statistics, garbage collection, and repacking.
 */
internal class ProjectRepositoryHistoryStorageHook(
	private val repository: ProjectRepository,
	private val activeStore: () -> WorkspaceStore? = { null },
) : WorkspaceHistoryStorageHook {
	override fun inspectStats(projectFile: Path?, nodeCount: Int): WorkspaceHistoryPackStats {
		val stats = projectFile?.let { repository.inspectStats(it) }
		if (stats != null) {
			return WorkspaceHistoryPackStats(
				formatVersion = stats.formatVersion,
				archiveSizeBytes = stats.archiveSizeBytes,
				packCount = stats.packCount,
				looseObjectCount = stats.looseObjectCount,
				looseRatio = stats.looseRatio,
				estimatedHistoryBytes = stats.estimatedHistoryBytes,
			)
		}
		return WorkspaceHistoryStorageHook.Default.inspectStats(projectFile, nodeCount)
	}

	override fun runGcAndRepack(
		projectFile: Path?,
		reachableNodeIds: Set<String>,
		repack: Boolean,
		dryRun: Boolean,
	): WorkspaceHistoryStorageGcOutcome {
		if (dryRun || projectFile == null || !Files.isRegularFile(projectFile)) {
			return WorkspaceHistoryStorageGcOutcome(reclaimedBytes = 0L, repacked = false)
		}
		val detected = ProjectFormatDetector.detect(projectFile) ?: return WorkspaceHistoryStorageGcOutcome()
		if (detected.containerVersion != ProjectFormatV3.VERSION) {
			return WorkspaceHistoryStorageGcOutcome(reclaimedBytes = 0L, repacked = false)
		}
		val existingStats = repository.inspectStats(projectFile)
		val needsGc = reachableNodeIds.isNotEmpty() && existingStats != null && reachableNodeIds.size < existingStats.historyNodeCount
		if (!repack && !needsGc) {
			return WorkspaceHistoryStorageGcOutcome(reclaimedBytes = 0L, repacked = false)
		}
		val keepIds = reachableNodeIds.takeIf { it.isNotEmpty() }
		val store = activeStore()
		val (_, gcResult) = if (store != null) {
			store.withDetachedV3Session(projectFile) {
				ProjectFormatV3.repackOrGc(projectFile, keepNodeIds = keepIds)
			}
		} else {
			ProjectFormatV3.repackOrGc(projectFile, keepNodeIds = keepIds)
		}
		return WorkspaceHistoryStorageGcOutcome(
			reclaimedBytes = gcResult.reclaimedBytes,
			repacked = repack || gcResult.removedObjects > 0,
		)
	}
}

internal fun HistoryRefsState.toProjectRefsState(headNodeId: String): ProjectRefsState = ProjectRefsState(
	headNodeId = headNodeId,
	currentBranch = activeBranch,
	branches = branches,
	tags = tags.mapValues { (_, tag) -> tag.nodeId },
	reflog = reflog.map { entry ->
		ProjectReflogEntry(
			timestamp = entry.timestamp.toString(),
			ref = entry.ref,
			oldNodeId = entry.oldNodeId,
			newNodeId = entry.newNodeId,
			reason = entry.reason,
		)
	},
)

internal fun ProjectRefsState.toHistoryRefsState(): HistoryRefsState {
	val restoredBranches = branches.ifEmpty { mapOf(HistoryRefsState.DEFAULT_BRANCH to headNodeId) }
	val restoredActive = currentBranch?.takeIf { it in restoredBranches }
		?: if (branches.isEmpty()) HistoryRefsState.DEFAULT_BRANCH else null
	val restoredTags = tags.mapValues { (name, nodeId) ->
		HistoryTag(name = name, nodeId = nodeId)
	}
	val restoredReflog = reflog.mapIndexed { idx, entry ->
		HistoryReflogEntry(
			id = "reflog-${idx + 1}",
			ref = entry.ref,
			oldNodeId = entry.oldNodeId,
			newNodeId = entry.newNodeId,
			reason = entry.reason,
			actor = "user",
			timestamp = runCatching { Instant.parse(entry.timestamp) }.getOrDefault(Instant.EPOCH),
		)
	}
	return HistoryRefsState(
		activeBranch = restoredActive,
		branches = restoredBranches,
		tags = restoredTags,
		reflog = restoredReflog,
	)
}

/** ViewModel-ready status snapshot for Git history state, storage metrics, and compaction thresholds. */
data class WorkspaceHistoryStatusSnapshot(
	val projectId: String,
	val state: String,
	val headNodeId: String,
	val activeBranch: String?,
	val detachedHead: Boolean,
	val unsavedChanges: Boolean,
	val nodeCount: Int,
	val branchCount: Int,
	val tagCount: Int,
	val reflogCount: Int,
	val estimatedSizeBytes: Long,
	val compactionStatus: HistoryCompactionStatus,
	val packStats: WorkspaceHistoryPackStats,
)

/** Result of running history GC and optional storage repack. */
data class WorkspaceHistoryGcResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val dryRun: Boolean,
	val prunedNodeIds: List<String>,
	val remainingNodeCount: Int,
	val prunedReflogEntries: Int,
	val protectedBranchCount: Int,
	val protectedTagCount: Int,
	val reclaimedBytes: Long,
	val repacked: Boolean,
)

/** Result of squashing a history range `[base..tip]` into one equivalent commit. */
data class WorkspaceHistorySquashResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val revisionId: String,
	val applied: Boolean,
	val baseNodeId: String,
	val oldTipNodeId: String,
	val collapsedNodeIds: List<String>,
	val preservedMilestoneIds: List<String>,
)

/** Result of resetting HEAD (and active branch if attached) to a resolved ref. */
data class WorkspaceHistoryResetResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val revisionId: String,
	val applied: Boolean,
	val previousNodeId: String,
	val activeBranch: String?,
)

/** Result of cherry-picking one commit's delta onto HEAD. */
data class WorkspaceHistoryCherryPickResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val revisionId: String,
	val applied: Boolean,
	val sourceNodeId: String,
	val replayedJournalEntries: Int,
)

/** Result of a `history_branch` command (`list`/`create`/`rename`/`delete`). */
data class WorkspaceHistoryBranchResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val action: String,
	val activeBranch: String?,
	val branches: List<HistoryBranch>,
	val changedBranch: String?,
)

/** Result of a `history_tag` command (`list`/`create`/`delete`). */
data class WorkspaceHistoryTagResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val action: String,
	val tags: List<HistoryTag>,
	val changedTag: String?,
)

/** Result of `history_log`. */
data class WorkspaceHistoryLogResult(
	val projectId: String,
	val state: String,
	val historyNodeId: String,
	val activeBranch: String?,
	val detachedHead: Boolean,
	val items: List<HistoryLogEntry>,
)

/** Pure-model semantic diff between two [WorkspaceDocument] snapshots aligned with v3 Merkle subtrees. */
data class WorkspaceDocumentDiff(
	val addedLayers: List<String> = emptyList(),
	val removedLayers: List<String> = emptyList(),
	val modifiedLayers: List<String> = emptyList(),
	val changedSettings: List<String> = emptyList(),
	val changedRigSubtrees: List<String> = emptyList(),
	val journalAddedCount: Int = 0,
	val journalRemovedCount: Int = 0,
	val layoutChanged: Boolean = false,
	val summaryLines: List<String> = emptyList(),
) {
	companion object {
		val Empty = WorkspaceDocumentDiff()

		fun compare(from: WorkspaceDocument, to: WorkspaceDocument): WorkspaceDocumentDiff {
			if (from === to || from == to) return Empty

			val fromLayers = from.source.layers.associateBy { it.id.raw }
			val toLayers = to.source.layers.associateBy { it.id.raw }
			val addedLayers = (toLayers.keys - fromLayers.keys).sorted()
			val removedLayers = (fromLayers.keys - toLayers.keys).sorted()
			val commonLayers = (fromLayers.keys intersect toLayers.keys).sorted()
			val modifiedLayers = commonLayers.filter { id ->
				fromLayers[id] != toLayers[id] ||
					from.layerVisibility[id] != to.layerVisibility[id] ||
					(id in from.deletedLayerIds) != (id in to.deletedLayerIds) ||
					from.layerOverrides[id] != to.layerOverrides[id] ||
					from.parentOverrides[id] != to.parentOverrides[id] ||
					from.meshOverrides[id] != to.meshOverrides[id] ||
					from.storedTextureOverrides[id] != to.storedTextureOverrides[id]
			}

			val changedSettings = (from.settings.keys + to.settings.keys)
				.filter { key -> from.settings[key] != to.settings[key] }
				.sorted()

			val changedRigSubtrees = diffRigSubtrees(from.rigEdits, to.rigEdits)
			val (journalAdded, journalRemoved) = diffJournalCounts(from.rigEdits.authoringJournal, to.rigEdits.authoringJournal)
			val layoutChanged = from.layout != to.layout

			val summary = buildList {
				if (addedLayers.isNotEmpty()) add("Added ${addedLayers.size} layer(s): ${addedLayers.take(5).joinToString(", ")}")
				if (removedLayers.isNotEmpty()) add("Removed ${removedLayers.size} layer(s): ${removedLayers.take(5).joinToString(", ")}")
				if (modifiedLayers.isNotEmpty()) add("Modified ${modifiedLayers.size} layer(s): ${modifiedLayers.take(5).joinToString(", ")}")
				if (changedSettings.isNotEmpty()) add("Changed settings: ${changedSettings.joinToString(", ")}")
				if (changedRigSubtrees.isNotEmpty()) add("Changed rig subtrees: ${changedRigSubtrees.joinToString(", ")}")
				if (journalAdded > 0 || journalRemoved > 0) add("Authoring journal delta: +$journalAdded / -$journalRemoved")
				if (layoutChanged) add("Layout state changed")
			}

			return WorkspaceDocumentDiff(
				addedLayers = addedLayers,
				removedLayers = removedLayers,
				modifiedLayers = modifiedLayers,
				changedSettings = changedSettings,
				changedRigSubtrees = changedRigSubtrees,
				journalAddedCount = journalAdded,
				journalRemovedCount = journalRemoved,
				layoutChanged = layoutChanged,
				summaryLines = summary,
			)
		}

		private fun diffRigSubtrees(a: RigEditOverlay, b: RigEditOverlay): List<String> {
			if (a === b || a == b) return emptyList()
			return buildList {
				if (a.importedCmo3 != b.importedCmo3) add("importedCmo3")
				if (a.modifierStack != b.modifierStack) add("modifierStack")
				if (a.physicsEdits != b.physicsEdits || a.physicsFps != b.physicsFps || a.physicsOrder != b.physicsOrder) add("physics")
				if (a.warpEdits != b.warpEdits) add("warps")
				if (a.swingEdits != b.swingEdits) add("swings")
				if (a.interiorEffects != b.interiorEffects) add("interiorEffects")
				if (a.keyformSetEdits != b.keyformSetEdits || a.keyformCopyEdits != b.keyformCopyEdits || a.keyformDeleteEdits != b.keyformDeleteEdits) add("keyformSetEdits")
				if (a.hitAreas != b.hitAreas) add("hitAreas")
				if (a.touchPolicies != b.touchPolicies) add("touchPolicies")
				if (a.dynamicSurfaces != b.dynamicSurfaces) add("dynamicSurfaces")
				if (a.colliders != b.colliders || a.meshColliders != b.meshColliders) add("colliders")
				if (a.logicGraph != b.logicGraph) add("logicGraph")
				if (a.motionClips != b.motionClips) add("clips")
				if (a.parameterEdits != b.parameterEdits || a.deletedParameterIds != b.deletedParameterIds) add("parameters")
				if (a.simEdits != b.simEdits) add("bakes")
				if (a.skeleton != b.skeleton) add("skeleton")
				if (a.structureEdits != b.structureEdits || a.expressions != b.expressions) add("overrides")
				if (a.authoringJournal != b.authoringJournal) add("journal")
			}
		}

		private fun diffJournalCounts(before: List<JsonObject>, after: List<JsonObject>): Pair<Int, Int> {
			var commonPrefix = 0
			val minSize = minOf(before.size, after.size)
			while (commonPrefix < minSize && (before[commonPrefix] === after[commonPrefix] || before[commonPrefix] == after[commonPrefix])) {
				commonPrefix++
			}
			return (after.size - commonPrefix) to (before.size - commonPrefix)
		}
	}
}

/** Pure helper that applies one commit's delta (`sourceParent -> source`) onto `target`. */
internal object WorkspaceCherryPicker {
	data class Applied(val document: WorkspaceDocument, val replayedJournalEntries: Int)

	fun apply(sourceParent: WorkspaceDocument, source: WorkspaceDocument, target: WorkspaceDocument): Applied {
		val parentJournal = sourceParent.rigEdits.authoringJournal
		val sourceJournal = source.rigEdits.authoringJournal
		var commonPrefix = 0
		val minSize = minOf(parentJournal.size, sourceJournal.size)
		while (commonPrefix < minSize && parentJournal[commonPrefix] == sourceJournal[commonPrefix]) {
			commonPrefix++
		}
		val journalDelta = if (commonPrefix == parentJournal.size && sourceJournal.size > parentJournal.size) {
			sourceJournal.subList(commonPrefix, sourceJournal.size)
		} else {
			emptyList()
		}

		val mergedVisibility = target.layerVisibility.toMutableMap()
		for (key in sourceParent.layerVisibility.keys + source.layerVisibility.keys) {
			if (sourceParent.layerVisibility[key] != source.layerVisibility[key]) {
				val v = source.layerVisibility[key]
				if (v == null) mergedVisibility.remove(key) else mergedVisibility[key] = v
			}
		}

		val addedDeleted = source.deletedLayerIds - sourceParent.deletedLayerIds
		val removedDeleted = sourceParent.deletedLayerIds - source.deletedLayerIds
		val mergedDeleted = (target.deletedLayerIds + addedDeleted) - removedDeleted

		val mergedOverrides = target.layerOverrides.toMutableMap()
		for (key in sourceParent.layerOverrides.keys + source.layerOverrides.keys) {
			if (sourceParent.layerOverrides[key] != source.layerOverrides[key]) {
				val v = source.layerOverrides[key]
				if (v == null) mergedOverrides.remove(key) else mergedOverrides[key] = v
			}
		}

		val mergedParents = target.parentOverrides.toMutableMap()
		for (key in sourceParent.parentOverrides.keys + source.parentOverrides.keys) {
			if (sourceParent.parentOverrides[key] != source.parentOverrides[key]) {
				if (key in source.parentOverrides) mergedParents[key] = source.parentOverrides[key]
				else mergedParents.remove(key)
			}
		}

		val mergedSettings = target.settings.toMutableMap()
		for (key in sourceParent.settings.keys + source.settings.keys) {
			if (sourceParent.settings[key] != source.settings[key]) {
				val v = source.settings[key]
				if (v == null) mergedSettings.remove(key) else mergedSettings[key] = v
			}
		}

		val mergedMeshOverrides = target.meshOverrides.toMutableMap()
		for (key in sourceParent.meshOverrides.keys + source.meshOverrides.keys) {
			if (sourceParent.meshOverrides[key] != source.meshOverrides[key]) {
				val v = source.meshOverrides[key]
				if (v == null) mergedMeshOverrides.remove(key) else mergedMeshOverrides[key] = v
			}
		}

		val mergedTextureOverrides = target.textureOverrides.toMutableMap()
		for (key in sourceParent.textureOverrides.keys + source.textureOverrides.keys) {
			if (sourceParent.textureOverrides[key] != source.textureOverrides[key]) {
				val v = source.textureOverrides[key]
				if (v == null) mergedTextureOverrides.remove(key) else mergedTextureOverrides[key] = v
			}
		}

		var nextRig = target.rigEdits
		if (journalDelta.isNotEmpty()) {
			nextRig = nextRig.copy(authoringJournal = nextRig.authoringJournal + journalDelta)
		}
		if (sourceParent.rigEdits.modifierStack != source.rigEdits.modifierStack) {
			nextRig = nextRig.copy(modifierStack = source.rigEdits.modifierStack)
		}
		if (sourceParent.rigEdits.physicsEdits != source.rigEdits.physicsEdits) {
			nextRig = nextRig.copy(physicsEdits = source.rigEdits.physicsEdits)
		}
		if (sourceParent.rigEdits.physicsFps != source.rigEdits.physicsFps) {
			nextRig = nextRig.copy(physicsFps = source.rigEdits.physicsFps)
		}
		if (sourceParent.rigEdits.physicsOrder != source.rigEdits.physicsOrder) {
			nextRig = nextRig.copy(physicsOrder = source.rigEdits.physicsOrder)
		}
		if (sourceParent.rigEdits.warpEdits != source.rigEdits.warpEdits) {
			nextRig = nextRig.copy(warpEdits = source.rigEdits.warpEdits)
		}
		if (sourceParent.rigEdits.swingEdits != source.rigEdits.swingEdits) {
			nextRig = nextRig.copy(swingEdits = source.rigEdits.swingEdits)
		}
		if (sourceParent.rigEdits.interiorEffects != source.rigEdits.interiorEffects) {
			nextRig = nextRig.copy(interiorEffects = source.rigEdits.interiorEffects)
		}
		if (sourceParent.rigEdits.keyformSetEdits != source.rigEdits.keyformSetEdits) {
			nextRig = nextRig.copy(keyformSetEdits = source.rigEdits.keyformSetEdits)
		}
		if (sourceParent.rigEdits.keyformCopyEdits != source.rigEdits.keyformCopyEdits) {
			nextRig = nextRig.copy(keyformCopyEdits = source.rigEdits.keyformCopyEdits)
		}
		if (sourceParent.rigEdits.keyformDeleteEdits != source.rigEdits.keyformDeleteEdits) {
			nextRig = nextRig.copy(keyformDeleteEdits = source.rigEdits.keyformDeleteEdits)
		}
		if (sourceParent.rigEdits.hitAreas != source.rigEdits.hitAreas) {
			nextRig = nextRig.copy(hitAreas = source.rigEdits.hitAreas)
		}
		if (sourceParent.rigEdits.touchPolicies != source.rigEdits.touchPolicies) {
			nextRig = nextRig.copy(touchPolicies = source.rigEdits.touchPolicies)
		}
		if (sourceParent.rigEdits.dynamicSurfaces != source.rigEdits.dynamicSurfaces) {
			nextRig = nextRig.copy(dynamicSurfaces = source.rigEdits.dynamicSurfaces)
		}
		if (sourceParent.rigEdits.colliders != source.rigEdits.colliders) {
			nextRig = nextRig.copy(colliders = source.rigEdits.colliders)
		}
		if (sourceParent.rigEdits.meshColliders != source.rigEdits.meshColliders) {
			nextRig = nextRig.copy(meshColliders = source.rigEdits.meshColliders)
		}
		if (sourceParent.rigEdits.logicGraph != source.rigEdits.logicGraph) {
			nextRig = nextRig.copy(logicGraph = source.rigEdits.logicGraph)
		}
		if (sourceParent.rigEdits.motionClips != source.rigEdits.motionClips) {
			nextRig = nextRig.copy(motionClips = source.rigEdits.motionClips)
		}
		if (sourceParent.rigEdits.parameterEdits != source.rigEdits.parameterEdits) {
			nextRig = nextRig.copy(parameterEdits = source.rigEdits.parameterEdits)
		}
		if (sourceParent.rigEdits.deletedParameterIds != source.rigEdits.deletedParameterIds) {
			nextRig = nextRig.copy(deletedParameterIds = source.rigEdits.deletedParameterIds)
		}
		if (sourceParent.rigEdits.simEdits != source.rigEdits.simEdits) {
			nextRig = nextRig.copy(simEdits = source.rigEdits.simEdits)
		}
		if (sourceParent.rigEdits.skeleton != source.rigEdits.skeleton) {
			nextRig = nextRig.copy(skeleton = source.rigEdits.skeleton)
		}
		if (sourceParent.rigEdits.structureEdits != source.rigEdits.structureEdits) {
			nextRig = nextRig.copy(structureEdits = source.rigEdits.structureEdits)
		}
		if (sourceParent.rigEdits.expressions != source.rigEdits.expressions) {
			nextRig = nextRig.copy(expressions = source.rigEdits.expressions)
		}

		val nextDocument = target.copy(
			layerVisibility = mergedVisibility,
			deletedLayerIds = mergedDeleted,
			layerOverrides = mergedOverrides,
			parentOverrides = mergedParents,
			settings = JsonObject(mergedSettings),
			meshOverrides = mergedMeshOverrides,
			textureOverrides = mergedTextureOverrides,
			rigEdits = nextRig,
		)
		return Applied(nextDocument, journalDelta.size)
	}
}

/** Strict result & job-result JSON schemas for all Git-compatible MCP history operations. */
internal object WorkspaceHistoryGitSchemas {
	private val s = WorkspaceResultSchema
	private val identity = s.identity

	private val logEntry = s.obj(
		mapOf(
			"id" to s.handle(),
			"parent_id" to s.nullable(s.handle()),
			"revision_id" to s.handle(),
			"summary" to s.string(),
			"actor" to s.handle(),
			"task_id" to s.nullable(s.string()),
			"created_at" to s.handle(),
			"is_head" to s.boolean(),
			"is_milestone" to s.boolean(),
			"branches" to s.array(s.handle()),
			"tags" to s.array(s.handle()),
		),
	)

	val historyLog = s.obj(
		identity + mapOf(
			"active_branch" to s.nullable(s.handle()),
			"detached_head" to s.boolean(),
			"items" to s.array(logEntry),
			"total" to s.integer(0),
		),
	)

	private val compactionStatus = s.obj(
		mapOf(
			"enabled" to s.boolean(),
			"step_threshold" to s.integer(0),
			"size_threshold_mb" to s.integer(0),
			"hot_keep_steps" to s.integer(1),
			"reflog_retention_days" to s.integer(0),
			"exceeds_step_threshold" to s.boolean(),
			"exceeds_size_threshold" to s.boolean(),
			"should_prompt" to s.boolean(),
		),
	)

	private val packStats = s.obj(
		mapOf(
			"format_version" to s.integer(1),
			"archive_size_bytes" to s.integer(0),
			"pack_count" to s.integer(0),
			"loose_object_count" to s.integer(0),
			"loose_ratio" to s.number(0),
			"estimated_history_bytes" to s.integer(0),
		),
	)

	val historyStatus = s.obj(
		identity + mapOf(
			"active_branch" to s.nullable(s.handle()),
			"detached_head" to s.boolean(),
			"unsaved_changes" to s.boolean(),
			"node_count" to s.integer(0),
			"branch_count" to s.integer(0),
			"tag_count" to s.integer(0),
			"reflog_count" to s.integer(0),
			"estimated_size_bytes" to s.integer(0),
			"compaction_status" to compactionStatus,
			"pack_stats" to packStats,
		),
	)

	private val branchItem = s.obj(
		mapOf(
			"name" to s.handle(),
			"head_node_id" to s.handle(),
			"is_active" to s.boolean(),
		),
	)

	val historyBranch = s.obj(
		identity + mapOf(
			"action" to s.choices("list", "create", "rename", "delete"),
			"active_branch" to s.nullable(s.handle()),
			"branches" to s.array(branchItem),
			"changed_branch" to s.nullable(s.handle()),
		),
	)

	private val tagItem = s.obj(
		mapOf(
			"name" to s.handle(),
			"node_id" to s.handle(),
			"message" to s.string(),
			"created_at" to s.handle(),
		),
	)

	val historyTag = s.obj(
		identity + mapOf(
			"action" to s.choices("list", "create", "delete"),
			"tags" to s.array(tagItem),
			"changed_tag" to s.nullable(s.handle()),
		),
	)

	val historyDiff = s.obj(
		identity + mapOf(
			"from_node_id" to s.handle(),
			"to_node_id" to s.handle(),
			"common_ancestor_id" to s.handle(),
			"steps_from_ancestor" to s.integer(0),
			"steps_to_ancestor" to s.integer(0),
			"identical" to s.boolean(),
			"added_layers" to s.array(s.handle()),
			"removed_layers" to s.array(s.handle()),
			"modified_layers" to s.array(s.handle()),
			"changed_settings" to s.array(s.handle()),
			"changed_rig_subtrees" to s.array(s.handle()),
			"journal_added_count" to s.integer(0),
			"journal_removed_count" to s.integer(0),
			"layout_changed" to s.boolean(),
			"summary_lines" to s.array(s.string()),
		),
	)

	val historyCherryPick = s.obj(
		identity + mapOf(
			"revision" to s.handle(),
			"applied" to s.boolean(),
			"source_node_id" to s.handle(),
			"replayed_journal_entries" to s.integer(0),
		),
	)

	val historyReset = s.obj(
		identity + mapOf(
			"revision" to s.handle(),
			"applied" to s.boolean(),
			"previous_node_id" to s.handle(),
			"active_branch" to s.nullable(s.handle()),
		),
	)

	val historyStep = s.obj(
		identity + mapOf(
			"revision" to s.handle(),
			"applied" to s.boolean(),
			"previous_node_id" to s.handle(),
			"steps_applied" to s.integer(0),
		),
	)

	val historySquash = s.obj(
		identity + mapOf(
			"revision" to s.handle(),
			"applied" to s.boolean(),
			"base_node_id" to s.handle(),
			"old_tip_node_id" to s.handle(),
			"collapsed_node_ids" to s.array(s.handle()),
			"preserved_milestone_ids" to s.array(s.handle()),
		),
	)

	val historyGcJobResult = s.obj(
		identity + mapOf(
			"dry_run" to s.boolean(),
			"pruned_nodes" to s.array(s.handle()),
			"remaining_nodes" to s.integer(0),
			"pruned_reflog_entries" to s.integer(0),
			"protected_branches" to s.integer(0),
			"protected_tags" to s.integer(0),
			"reclaimed_bytes" to s.integer(0),
			"repacked" to s.boolean(),
		),
	)
}

internal fun registerHistoryGitOperations(
	registry: WorkspaceOperationRegistry,
	workspace: WorkspaceBackend,
	jobs: WorkspaceJobs,
) {
	fun reqSchema(fields: Map<String, JsonObject>, required: List<String> = emptyList()) = buildJsonObject {
		put("type", "object")
		put("additionalProperties", false)
		put("properties", JsonObject(fields))
		if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
	}
	fun str() = buildJsonObject { put("type", "string"); put("minLength", 1) }
	fun anyStr() = buildJsonObject { put("type", "string") }
	fun bool() = buildJsonObject { put("type", "boolean") }
	fun intRange(min: Int, max: Int) = buildJsonObject { put("type", "integer"); put("minimum", min); put("maximum", max) }
	fun choices(vararg values: String) = buildJsonObject { put("type", "string"); put("enum", JsonArray(values.map(::JsonPrimitive))) }

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_log",
			description = "Inspect commit log from a ref, branch, or across all branches (Git log semantics). Supports ref, branch, limit, since (ISO-8601), and graph.",
			requestSchema = reqSchema(
				mapOf(
					"ref" to str(),
					"branch" to str(),
					"limit" to intRange(1, 500),
					"since" to str(),
					"graph" to bool(),
				),
			),
			kind = WorkspaceOperationKind.QUERY,
			resultSchema = WorkspaceHistoryGitSchemas.historyLog,
		),
	) { request, _ ->
		val branch = request["branch"]?.jsonPrimitive?.contentOrNull
		val ref = branch ?: request["ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD"
		val limit = request["limit"]?.jsonPrimitive?.intOrNull ?: 50
		val since = request["since"]?.jsonPrimitive?.contentOrNull?.let { raw ->
			runCatching { Instant.parse(raw) }.getOrElse { throw IllegalArgumentException("Invalid ISO-8601 timestamp for since: $raw") }
		}
		val graph = request["graph"]?.jsonPrimitive?.booleanOrNull ?: false
		val result = workspace.historyLog(ref = ref, limit = limit, since = since, includeAllBranches = graph)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("active_branch", result.activeBranch?.let(::JsonPrimitive) ?: JsonNull)
				put("detached_head", result.detachedHead)
				put(
					"items",
					JsonArray(
						result.items.map { entry ->
							buildJsonObject {
								put("id", entry.node.id)
								put("parent_id", entry.node.parentId?.let(::JsonPrimitive) ?: JsonNull)
								put("revision_id", entry.node.revisionId)
								put("summary", entry.node.summary)
								put("actor", entry.node.actor)
								put("task_id", entry.node.taskId?.let(::JsonPrimitive) ?: JsonNull)
								put("created_at", entry.node.createdAt.toString())
								put("is_head", entry.isHead)
								put("is_milestone", entry.isMilestone)
								put("branches", JsonArray(entry.branches.map(::JsonPrimitive)))
								put("tags", JsonArray(entry.tags.map(::JsonPrimitive)))
							}
						},
					),
				)
				put("total", result.items.size)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_status",
			description = "Return current HEAD, active branch or detached status, unsaved state, history compaction threshold evaluation, and storage pack stats.",
			requestSchema = reqSchema(emptyMap()),
			kind = WorkspaceOperationKind.QUERY,
			resultSchema = WorkspaceHistoryGitSchemas.historyStatus,
		),
	) { _, _ ->
		val status = workspace.historyStatus()
		val comp = status.compactionStatus
		val pack = status.packStats
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", status.projectId)
				put("state", status.state)
				put("history_node_id", status.headNodeId)
				put("active_branch", status.activeBranch?.let(::JsonPrimitive) ?: JsonNull)
				put("detached_head", status.detachedHead)
				put("unsaved_changes", status.unsavedChanges)
				put("node_count", status.nodeCount)
				put("branch_count", status.branchCount)
				put("tag_count", status.tagCount)
				put("reflog_count", status.reflogCount)
				put("estimated_size_bytes", status.estimatedSizeBytes)
				put(
					"compaction_status",
					buildJsonObject {
						put("enabled", comp.settings.historyCompactionEnabled)
						put("step_threshold", comp.settings.historyStepThreshold)
						put("size_threshold_mb", comp.settings.historySizeThresholdMb)
						put("hot_keep_steps", comp.settings.historyHotKeepSteps)
						put("reflog_retention_days", comp.settings.historyReflogRetentionDays)
						put("exceeds_step_threshold", comp.exceedsStepThreshold)
						put("exceeds_size_threshold", comp.exceedsSizeThreshold)
						put("should_prompt", comp.shouldPrompt)
					},
				)
				put(
					"pack_stats",
					buildJsonObject {
						put("format_version", pack.formatVersion)
						put("archive_size_bytes", pack.archiveSizeBytes)
						put("pack_count", pack.packCount)
						put("loose_object_count", pack.looseObjectCount)
						put("loose_ratio", pack.looseRatio)
						put("estimated_history_bytes", pack.estimatedHistoryBytes)
					},
				)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_branch",
			description = "List, create, rename, or delete named history branches (`refs/heads/*`).",
			requestSchema = reqSchema(
				mapOf(
					"action" to choices("list", "create", "rename", "delete"),
					"name" to str(),
					"new_name" to str(),
					"target_ref" to str(),
					"force" to bool(),
				),
				required = listOf("action"),
			),
			kind = WorkspaceOperationKind.SESSION,
			resultSchema = WorkspaceHistoryGitSchemas.historyBranch,
		),
	) { request, context ->
		val action = request.getValue("action").jsonPrimitive.content
		val name = request["name"]?.jsonPrimitive?.contentOrNull
		val newName = request["new_name"]?.jsonPrimitive?.contentOrNull
		val targetRef = request["target_ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD"
		val force = request["force"]?.jsonPrimitive?.booleanOrNull ?: false
		val result = workspace.historyBranch(
			action = action,
			name = name,
			newName = newName,
			targetRef = targetRef,
			force = force,
			author = context.author,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("action", result.action)
				put("active_branch", result.activeBranch?.let(::JsonPrimitive) ?: JsonNull)
				put(
					"branches",
					JsonArray(
						result.branches.map { branch ->
							buildJsonObject {
								put("name", branch.name)
								put("head_node_id", branch.headNodeId)
								put("is_active", branch.name == result.activeBranch)
							}
						},
					),
				)
				put("changed_branch", result.changedBranch?.let(::JsonPrimitive) ?: JsonNull)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_tag",
			description = "List, create, or delete immutable named history tags (`refs/tags/*`) protected from GC.",
			requestSchema = reqSchema(
				mapOf(
					"action" to choices("list", "create", "delete"),
					"name" to str(),
					"target_ref" to str(),
					"message" to anyStr(),
				),
				required = listOf("action"),
			),
			kind = WorkspaceOperationKind.SESSION,
			resultSchema = WorkspaceHistoryGitSchemas.historyTag,
		),
	) { request, context ->
		val action = request.getValue("action").jsonPrimitive.content
		val name = request["name"]?.jsonPrimitive?.contentOrNull
		val targetRef = request["target_ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD"
		val message = request["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
		val result = workspace.historyTag(
			action = action,
			name = name,
			targetRef = targetRef,
			message = message,
			author = context.author,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("action", result.action)
				put(
					"tags",
					JsonArray(
						result.tags.map { tag ->
							buildJsonObject {
								put("name", tag.name)
								put("node_id", tag.nodeId)
								put("message", tag.message)
								put("created_at", tag.createdAt.toString())
							}
						},
					),
				)
				put("changed_tag", result.changedTag?.let(::JsonPrimitive) ?: JsonNull)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_diff",
			description = "Compare two history refs (e.g. HEAD~1 and HEAD, or tag/branch names) and report changed layers, settings, rig subtrees, and journal delta.",
			requestSchema = reqSchema(
				mapOf(
					"from_ref" to str(),
					"to_ref" to str(),
				),
			),
			kind = WorkspaceOperationKind.QUERY,
			resultSchema = WorkspaceHistoryGitSchemas.historyDiff,
		),
	) { request, _ ->
		val fromRef = request["from_ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD~1"
		val toRef = request["to_ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD"
		val headMeta = workspace.historyLog(ref = "HEAD", limit = 1)
		val diff = workspace.historyDiff(fromRef, toRef)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", headMeta.projectId)
				put("state", headMeta.state)
				put("history_node_id", headMeta.historyNodeId)
				put("from_node_id", diff.fromNode.id)
				put("to_node_id", diff.toNode.id)
				put("common_ancestor_id", diff.commonAncestorId)
				put("steps_from_ancestor", diff.stepsFromAncestor)
				put("steps_to_ancestor", diff.stepsToAncestor)
				put("identical", diff.identical)
				put("added_layers", JsonArray(diff.delta.addedLayers.map(::JsonPrimitive)))
				put("removed_layers", JsonArray(diff.delta.removedLayers.map(::JsonPrimitive)))
				put("modified_layers", JsonArray(diff.delta.modifiedLayers.map(::JsonPrimitive)))
				put("changed_settings", JsonArray(diff.delta.changedSettings.map(::JsonPrimitive)))
				put("changed_rig_subtrees", JsonArray(diff.delta.changedRigSubtrees.map(::JsonPrimitive)))
				put("journal_added_count", diff.delta.journalAddedCount)
				put("journal_removed_count", diff.delta.journalRemovedCount)
				put("layout_changed", diff.delta.layoutChanged)
				put("summary_lines", JsonArray(diff.delta.summaryLines.map(::JsonPrimitive)))
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_cherry_pick",
			description = "Replay one historical commit's authoring journal and overlay delta onto the current HEAD as a new commit.",
			requestSchema = reqSchema(
				mapOf(
					"state" to str(),
					"ref" to str(),
					"summary" to str(),
				),
				required = listOf("state", "ref"),
			),
			kind = WorkspaceOperationKind.DOCUMENT,
			resultSchema = WorkspaceHistoryGitSchemas.historyCherryPick,
		),
	) { request, context ->
		val result = workspace.cherryPickHistory(
			expectedState = request.getValue("state").jsonPrimitive.content,
			sourceRef = request.getValue("ref").jsonPrimitive.content,
			summary = request["summary"]?.jsonPrimitive?.contentOrNull,
			author = context.author,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("revision", result.revisionId)
				put("applied", result.applied)
				put("source_node_id", result.sourceNodeId)
				put("replayed_journal_entries", result.replayedJournalEntries)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_reset",
			description = "Move HEAD (and the active branch pointer when attached) to a target ref while preserving the previous tip in the reflog.",
			requestSchema = reqSchema(
				mapOf(
					"state" to str(),
					"ref" to str(),
				),
				required = listOf("state", "ref"),
			),
			kind = WorkspaceOperationKind.DOCUMENT,
			resultSchema = WorkspaceHistoryGitSchemas.historyReset,
		),
	) { request, context ->
		val result = workspace.resetHistory(
			expectedState = request.getValue("state").jsonPrimitive.content,
			targetRef = request.getValue("ref").jsonPrimitive.content,
			author = context.author,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("revision", result.revisionId)
				put("applied", result.applied)
				put("previous_node_id", result.previousNodeId)
				put("active_branch", result.activeBranch?.let(::JsonPrimitive) ?: JsonNull)
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_undo",
			description = "Move HEAD backward by steps (default 1) along parent commits. Returns applied=false when already at the root commit.",
			requestSchema = reqSchema(
				mapOf(
					"steps" to intRange(1, 100),
				),
			),
			kind = WorkspaceOperationKind.DOCUMENT,
			resultSchema = WorkspaceHistoryGitSchemas.historyStep,
		),
	) { request, context ->
		val requestedSteps = request["steps"]?.jsonPrimitive?.intOrNull ?: 1
		val history = workspace.history()
		val byId = history.nodes.associateBy { it.id }
		var cursor = history.headNodeId
		var appliedSteps = 0
		while (appliedSteps < requestedSteps) {
			val parent = byId[cursor]?.parentId ?: break
			cursor = parent
			appliedSteps++
		}
		if (appliedSteps == 0) {
			val snap = workspace.snapshot()
			val headNode = byId[history.headNodeId]
			WorkspaceOperationOutput(
				buildJsonObject {
					put("project_id", requireNotNull(snap.projectId))
					put("state", snap.state)
					put("history_node_id", history.headNodeId)
					put("revision", headNode?.revisionId ?: snap.revisionId ?: history.headNodeId)
					put("applied", false)
					put("previous_node_id", history.headNodeId)
					put("steps_applied", 0)
				},
			)
		} else {
			val checked = workspace.checkoutHistory(cursor, context.author)
			WorkspaceOperationOutput(
				buildJsonObject {
					put("project_id", requireNotNull(checked.projectId))
					put("state", requireNotNull(checked.state))
					put("history_node_id", checked.historyNodeId)
					put("revision", checked.revisionId)
					put("applied", true)
					put("previous_node_id", history.headNodeId)
					put("steps_applied", appliedSteps)
				},
			)
		}
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_redo",
			description = "Move HEAD forward by steps (default 1) along the most recent child commit. Returns applied=false when HEAD has no child commits.",
			requestSchema = reqSchema(
				mapOf(
					"steps" to intRange(1, 100),
				),
			),
			kind = WorkspaceOperationKind.DOCUMENT,
			resultSchema = WorkspaceHistoryGitSchemas.historyStep,
		),
	) { request, context ->
		val requestedSteps = request["steps"]?.jsonPrimitive?.intOrNull ?: 1
		val history = workspace.history()
		val childrenByParent = history.nodes.groupBy { it.parentId }
		var cursor = history.headNodeId
		var appliedSteps = 0
		while (appliedSteps < requestedSteps) {
			val next = childrenByParent[cursor]?.lastOrNull()?.id ?: break
			cursor = next
			appliedSteps++
		}
		if (appliedSteps == 0) {
			val snap = workspace.snapshot()
			val headNode = history.nodes.firstOrNull { it.id == history.headNodeId }
			WorkspaceOperationOutput(
				buildJsonObject {
					put("project_id", requireNotNull(snap.projectId))
					put("state", snap.state)
					put("history_node_id", history.headNodeId)
					put("revision", headNode?.revisionId ?: snap.revisionId ?: history.headNodeId)
					put("applied", false)
					put("previous_node_id", history.headNodeId)
					put("steps_applied", 0)
				},
			)
		} else {
			val checked = workspace.checkoutHistory(cursor, context.author)
			WorkspaceOperationOutput(
				buildJsonObject {
					put("project_id", requireNotNull(checked.projectId))
					put("state", requireNotNull(checked.state))
					put("history_node_id", checked.historyNodeId)
					put("revision", checked.revisionId)
					put("applied", true)
					put("previous_node_id", history.headNodeId)
					put("steps_applied", appliedSteps)
				},
			)
		}
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_squash",
			description = "Collapse a commit range [base_ref..tip_ref] into one equivalent commit while preserving milestones and tagged nodes.",
			requestSchema = reqSchema(
				mapOf(
					"state" to str(),
					"base_ref" to str(),
					"tip_ref" to str(),
					"summary" to str(),
				),
				required = listOf("state", "base_ref", "summary"),
			),
			kind = WorkspaceOperationKind.DOCUMENT,
			resultSchema = WorkspaceHistoryGitSchemas.historySquash,
		),
	) { request, context ->
		val result = workspace.squashHistory(
			expectedState = request.getValue("state").jsonPrimitive.content,
			baseRef = request.getValue("base_ref").jsonPrimitive.content,
			tipRef = request["tip_ref"]?.jsonPrimitive?.contentOrNull ?: "HEAD",
			summary = request.getValue("summary").jsonPrimitive.content,
			author = context.author,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("project_id", result.projectId)
				put("state", result.state)
				put("history_node_id", result.historyNodeId)
				put("revision", result.revisionId)
				put("applied", result.applied)
				put("base_node_id", result.baseNodeId)
				put("old_tip_node_id", result.oldTipNodeId)
				put("collapsed_node_ids", JsonArray(result.collapsedNodeIds.map(::JsonPrimitive)))
				put("preserved_milestone_ids", JsonArray(result.preservedMilestoneIds.map(::JsonPrimitive)))
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "history_gc",
			description = "Run background history garbage collection and optional packfile repack, pruning unreachable nodes outside HEAD, branches, tags, milestones, and the reflog window.",
			requestSchema = reqSchema(
				mapOf(
					"dry_run" to bool(),
					"repack" to bool(),
					"hot_keep_steps" to intRange(1, HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE.last),
					"reflog_retention_days" to intRange(0, HistoryCompactionSettings.REFLOG_RETENTION_DAYS_RANGE.last),
				),
			),
			kind = WorkspaceOperationKind.OUTPUT,
			jobBacked = true,
			resultSchema = WorkspaceJobResultSchemas.snapshot("history_gc"),
			jobResultSchema = WorkspaceJobResultSchemas.result("history_gc"),
		),
	) { request, _ ->
		val dryRun = request["dry_run"]?.jsonPrimitive?.booleanOrNull ?: false
		val repack = request["repack"]?.jsonPrimitive?.booleanOrNull ?: true
		val hotKeepSteps = request["hot_keep_steps"]?.jsonPrimitive?.intOrNull
		val reflogRetentionDays = request["reflog_retention_days"]?.jsonPrimitive?.intOrNull
		startWorkspaceOperationJob(workspace, jobs, "history_gc") {
			val gc = workspace.runHistoryGc(
				dryRun = dryRun,
				repack = repack,
				hotKeepSteps = hotKeepSteps,
				reflogRetentionDays = reflogRetentionDays,
			)
			WorkspaceOperationOutput(
				buildJsonObject {
					put("project_id", gc.projectId)
					put("state", gc.state)
					put("history_node_id", gc.historyNodeId)
					put("dry_run", gc.dryRun)
					put("pruned_nodes", JsonArray(gc.prunedNodeIds.map(::JsonPrimitive)))
					put("remaining_nodes", gc.remainingNodeCount)
					put("pruned_reflog_entries", gc.prunedReflogEntries)
					put("protected_branches", gc.protectedBranchCount)
					put("protected_tags", gc.protectedTagCount)
					put("reclaimed_bytes", gc.reclaimedBytes)
					put("repacked", gc.repacked)
				},
			)
		}
	}
}
