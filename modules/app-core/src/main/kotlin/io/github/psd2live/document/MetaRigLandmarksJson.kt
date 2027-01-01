/** Deterministic JSON codec and mesh-ID forwarding for solidified MetaRigLandmarks. */
package io.github.psd2live.document

import io.github.psd2live.format.model.EyeLandmark
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.HeadAlignmentLandmark
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.MeshLandmark
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.MouthLandmark
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Deterministic JSON codec and mesh-ID forwarding for solidified [MetaRigLandmarks].
 */
object MetaRigLandmarksJson {
	const val SCHEMA = "meta-rig-landmarks/1"

	fun toJson(landmarks: MetaRigLandmarks): JsonObject = buildJsonObject {
		put("schema", SCHEMA)
		put("faceCenterX", landmarks.faceCenterX)
		put("faceCenterY", landmarks.faceCenterY)
		landmarks.headBounds?.let { put("headBounds", encodeRect(it)) }
		landmarks.headAlignment?.let { h ->
			put("headAlignment", buildJsonObject {
				put("originX", h.originX)
				put("originY", h.originY)
				put("cosAngle", h.cosAngle)
				put("sinAngle", h.sinAngle)
				put("initialAngleZ", h.initialAngleZ)
			})
		}
		landmarks.torsoBounds?.let { put("torsoBounds", encodeRect(it)) }
		landmarks.legsBounds?.let { put("legsBounds", encodeRect(it)) }
		landmarks.standingY?.let { put("standingY", it) }
		if (landmarks.eyes.isNotEmpty()) {
			put("eyes", buildJsonArray {
				for (eye in landmarks.eyes.sortedBy { it.side }) {
					add(buildJsonObject {
						put("side", eye.side)
						eye.whiteBounds?.let { put("whiteBounds", encodeRect(it)) }
						eye.lashBounds?.let { put("lashBounds", encodeRect(it)) }
						eye.irisBounds?.let { put("irisBounds", encodeRect(it)) }
						put("centroidX", eye.centroidX)
						put("centroidY", eye.centroidY)
						eye.centerline?.let { cl ->
							put("centerline", JsonArray(List(cl.size) { idx -> JsonPrimitive(cl[idx]) }))
						}
					})
				}
			})
		}
		landmarks.mouth?.let { m ->
			put("mouth", buildJsonObject {
				put("apertureBounds", encodeRect(m.apertureBounds))
				put("upperLipY", m.upperLipY)
				put("lowerLipY", m.lowerLipY)
			})
		}
		if (landmarks.meshes.isNotEmpty()) {
			put("meshes", buildJsonArray {
				for (mesh in landmarks.meshes.sortedBy { it.mesh }) {
					add(buildJsonObject {
						put("mesh", mesh.mesh)
						mesh.layer?.let { put("layer", it) }
						put("semanticTag", mesh.semanticTag)
						put("side", mesh.side)
						mesh.role?.let { put("role", it) }
						mesh.group?.let { put("group", it) }
						put("restBounds", encodeRect(mesh.restBounds))
						put("centroidX", mesh.centroidX)
						put("centroidY", mesh.centroidY)
					})
				}
			})
		}
	}

	fun fromJson(obj: JsonObject): MetaRigLandmarks {
		val schema = obj["schema"]?.jsonPrimitive?.contentOrNull
		require(schema == null || schema == SCHEMA) { "Unsupported MetaRigLandmarks schema: $schema" }
		return MetaRigLandmarks(
			faceCenterX = obj.getValue("faceCenterX").jsonPrimitive.float,
			faceCenterY = obj.getValue("faceCenterY").jsonPrimitive.float,
			headBounds = (obj["headBounds"] as? JsonArray)?.let(::decodeRect),
			headAlignment = (obj["headAlignment"] as? JsonObject)?.let { h ->
				HeadAlignmentLandmark(
					originX = h.getValue("originX").jsonPrimitive.float,
					originY = h.getValue("originY").jsonPrimitive.float,
					cosAngle = h.getValue("cosAngle").jsonPrimitive.float,
					sinAngle = h.getValue("sinAngle").jsonPrimitive.float,
					initialAngleZ = h.getValue("initialAngleZ").jsonPrimitive.float,
				)
			},
			torsoBounds = (obj["torsoBounds"] as? JsonArray)?.let(::decodeRect),
			legsBounds = (obj["legsBounds"] as? JsonArray)?.let(::decodeRect),
			standingY = obj["standingY"]?.jsonPrimitive?.floatOrNull,
			eyes = (obj["eyes"] as? JsonArray).orEmpty().map { elem ->
				val e = elem.jsonObject
				EyeLandmark(
					side = e.getValue("side").jsonPrimitive.content,
					whiteBounds = (e["whiteBounds"] as? JsonArray)?.let(::decodeRect),
					lashBounds = (e["lashBounds"] as? JsonArray)?.let(::decodeRect),
					irisBounds = (e["irisBounds"] as? JsonArray)?.let(::decodeRect),
					centroidX = e["centroidX"]?.jsonPrimitive?.floatOrNull ?: 0f,
					centroidY = e["centroidY"]?.jsonPrimitive?.floatOrNull ?: 0f,
					centerline = (e["centerline"] as? JsonArray)?.let { arr ->
						Floats.wrap(FloatArray(arr.size) { idx -> arr[idx].jsonPrimitive.float })
					},
				)
			},
			mouth = (obj["mouth"] as? JsonObject)?.let { m ->
				MouthLandmark(
					apertureBounds = decodeRect(m.getValue("apertureBounds").jsonArray),
					upperLipY = m.getValue("upperLipY").jsonPrimitive.float,
					lowerLipY = m.getValue("lowerLipY").jsonPrimitive.float,
				)
			},
			meshes = (obj["meshes"] as? JsonArray).orEmpty().map { elem ->
				val m = elem.jsonObject
				MeshLandmark(
					mesh = m.getValue("mesh").jsonPrimitive.content,
					layer = m["layer"]?.jsonPrimitive?.contentOrNull,
					semanticTag = m["semanticTag"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN",
					side = m["side"]?.jsonPrimitive?.contentOrNull ?: "NONE",
					role = m["role"]?.jsonPrimitive?.contentOrNull,
					group = m["group"]?.jsonPrimitive?.contentOrNull,
					restBounds = decodeRect(m.getValue("restBounds").jsonArray),
					centroidX = m.getValue("centroidX").jsonPrimitive.float,
					centroidY = m.getValue("centroidY").jsonPrimitive.float,
				)
			},
		)
	}

	fun forwardMeshes(landmarks: MetaRigLandmarks, meshRenames: Map<String, String>): MetaRigLandmarks {
		if (meshRenames.isEmpty() || landmarks.meshes.none { it.mesh in meshRenames }) return landmarks
		val byId = LinkedHashMap<String, MeshLandmark>(landmarks.meshes.size)
		for (entry in landmarks.meshes) {
			val mappedId = meshRenames[entry.mesh] ?: entry.mesh
			byId[mappedId] = if (mappedId == entry.mesh) entry else entry.copy(mesh = mappedId)
		}
		return landmarks.copy(meshes = byId.values.toList())
	}

	private fun encodeRect(r: LandmarkRect): JsonArray = JsonArray(
		listOf(
			JsonPrimitive(r.left),
			JsonPrimitive(r.top),
			JsonPrimitive(r.right),
			JsonPrimitive(r.bottom),
		),
	)

	private fun decodeRect(arr: JsonArray): LandmarkRect {
		require(arr.size == 4) { "Expected 4-element LandmarkRect array, got ${arr.size}" }
		return LandmarkRect(
			left = arr[0].jsonPrimitive.float,
			top = arr[1].jsonPrimitive.float,
			right = arr[2].jsonPrimitive.float,
			bottom = arr[3].jsonPrimitive.float,
		)
	}
}
