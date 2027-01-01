/** Pure JSON and archive decoders for legacy v1/v2 and pre-refactor v3 snapshots. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MetaRigLandmarksJson
import io.github.psd2live.document.ModelSidecarSpecs
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.RuntimeExtensionSpecs
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.RigIrObjects
import io.github.psd2live.project.ReferencePins
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Decodes legacy snapshot structures into clean single-source model objects. */
internal object LegacySnapshotDecoder {
	fun decodeLegacyCheckpoint(index: JsonObject, reader: LegacyArchiveReader): MaterializedRigCodec.Decoded? {
		val header = index["header"] as? JsonObject ?: return null
		val frameHash = index["frame"]?.jsonPrimitive?.contentOrNull ?: return null
		val frame = reader.loadRigObject(frameHash) ?: return null
		val deformers = index["deformers"]?.jsonArray.orEmpty().map { h ->
			reader.loadRigObject(h.jsonPrimitive.content) ?: return null
		}
		val meshes = index["meshes"]?.jsonArray.orEmpty().map { h ->
			reader.loadRigObject(h.jsonPrimitive.content) ?: return null
		}
		return runCatching {
			MaterializedRigCodec.decode(header, RigIrObjects.Objects(frame, deformers, meshes))
		}.getOrNull()
	}

	fun decodeLegacySource(
		raw: JsonObject,
		deletedIds: Set<String>,
		assets: AssetPool,
		reader: LegacyArchiveReader,
		rasterCache: MutableMap<String, ByteArray>,
	): Pair<WorkspaceSourceArt, Map<String, AssetId>> {
		val canvasW = raw["canvasWidth"]?.jsonPrimitive?.intOrNull ?: 1
		val canvasH = raw["canvasHeight"]?.jsonPrimitive?.intOrNull ?: 1
		val groups: List<SourceGroup> = (raw["groups"] as? JsonArray).orEmpty().map { el ->
			val g = el.jsonObject
			val pathVal = g["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
			val nameVal = g["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
			val visibleVal = g["visible"]?.jsonPrimitive?.booleanOrNull ?: true
			val opacityVal = g["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f
			val clippedVal = g["clipped"]?.jsonPrimitive?.booleanOrNull ?: false
			val blendVal = g["blend"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerBlend.valueOf(it) }.getOrNull() } ?: LayerBlend.Normal
			val passThroughVal = g["passThrough"]?.jsonPrimitive?.booleanOrNull ?: true
			object : SourceGroup {
				override val path: String = pathVal
				override val name: String = nameVal
				override val visible: Boolean = visibleVal
				override val opacity: Float = opacityVal
				override val clipped: Boolean = clippedVal
				override val blend: LayerBlend = blendVal
				override val passThrough: Boolean = passThroughVal
			}
		}
		val bindings = LinkedHashMap<String, AssetId>()
		val layers = (raw["layers"] as? JsonArray).orEmpty().mapNotNull { el ->
			val obj = el.jsonObject
			val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			if (id in deletedIds) return@mapNotNull null
			val left = obj["left"]?.jsonPrimitive?.intOrNull ?: 0
			val top = obj["top"]?.jsonPrimitive?.intOrNull ?: 0
			val width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0
			val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
			val assetId = obj["assetId"]?.jsonPrimitive?.contentOrNull?.let(::AssetId)
			val linkedAsset = assetId?.let(assets::asset)
			if (linkedAsset != null) bindings[id] = linkedAsset.id
			val raster = if (linkedAsset != null) {
				linkedAsset.pixels.decodeRaster()
			} else {
				val rw = obj["rasterWidth"]?.jsonPrimitive?.intOrNull ?: width
				val rh = obj["rasterHeight"]?.jsonPrimitive?.intOrNull ?: height
				val blob = obj["rgbaBlob"]?.jsonPrimitive?.contentOrNull
				if (blob != null && rw > 0 && rh > 0) {
					LayerRaster(rw, rh, rasterCache.getOrPut(blob) { reader.loadRaster(blob, rw, rh) })
				} else {
					LayerRaster(maxOf(1, rw), maxOf(1, rh), ByteArray(maxOf(1, rw) * maxOf(1, rh) * 4))
				}
			}
			val rect = when (val rectElem = obj["rect"]) {
				is JsonArray -> rectElem.takeIf { it.size == 4 }?.let { a ->
					LayerCanvasRect(
						a[0].jsonPrimitive.floatOrNull ?: left.toFloat(),
						a[1].jsonPrimitive.floatOrNull ?: top.toFloat(),
						a[2].jsonPrimitive.floatOrNull ?: width.toFloat(),
						a[3].jsonPrimitive.floatOrNull ?: height.toFloat(),
					)
				}
				is JsonObject -> LayerCanvasRect(
					rectElem["left"]?.jsonPrimitive?.floatOrNull ?: left.toFloat(),
					rectElem["top"]?.jsonPrimitive?.floatOrNull ?: top.toFloat(),
					rectElem["width"]?.jsonPrimitive?.floatOrNull ?: width.toFloat(),
					rectElem["height"]?.jsonPrimitive?.floatOrNull ?: height.toFloat(),
				)
				else -> null
			}
			val tfArr = obj["transform"] as? JsonArray
			val transform = tfArr?.takeIf { it.size == 6 }?.let { a ->
				LayerTransform(
					a[0].jsonPrimitive.floatOrNull ?: 1f, a[1].jsonPrimitive.floatOrNull ?: 0f,
					a[2].jsonPrimitive.floatOrNull ?: 0f, a[3].jsonPrimitive.floatOrNull ?: 1f,
					a[4].jsonPrimitive.floatOrNull ?: 0f, a[5].jsonPrimitive.floatOrNull ?: 0f,
				).takeUnless { it.isIdentity }
			}
			val channelMask = ChannelMask(
				red = obj["channelRed"]?.jsonPrimitive?.booleanOrNull ?: true,
				green = obj["channelGreen"]?.jsonPrimitive?.booleanOrNull ?: true,
				blue = obj["channelBlue"]?.jsonPrimitive?.booleanOrNull ?: true,
				alpha = obj["channelAlpha"]?.jsonPrimitive?.booleanOrNull ?: true,
			)
			WorkspaceSourceLayer(
				id = LayerId(id),
				name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
				groupPath = obj["groupPath"]?.jsonPrimitive?.contentOrNull.orEmpty(),
				kind = obj["kind"]?.jsonPrimitive?.contentOrNull?.let { runCatching { SourceLayerKind.valueOf(it) }.getOrNull() } ?: SourceLayerKind.Raster,
				visible = obj["visible"]?.jsonPrimitive?.booleanOrNull ?: true,
				order = obj["order"]?.jsonPrimitive?.intOrNull ?: 0,
				bounds = LayerBounds(left, top, width, height),
				opacity = obj["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f,
				clipped = obj["clipped"]?.jsonPrimitive?.booleanOrNull ?: false,
				blend = obj["blend"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerBlend.valueOf(it) }.getOrNull() } ?: LayerBlend.Normal,
				channelMask = channelMask,
				raster = raster,
				sourceAssetId = obj["sourceAssetId"]?.jsonPrimitive?.contentOrNull,
				sourceSpatialReferenceId = obj["sourceSpatialReferenceId"]?.jsonPrimitive?.contentOrNull,
				derived = obj["derived"]?.jsonPrimitive?.booleanOrNull ?: false,
				rect = rect,
				layerTransform = transform,
				idIsStable = obj["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
			)
		}
		return WorkspaceSourceArt(canvasW, canvasH, layers, groups) to bindings
	}

	fun decodeCleanRigOverlay(rig: JsonObject): RigEditOverlay = RigEditOverlay(
		skeleton = when (val sk = rig["skeleton"]) {
			null -> SkeletonSpec.Disabled
			JsonNull -> null
			else -> runCatching { SkeletonSpec.fromJson(sk.jsonObject) }.getOrNull()
		},
		physicsEdits = (rig["physics"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigPhysicsEdit.fromJson(it.jsonObject) }.getOrNull() },
		disabledPhysicsIds = (rig["physicsDisabled"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet(),
		physicsOrder = (rig["physicsOrder"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
		physicsFps = rig["physicsFps"]?.jsonPrimitive?.intOrNull ?: RigEditOverlay.DEFAULT_PHYSICS_FPS,
		interiorEffects = (rig["interiorEffects"] as? JsonArray).orEmpty().mapNotNull { runCatching { NativeInteriorEffect.fromJson(it.jsonObject) }.getOrNull() },
		swingEdits = (rig["swings"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigSwingEdit.fromJson(it.jsonObject) }.getOrNull() },
		motionClips = (rig["motions"] as? JsonArray).orEmpty().mapNotNull { runCatching { MotionData.fromJson(it.jsonObject) }.getOrNull() },
		motionSources = (rig["motionSources"] as? JsonObject)?.mapValues { it.value.jsonObject }.orEmpty(),
		motionPresets = MotionPresetSettings.fromJson(rig["motionPresets"] as? JsonObject),
		expressions = (rig["expressions"] as? JsonArray)?.mapNotNull { runCatching { ModelSidecarSpecs.fromJson(it.jsonObject) }.getOrNull() },
		pose = (rig["pose"] as? JsonObject)?.let { runCatching { ModelSidecarSpecs.fromPoseJson(it) }.getOrNull() },
		modifierStack = rig["modifierStack"] as? JsonObject,
		simEdits = (rig["simulations"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigSimEdit.fromJson(it.jsonObject) }.getOrNull() },
		hitAreas = (rig["hitAreas"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigHitAreaSpec.fromJson(it.jsonObject) }.getOrNull() },
		touchPolicies = (rig["touchPolicies"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 }.orEmpty(),
		meshColliders = (rig["meshColliders"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) }.getOrNull() },
		colliders = (rig["colliders"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.colliderFromJson(it.jsonObject) }.getOrNull() },
		dynamicSurfaces = (rig["dynamicSurfaces"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) }.getOrNull() },
		logicGraph = (rig["logicGraph"] as? JsonObject)?.let { runCatching { RuntimeExtensionSpecs.logicGraphFromJson(it) }.getOrNull() },
		landmarks = (rig["landmarks"] as? JsonObject)?.let { runCatching { MetaRigLandmarksJson.fromJson(it) }.getOrNull() },
		generatorOverrides = (rig["generatorOverrides"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject },
	)

	fun decodeLayerOverrides(obj: JsonObject?, remaining: Set<String>? = null): Map<String, LayerClassificationOverride> =
		obj.orEmpty().mapNotNull { (k, el) ->
			if (remaining != null && k !in remaining) return@mapNotNull null
			val o = el.jsonObject
			val type = o["type"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerType.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			val tag = o["tag"]?.jsonPrimitive?.contentOrNull?.let { runCatching { SemanticTag.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			val side = o["side"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Side.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			k to LayerClassificationOverride(
				type = type,
				tag = tag,
				side = side,
				parameter = o["parameter"]?.jsonPrimitive?.contentOrNull.orEmpty(),
				switchId = (o["switchId"] ?: o["switch"])?.jsonPrimitive?.intOrNull ?: 0,
				role = o["part"]?.jsonPrimitive?.contentOrNull?.let { n -> PartRole.entries.firstOrNull { it.name == n } },
			)
		}.toMap()

	fun decodeMeshOverrides(obj: JsonObject?, remaining: Set<String>? = null): Map<String, MeshSettings> =
		obj.orEmpty().mapNotNull { (k, el) ->
			if (remaining != null && k !in remaining) return@mapNotNull null
			val o = el.jsonObject
			k to MeshSettings(
				outerMargin = o["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f,
				edgeMode = o["edgeMode"]?.jsonPrimitive?.contentOrNull?.let { runCatching { MeshEdgeMode.valueOf(it) }.getOrNull() } ?: MeshEdgeMode.SINGLE,
				edgeWidth = o["edgeWidth"]?.jsonPrimitive?.floatOrNull ?: 10.0f,
				maxEdgeDistance = o["maxEdgeDistance"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				interiorDensity = o["interiorDensity"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				fillAlgorithm = o["fillAlgorithm"]?.jsonPrimitive?.contentOrNull?.let { runCatching { MeshFillAlgorithm.valueOf(it) }.getOrNull() } ?: MeshFillAlgorithm.GRADED_POISSON,
				suppressBoundaryDiagonals = o["suppressBoundaryDiagonals"]?.jsonPrimitive?.booleanOrNull ?: false,
				fillParameters = WorkspaceSettingsCodec.decodeFillParameters(o["fillParameters"]),
				wrap = WorkspaceSettingsCodec.decodeWrap(o["wrap"]),
				alphaCoverage = o["alphaCoverage"]?.jsonPrimitive?.booleanOrNull,
				alphaThreshold = o["alphaThreshold"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 255),
			)
		}.toMap()

	fun decodeLegacyPackConfig(rawSettings: JsonObject): AtlasPackConfig {
		val nested = rawSettings["atlas"] as? JsonObject
		val rawPageSize = nested?.get("pageSize")?.jsonPrimitive?.intOrNull
			?: rawSettings["atlasSize"]?.jsonPrimitive?.intOrNull
			?: 4096
		val pageSize = generateSequence(AtlasPackConfig.MIN_PAGE_SIZE) { it * 2 }
			.firstOrNull { it >= rawPageSize || it >= AtlasPackConfig.MAX_PAGE_SIZE }
			?: AtlasPackConfig.MAX_PAGE_SIZE
		val maxPages = (nested?.get("maxPages")?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, AtlasPackConfig.MAX_PAGES_LIMIT)
		val margin = (nested?.get("safetyMarginPx")?.jsonPrimitive?.intOrNull
			?: nested?.get("padding")?.jsonPrimitive?.intOrNull
			?: rawSettings["texturePadding"]?.jsonPrimitive?.intOrNull
			?: AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX).coerceIn(0, AtlasPackConfig.MAX_SAFETY_MARGIN_PX)
		val rot = nested?.get("rotationMode")?.jsonPrimitive?.contentOrNull?.let { raw ->
			AtlasRotationMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
		} ?: AtlasRotationMode.ORTHOGONAL_90
		return AtlasPackConfig(
			pageSize = pageSize.coerceIn(AtlasPackConfig.MIN_PAGE_SIZE, AtlasPackConfig.MAX_PAGE_SIZE),
			maxPages = maxPages,
			safetyMarginPx = margin,
			bleedEdgeColors = nested?.get("bleedEdgeColors")?.jsonPrimitive?.booleanOrNull ?: true,
			rotationMode = rot,
			compressUniformRegions = nested?.get("compressUniformRegions")?.jsonPrimitive?.booleanOrNull ?: true,
			allowHollowNesting = nested?.get("allowHollowNesting")?.jsonPrimitive?.booleanOrNull ?: true,
			shrinkTailPage = nested?.get("shrinkTailPage")?.jsonPrimitive?.booleanOrNull ?: false,
		)
	}

	fun convertLegacyOverrides(
		rawOverrides: JsonObject?,
		scene: SceneState,
	): Map<String, AtlasIslandOverride> {
		if (rawOverrides == null || rawOverrides.isEmpty()) return emptyMap()
		val overrides = LinkedHashMap<String, AtlasIslandOverride>()
		for (mesh in scene.meshes) {
			val raw = (mesh.layerId?.let(rawOverrides::get) ?: rawOverrides[mesh.id]) as? JsonObject ?: continue
			val density = (raw["density"]?.jsonPrimitive?.floatOrNull ?: 1f).coerceIn(0.0625f, 16f)
			val locked = raw["lock"]?.jsonPrimitive?.booleanOrNull == true
			val ov = AtlasIslandOverride(density = density, locked = locked)
			if (!ov.isDefault) overrides[mesh.id] = ov
		}
		return overrides
	}

	/**
	 * Rebinds pinned historical builtin plugin references (e.g. `builtin.xxx@1.0.69` from an older app release)
	 * onto the current build's bundled [BuiltinModifierPlugins] references so Path A fallback evaluation and
	 * Path B modern recompute never fail with `Missing plugin: builtin.*@<oldVersion>`.
	 * Third-party / custom plugin references are preserved verbatim.
	 */
	fun upgradeBuiltinPluginReferences(stackJson: JsonObject?): JsonObject? {
		if (stackJson == null) return null
		val stack = runCatching { RigModifierStack.fromJson(stackJson) }.getOrNull() ?: return stackJson
		var changed = false
		val upgradedInstances = stack.instances.map { instance ->
			val plugin = instance.plugin
			val isBuiltin = plugin == null || plugin.id == "builtin" || plugin.id.startsWith("builtin.")
			val currentRef = if (isBuiltin) BuiltinModifierPlugins.reference(instance.type, instance.version) else null
			if (currentRef != null && plugin != currentRef) {
				changed = true
				instance.copy(plugin = currentRef)
			} else instance
		}
		val upgradedApplied = stack.appliedCapabilities.map { cap ->
			val plugin = cap.plugin
			val isBuiltin = plugin != null && (plugin.id == "builtin" || plugin.id.startsWith("builtin."))
			val currentRef = if (isBuiltin) BuiltinModifierPlugins.reference(cap.type, cap.version) else null
			if (currentRef != null && plugin != currentRef) {
				changed = true
				cap.copy(plugin = currentRef)
			} else cap
		}
		return if (changed) {
			stack.copy(instances = upgradedInstances, appliedCapabilities = upgradedApplied).toJson()
		} else stackJson
	}

	fun decodeLegacyLayoutReferences(rawLayout: JsonObject?): List<SceneReferenceNode> {
		if (rawLayout == null) return emptyList()
		val items = (rawLayout["references"] as? JsonArray)?.mapNotNull { it as? JsonObject }
			?: listOfNotNull(rawLayout["reference"] as? JsonObject)
		return items.mapNotNull { value ->
			val rectArr = (value["rect"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }
			if (rectArr == null || rectArr.size < 4) return@mapNotNull null
			val assetRaw = value["assetId"]?.jsonPrimitive?.contentOrNull
				?: value["materialId"]?.jsonPrimitive?.contentOrNull
				?: return@mapNotNull null
			SceneReferenceNode(
				id = value["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: SceneReferenceNode.FIRST_ID,
				assetId = AssetId(assetRaw),
				rect = LayerCanvasRect(rectArr[0], rectArr[1], rectArr[2], rectArr[3]),
				opacity = (value["opacity"]?.jsonPrimitive?.floatOrNull ?: 0.5f).coerceIn(0f, 1f),
				visible = value["visible"]?.jsonPrimitive?.booleanOrNull ?: true,
				rotation = value["rotation"]?.jsonPrimitive?.floatOrNull?.takeIf { it.isFinite() } ?: 0f,
				locked = value["locked"]?.jsonPrimitive?.booleanOrNull ?: false,
				under = value["under"]?.jsonPrimitive?.booleanOrNull ?: false,
				pins = value["pins"]?.let { runCatching { ReferencePins.decode(it) }.getOrNull() }.orEmpty(),
			)
		}
	}

	fun mergeReferenceNodes(
		sceneRefs: List<SceneReferenceNode>,
		legacyRefs: List<SceneReferenceNode>,
	): List<SceneReferenceNode> {
		if (legacyRefs.isEmpty()) return sceneRefs
		if (sceneRefs.isEmpty()) return legacyRefs
		val seen = sceneRefs.mapTo(HashSet()) { it.id }
		return sceneRefs + legacyRefs.filter { it.id !in seen }
	}

	fun cleanRigOverlay(
		source: RigEditOverlay,
		physics: List<RigPhysicsEdit>,
		meshOnly: Boolean,
		stripModifierStack: Boolean = false,
		solidifyStackToEmpty: Boolean = false,
		stripLegacyGenerators: Boolean = false,
	): RigEditOverlay = RigEditOverlay(
		skeleton = source.skeleton,
		physicsEdits = physics,
		disabledPhysicsIds = source.disabledPhysicsIds,
		physicsOrder = source.physicsOrder.ifEmpty { physics.map { it.id } },
		physicsFps = source.physicsFps,
		interiorEffects = if (stripLegacyGenerators) emptyList() else source.interiorEffects,
		swingEdits = if (stripLegacyGenerators) emptyList() else source.swingEdits,
		motionClips = source.motionClips,
		motionSources = source.motionSources,
		motionPresets = source.motionPresets,
		expressions = source.expressions,
		pose = source.pose,
		modifierStack = when {
			stripModifierStack -> null
			solidifyStackToEmpty -> RigModifierStack(meshOnlyExport = meshOnly).toJson()
			else -> source.modifierStack ?: RigModifierStack(meshOnlyExport = meshOnly).toJson()
		},
		simEdits = if (stripLegacyGenerators) emptyList() else source.simEdits,
		hitAreas = source.hitAreas,
		touchPolicies = source.touchPolicies,
		meshColliders = source.meshColliders,
		dynamicSurfaces = source.dynamicSurfaces,
		logicGraph = source.logicGraph,
		colliders = source.colliders,
		landmarks = source.landmarks,
		generatorOverrides = source.generatorOverrides,
	)
}
