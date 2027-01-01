/**
 * JSON encoding/decoding helpers for workspace documents, sources, history nodes, tasks,
 * and shared simulation bakes used by [WorkspaceStore].
 */
package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MetaRigLandmarksJson
import io.github.psd2live.document.ModelSidecarSpecs
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.RuntimeExtensionSpecs
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.WorkspaceSourceMetadata
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.document.transform
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.asset.SceneLayerRole
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.history.WorkspaceHistoryNode
import io.github.psd2live.util.IdentityWeakCache
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.Path

internal val cleanSnapshotKeys = setOf(
	"version", "settings", "canvasWidth", "canvasHeight", "groups", "layers",
	"layerVisibility", "layerOverrides", "parentOverrides", "meshOverrides",
	WorkspaceLayoutCodec.LAYOUT, AssetPoolCodec.ASSETS,
	SceneStateCodec.SCENE,
	AtlasStateCodec.ATLAS, "rigEdits",
)

internal val cleanRigKeys = setOf(
	"skeleton", "physics", "physicsDisabled", "physicsOrder", "physicsFps",
	"swings", "motions", "motionSources", "motionPresets", "simulations",
	"interiorEffects", "hitAreas", "expressions", "pose", "modifierStack",
	"touchPolicies", "meshColliders", "colliders", "dynamicSurfaces", "logicGraph", "landmarks",
	"generatorOverrides",
)

internal val cleanLayoutKeys = setOf(
	"layerTags", "generation", "referenceLayerIds",
	"referencePins", "drawingKit", "drawings", "hdCandidates", "hdReports", "hdDiagnostics",
)

/** Each bake's packed bytes and their hash, by the identity of its JSON object. */
private val packedBakes = IdentityWeakCache<JsonObject, Pair<String, ByteArray>>()

/** Each bake's JSON as last stored, while memory allows, so encoding a commit does not write its numbers out again. */
private val bakeJson = IdentityWeakCache<SimBakeResult, SoftReference<JsonObject>>()

private fun storedBakeJson(bake: SimBakeResult): JsonObject =
	bakeJson.getOrPut(bake) { SoftReference(bake.toJson()) }.get() ?: bake.toJson().also { bakeJson.put(bake, SoftReference(it)) }

internal fun detectLegacyKeysImpl(snapshot: JsonObject): List<String> {
	val reasons = LinkedHashSet<String>()
	if (MerkleTreeV3.LEGACY_SUBTREE_MARKER in snapshot) reasons += "legacy_merkle_subtree"
	val unknownRoot = snapshot.keys - cleanSnapshotKeys
	if (unknownRoot.isNotEmpty()) reasons += "legacy_root_keys:${unknownRoot.sorted().joinToString(",")}"
	val rig = snapshot["rigEdits"] as? JsonObject
	if (rig != null) {
		if (MerkleTreeV3.LEGACY_SUBTREE_MARKER in rig) reasons += "legacy_rig_subtree"
		val unknownRig = rig.keys - cleanRigKeys - MerkleTreeV3.LEGACY_SUBTREE_MARKER
		if (unknownRig.isNotEmpty()) reasons += "legacy_rig_keys:${unknownRig.sorted().joinToString(",")}"
	}
	val layout = snapshot[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
	if (layout != null) {
		val unknownLayout = layout.keys - cleanLayoutKeys
		if (unknownLayout.isNotEmpty()) reasons += "legacy_layout_keys:${unknownLayout.sorted().joinToString(",")}"
	}
	return reasons.toList()
}

internal fun packedBakeImpl(bake: JsonObject): Pair<String, ByteArray> = packedBakes.getOrPut(bake) {
	val bytes = PackedJson.encode(bake)
	WorkspaceRevisions.sha256(bytes) to bytes
}

internal fun unpackBakeImpl(hash: String, bytes: ByteArray): JsonObject {
	require(WorkspaceRevisions.sha256(bytes) == hash) { "Bake checksum mismatch: $hash" }
	return PackedJson.decode(bytes).jsonObject
}

internal fun shareBakesImpl(simulations: JsonArray, write: (String, ByteArray) -> Unit): JsonArray {
	var changed = false
	val shared = simulations.map { simulation ->
		val bake = (simulation as? JsonObject)?.get("bake") as? JsonObject
		if (bake == null || WorkspaceStore.isBakeReference(bake)) simulation
		else {
			val (hash, bytes) = packedBakeImpl(bake)
			write(hash, bytes)
			changed = true
			JsonObject(simulation.jsonObject + ("bake" to buildJsonObject { put(WorkspaceStore.BAKE_REF, hash) }))
		}
	}
	return if (changed) JsonArray(shared) else simulations
}

internal fun resolveBakesImpl(
	simulations: JsonArray,
	inline: MutableMap<JsonObject, JsonObject>? = null,
	read: (String) -> JsonObject,
): JsonArray {
	var changed = false
	val resolved = simulations.map { simulation ->
		val bake = (simulation as? JsonObject)?.get("bake") as? JsonObject
		val reference = bake?.takeIf(WorkspaceStore::isBakeReference)
		if (bake == null) simulation
		else if (reference == null) {
			val shared = inline?.getOrPut(bake) { bake } ?: bake
			if (shared !== bake) { changed = true; JsonObject(simulation.jsonObject + ("bake" to shared)) } else simulation
		} else {
			val hash = reference.getValue(WorkspaceStore.BAKE_REF).jsonPrimitive.content
			require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid bake reference" }
			changed = true
			JsonObject(simulation.jsonObject + ("bake" to read(hash)))
		}
	}
	return if (changed) JsonArray(resolved) else simulations
}

internal fun shareContentImpl(value: JsonObject, write: (String, () -> ByteArray) -> Unit): JsonObject {
	val rig = value["rigEdits"]?.jsonObject ?: return value
	val simulations = rig[WorkspaceStore.SIMULATIONS] as? JsonArray ?: return value
	val shared = shareBakesImpl(simulations) { hash, bytes -> write("history/bakes/$hash.bin") { bytes } }
	if (shared === simulations) return value
	return JsonObject(value + ("rigEdits" to JsonObject(rig + (WorkspaceStore.SIMULATIONS to shared))))
}

internal fun expandSnapshotImpl(project: Path, snapshot: JsonObject, shared: WorkspaceStore.SharedContent): JsonObject {
	val rig = snapshot["rigEdits"] as? JsonObject ?: return snapshot
	val simulations = rig[WorkspaceStore.SIMULATIONS] as? JsonArray ?: return snapshot
	val resolved = resolveBakesImpl(simulations, shared.inlineBakes) { hash ->
		shared.bakes.getOrPut(hash) {
			val file = project.resolve("history/bakes/$hash.bin")
			require(Files.isRegularFile(file)) { "Bake is missing: $hash" }
			unpackBakeImpl(hash, Files.readAllBytes(file))
		}
	}
	if (resolved === simulations) return snapshot
	return JsonObject(snapshot + ("rigEdits" to JsonObject(rig + (WorkspaceStore.SIMULATIONS to resolved))))
}

internal fun encodeDocumentImpl(store: WorkspaceStore, document: WorkspaceDocument, project: Path): JsonObject = buildJsonObject {
	put("settings", document.settings)
	put("version", WorkspaceStore.STORE_VERSION)
	encodeSource(store, document.source, project, document.assets).forEach { (key, value) -> put(key, value) }
	putJsonObject("layerVisibility") { document.layerVisibility.toSortedMap().forEach { (id, visible) -> put(id, visible) } }
	putJsonObject("layerOverrides") {
		document.layerOverrides.toSortedMap().forEach { (id, override) ->
			put(id, buildJsonObject {
				put("type", override.type.name)
				put("tag", override.tag.name)
				put("side", override.side.name)
				put("parameter", override.parameter)
				put("switchId", override.switchId)
				override.role?.let { put("part", it.name) }
			})
		}
	}
	putJsonObject("parentOverrides") {
		document.parentOverrides.toSortedMap().forEach { (id, parent) ->
			if (parent == null) put(id, JsonNull) else put(id, parent)
		}
	}
	putJsonObject("meshOverrides") {
		document.meshOverrides.toSortedMap().forEach { (id, s) ->
			put(id, buildJsonObject {
				put("outerMargin", s.outerMargin)
				put("edgeMode", s.edgeMode.name)
				put("edgeWidth", s.edgeWidth)
				put("maxEdgeDistance", s.maxEdgeDistance)
				put("interiorDensity", s.interiorDensity)
				put("fillAlgorithm", s.fillAlgorithm.name)
				put("suppressBoundaryDiagonals", s.suppressBoundaryDiagonals)
				put("fillParameters", WorkspaceSettingsCodec.encodeFillParameters(s.fillParameters))
				if (s.wrap != 0f) put("wrap", s.wrap)
				s.alphaCoverage?.let { put("alphaCoverage", it) }
				s.alphaThreshold?.let { put("alphaThreshold", it) }
			})
		}
	}
	WorkspaceLayoutCodec.encodeLayout(document.layout)?.let { put(WorkspaceLayoutCodec.LAYOUT, it) }
	AssetPoolCodec.encode(
		pool = document.assets,
		rgbaRef = { store.persistRaster(project, it.rgba, it.width, it.height) },
		pngRef = { store.persistPng(project, it) },
		computeCanonicalSha256 = document.atlas.mode != AtlasMode.EXTERNAL,
	)?.let { put(AssetPoolCodec.ASSETS, it) }
	if (document.scene != SceneState.Empty) {
		put(
			SceneStateCodec.SCENE,
			SceneStateCodec.encode(
				scene = document.scene,
				encodeMotion = MotionData::toJson,
				encodePhysics = RigPhysicsEdit::toJson,
			),
		)
	}
	AtlasStateCodec.encode(document.atlas)?.let { put(AtlasStateCodec.ATLAS, it) }
	putJsonObject("rigEdits") {
		document.rigEdits.modifierStack?.let { put("modifierStack", it) }
		put("skeleton", document.rigEdits.skeleton?.toJson() ?: JsonNull)
		putJsonArray("physics") { document.rigEdits.physicsEdits.forEach { add(it.toJson()) } }
		if (document.rigEdits.disabledPhysicsIds.isNotEmpty()) putJsonArray("physicsDisabled") { document.rigEdits.disabledPhysicsIds.sorted().forEach { add(JsonPrimitive(it)) } }
		if (document.rigEdits.physicsOrder.isNotEmpty()) putJsonArray("physicsOrder") { document.rigEdits.physicsOrder.forEach { add(JsonPrimitive(it)) } }
		if (document.rigEdits.physicsFps != RigEditOverlay.DEFAULT_PHYSICS_FPS) put("physicsFps", document.rigEdits.physicsFps)
		if (document.rigEdits.interiorEffects.isNotEmpty()) putJsonArray("interiorEffects") { document.rigEdits.interiorEffects.forEach { add(it.toJson()) } }
		putJsonArray("swings") { document.rigEdits.swingEdits.forEach { add(it.toJson()) } }
		putJsonArray("motions") { document.rigEdits.motionClips.forEach { add(MotionData.toJson(it)) } }
		if (document.rigEdits.motionSources.isNotEmpty()) put("motionSources", JsonObject(document.rigEdits.motionSources))
		if (document.rigEdits.motionPresets.isNotEmpty()) put("motionPresets", MotionPresetSettings.toJson(document.rigEdits.motionPresets))
		document.rigEdits.expressions?.let { expressions -> putJsonArray("expressions") { expressions.forEach { add(ModelSidecarSpecs.toJson(it)) } } }
		document.rigEdits.pose?.let { put("pose", ModelSidecarSpecs.toJson(it)) }
		if (document.rigEdits.simEdits.isNotEmpty()) putJsonArray("simulations") { document.rigEdits.simEdits.forEach { add(encodeSimulation(it)) } }
		if (document.rigEdits.hitAreas.isNotEmpty()) putJsonArray("hitAreas") { document.rigEdits.hitAreas.forEach { add(RigHitAreaSpec.toJson(it)) } }
		if (document.rigEdits.touchPolicies.isNotEmpty()) put("touchPolicies", JsonObject(document.rigEdits.touchPolicies.mapValues { JsonPrimitive(it.value) }))
		if (document.rigEdits.meshColliders.isNotEmpty()) putJsonArray("meshColliders") { document.rigEdits.meshColliders.forEach { add(RuntimeExtensionSpecs.meshColliderToJson(it)) } }
		if (document.rigEdits.colliders.isNotEmpty()) putJsonArray("colliders") { document.rigEdits.colliders.forEach { add(RuntimeExtensionSpecs.colliderToJson(it)) } }
		if (document.rigEdits.dynamicSurfaces.isNotEmpty()) putJsonArray("dynamicSurfaces") { document.rigEdits.dynamicSurfaces.forEach { add(RuntimeExtensionSpecs.surfaceToJson(it)) } }
		document.rigEdits.logicGraph?.takeIf { !it.isEmpty }?.let { put("logicGraph", RuntimeExtensionSpecs.logicGraphToJson(it)) }
		document.rigEdits.landmarks?.let { put("landmarks", MetaRigLandmarksJson.toJson(it)) }
		if (document.rigEdits.generatorOverrides.isNotEmpty()) putJsonArray("generatorOverrides") { document.rigEdits.generatorOverrides.forEach { add(it) } }
	}
}

internal fun decodeDocumentImpl(
	store: WorkspaceStore,
	value: JsonObject,
	project: Path,
	rasterCache: MutableMap<String, ByteArray>,
	bakes: MutableMap<JsonObject, SimBakeResult>,
): WorkspaceDocument {
	val assets = AssetPoolCodec.decode(
		value = value[AssetPoolCodec.ASSETS]?.jsonObject,
		rasterOf = { hash, width, height -> rasterCache.getOrPut(hash) { store.loadRaster(project, hash, width, height) } },
		pngOf = { hash -> store.loadPng(project, hash) },
		pngDecoder = { pngBytes ->
			val img = PngCodec.read(pngBytes)
			LayerRaster(img.width, img.height, img.rgba)
		},
	)
	val layout = WorkspaceLayoutCodec.decode(value[WorkspaceLayoutCodec.LAYOUT]?.jsonObject)
	val source = decodeSource(store, value, project, rasterCache, assets, layout.referenceLayerIds)
	val overrides = value.optionalObject("layerOverrides").mapValues { (_, element) ->
		val override = element.jsonObject
		LayerClassificationOverride(
			type = WorkspaceStore.enumValue(override.requiredString("type")),
			tag = WorkspaceStore.enumValue(override.requiredString("tag")),
			side = WorkspaceStore.enumValue(override.requiredString("side")),
			parameter = override.requiredString("parameter"),
			switchId = override.requiredInt("switchId"),
			role = override["part"]?.jsonPrimitive?.contentOrNull?.let { name -> PartRole.entries.firstOrNull { it.name == name } },
		)
	}
	val rigEditObject = value.optionalObject("rigEdits")
	val rigEdits = RigEditOverlay(
		skeleton = when (val skeleton = rigEditObject["skeleton"]) {
			null -> SkeletonSpec.Disabled
			JsonNull -> null
			else -> SkeletonSpec.fromJson(skeleton.jsonObject)
		},
		physicsEdits = rigEditObject.optionalArray("physics").map { RigPhysicsEdit.fromJson(it.jsonObject) },
		disabledPhysicsIds = rigEditObject.optionalArray("physicsDisabled").map { it.jsonPrimitive.content }.toSet(),
		physicsOrder = rigEditObject.optionalArray("physicsOrder").map { it.jsonPrimitive.content },
		physicsFps = rigEditObject["physicsFps"]?.jsonPrimitive?.intOrNull ?: RigEditOverlay.DEFAULT_PHYSICS_FPS,
		interiorEffects = rigEditObject.optionalArray("interiorEffects").map { NativeInteriorEffect.fromJson(it.jsonObject) },
		swingEdits = rigEditObject.optionalArray("swings").map { RigSwingEdit.fromJson(it.jsonObject) },
		motionClips = rigEditObject.optionalArray("motions").map { MotionData.fromJson(it.jsonObject) },
		motionSources = rigEditObject["motionSources"]?.jsonObject?.mapValues { it.value.jsonObject }.orEmpty(),
		motionPresets = MotionPresetSettings.fromJson(rigEditObject["motionPresets"]?.jsonObject),
		expressions = rigEditObject["expressions"]?.jsonArray?.map { ModelSidecarSpecs.fromJson(it.jsonObject) },
		pose = rigEditObject["pose"]?.jsonObject?.let(ModelSidecarSpecs::fromPoseJson),
		modifierStack = rigEditObject["modifierStack"]?.jsonObject,
		simEdits = rigEditObject.optionalArray("simulations").map { decodeSimulation(it.jsonObject, bakes) },
		hitAreas = rigEditObject.optionalArray("hitAreas").map { RigHitAreaSpec.fromJson(it.jsonObject) },
		touchPolicies = rigEditObject["touchPolicies"]?.jsonObject?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 }.orEmpty(),
		meshColliders = rigEditObject.optionalArray("meshColliders").map { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) },
		colliders = rigEditObject.optionalArray("colliders").map { RuntimeExtensionSpecs.colliderFromJson(it.jsonObject) },
		dynamicSurfaces = rigEditObject.optionalArray("dynamicSurfaces").map { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) },
		logicGraph = rigEditObject["logicGraph"]?.jsonObject?.let(RuntimeExtensionSpecs::logicGraphFromJson),
		landmarks = rigEditObject["landmarks"]?.jsonObject?.let(MetaRigLandmarksJson::fromJson),
		generatorOverrides = rigEditObject.optionalArray("generatorOverrides").map { it.jsonObject },
	).withSkeletonNode()
	val meshOverrides = value.optionalObject("meshOverrides").mapValues { (_, element) ->
		val obj = element.jsonObject
		MeshSettings(
			outerMargin = obj["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f,
			edgeMode = obj["edgeMode"]?.jsonPrimitive?.contentOrNull?.let { name ->
				MeshEdgeMode.entries.firstOrNull { it.name == name }
			} ?: if (obj["innerMarginEnabled"]?.jsonPrimitive?.booleanOrNull == true)
				MeshEdgeMode.DOUBLE else MeshEdgeMode.SINGLE,
			edgeWidth = obj["edgeWidth"]?.jsonPrimitive?.floatOrNull
				?: ((obj["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f) +
					(obj["innerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f)),
			maxEdgeDistance = obj["maxEdgeDistance"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
			interiorDensity = obj["interiorDensity"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
			fillAlgorithm = obj["fillAlgorithm"]?.jsonPrimitive?.contentOrNull
				?.let { name -> MeshFillAlgorithm.entries.firstOrNull { it.name == name } }
				?: MeshFillAlgorithm.GRADED_POISSON,
			suppressBoundaryDiagonals = obj["suppressBoundaryDiagonals"]?.jsonPrimitive?.booleanOrNull ?: false,
			fillParameters = WorkspaceSettingsCodec.decodeFillParameters(obj["fillParameters"]),
			wrap = WorkspaceSettingsCodec.decodeWrap(obj["wrap"]),
			alphaCoverage = obj["alphaCoverage"]?.jsonPrimitive?.booleanOrNull,
			alphaThreshold = obj["alphaThreshold"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 255),
		)
	}
	val scene = SceneStateCodec.decode(
		value = value[SceneStateCodec.SCENE]?.jsonObject,
		decodeMotion = { MotionData.fromJson(it.jsonObject) },
		decodePhysics = { RigPhysicsEdit.fromJson(it.jsonObject) },
	)
	val atlas = AtlasStateCodec.decode(value[AtlasStateCodec.ATLAS]?.jsonObject)
	return WorkspaceDocument(
		source = source,
		layerVisibility = value.optionalObject("layerVisibility").mapValues {
			it.value.jsonPrimitive.booleanOrNull ?: WorkspaceStore.invalid("layerVisibility.${it.key}")
		},
		layerOverrides = overrides,
		parentOverrides = value.optionalObject("parentOverrides").mapValues { it.value.jsonPrimitive.contentOrNull },
		rigEdits = rigEdits,
		settings = value["settings"] as? JsonObject ?: JsonObject(emptyMap()),
		meshOverrides = meshOverrides,
		layout = layout,
		assets = assets,
		scene = scene,
		atlas = atlas,
	)
}

private fun encodeSource(
	store: WorkspaceStore,
	source: SourceArt,
	project: Path,
	assets: AssetPool? = null,
): JsonObject = buildJsonObject {
	put("canvasWidth", source.widthPx)
	put("canvasHeight", source.heightPx)
	putJsonArray("groups") {
		source.groups.forEach { group ->
			add(buildJsonObject {
				put("path", group.path)
				put("name", group.name)
				put("visible", group.visible)
				put("opacity", group.opacity)
				put("clipped", group.clipped)
				put("blend", group.blend.name)
				put("passThrough", group.passThrough)
			})
		}
	}
	fun canReferenceAsset(layer: SourceLayer): AssetBackedSourceLayer? {
		if (assets == null) return null
		val backed = layer as? AssetBackedSourceLayer ?: return null
		val live = assets.asset(backed.assetId) ?: return null
		return if (live.pixels.width == backed.pixels.width && live.pixels.height == backed.pixels.height &&
			live.pixels.samePixelsAs(backed.pixels)) backed else null
	}
	val unbacked = source.layers.filter { canReferenceAsset(it) == null }
	if (unbacked.size >= 4) {
		val distinct = LinkedHashMap<String, LayerRaster>()
		unbacked.forEach { layer ->
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			distinct.putIfAbsent(hash, layer.raster)
		}
		if (distinct.size >= 2) {
			distinct.values.toList().parallelStream().forEach { r ->
				store.persistRaster(project, r.rgba, r.width, r.height)
			}
		}
	}
	putJsonArray("layers") {
		source.layers.forEach { layer ->
			val workspaceLayer = layer as? WorkspaceSourceMetadata
			val backed = canReferenceAsset(layer)
			add(buildJsonObject {
				put("id", layer.id.raw)
				put("name", layer.name)
				put("groupPath", layer.groupPath)
				put("kind", layer.kind.name)
				put("visible", layer.visible)
				put("order", layer.order)
				put("left", layer.bounds.left)
				put("top", layer.bounds.top)
				put("width", layer.bounds.width)
				put("height", layer.bounds.height)
				put("opacity", layer.opacity)
				put("clipped", layer.clipped)
				put("blend", layer.blend.name)
				put("channelRed", layer.channelMask.red)
				put("channelGreen", layer.channelMask.green)
				put("channelBlue", layer.channelMask.blue)
				put("channelAlpha", layer.channelMask.alpha)
				if (backed != null) {
					put("assetId", backed.assetId.raw)
				} else {
					val blobHash = store.persistRaster(project, layer.raster.rgba, layer.raster.width, layer.raster.height)
					put("rasterWidth", layer.raster.width)
					put("rasterHeight", layer.raster.height)
					put("rgbaBlob", blobHash)
				}
				if (!layer.idIsStable) put("idIsStable", false)
				put("derived", workspaceLayer?.derived == true)
				workspaceLayer?.sourceAssetId?.let { put("sourceAssetId", it) }
				workspaceLayer?.sourceSpatialReferenceId?.let { put("sourceSpatialReferenceId", it) }
				layer.storedCanvasRect?.let { rect ->
					putJsonArray("rect") { add(JsonPrimitive(rect.left)); add(JsonPrimitive(rect.top)); add(JsonPrimitive(rect.width)); add(JsonPrimitive(rect.height)) }
				}
				layer.transform.takeUnless { it.isIdentity }?.let { transform ->
					putJsonArray("transform") { transform.toList().forEach { add(JsonPrimitive(it)) } }
				}
			})
		}
	}
}

private fun decodeTransform(element: JsonElement): LayerTransform? {
	val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: WorkspaceStore.invalid("transform") }
	return try {
		LayerTransform.of(values).takeUnless { it.isIdentity }
	} catch (_: IllegalArgumentException) {
		WorkspaceStore.invalid("transform")
	}
}

private fun decodeSource(
	store: WorkspaceStore,
	value: JsonObject,
	project: Path,
	rasterCache: MutableMap<String, ByteArray>,
	assets: AssetPool = AssetPool.Empty,
	referenceLayerIds: Set<String> = emptySet(),
): SourceArt {
	val groups: List<SourceGroup> = value.optionalArray("groups").map { element ->
		val group = element.jsonObject
		WorkspaceSourceGroup(
			path = group.requiredString("path"),
			name = group.requiredString("name"),
			visible = group.requiredBoolean("visible"),
			opacity = group.requiredFloat("opacity"),
			clipped = group.requiredBoolean("clipped"),
			blend = WorkspaceStore.enumValue(group.requiredString("blend")),
			passThrough = group.requiredBoolean("passThrough"),
		)
	}
	val rawLayers = value.optionalArray("layers").map { it.jsonObject }
	val allAssetBacked = rawLayers.all { layer ->
		val aid = layer.optionalString("assetId")
		aid != null && assets.asset(aid) != null
	}
	if (allAssetBacked) {
		val spatial = LinkedHashMap<String, Pair<String?, String?>>()
		val records = rawLayers.map { layer ->
			val id = LayerId(layer.requiredString("id"))
			val assetId = AssetId(layer.requiredString("assetId"))
			val srcAsset = layer.optionalString("sourceAssetId")
			val srcSpatial = layer.optionalString("sourceSpatialReferenceId")
			if (srcAsset != null || srcSpatial != null) spatial[id.raw] = srcAsset to srcSpatial
			SceneLayerRecord(
				id = id,
				assetId = assetId,
				name = layer.requiredString("name"),
				groupPath = layer.requiredString("groupPath"),
				kind = WorkspaceStore.enumValue(layer.requiredString("kind")),
				visible = layer.requiredBoolean("visible"),
				order = layer.requiredInt("order"),
				bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
				opacity = layer.requiredFloat("opacity"),
				clipped = layer.requiredBoolean("clipped"),
				blend = WorkspaceStore.enumValue(layer.requiredString("blend")),
				channelMask = ChannelMask(
					red = layer.requiredBoolean("channelRed"),
					green = layer.requiredBoolean("channelGreen"),
					blue = layer.requiredBoolean("channelBlue"),
					alpha = layer.requiredBoolean("channelAlpha"),
				),
				rect = layer["rect"]?.let { element ->
					val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: WorkspaceStore.invalid("rect") }
					if (values.size != 4) WorkspaceStore.invalid("rect")
					LayerCanvasRect(values[0], values[1], values[2], values[3])
				},
				layerTransform = layer["transform"]?.let(::decodeTransform),
				idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
				derived = layer.requiredBoolean("derived"),
				role = if (id.raw in referenceLayerIds) SceneLayerRole.REFERENCE_IN_STACK
					else SceneLayerRole.MODEL,
			)
		}
		return AssetBackedSourceArt(
			widthPx = value.requiredInt("canvasWidth"),
			heightPx = value.requiredInt("canvasHeight"),
			assets = assets,
			records = records,
			groups = groups,
			spatialMetadataByLayerId = spatial,
		)
	}
	val layers: List<SourceLayer> = rawLayers.map { layer ->
		val assetId = layer.optionalString("assetId")?.let(::AssetId)
		val asset = assetId?.let(assets::asset)
		val rect = layer["rect"]?.let { element ->
			val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: WorkspaceStore.invalid("rect") }
			if (values.size != 4) WorkspaceStore.invalid("rect")
			LayerCanvasRect(values[0], values[1], values[2], values[3])
		}
		val xf = layer["transform"]?.let(::decodeTransform)
		if (asset != null) {
			val id = LayerId(layer.requiredString("id"))
			AssetBackedSourceLayer(
				record = SceneLayerRecord(
					id = id,
					assetId = asset.id,
					name = layer.requiredString("name"),
					groupPath = layer.requiredString("groupPath"),
					kind = WorkspaceStore.enumValue(layer.requiredString("kind")),
					visible = layer.requiredBoolean("visible"),
					order = layer.requiredInt("order"),
					bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
					opacity = layer.requiredFloat("opacity"),
					clipped = layer.requiredBoolean("clipped"),
					blend = WorkspaceStore.enumValue(layer.requiredString("blend")),
					channelMask = ChannelMask(
						red = layer.requiredBoolean("channelRed"),
						green = layer.requiredBoolean("channelGreen"),
						blue = layer.requiredBoolean("channelBlue"),
						alpha = layer.requiredBoolean("channelAlpha"),
					),
					rect = rect,
					layerTransform = xf,
					idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
					derived = layer.requiredBoolean("derived"),
					role = if (id.raw in referenceLayerIds) SceneLayerRole.REFERENCE_IN_STACK
						else SceneLayerRole.MODEL,
				),
				pixels = asset.pixels,
				sourceAssetId = layer.optionalString("sourceAssetId"),
				sourceSpatialReferenceId = layer.optionalString("sourceSpatialReferenceId"),
			)
		} else {
			val rasterWidth = layer.requiredInt("rasterWidth")
			val rasterHeight = layer.requiredInt("rasterHeight")
			val blobHash = layer.requiredString("rgbaBlob")
			WorkspaceSourceLayer(
				id = LayerId(layer.requiredString("id")),
				idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
				name = layer.requiredString("name"),
				groupPath = layer.requiredString("groupPath"),
				kind = WorkspaceStore.enumValue(layer.requiredString("kind")),
				visible = layer.requiredBoolean("visible"),
				order = layer.requiredInt("order"),
				bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
				opacity = layer.requiredFloat("opacity"),
				clipped = layer.requiredBoolean("clipped"),
				blend = WorkspaceStore.enumValue(layer.requiredString("blend")),
				channelMask = ChannelMask(
					red = layer.requiredBoolean("channelRed"),
					green = layer.requiredBoolean("channelGreen"),
					blue = layer.requiredBoolean("channelBlue"),
					alpha = layer.requiredBoolean("channelAlpha"),
				),
				raster = LayerRaster(
					rasterWidth,
					rasterHeight,
					rasterCache.getOrPut(blobHash) { store.loadRaster(project, blobHash, rasterWidth, rasterHeight) },
				),
				sourceAssetId = layer.optionalString("sourceAssetId"),
				sourceSpatialReferenceId = layer.optionalString("sourceSpatialReferenceId"),
				derived = layer.requiredBoolean("derived"),
				rect = rect,
				layerTransform = xf,
			)
		}
	}
	return WorkspaceSourceArt(value.requiredInt("canvasWidth"), value.requiredInt("canvasHeight"), layers, groups)
}

internal fun encodeNode(node: WorkspaceHistoryNode): JsonObject = buildJsonObject {
	put("version", WorkspaceStore.STORE_VERSION)
	put("id", node.id)
	node.parentId?.let { put("parentId", it) }
	put("revisionId", node.revisionId)
	put("snapshotHash", node.snapshotHash)
	put("summary", node.summary)
	put("actor", node.actor)
	node.taskId?.let { put("taskId", it) }
	put("createdAt", node.createdAt.toString())
}

internal fun encodeTask(task: WorkspaceTaskSnapshot): JsonObject = buildJsonObject {
	put("id", task.id)
	put("objective", task.objective)
	putJsonArray("plan") { task.plan.forEach { add(JsonPrimitive(it)) } }
	put("status", task.status.name)
	task.currentStep?.let { put("currentStep", it) }
	put("progress", task.progress)
	put("inputRevisionId", task.inputRevisionId)
	put("inputHistoryHeadNodeId", task.inputHistoryHeadNodeId)
	put("createdAt", task.createdAt)
	put("updatedAt", task.updatedAt)
	putJsonArray("artifactIds") { task.artifactIds.forEach { add(JsonPrimitive(it)) } }
	putJsonArray("events") {
		task.events.forEach { event ->
			add(buildJsonObject {
				put("sequence", event.sequence)
				put("createdAt", event.createdAt)
				put("status", event.status.name)
				put("message", event.message)
				putJsonArray("artifactIds") { event.artifactIds.forEach { add(JsonPrimitive(it)) } }
			})
		}
	}
}

internal fun decodeTask(element: JsonElement): WorkspaceTaskSnapshot {
	val task = element.jsonObject
	return WorkspaceTaskSnapshot(
		id = task.requiredString("id"),
		objective = task.requiredString("objective"),
		plan = task.optionalArray("plan").map { it.jsonPrimitive.content },
		status = WorkspaceStore.enumValue(task.requiredString("status")),
		currentStep = task["currentStep"]?.jsonPrimitive?.intOrNull,
		progress = task.requiredFloat("progress"),
		inputRevisionId = task.requiredString("inputRevisionId"),
		inputHistoryHeadNodeId = task.requiredString("inputHistoryHeadNodeId"),
		createdAt = task.requiredString("createdAt"),
		updatedAt = task.requiredString("updatedAt"),
		artifactIds = task.optionalArray("artifactIds").map { it.jsonPrimitive.content },
		events = task.optionalArray("events").map { eventElement ->
			val event = eventElement.jsonObject
			WorkspaceTaskEventSnapshot(
				sequence = event.requiredLong("sequence"),
				createdAt = event.requiredString("createdAt"),
				status = WorkspaceStore.enumValue(event.requiredString("status")),
				message = event.requiredString("message"),
				artifactIds = event.optionalArray("artifactIds").map { it.jsonPrimitive.content },
			)
		},
	)
}

/** [edit] as stored; a bake already written keeps its JSON object, so sharing it finds the file it made. */
private fun encodeSimulation(edit: RigSimEdit): JsonObject {
	val bake = edit.bake ?: return edit.toJson()
	// The bake is the edit's last field.
	return JsonObject(edit.copy(bake = null).toJson() + ("bake" to storedBakeJson(bake)))
}

/** [value] as an edit; revisions loaded together hold one bake object per bake ([bakes], by JSON object). */
private fun decodeSimulation(value: JsonObject, bakes: MutableMap<JsonObject, SimBakeResult>): RigSimEdit {
	val bake = value["bake"] as? JsonObject ?: return RigSimEdit.fromJson(value)
	val edit = RigSimEdit.fromJson(JsonObject(value - "bake"))
	// Saving the bake again writes the JSON it was read from.
	val result = bakes.getOrPut(bake) { SimBakeResult.fromJson(bake).also { bakeJson.put(it, SoftReference(bake)) } }
	return edit.copy(bake = result)
}

data class WorkspaceSourceGroup(
	override val path: String,
	override val name: String,
	override val visible: Boolean,
	override val opacity: Float,
	override val clipped: Boolean,
	override val blend: LayerBlend,
	override val passThrough: Boolean,
) : SourceGroup

internal fun JsonObject.requiredString(name: String): String = this[name]?.jsonPrimitive?.contentOrNull ?: WorkspaceStore.invalid(name)
internal fun JsonObject.optionalString(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull
internal fun JsonObject.requiredInt(name: String): Int = this[name]?.jsonPrimitive?.intOrNull ?: WorkspaceStore.invalid(name)
internal fun JsonObject.requiredLong(name: String): Long = this[name]?.jsonPrimitive?.longOrNull ?: WorkspaceStore.invalid(name)
internal fun JsonObject.requiredFloat(name: String): Float = this[name]?.jsonPrimitive?.floatOrNull ?: WorkspaceStore.invalid(name)
internal fun JsonObject.requiredBoolean(name: String): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: WorkspaceStore.invalid(name)
internal fun JsonObject.requiredObject(name: String): JsonObject = this[name]?.jsonObject ?: WorkspaceStore.invalid(name)
internal fun JsonObject.optionalObject(name: String): JsonObject = this[name]?.jsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.optionalArray(name: String): JsonArray = this[name]?.jsonArray ?: JsonArray(emptyList())
