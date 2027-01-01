/** Core-only helper that previews recomputes and solidifies legacy documents onto the modern base foundation. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.migration.ProjectMigrationRecomputePreview
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config

/**
 * Core-only legacy solidification and recompute helper isolated in `io.github.psd2live.migration.legacy`.
 *
 * Depends strictly on `document/`, `rig/`, `core/`, and `project/` — zero `application/` imports.
 */
object LegacySolidifier {
	fun previewRecompute(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		checkCancelled: () -> Unit = {},
	): ProjectMigrationRecomputePreview {
		checkCancelled()
		val driftCount = model.rig.supersededEntryNotes.count { it.dataLost }
		val affectedLayers = document.source.layers.filter { it.visible }.map { it.id.raw }
		val stack = document.rigEdits.modifierStack?.let(RigModifierStack::fromJson)
		return ProjectMigrationRecomputePreview(
			exactMatch = driftCount == 0,
			affectedLayerIds = affectedLayers,
			modifierCount = stack?.instances?.size ?: 0,
			changedFields = emptyList(),
			droppedDriftCount = driftCount,
		)
	}

	fun applyDocumentPath(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		path: ProjectMigrationPath,
		checkCancelled: () -> Unit = {},
	): WorkspaceDocument = when (path) {
		ProjectMigrationPath.READ_ONLY_INSPECT -> document
		ProjectMigrationPath.IMPORT_PURE_IR,
		ProjectMigrationPath.RECOMPUTE_MODERN,
		ProjectMigrationPath.LOSSLESS_SOLIDIFY -> {
			val normalized = LegacyProjectConverter.normalizeToSingleSourceDocument(document, model, checkCancelled)
			solidifyBaseFoundation(normalized, model)
		}
	}

	fun solidifyBaseFoundation(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
		if (document.atlas.mode == AtlasMode.EXTERNAL) return document
		val overlay = document.rigEdits
		val config = document.config()
		val nextLandmarks = overlay.landmarks ?: run {
			val compiledIr = runCatching { RigIrCompiler.compile(model, allowMissingPlugins = true) }.getOrNull()
			compiledIr?.authoring?.landmarks ?: runCatching {
				MetaRigLandmarksExtractor.capture(
					analysis = model.analysis,
					config = config,
					layersByMesh = model.rig.layerIdByDrawableId,
					rig = compiledIr,
				)
			}.getOrNull()
		}
		val nextStack = overlay.modifierStack ?: RigModifierStack(meshOnlyExport = config.meshOnly).toJson()
		val nextPhysics = if (overlay.physicsEdits.isNotEmpty()) overlay.physicsEdits else PhysicsCatalog.active(model)
		if (nextLandmarks == overlay.landmarks && nextStack == overlay.modifierStack && nextPhysics == overlay.physicsEdits) {
			return document
		}
		return document.copy(
			rigEdits = overlay.copy(
				modifierStack = nextStack,
				physicsEdits = nextPhysics,
				landmarks = nextLandmarks,
			),
		)
	}
}
