/** Deterministic JSON encoder and decoder for persisting SceneState graphs. */
package io.github.psd2live.document.scene

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.asset.SceneLayerRole
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Deterministic JSON codec for [SceneState], ready for v3 Merkle persistence under `WorkspaceDocument.scene`.
 *
 * Encodes all scene-graph entities (parts, deformers, atlas-decoupled ArtMeshes with `assetId + assetUvs`,
 * rootChildren, parameters, keyforms, glues, deformPaths, vertexGroups, canvas layers, reference overlays,
 * hitAreas, and optional motions/physics via caller-supplied codecs) with zero pixel duplication.
 */
object SceneStateCodec {
	const val SCENE = "scene"
	const val FORMAT_VERSION = 1

	fun encode(
		scene: SceneState,
		encodeMotion: ((MotionClip) -> JsonElement)? = null,
		encodePhysics: ((RigPhysicsEdit) -> JsonElement)? = null,
	): JsonObject = buildJsonObject {
		put("version", FORMAT_VERSION)
		put("canvasWidth", scene.canvasWidth)
		put("canvasHeight", scene.canvasHeight)
		scene.worldOriginX?.let { put("worldOriginX", it) }
		scene.worldOriginY?.let { put("worldOriginY", it) }
		scene.pixelsPerUnit?.let { put("pixelsPerUnit", it) }
		scene.rootPartId?.let { put("rootPartId", it) }
		if (scene.authoredParameterRoles.isNotEmpty()) putJsonArray("authoredParameterRoles") {
			for (role in scene.authoredParameterRoles) addJsonObject {
				put("role", role.role)
				putJsonArray("parameters") { role.parameters.forEach { add(JsonPrimitive(it)) } }
			}
		}
		if (scene.authoredRestPose.isNotEmpty()) putJsonObject("authoredRestPose") {
			scene.authoredRestPose.toSortedMap().forEach { (k, v) -> put(k, v) }
		}
		if (scene.authoredVirtualBones.isNotEmpty()) putJsonArray("authoredVirtualBones") {
			scene.authoredVirtualBones.forEach { add(JsonPrimitive(it)) }
		}
		if (scene.parts.isNotEmpty()) putJsonArray("parts") {
			for (part in scene.parts) addJsonObject {
				put("id", part.id)
				put("name", part.name)
				part.parentPartId?.let { put("parentPartId", it) }
				if (part.children.isNotEmpty()) putJsonArray("children") {
					part.children.forEach { add(encodeChildRef(it)) }
				}
				if (!part.visible) put("visible", false)
				if (part.locked) put("locked", true)
			}
		}
		if (scene.deformers.isNotEmpty()) putJsonArray("deformers") {
			for (def in scene.deformers) addJsonObject {
				put("id", def.id)
				put("name", def.name)
				def.parentDeformerId?.let { put("parentDeformerId", it) }
				def.partId?.let { put("partId", it) }
				if (def.opacity != 1f) put("opacity", def.opacity)
				if (!def.visible) put("visible", false)
				if (def.locked) put("locked", true)
				when (def) {
					is WarpDeformerNode -> {
						put("type", "warp")
						put("rows", def.rows)
						put("columns", def.columns)
						if (def.isQuadTransform) put("isQuadTransform", true)
						putJsonArray("controlPoints") { def.controlPoints.forEach { add(JsonPrimitive(it)) } }
						if (def.bezierRows != 2) put("bezierRows", def.bezierRows)
						if (def.bezierColumns != 2) put("bezierColumns", def.bezierColumns)
						if (def.bezierControlsByKey.isNotEmpty()) putJsonObject("bezierControls") {
							def.bezierControlsByKey.toSortedMap().forEach { (k, c) ->
								put(k, encodeBezierControls(c))
							}
						}
					}

					is RotationDeformerNode -> {
						put("type", "rotation")
						put("originX", def.originX)
						put("originY", def.originY)
						if (def.angle != 0f) put("angle", def.angle)
						if (def.scale != 1f) put("scale", def.scale)
						if (def.baseAngle != 0f) put("baseAngle", def.baseAngle)
						if (def.flipX) put("flipX", true)
						if (def.flipY) put("flipY", true)
					}
				}
			}
		}
		if (scene.meshes.isNotEmpty()) putJsonArray("meshes") {
			for (mesh in scene.meshes) addJsonObject {
				put("id", mesh.id)
				put("name", mesh.name)
				put("assetId", mesh.assetId.raw)
				mesh.layerId?.let { put("layerId", it) }
				putJsonArray("restPositions") { mesh.restPositions.forEach { add(JsonPrimitive(it)) } }
				putJsonArray("assetUvs") { mesh.assetUvs.forEach { add(JsonPrimitive(it)) } }
				putJsonArray("indices") { mesh.indices.forEach { add(JsonPrimitive(it)) } }
				mesh.parentDeformerId?.let { put("parentDeformerId", it) }
				mesh.partId?.let { put("partId", it) }
				if (mesh.drawOrder != 500f) put("drawOrder", mesh.drawOrder)
				if (mesh.opacity != 1f) put("opacity", mesh.opacity)
				if (mesh.maskedBy.isNotEmpty()) putJsonArray("maskedBy") { mesh.maskedBy.forEach { add(JsonPrimitive(it)) } }
				if (mesh.invertMask) put("invertMask", true)
				if (mesh.blendMode != "NORMAL") put("blendMode", mesh.blendMode)
				if (!mesh.visible) put("visible", false)
				if (mesh.locked) put("locked", true)
				if (mesh.userData.isNotEmpty()) put("userData", mesh.userData)
				if (mesh.meshingExplicit) {
					put("meshingExplicit", true)
					if (mesh.meshingUserEdges.isNotEmpty()) putJsonArray("meshingUserEdges") { mesh.meshingUserEdges.forEach { add(JsonPrimitive(it)) } }
					if (mesh.meshingSupportEdges.isNotEmpty()) putJsonArray("meshingSupportEdges") { mesh.meshingSupportEdges.forEach { add(JsonPrimitive(it)) } }
				}
			}
		}
		if (scene.rootChildren.isNotEmpty()) putJsonArray("rootChildren") {
			scene.rootChildren.forEach { add(encodeChildRef(it)) }
		}
		if (scene.parameters.isNotEmpty()) putJsonArray("parameters") {
			for (p in scene.parameters) addJsonObject {
				put("id", p.id)
				put("name", p.name)
				put("min", p.min)
				put("max", p.max)
				put("default", p.default)
				if (p.repeat) put("repeat", true)
				if (p.kind != "NORMAL") put("kind", p.kind)
			}
		}
		if (scene.keyforms.isNotEmpty()) putJsonArray("keyforms") {
			for (kf in scene.keyforms) addJsonObject {
				put("targetKind", kf.targetKind.name)
				put("targetId", kf.targetId)
				putJsonObject("coordinate") {
					kf.coordinate.forEach { (k, v) -> put(k, v) }
				}
				kf.vertexDeltas?.let { arr -> putJsonArray("vertexDeltas") { arr.forEach { add(JsonPrimitive(it)) } } }
				kf.controlPoints?.let { arr -> putJsonArray("controlPoints") { arr.forEach { add(JsonPrimitive(it)) } } }
				kf.originX?.let { put("originX", it) }
				kf.originY?.let { put("originY", it) }
				kf.angle?.let { put("angle", it) }
				kf.scale?.let { put("scale", it) }
				kf.opacity?.let { put("opacity", it) }
				kf.drawOrder?.let { put("drawOrder", it) }
				kf.multiplyColor?.let { arr -> putJsonArray("multiplyColor") { arr.forEach { add(JsonPrimitive(it)) } } }
				kf.screenColor?.let { arr -> putJsonArray("screenColor") { arr.forEach { add(JsonPrimitive(it)) } } }
				kf.glueIntensity?.let { put("glueIntensity", it) }
				kf.flipX?.let { put("flipX", it) }
				kf.flipY?.let { put("flipY", it) }
			}
		}
		if (scene.glues.isNotEmpty()) putJsonArray("glues") {
			for (glue in scene.glues) addJsonObject {
				put("id", glue.id)
				put("meshA", glue.meshA)
				put("meshB", glue.meshB)
				if (glue.intensity != 1f) put("intensity", glue.intensity)
				putJsonArray("pairs") {
					for (pair in glue.pairs) addJsonObject {
						put("a", pair.indexA)
						put("b", pair.indexB)
						put("wa", pair.weightA)
						put("wb", pair.weightB)
					}
				}
			}
		}
		if (scene.deformPaths.isNotEmpty()) putJsonArray("deformPaths") {
			for (path in scene.deformPaths) addJsonObject {
				put("id", path.id)
				put("meshId", path.meshId)
				if (path.width != 50f) put("width", path.width)
				if (path.hardness != 50f) put("hardness", path.hardness)
				if (path.closed) put("closed", true)
				if (path.editLevel != 2) put("editLevel", path.editLevel)
				putJsonArray("points") {
					for (pt in path.points) addJsonObject {
						put("a", pt.a); put("b", pt.b); put("c", pt.c)
						put("wa", pt.wa); put("wb", pt.wb); put("wc", pt.wc)
						if (pt.corner) put("corner", true)
					}
				}
			}
		}
		if (scene.vertexGroups.isNotEmpty()) putJsonArray("vertexGroups") {
			for (vg in scene.vertexGroups) addJsonObject {
				put("name", vg.name)
				put("meshId", vg.meshId)
				put("kind", vg.kind)
				putJsonArray("weights") { vg.weights.forEach { add(JsonPrimitive(it)) } }
			}
		}
		if (scene.layers.isNotEmpty()) putJsonArray("layers") {
			for (layer in scene.layers) addJsonObject {
				put("id", layer.id.raw)
				put("assetId", layer.assetId.raw)
				put("name", layer.name)
				if (layer.groupPath.isNotEmpty()) put("groupPath", layer.groupPath)
				if (layer.kind != SourceLayerKind.Raster) put("kind", layer.kind.name)
				if (!layer.visible) put("visible", false)
				put("order", layer.order)
				putJsonArray("bounds") {
					add(JsonPrimitive(layer.bounds.left))
					add(JsonPrimitive(layer.bounds.top))
					add(JsonPrimitive(layer.bounds.width))
					add(JsonPrimitive(layer.bounds.height))
				}
				if (layer.opacity != 1f) put("opacity", layer.opacity)
				if (layer.clipped) put("clipped", true)
				if (layer.blend != LayerBlend.Normal) put("blend", layer.blend.name)
				if (layer.channelMask != ChannelMask.ALL) putJsonArray("channelMask") {
					add(JsonPrimitive(layer.channelMask.red))
					add(JsonPrimitive(layer.channelMask.green))
					add(JsonPrimitive(layer.channelMask.blue))
					add(JsonPrimitive(layer.channelMask.alpha))
				}
				layer.rect?.let { r ->
					putJsonArray("rect") {
						add(JsonPrimitive(r.left)); add(JsonPrimitive(r.top))
						add(JsonPrimitive(r.width)); add(JsonPrimitive(r.height))
					}
				}
				layer.layerTransform?.let { t ->
					putJsonArray("layerTransform") { t.toList().forEach { add(JsonPrimitive(it)) } }
				}
				if (!layer.idIsStable) put("idIsStable", false)
				if (layer.derived) put("derived", true)
				if (layer.role != SceneLayerRole.MODEL) put("role", layer.role.name)
				if (layer.locked) put("locked", true)
			}
		}
		if (scene.references.isNotEmpty()) putJsonArray("references") {
			for (ref in scene.references) addJsonObject {
				put("id", ref.id)
				put("assetId", ref.assetId.raw)
				putJsonArray("rect") {
					add(JsonPrimitive(ref.rect.left)); add(JsonPrimitive(ref.rect.top))
					add(JsonPrimitive(ref.rect.width)); add(JsonPrimitive(ref.rect.height))
				}
				if (ref.opacity != 0.5f) put("opacity", ref.opacity)
				if (!ref.visible) put("visible", false)
				if (ref.rotation != 0f) put("rotation", ref.rotation)
				if (ref.locked) put("locked", true)
				if (ref.under) put("under", true)
				if (ref.pins.isNotEmpty()) putJsonArray("pins") {
					for (pin in ref.pins) addJsonObject {
						pin.toSortedMap().forEach { (k, v) -> put(k, v) }
					}
				}
			}
		}
		if (scene.hitAreas.isNotEmpty()) putJsonArray("hitAreas") {
			scene.hitAreas.forEach { add(RigHitAreaSpec.toJson(it)) }
		}
		if (scene.motions.isNotEmpty() && encodeMotion != null) putJsonArray("motions") {
			scene.motions.forEach { add(encodeMotion(it)) }
		}
		if (scene.physics.isNotEmpty() && encodePhysics != null) putJsonArray("physics") {
			scene.physics.forEach { add(encodePhysics(it)) }
		}
		if (scene.parameterTree.isNotEmpty()) putJsonArray("parameterTree") {
			scene.parameterTree.forEach { add(encodeParamTreeNode(it)) }
		}
		if (scene.parameterLinks.isNotEmpty()) putJsonArray("parameterLinks") {
			for (link in scene.parameterLinks) addJsonObject {
				put("horizontal", link.horizontal)
				put("vertical", link.vertical)
			}
		}
	}

	fun decode(
		value: JsonObject?,
		decodeMotion: ((JsonElement) -> MotionClip)? = null,
		decodePhysics: ((JsonElement) -> RigPhysicsEdit)? = null,
	): SceneState {
		if (value == null) return SceneState.Empty
		val parts = value["parts"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			PartNode(
				id = obj.getValue("id").jsonPrimitive.content,
				name = obj.getValue("name").jsonPrimitive.content,
				parentPartId = obj["parentPartId"]?.jsonPrimitive?.contentOrNull,
				children = obj["children"]?.jsonArray.orEmpty().map { decodeChildRef(it.jsonObject) },
				visible = obj["visible"]?.jsonPrimitive?.boolean ?: true,
				locked = obj["locked"]?.jsonPrimitive?.boolean ?: false,
			)
		}
		val deformers = value["deformers"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			val id = obj.getValue("id").jsonPrimitive.content
			val name = obj.getValue("name").jsonPrimitive.content
			val parentDeformerId = obj["parentDeformerId"]?.jsonPrimitive?.contentOrNull
			val partId = obj["partId"]?.jsonPrimitive?.contentOrNull
			val opacity = obj["opacity"]?.jsonPrimitive?.float ?: 1f
			val visible = obj["visible"]?.jsonPrimitive?.boolean ?: true
			val locked = obj["locked"]?.jsonPrimitive?.boolean ?: false
			when (obj.getValue("type").jsonPrimitive.content) {
				"warp" -> WarpDeformerNode(
					id = id,
					name = name,
					parentDeformerId = parentDeformerId,
					partId = partId,
					rows = obj.getValue("rows").jsonPrimitive.int,
					columns = obj.getValue("columns").jsonPrimitive.int,
					controlPoints = floatArray(obj.getValue("controlPoints").jsonArray),
					opacity = opacity,
					visible = visible,
					locked = locked,
					isQuadTransform = obj["isQuadTransform"]?.jsonPrimitive?.boolean ?: false,
					bezierRows = obj["bezierRows"]?.jsonPrimitive?.int ?: 2,
					bezierColumns = obj["bezierColumns"]?.jsonPrimitive?.int ?: 2,
					bezierControlsByKey = (obj["bezierControls"] as? JsonObject)?.mapValues { (_, v) ->
						decodeBezierControls(v.jsonObject)
					}.orEmpty(),
				)

				"rotation" -> RotationDeformerNode(
					id = id,
					name = name,
					parentDeformerId = parentDeformerId,
					partId = partId,
					originX = obj.getValue("originX").jsonPrimitive.float,
					originY = obj.getValue("originY").jsonPrimitive.float,
					angle = obj["angle"]?.jsonPrimitive?.float ?: 0f,
					scale = obj["scale"]?.jsonPrimitive?.float ?: 1f,
					opacity = opacity,
					visible = visible,
					locked = locked,
					baseAngle = obj["baseAngle"]?.jsonPrimitive?.float ?: 0f,
					flipX = obj["flipX"]?.jsonPrimitive?.boolean ?: false,
					flipY = obj["flipY"]?.jsonPrimitive?.boolean ?: false,
				)

				else -> throw IllegalArgumentException("Unknown deformer type: ${obj["type"]}")
			}
		}
		val meshes = value["meshes"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			ArtMeshNode(
				id = obj.getValue("id").jsonPrimitive.content,
				name = obj.getValue("name").jsonPrimitive.content,
				assetId = AssetId(obj.getValue("assetId").jsonPrimitive.content),
				layerId = obj["layerId"]?.jsonPrimitive?.contentOrNull,
				restPositions = floatArray(obj.getValue("restPositions").jsonArray),
				assetUvs = floatArray(obj.getValue("assetUvs").jsonArray),
				indices = intArray(obj.getValue("indices").jsonArray),
				parentDeformerId = obj["parentDeformerId"]?.jsonPrimitive?.contentOrNull,
				partId = obj["partId"]?.jsonPrimitive?.contentOrNull,
				drawOrder = obj["drawOrder"]?.jsonPrimitive?.float ?: 500f,
				opacity = obj["opacity"]?.jsonPrimitive?.float ?: 1f,
				maskedBy = obj["maskedBy"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
				invertMask = obj["invertMask"]?.jsonPrimitive?.boolean ?: false,
				blendMode = obj["blendMode"]?.jsonPrimitive?.content ?: "NORMAL",
				visible = obj["visible"]?.jsonPrimitive?.boolean ?: true,
				locked = obj["locked"]?.jsonPrimitive?.boolean ?: false,
				userData = obj["userData"]?.jsonPrimitive?.content.orEmpty(),
				meshingExplicit = obj["meshingExplicit"]?.jsonPrimitive?.boolean ?: false,
				meshingUserEdges = obj["meshingUserEdges"]?.jsonArray?.let(::intArray)?.let { if (it.size % 2 == 0) it else it.copyOf(it.size - 1) } ?: IntArray(0),
				meshingSupportEdges = obj["meshingSupportEdges"]?.jsonArray?.let(::intArray)?.let { if (it.size % 2 == 0) it else it.copyOf(it.size - 1) } ?: IntArray(0),
			)
		}
		val rootChildren = value["rootChildren"]?.jsonArray.orEmpty().map { decodeChildRef(it.jsonObject) }
		val parameters = value["parameters"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneParameterNode(
				id = obj.getValue("id").jsonPrimitive.content,
				name = obj.getValue("name").jsonPrimitive.content,
				min = obj.getValue("min").jsonPrimitive.float,
				max = obj.getValue("max").jsonPrimitive.float,
				default = obj.getValue("default").jsonPrimitive.float,
				repeat = obj["repeat"]?.jsonPrimitive?.boolean ?: false,
				kind = obj["kind"]?.jsonPrimitive?.content ?: "NORMAL",
			)
		}
		val keyforms = value["keyforms"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneKeyformEntry(
				targetKind = SceneKeyformTargetKind.valueOf(obj.getValue("targetKind").jsonPrimitive.content),
				targetId = obj.getValue("targetId").jsonPrimitive.content,
				coordinate = obj.getValue("coordinate").jsonObject.mapValues { it.value.jsonPrimitive.float },
				vertexDeltas = obj["vertexDeltas"]?.jsonArray?.let(::floatArray),
				controlPoints = obj["controlPoints"]?.jsonArray?.let(::floatArray),
				originX = obj["originX"]?.jsonPrimitive?.float,
				originY = obj["originY"]?.jsonPrimitive?.float,
				angle = obj["angle"]?.jsonPrimitive?.float,
				scale = obj["scale"]?.jsonPrimitive?.float,
				opacity = obj["opacity"]?.jsonPrimitive?.float,
				drawOrder = obj["drawOrder"]?.jsonPrimitive?.float,
				multiplyColor = obj["multiplyColor"]?.jsonArray?.let(::floatArray),
				screenColor = obj["screenColor"]?.jsonArray?.let(::floatArray),
				glueIntensity = obj["glueIntensity"]?.jsonPrimitive?.float,
				flipX = obj["flipX"]?.jsonPrimitive?.boolean,
				flipY = obj["flipY"]?.jsonPrimitive?.boolean,
			)
		}
		val glues = value["glues"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneGlueNode(
				id = obj.getValue("id").jsonPrimitive.content,
				meshA = obj.getValue("meshA").jsonPrimitive.content,
				meshB = obj.getValue("meshB").jsonPrimitive.content,
				pairs = obj["pairs"]?.jsonArray.orEmpty().map { pel ->
					val p = pel.jsonObject
					SceneGluePair(
						indexA = p.getValue("a").jsonPrimitive.int,
						indexB = p.getValue("b").jsonPrimitive.int,
						weightA = p.getValue("wa").jsonPrimitive.float,
						weightB = p.getValue("wb").jsonPrimitive.float,
					)
				},
				intensity = obj["intensity"]?.jsonPrimitive?.float ?: 1f,
			)
		}
		val deformPaths = value["deformPaths"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneDeformPathNode(
				id = obj.getValue("id").jsonPrimitive.content,
				meshId = obj.getValue("meshId").jsonPrimitive.content,
				points = obj["points"]?.jsonArray.orEmpty().map { pel ->
					val p = pel.jsonObject
					SceneDeformPathPoint(
						a = p.getValue("a").jsonPrimitive.int,
						b = p.getValue("b").jsonPrimitive.int,
						c = p.getValue("c").jsonPrimitive.int,
						wa = p.getValue("wa").jsonPrimitive.float,
						wb = p.getValue("wb").jsonPrimitive.float,
						wc = p.getValue("wc").jsonPrimitive.float,
						corner = p["corner"]?.jsonPrimitive?.boolean ?: false,
					)
				},
				width = obj["width"]?.jsonPrimitive?.float ?: 50f,
				hardness = obj["hardness"]?.jsonPrimitive?.float ?: 50f,
				closed = obj["closed"]?.jsonPrimitive?.boolean ?: false,
				editLevel = obj["editLevel"]?.jsonPrimitive?.int ?: 2,
			)
		}
		val vertexGroups = value["vertexGroups"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneVertexGroupNode(
				name = obj.getValue("name").jsonPrimitive.content,
				meshId = obj.getValue("meshId").jsonPrimitive.content,
				kind = obj.getValue("kind").jsonPrimitive.content,
				weights = floatArray(obj.getValue("weights").jsonArray),
			)
		}
		val layers = value["layers"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			val b = obj.getValue("bounds").jsonArray.map { it.jsonPrimitive.int }
			val cm = obj["channelMask"]?.jsonArray?.map { it.jsonPrimitive.boolean }
			SceneLayerRecord(
				id = LayerId(obj.getValue("id").jsonPrimitive.content),
				assetId = AssetId(obj.getValue("assetId").jsonPrimitive.content),
				name = obj.getValue("name").jsonPrimitive.content,
				groupPath = obj["groupPath"]?.jsonPrimitive?.content.orEmpty(),
				kind = obj["kind"]?.jsonPrimitive?.content?.let { SourceLayerKind.valueOf(it) } ?: SourceLayerKind.Raster,
				visible = obj["visible"]?.jsonPrimitive?.boolean ?: true,
				order = obj["order"]?.jsonPrimitive?.int ?: 0,
				bounds = LayerBounds(b[0], b[1], b[2], b[3]),
				opacity = obj["opacity"]?.jsonPrimitive?.float ?: 1f,
				clipped = obj["clipped"]?.jsonPrimitive?.boolean ?: false,
				blend = obj["blend"]?.jsonPrimitive?.content?.let { LayerBlend.valueOf(it) } ?: LayerBlend.Normal,
				channelMask = if (cm != null && cm.size == 4) ChannelMask(cm[0], cm[1], cm[2], cm[3]) else ChannelMask.ALL,
				rect = obj["rect"]?.jsonArray?.map { it.jsonPrimitive.float }?.let { LayerCanvasRect(it[0], it[1], it[2], it[3]) },
				layerTransform = obj["layerTransform"]?.jsonArray?.map { it.jsonPrimitive.float }?.let(LayerTransform::of),
				idIsStable = obj["idIsStable"]?.jsonPrimitive?.boolean ?: true,
				derived = obj["derived"]?.jsonPrimitive?.boolean ?: false,
				role = obj["role"]?.jsonPrimitive?.content?.let { SceneLayerRole.valueOf(it) } ?: SceneLayerRole.MODEL,
				locked = obj["locked"]?.jsonPrimitive?.boolean ?: false,
			)
		}
		val references = value["references"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			val r = obj.getValue("rect").jsonArray.map { it.jsonPrimitive.float }
			SceneReferenceNode(
				id = obj.getValue("id").jsonPrimitive.content,
				assetId = AssetId(obj.getValue("assetId").jsonPrimitive.content),
				rect = LayerCanvasRect(r[0], r[1], r[2], r[3]),
				opacity = obj["opacity"]?.jsonPrimitive?.float ?: 0.5f,
				visible = obj["visible"]?.jsonPrimitive?.boolean ?: true,
				rotation = obj["rotation"]?.jsonPrimitive?.float ?: 0f,
				locked = obj["locked"]?.jsonPrimitive?.boolean ?: false,
				under = obj["under"]?.jsonPrimitive?.boolean ?: false,
				pins = obj["pins"]?.jsonArray.orEmpty().map { pinEl ->
					pinEl.jsonObject.mapValues { it.value.jsonPrimitive.float }
				},
			)
		}
		val hitAreas = value["hitAreas"]?.jsonArray.orEmpty().map { RigHitAreaSpec.fromJson(it.jsonObject) }
		val motions = if (decodeMotion != null) value["motions"]?.jsonArray.orEmpty().map(decodeMotion) else emptyList()
		val physics = if (decodePhysics != null) value["physics"]?.jsonArray.orEmpty().map(decodePhysics) else emptyList()
		val parameterTree = value["parameterTree"]?.jsonArray.orEmpty().map { decodeParamTreeNode(it.jsonObject) }
		val parameterLinks = value["parameterLinks"]?.jsonArray.orEmpty().map { el ->
			val obj = el.jsonObject
			SceneParameterLink(
				horizontal = obj.getValue("horizontal").jsonPrimitive.content,
				vertical = obj.getValue("vertical").jsonPrimitive.content,
			)
		}
		return SceneState(
			canvasWidth = value["canvasWidth"]?.jsonPrimitive?.int ?: 0,
			canvasHeight = value["canvasHeight"]?.jsonPrimitive?.int ?: 0,
			worldOriginX = value["worldOriginX"]?.jsonPrimitive?.float,
			worldOriginY = value["worldOriginY"]?.jsonPrimitive?.float,
			pixelsPerUnit = value["pixelsPerUnit"]?.jsonPrimitive?.float,
			parts = parts,
			deformers = deformers,
			meshes = meshes,
			rootChildren = rootChildren,
			parameters = parameters,
			keyforms = keyforms,
			glues = glues,
			deformPaths = deformPaths,
			vertexGroups = vertexGroups,
			layers = layers,
			references = references,
			hitAreas = hitAreas,
			motions = motions,
			physics = physics,
			parameterTree = parameterTree,
			parameterLinks = parameterLinks,
			rootPartId = value["rootPartId"]?.jsonPrimitive?.contentOrNull,
			authoredParameterRoles = value["authoredParameterRoles"]?.jsonArray.orEmpty().map { el ->
				val obj = el.jsonObject
				SceneParameterRole(
					role = obj.getValue("role").jsonPrimitive.content,
					parameters = obj["parameters"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
				)
			},
			authoredRestPose = value["authoredRestPose"]?.jsonObject?.mapValues { (_, v) -> v.jsonPrimitive.float }.orEmpty(),
			authoredVirtualBones = value["authoredVirtualBones"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
		)
	}

	private fun encodeParamTreeNode(node: SceneParameterTreeNode): JsonObject = buildJsonObject {
		when (node) {
			is SceneParameterTreeNode.ParamRef -> {
				put("kind", "param")
				put("id", node.id)
			}
			is SceneParameterTreeNode.GroupNode -> {
				put("kind", "group")
				put("id", node.id)
				put("name", node.name)
				if (!node.initiallyOpen) put("initiallyOpen", false)
				if (node.children.isNotEmpty()) putJsonArray("children") {
					node.children.forEach { add(encodeParamTreeNode(it)) }
				}
				node.labelColorKind?.let { put("labelColorKind", it) }
				node.labelColorArgb?.let { put("labelColorArgb", it) }
			}
		}
	}

	private fun decodeParamTreeNode(obj: JsonObject): SceneParameterTreeNode = when (obj.getValue("kind").jsonPrimitive.content) {
		"param" -> SceneParameterTreeNode.ParamRef(obj.getValue("id").jsonPrimitive.content)
		"group" -> SceneParameterTreeNode.GroupNode(
			id = obj.getValue("id").jsonPrimitive.content,
			name = obj.getValue("name").jsonPrimitive.content,
			initiallyOpen = obj["initiallyOpen"]?.jsonPrimitive?.boolean ?: true,
			children = obj["children"]?.jsonArray.orEmpty().map { decodeParamTreeNode(it.jsonObject) },
			labelColorKind = obj["labelColorKind"]?.jsonPrimitive?.contentOrNull,
			labelColorArgb = obj["labelColorArgb"]?.jsonPrimitive?.int,
		)
		else -> throw IllegalArgumentException("Unknown parameterTree node kind: ${obj["kind"]}")
	}

	private fun encodeBezierControls(c: SceneBezierControls): JsonObject = buildJsonObject {
		put("rows", c.rows)
		put("columns", c.columns)
		if (c.basisFingerprint.isNotEmpty()) put("basis", c.basisFingerprint)
		putJsonArray("residual") { c.residual.forEach { add(JsonPrimitive(it)) } }
		putJsonArray("anchors") {
			for (a in c.anchors) addJsonObject {
				put("r", a.row); put("c", a.col); put("x", a.x); put("y", a.y)
			}
		}
		putJsonArray("handles") {
			for (h in c.handles) addJsonObject {
				put("r", h.row); put("c", h.col); put("d", h.dir); put("x", h.x); put("y", h.y)
			}
		}
	}

	private fun decodeBezierControls(obj: JsonObject): SceneBezierControls = SceneBezierControls(
		rows = obj.getValue("rows").jsonPrimitive.int,
		columns = obj.getValue("columns").jsonPrimitive.int,
		anchors = obj["anchors"]?.jsonArray.orEmpty().map { el ->
			val a = el.jsonObject
			SceneBezierAnchor(
				row = a.getValue("r").jsonPrimitive.int,
				col = a.getValue("c").jsonPrimitive.int,
				x = a.getValue("x").jsonPrimitive.float,
				y = a.getValue("y").jsonPrimitive.float,
			)
		},
		handles = obj["handles"]?.jsonArray.orEmpty().map { el ->
			val h = el.jsonObject
			SceneBezierHandle(
				row = h.getValue("r").jsonPrimitive.int,
				col = h.getValue("c").jsonPrimitive.int,
				dir = h.getValue("d").jsonPrimitive.content,
				x = h.getValue("x").jsonPrimitive.float,
				y = h.getValue("y").jsonPrimitive.float,
			)
		},
		residual = floatArray(obj.getValue("residual").jsonArray),
		basisFingerprint = obj["basis"]?.jsonPrimitive?.contentOrNull.orEmpty(),
	)

	private fun encodeChildRef(ref: SceneChildRef): JsonObject = buildJsonObject {
		when (ref) {
			is SceneChildRef.PartRef -> { put("kind", "part"); put("id", ref.id) }
			is SceneChildRef.MeshRef -> { put("kind", "mesh"); put("id", ref.id) }
		}
	}

	private fun decodeChildRef(obj: JsonObject): SceneChildRef {
		val id = obj.getValue("id").jsonPrimitive.content
		return when (obj.getValue("kind").jsonPrimitive.content) {
			"part" -> SceneChildRef.PartRef(id)
			"mesh" -> SceneChildRef.MeshRef(id)
			else -> throw IllegalArgumentException("Unknown scene child ref kind: ${obj["kind"]}")
		}
	}

	private fun floatArray(arr: JsonArray): FloatArray = FloatArray(arr.size) { arr[it].jsonPrimitive.float }
	private fun intArray(arr: JsonArray): IntArray = IntArray(arr.size) { arr[it].jsonPrimitive.int }
}
