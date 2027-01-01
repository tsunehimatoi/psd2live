/** Helpers for replaying legacy rig edit overlays and rebuilding rigs under modifier stacks. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.applyKeyformCopy
import io.github.psd2live.core.applyKeyformDelete
import io.github.psd2live.core.applyKeyformSet
import io.github.psd2live.core.applyTo
import io.github.psd2live.core.finished
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.core.withDrawOrderOverrides
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigKeyformChannelsEdit
import io.github.psd2live.document.RigKeyformCopyEdit
import io.github.psd2live.document.RigKeyformDeleteEdit
import io.github.psd2live.document.RigKeyformGeometryEdit
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.document.RigWarpEdit
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Replays legacy puppet edits, baselines, visibility fixes, and modifier evaluations. */
internal object LegacyRigOverlayReplay {
	/**
	 * [config] with the settings the rig was generated with before [journal] changed its meshes. The records of the
	 * journal hold the changed meshes, and build on those the earlier settings make. Its [checkpoint] holds a whole rig,
	 * which the other generation settings before it no longer matter to.
	 */
	fun beforeEdits(config: PipelineConfig, journal: List<JsonObject>, checkpoint: Int = -1): PipelineConfig {
		fun record(op: String, from: Int = 0) = journal.drop(from).firstOrNull { it["op"]?.jsonPrimitive?.contentOrNull == op }
		var earlier = config
		record("rig_generation_baseline", checkpoint + 1)?.let { rig ->
			earlier = WorkspaceSettingsCodec.decode(rig.getValue("settings").jsonObject, earlier).copy(
				layerOverrides = LegacySnapshotDecoder.decodeLayerOverrides(rig["classifications"] as? JsonObject),
				parentOverrides = (rig["parents"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.contentOrNull },
			)
		}
		record("mesh_generation_baseline")?.getValue("settings")?.jsonObject?.let { mesh ->
			// Settings from before the choice of units are in pixels.
			val units = if ("meshUnits" in mesh) earlier else earlier.copy(meshUnits = MeshUnits.PIXELS)
			earlier = WorkspaceSettingsCodec.decode(mesh, units).copy(meshOverrides = LegacySnapshotDecoder.decodeMeshOverrides(mesh["meshOverrides"] as? JsonObject))
		}
		return earlier
	}

	/**
	 * [visibility] without the layers that are on while a mesh of theirs was hidden by itself. A document shows all the
	 * meshes of a layer that is on, so such a layer leaves it to its meshes.
	 */
	fun layersShownWithMeshes(visibility: Map<String, Boolean>, rig: BuiltRig): Map<String, Boolean> {
		val hidden = rig.puppet.drawables.filterNot { it.isVisible }.mapNotNullTo(HashSet()) { rig.layerIdByDrawableId[it.id.raw] }
		return visibility.filterNot { (layer, shown) -> shown && layer in hidden }
	}

	/**
	 * [authored] with what old releases put on top of its author's edits, in their order: what the generators of [overlay]
	 * make, the edits of that, the layers that are off or deleted, and the draw orders set on layers.
	 */
	fun finished(authored: AuthoredRig, overlay: RigEditOverlay, panel: LegacyPanelEdits, config: PipelineConfig, deleted: Set<String>): BuiltRig {
		val generated = authored.finished(overlay, config.layerVisibility)
		return withoutLayers(generated.copy(puppet = panel.applyTo(generated.puppet)), deleted).withDrawOrderOverrides(config.drawOrderOverrides)
	}

	/** [rig] without the meshes of [layers]. */
	fun withoutLayers(rig: BuiltRig, layers: Set<String>): BuiltRig {
		val meshes = rig.layerIdByDrawableId.filterValues { it in layers }.keys
		if (meshes.isEmpty()) return rig
		return rig.copy(
			puppet = LegacyJournalReplay.deleteMeshes(rig.puppet, meshes.mapTo(HashSet(), ::DrawableId)),
			layerIdByDrawableId = rig.layerIdByDrawableId - meshes,
			pageByDrawableId = rig.pageByDrawableId - meshes,
			sourceBoundsByDrawableId = rig.sourceBoundsByDrawableId - meshes,
		)
	}

	fun SourceArt.without(deleted: Set<String>): SourceArt = if (layers.none { it.id.raw in deleted }) this
	else WorkspaceSourceArt(widthPx, heightPx, layers.filterNot { it.id.raw in deleted }, groups)

	/** The preview of [authored], a rig without modifiers made from the artwork [source], with the modifier stack of [config] run over it. */
	fun underModifiers(
		pipeline: PSD2LivePipeline,
		authored: BuiltRig,
		source: SourceArt,
		config: PipelineConfig,
		progress: ProgressListener,
	): RigPreviewModel {
		pipeline.deferRuntimeBundles = true
		val (assets, backed) = AssetPoolBuilder.ingest(source)
		val scene = SceneStateMapper.fromRig(authored, backed, assets, PackedAtlas(emptyList(), emptyMap()))
		return pipeline.buildPreview(
			source = backed,
			config = config,
			progress = progress,
			scene = LegacyArtwork.onPictures(scene, authored, backed),
			assets = assets,
			// A picture of one colour would be packed as a swatch, which forgets where on it each vertex is.
			atlasState = AtlasState(mode = AtlasMode.AUTO, config = config.atlas.config.copy(compressUniformRegions = false)),
		)
	}

	fun hasLegacyPuppetEdits(rawRig: JsonObject): Boolean =
		listOf("parameters", "deletedParameterIds", "structure", "warps", "keyformSets", "keyformCopies", "keyformDeletes")
			.any { key -> (rawRig[key] as? JsonArray)?.isNotEmpty() == true }

	fun applyLegacyRigEdits(
		initial: PuppetModel,
		rawRig: JsonObject,
		panel: LegacyPanelEdits? = null,
		drifted: LegacyDriftedEdits? = null,
	): PuppetModel {
		var puppet = initial
		val deletedParams = (rawRig["deletedParameterIds"] as? JsonArray).orEmpty()
			.mapNotNull { it.jsonPrimitive.contentOrNull }
			.toSet()
		for (id in deletedParams.sorted()) puppet = puppet.withParameterDeleted(ParameterId(id))
		for (pe in (rawRig["parameters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
			val id = ParameterId(pe["id"]?.jsonPrimitive?.contentOrNull ?: continue)
			val min = pe["min"]?.jsonPrimitive?.floatOrNull ?: -1f
			val max = pe["max"]?.jsonPrimitive?.floatOrNull ?: 1f
			val edited = Parameter(
				id = id,
				name = pe["name"]?.jsonPrimitive?.contentOrNull ?: id.raw,
				min = min,
				max = max,
				default = (pe["default"]?.jsonPrimitive?.floatOrNull ?: 0f).coerceIn(min, max),
				kind = pe["kind"]?.jsonPrimitive?.contentOrNull
					?.let { k -> ParameterKind.entries.firstOrNull { it.name.equals(k, ignoreCase = true) } }
					?: ParameterKind.NORMAL,
				repeat = pe["repeat"]?.jsonPrimitive?.booleanOrNull ?: false,
			)
			puppet = puppet.withParameterCreated(id, edited.name, edited.kind).withParameterRange(id, edited.min, edited.default, edited.max)
			puppet = puppet.copy(parameters = puppet.parameters.map { if (it.id == id) edited else it })
		}
		val structureEdits = (rawRig["structure"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		val createdWarps = structureEdits.filter { it["action"]?.jsonPrimitive?.contentOrNull == "create_warp" }
			.mapTo(HashSet()) { it["id"]?.jsonPrimitive?.contentOrNull }
		for (we in (rawRig["warps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map(RigWarpEdit::fromJson)) {
			if (we.id !in createdWarps) puppet = we.applyTo(puppet)
		}
		puppet = RigStructureEdits.replay(puppet, structureEdits.filterNot { panel?.waits(it) == true })
		val kfSets = (rawRig["keyformSets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfSets) {
			val target = decodeLegacyTargetRef(obj["target"] as? JsonObject ?: continue)
			val coord = (obj["coordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val geoObj = obj["geometry"] as? JsonObject
			val chObj = obj["channels"] as? JsonObject
			val geo = geoObj?.takeIf { it.isNotEmpty() }?.let { g ->
				RigKeyformGeometryEdit(
					controlPoints = (g["controlPoints"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					originX = g["originX"]?.jsonPrimitive?.floatOrNull,
					originY = g["originY"]?.jsonPrimitive?.floatOrNull,
					angle = g["angle"]?.jsonPrimitive?.floatOrNull,
					scale = g["scale"]?.jsonPrimitive?.floatOrNull,
					positionDeltas = (g["positionDeltas"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
				)
			}
			val ch = chObj?.takeIf { it.isNotEmpty() }?.let { c ->
				RigKeyformChannelsEdit(
					opacity = c["opacity"]?.jsonPrimitive?.floatOrNull,
					drawOrder = c["drawOrder"]?.jsonPrimitive?.floatOrNull,
					multiplyColor = (c["multiplyColor"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					screenColor = (c["screenColor"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					glueIntensity = c["glueIntensity"]?.jsonPrimitive?.floatOrNull,
					flipX = c["flipX"]?.jsonPrimitive?.booleanOrNull,
					flipY = c["flipY"]?.jsonPrimitive?.booleanOrNull,
				)
			}
			if (coord.isNotEmpty() && (geo != null || ch != null)) {
				val edit = RigKeyformSetEdit(target, coord, geo, ch)
				puppet = drifted?.apply(puppet, edit) ?: applyKeyformSet(puppet, edit)
			}
		}
		val kfCopies = (rawRig["keyformCopies"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfCopies) {
			val srcTarget = decodeLegacyTargetRef(obj["sourceTarget"] as? JsonObject ?: continue)
			val dstTarget = decodeLegacyTargetRef(obj["destinationTarget"] as? JsonObject ?: continue)
			val srcCoord = (obj["sourceCoordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val dstCoord = (obj["destinationCoordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val channels = (obj["channels"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.takeIf { it.isNotEmpty() }
			if (srcCoord.isNotEmpty() && dstCoord.isNotEmpty()) {
				val edit = RigKeyformCopyEdit(srcTarget, srcCoord, dstTarget, dstCoord, channels)
				puppet = drifted?.apply(puppet, edit) ?: applyKeyformCopy(puppet, edit)
			}
		}
		val kfDeletes = (rawRig["keyformDeletes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfDeletes) {
			val target = decodeLegacyTargetRef(obj["target"] as? JsonObject ?: continue)
			val paramId = obj["parameterId"]?.jsonPrimitive?.contentOrNull ?: continue
			val keyVal = obj["keyValue"]?.jsonPrimitive?.floatOrNull
			val channel = obj["channel"]?.jsonPrimitive?.contentOrNull
			puppet = applyKeyformDelete(puppet, RigKeyformDeleteEdit(target, paramId, keyVal, channel))
		}
		return puppet
	}

	private fun decodeLegacyTargetRef(obj: JsonObject): RigTargetRef = RigTargetRef(
		kind = RigTargetKind.fromString(obj.getValue("kind").jsonPrimitive.content),
		id = obj.getValue("id").jsonPrimitive.content,
		secondaryId = obj["secondaryId"]?.jsonPrimitive?.contentOrNull,
		glueId = obj["glueId"]?.jsonPrimitive?.contentOrNull,
	)

	fun projectPositionsToAssetBox(
		restPositions: FloatArray,
		bounds: Bounds?,
		asset: ImageAsset?,
	): FloatArray {
		if (asset == null || restPositions.size < 2) return restPositions.copyOf()
		var minX = bounds?.left ?: Float.POSITIVE_INFINITY
		var minY = bounds?.top ?: Float.POSITIVE_INFINITY
		var maxX = bounds?.right ?: Float.NEGATIVE_INFINITY
		var maxY = bounds?.bottom ?: Float.NEGATIVE_INFINITY
		if (!minX.isFinite() || !maxX.isFinite() || maxX <= minX || !minY.isFinite() || !maxY.isFinite() || maxY <= minY) {
			minX = Float.POSITIVE_INFINITY; minY = Float.POSITIVE_INFINITY
			maxX = Float.NEGATIVE_INFINITY; maxY = Float.NEGATIVE_INFINITY
			var i = 0
			while (i + 1 < restPositions.size) {
				if (restPositions[i] < minX) minX = restPositions[i]
				if (restPositions[i] > maxX) maxX = restPositions[i]
				if (restPositions[i + 1] < minY) minY = restPositions[i + 1]
				if (restPositions[i + 1] > maxY) maxY = restPositions[i + 1]
				i += 2
			}
		}
		val spanX = (maxX - minX).coerceAtLeast(1e-4f)
		val spanY = (maxY - minY).coerceAtLeast(1e-4f)
		val w = asset.pixels.width.toFloat()
		val h = asset.pixels.height.toFloat()
		val out = FloatArray(restPositions.size)
		var i = 0
		while (i + 1 < restPositions.size) {
			out[i] = ((restPositions[i] - minX) / spanX) * w
			out[i + 1] = ((restPositions[i + 1] - minY) / spanY) * h
			i += 2
		}
		return out
	}
}
