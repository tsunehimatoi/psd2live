/**
 * glTF 2.0 binary (.glb) export target baking RigIR meshes, morph targets, skins, and clip animations.
 */
package io.github.psd2live.targets.gltf

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.eval.IrRotationWorld
import io.github.psd2live.format.eval.buildBoneWorld
import io.github.psd2live.format.eval.buildDeformerWorlds
import io.github.psd2live.format.eval.restInfluenceIntensity
import io.github.psd2live.format.eval.rotationXform
import io.github.psd2live.format.model.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * glTF 2.0 binary (`.glb`): every visible mesh becomes a flat, unlit, textured mesh in the rig's rest pose,
 * stacked toward the viewer in draw order. Each parameter key becomes a morph target per mesh it moves,
 * sampled by the host's evaluator with the other parameters at their defaults; a parameter value maps to
 * weights falling linearly between its neighbouring keys (`extras.psd2live.parameters` lists the keys,
 * `extras.targetNames` names each target `id=key`). Clips become weight animations sampled at `clip_fps`
 * with redundant keys dropped. What summing parameters misses is measured and reported.
 *
 * Units are meters at `pixels_per_meter` (default 1000), y up, the canvas' bottom center at the origin.
 * Settings: `pixels_per_meter`, `clip_fps` (default 30), `clips` (default true), `sample_pairs` (default 48).
 */
private class SkinAttributesResult(val jointsAccessor: Int, val weightsAccessor: Int, val usesStaticRoot: Boolean)

public class GltfTarget(private val evaluator: GeometryEvaluator) : ExportTarget {
	override val id: String = "gltf"
	override val family: TargetFamily = TargetFamily.RIG
	override val description: String = "glTF 2.0 binary with morph targets (.glb)"
	override val capabilities: CapabilityProfile = CapabilityProfile(bones = true, skinning = true, parameterGrid = 1, timeline = true)
	override val settings: List<TargetSetting> = listOf(
		TargetSetting.CLIPS, TargetSetting.Number("clip_fps", 30.0, 1.0, 120.0, 1.0, 0),
		TargetSetting.Number("pixels_per_meter", 1000.0, 1.0, 100000.0, 100.0, 0), TargetSetting.SAMPLE_PAIRS,
	)

	/** Layers stack this far apart, in meters, so depth sorting keeps the draw order. */
	private val layerGap = 0.0005f

	private class Target(val parameter: Int, val key: Int, val name: String, val deltas: FloatArray)

	override fun plan(ir: RigIR, options: ExportOptions): LoweredExport {
		require(ir.textures.pages.all { it.png.size > 0 }) { "Texture pages have no pixels" }
		val scale = 1f / (options.setting("pixels_per_meter")?.toFloatOrNull()?.takeIf { it > 0f } ?: 1000f)
		val fps = options.setting("clip_fps")?.toFloatOrNull()?.takeIf { it > 0f } ?: 30f
		val losses = ArrayList(CapabilityScan.scan(ir, capabilities, options,
			defaults = mapOf(Feature.WARP_LATTICE to Handling.BAKED, Feature.BLEND_SHAPES to Handling.BAKED, Feature.GLUE to Handling.BAKED)))
		val allVisibleSlicesByHost = ir.surfaceSlices.filter { it.visible }.groupBy { it.meshId }
		val meshById = ir.meshes.associateBy { it.id }
		val slicesByHost = allVisibleSlicesByHost.mapValues { (meshId, slices) ->
			val host = meshById[meshId] ?: return@mapValues emptyList()
			slices.filter { slicePage(ir, host, it) in ir.textures.pages.indices }
		}.filterValues { it.isNotEmpty() }
		val explicitRenderIds = HashSet<String>().also { collectRenderRootIds(ir.renderRoot, it) }
		val keepHostWithSlices = HashSet<String>()
		val meshes = ir.meshes.filter { mesh ->
			if (mesh.geometry == null) return@filter false
			val allSlices = allVisibleSlicesByHost[mesh.id].orEmpty()
			val hostTextured = mesh.visible && (ir.textures.bindings[mesh.id] ?: mesh.page) in ir.textures.pages.indices
			if (allSlices.isNotEmpty()) {
				val keepHost = hostTextured && explicitRenderIds.isNotEmpty() && mesh.id in explicitRenderIds
				if (keepHost) keepHostWithSlices += mesh.id
				keepHost || slicesByHost[mesh.id].orEmpty().isNotEmpty()
			} else {
				hostTextured
			}
		}
		val glb = evaluator.open(ir).use { session ->
			val bake = ParameterBake(ir, session, linkedPairs = false)
			losses += bake.crossTermLosses(options.int("sample_pairs", 48))
			val clips = if (options.flag("clips", true)) ir.clips else emptyList()
			Writer(ir, meshes, slicesByHost, keepHostWithSlices, bake, session, scale, fps, clips, losses).glb()
		}
		return object : LoweredExport {
			override val losses: List<LossEntry> = losses
			override fun write(sink: OutputSink) = sink.write("${options.baseName}.glb", glb)
		}
	}

	private fun slicePage(ir: RigIR, host: Mesh, slice: SurfaceSlice): Int =
		ir.textures.bindings[slice.id]
			?: slice.page.takeIf { it >= 0 }
			?: ir.textures.bindings[host.id]
			?: host.page

	private fun collectRenderRootIds(node: RenderNode, out: MutableSet<String>) {
		when (node) {
			is RenderMesh -> out += node.id
			is RenderGroup -> node.children.forEach { collectRenderRootIds(it, out) }
		}
	}

	private inner class Writer(
		val ir: RigIR, val meshes: List<Mesh>, val slicesByHost: Map<String, List<SurfaceSlice>>,
		val keepHostWithSlices: Set<String>,
		val bake: ParameterBake, val session: GeometrySession, val scale: Float, val fps: Float, val clips: List<Clip>,
		val losses: MutableList<LossEntry>,
	) {
		private val binary = ByteArrayOutputStream()
		private val bufferViews = ArrayList<J>()
		private val accessors = ArrayList<J>()
		private val axes: List<BakeAxis> = bake.axes + extraGltfAxes(ir, bake.axes)
		private val allSamples: Map<BakeAxis, List<List<PoseGeometry>>> = buildMap {
			putAll(bake.samples)
			for (axis in axes) if (axis !in this) {
				put(axis, axis.xKeys.indices.map { xi -> axis.yKeys.indices.map { yi -> session.evaluate(axis.pose(xi, yi)) } })
			}
		}
		/** Appends [bytes] aligned to 4 as a buffer view; returns its index. */
		private fun view(bytes: ByteArray, target: Int? = null): Int {
			while (binary.size() % 4 != 0) binary.write(0)
			val offset = binary.size()
			binary.write(bytes)
			bufferViews += J.obj(*listOfNotNull("buffer" to J.Num(0), "byteOffset" to J.Num(offset), "byteLength" to J.Num(bytes.size),
				target?.let { "target" to J.Num(it) }).toTypedArray())
			return bufferViews.size - 1
		}

		private fun floats(values: FloatArray, components: Int, type: String, bounds: Boolean, target: Int? = 34962): Int {
			val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
			values.forEach(buffer::putFloat)
			val view = view(buffer.array(), target)
			val count = values.size / components
			val entries = mutableListOf<Pair<String, J>>("bufferView" to J.Num(view), "componentType" to J.Num(5126), "count" to J.Num(count), "type" to J.Str(type))
			if (bounds) {
				val lo = FloatArray(components) { Float.MAX_VALUE }; val hi = FloatArray(components) { -Float.MAX_VALUE }
				for (i in values.indices) { lo[i % components] = min(lo[i % components], values[i]); hi[i % components] = max(hi[i % components], values[i]) }
				entries += "min" to J.floats(lo); entries += "max" to J.floats(hi)
			}
			accessors += J.Obj(entries)
			return accessors.size - 1
		}

		private fun uShorts4(values: ShortArray): Int {
			val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
			values.forEach(buffer::putShort)
			val view = view(buffer.array(), 34962)
			accessors += J.obj("bufferView" to J.Num(view), "componentType" to J.Num(5123), "count" to J.Num(values.size / 4), "type" to J.Str("VEC4"))
			return accessors.size - 1
		}

		private fun indices(values: Ints): Int {
			val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
			for (i in 0 until values.size) buffer.putInt(values[i])
			val view = view(buffer.array(), 34963)
			accessors += J.obj("bufferView" to J.Num(view), "componentType" to J.Num(5125), "count" to J.Num(values.size), "type" to J.Str("SCALAR"))
			return accessors.size - 1
		}

		/** Canvas pixels (y down) to meters (y up), bottom center at the origin, at depth [z]. */
		private fun place(points: FloatArray, z: Float): FloatArray = FloatArray(points.size / 2 * 3) { i ->
			val v = i / 3
			when (i % 3) {
				0 -> (points[v * 2] - ir.canvas.width / 2f) * scale
				1 -> (ir.canvas.height - points[v * 2 + 1]) * scale
				else -> z
			}
		}

		private fun offsetsOf(axis: BakeAxis, xi: Int, meshId: String): FloatArray {
			val restPos = bake.rest.positions[meshId] ?: ir.meshes.first { it.id == meshId }.geometry!!.positions.shared()
			val posed = allSamples.getValue(axis)[xi][0].positions[meshId] ?: restPos
			return FloatArray(restPos.size) { posed[it] - restPos[it] }
		}

		/** The targets of [mesh]: every key, other than the default, of every parameter that moves it. */
		private fun targets(mesh: Mesh): List<Target> = axes.flatMap { axis ->
			axis.xKeys.indices.filter { axis.xKeys[it] != axis.x.default }.mapNotNull { xi ->
				val offsets = offsetsOf(axis, xi, mesh.id)
				if (offsets.all { abs(it) < 1e-3f }) return@mapNotNull null
				val deltas = FloatArray(offsets.size / 2 * 3) { i -> when (i % 3) { 0 -> offsets[i / 3 * 2] * scale; 1 -> -offsets[i / 3 * 2 + 1] * scale; else -> 0f } }
				Target(axes.indexOf(axis), xi, "${axis.x.id}=${axis.xKeys[xi]}", deltas)
			}
		}

		/** Weights of [targets] when the parameters are at [values]: hats over each parameter's keys. */
		private fun weights(targets: List<Target>, values: Map<String, Float>): FloatArray = FloatArray(targets.size) { t ->
			val axis = axes[targets[t].parameter]
			val keys = axis.xKeys
			val v = (values[axis.x.id] ?: axis.x.default).coerceIn(keys.first(), keys.last())
			val k = targets[t].key
			when {
				keys[k] == v -> 1f
				k > 0 && v > keys[k - 1] && v < keys[k] -> (v - keys[k - 1]) / (keys[k] - keys[k - 1])
				k < keys.size - 1 && v > keys[k] && v < keys[k + 1] -> (keys[k + 1] - v) / (keys[k + 1] - keys[k])
				else -> 0f
			}
		}

		private fun orderedBones(): List<Bone> {
			val enabled = ir.bones.filter { it.enabled }
			if (enabled.isEmpty()) return emptyList()
			val byId = enabled.associateBy { it.id }
			return buildList {
				val seen = HashSet<String>()
				fun visit(b: Bone, path: Set<String>) {
					if (b.id in seen || b.id in path) return
					b.parent?.let { byId[it] }?.let { visit(it, path + b.id) }
					if (seen.add(b.id)) add(b)
				}
				enabled.forEach { visit(it, emptySet()) }
			}
		}

		private fun meshDrawOrder(mesh: Mesh): Float {
			val slices = slicesByHost[mesh.id].orEmpty()
			val hostOrder = bake.rest.drawOrder[mesh.id] ?: mesh.drawOrder
			if (slices.isNotEmpty()) {
				val minSlice = slices.minOf { bake.rest.drawOrder[it.id] ?: it.drawOrder }
				return if (mesh.id in keepHostWithSlices) minOf(hostOrder, minSlice) else minSlice
			}
			return hostOrder
		}

		private fun material(name: String, texturePage: Int, multiply: Rgb, opacity: Float): Int {
			materials += J.obj(
				"name" to J.Str(name),
				"pbrMetallicRoughness" to J.obj(
					"baseColorTexture" to J.obj("index" to J.Num(texturePage)),
					"baseColorFactor" to J.vec(multiply.red, multiply.green, multiply.blue, opacity),
					"metallicFactor" to J.Num(0), "roughnessFactor" to J.Num(1)),
				"alphaMode" to J.Str("BLEND"), "doubleSided" to J.Bool(true),
				"extensions" to J.obj("KHR_materials_unlit" to J.obj()))
			return materials.size - 1
		}

		private val materials = ArrayList<J>()

		private fun skinAttributes(mesh: Mesh, jointIndex: Map<String, Int>, staticJointIndex: Int): SkinAttributesResult? {
			val boneInfs = mesh.influences.filter { inf ->
				val src = inf.source
				src is InfluenceSource.Bone && src.boneId in jointIndex
			}
			if (boneInfs.isEmpty()) return null
			val vCount = mesh.geometry!!.positions.size / 2
			val perVertex = Array(vCount) { LinkedHashMap<Int, Float>() }
			for (inf in boneInfs) {
				val jIdx = jointIndex.getValue((inf.source as InfluenceSource.Bone).boneId)
				val scaleW = restInfluenceIntensity(ir, inf)
				if (scaleW <= 1e-5f) continue
				if (inf.vertexIndices.size == 0) {
					val limit = minOf(vCount, inf.weights.size)
					for (v in 0 until limit) {
						val w = inf.weights[v] * scaleW
						if (w > 1e-5f) perVertex[v].merge(jIdx, w, Float::plus)
					}
				} else {
					val limit = minOf(inf.vertexIndices.size, inf.weights.size)
					for (k in 0 until limit) {
						val v = inf.vertexIndices[k]
						if (v !in 0 until vCount) continue
						val w = inf.weights[k] * scaleW
						if (w > 1e-5f) perVertex[v].merge(jIdx, w, Float::plus)
					}
				}
			}
			if (perVertex.all { it.isEmpty() }) return null
			val joints = ShortArray(vCount * 4)
			val weights = FloatArray(vCount * 4)
			var usesStaticRoot = false
			var maxBoneWeights = 0
			for (v in 0 until vCount) {
				val map = perVertex[v]
				val sum = map.values.sum()
				val residual = 1f - sum
				if (residual > 1e-5f) {
					map[staticJointIndex] = residual
					usesStaticRoot = true
				}
				if (map.size > maxBoneWeights) maxBoneWeights = map.size
				val top4 = map.entries.sortedByDescending { it.value }.take(4)
				val norm = top4.sumOf { it.value.toDouble() }.toFloat().coerceAtLeast(1e-6f)
				for (j in top4.indices) {
					val joint = top4[j].key
					require(joint in 0..0xFFFF) {
						"glTF skin joint index $joint on mesh ${mesh.id} exceeds UNSIGNED_SHORT range (0..65535)"
					}
					joints[v * 4 + j] = joint.toShort()
					weights[v * 4 + j] = top4[j].value / norm
				}
			}
			if (maxBoneWeights > 4) {
				losses += LossEntry(
					objectId = mesh.id,
					feature = Feature.SKINNING,
					handling = Handling.APPROXIMATED,
					note = "Mesh ${mesh.id} has up to $maxBoneWeights bone weights per vertex; glTF JOINTS_0/WEIGHTS_0 keeps the top 4",
				)
			}
			return SkinAttributesResult(uShorts4(joints), floats(weights, 4, "VEC4", bounds = false), usesStaticRoot)
		}

		fun glb(): ByteArray {
			val rest = bake.rest
			// Sort every rendered drawable (unsliced meshes + individual slices) back to front so depth-split
			// slices get distinct Z layers and interleave properly with intermediate meshes.
			class DrawableLayer(val id: String, val drawOrder: Float, val rigOrder: Int)
			val drawableLayers = buildList {
				var order = 0
				for (mesh in meshes) {
					val slices = slicesByHost[mesh.id].orEmpty()
					if (slices.isEmpty() || mesh.id in keepHostWithSlices) {
						add(DrawableLayer(mesh.id, rest.drawOrder[mesh.id] ?: mesh.drawOrder, order++))
					}
					for (slice in slices) {
						add(DrawableLayer(slice.id, rest.drawOrder[slice.id] ?: slice.drawOrder, order++))
					}
				}
			}.sortedWith(compareBy({ it.drawOrder }, { it.rigOrder }))
			val layerByDrawable = drawableLayers.withIndex().associate { it.value.id to it.index }

			// Back to front by rest draw order, then rig order.
			val stacked = meshes.withIndex().sortedWith(compareBy({ meshDrawOrder(it.value) }, { it.index })).map { it.value }
			val images = ir.textures.pages.map { page -> J.obj("bufferView" to J.Num(view(page.png.shared())), "mimeType" to J.Str("image/png")) }
			val gltfMeshes = ArrayList<J>(); val nodes = ArrayList<J>()
			val meshTargets = ArrayList<List<Target>>()

			val bones = orderedBones()
			val jointIndex = bones.withIndex().associate { it.value.id to it.index }
			val staticJointIndex = bones.size
			var needsStaticRootJoint = false

			for (mesh in stacked) {
				val g = mesh.geometry!!
				val positions = rest.positions[mesh.id] ?: g.positions.shared()
				val targets = targets(mesh)
				meshTargets += targets
				val defaultUv = floats(g.uvs.shared(), 2, "VEC2", bounds = false)
				val targetAccessors = targets.map { J.obj("POSITION" to J.Num(floats(it.deltas, 3, "VEC3", bounds = true))) }
				val skinAttrs = skinAttributes(mesh, jointIndex, staticJointIndex)
				if (skinAttrs?.usesStaticRoot == true) needsStaticRootJoint = true

				val slices = slicesByHost[mesh.id].orEmpty()
					.sortedBy { layerByDrawable.getValue(it.id) }

				val primitives = buildList {
					if (slices.isEmpty() || mesh.id in keepHostWithSlices) {
						val z = layerByDrawable.getValue(mesh.id) * layerGap
						val position = floats(place(positions, z), 3, "VEC3", bounds = true)
						val opacity = rest.opacity[mesh.id] ?: mesh.opacity
						val matIdx = material(mesh.id, ir.textures.bindings[mesh.id] ?: mesh.page, mesh.multiply, opacity)
						val attrs = buildList<Pair<String, J>> {
							add("POSITION" to J.Num(position))
							add("TEXCOORD_0" to J.Num(defaultUv))
							skinAttrs?.let { add("JOINTS_0" to J.Num(it.jointsAccessor)); add("WEIGHTS_0" to J.Num(it.weightsAccessor)) }
						}
						add(J.obj(*listOfNotNull(
							"attributes" to J.Obj(attrs),
							"indices" to J.Num(indices(g.indices)), "material" to J.Num(matIdx),
							targetAccessors.takeIf { it.isNotEmpty() }?.let { "targets" to J.arr(it) }).toTypedArray()))
					}
					for (slice in slices) {
						val z = layerByDrawable.getValue(slice.id) * layerGap
						val slicePosition = floats(place(positions, z), 3, "VEC3", bounds = true)
						val page = slicePage(ir, mesh, slice)
						val opacity = rest.opacity[slice.id] ?: slice.opacity
						val matIdx = material(slice.id, page, slice.multiply, opacity)
						val uvAcc = slice.uvs?.let { floats(it.shared(), 2, "VEC2", bounds = false) } ?: defaultUv
						val attrs = buildList<Pair<String, J>> {
							add("POSITION" to J.Num(slicePosition))
							add("TEXCOORD_0" to J.Num(uvAcc))
							skinAttrs?.let { add("JOINTS_0" to J.Num(it.jointsAccessor)); add("WEIGHTS_0" to J.Num(it.weightsAccessor)) }
						}
						add(J.obj(*listOfNotNull(
							"attributes" to J.Obj(attrs),
							"indices" to J.Num(indices(slice.indices)), "material" to J.Num(matIdx),
							targetAccessors.takeIf { it.isNotEmpty() }?.let { "targets" to J.arr(it) }).toTypedArray()))
					}
				}
				gltfMeshes += J.obj(*listOfNotNull("name" to J.Str(mesh.id), "primitives" to J.arr(primitives),
					targets.takeIf { it.isNotEmpty() }?.let { "weights" to J.floats(FloatArray(it.size)) },
					targets.takeIf { it.isNotEmpty() }?.let { t -> "extras" to J.obj("targetNames" to J.arr(t.map { J.Str(it.name) })) }).toTypedArray())
				nodes += J.obj(*listOfNotNull(
					"name" to J.Str(mesh.id),
					"mesh" to J.Num(gltfMeshes.size - 1),
					if (skinAttrs != null) "skin" to J.Num(0) else null,
				).toTypedArray())
			}

			val rigChildren = ArrayList<Int>(stacked.indices.toList())
			var skins: List<J>? = null
			if (bones.isNotEmpty()) {
				class Affine2D(val m00: Float, val m01: Float, val m10: Float, val m11: Float, val tx: Float, val ty: Float) {
					fun inverse(): Affine2D {
						val det = m00 * m11 - m01 * m10
						if (abs(det) <= 1e-8f) return Affine2D(1f, 0f, 0f, 1f, 0f, 0f)
						val ia = m11 / det; val ib = -m01 / det; val ic = -m10 / det; val id = m00 / det
						return Affine2D(ia, ib, ic, id, -(ia * tx + ib * ty), -(ic * tx + id * ty))
					}
					operator fun times(o: Affine2D): Affine2D = Affine2D(
						m00 * o.m00 + m01 * o.m10, m00 * o.m01 + m01 * o.m11,
						m10 * o.m00 + m11 * o.m10, m10 * o.m01 + m11 * o.m11,
						m00 * o.tx + m01 * o.ty + tx, m10 * o.tx + m11 * o.ty + ty,
					)
				}
				val evalWorlds = buildDeformerWorlds(ir)
				val worlds = HashMap<String, Affine2D>(bones.size)
				for (b in bones) {
					val xf = (evalWorlds[b.id] as? IrRotationWorld)?.xform
						?: buildBoneWorld(b.copy(pivot = null), { 0f }, { 0f }, b.parent?.let { evalWorlds[it] })?.xform
						?: rotationXform(b.restAngle, 1f, b.flipX, b.flipY, b.restX, b.restY)
					worlds[b.id] = Affine2D(
						m00 = xf.c12, m01 = -xf.c15,
						m10 = -xf.c14, m11 = xf.c13,
						tx = (xf.ox - ir.canvas.width / 2f) * scale,
						ty = (ir.canvas.height - xf.oy) * scale,
					)
				}
				val jointNodeOffset = nodes.size
				val childJointNodes = HashMap<String, MutableList<Int>>()
				for ((i, b) in bones.withIndex()) {
					val nodeIdx = jointNodeOffset + i
					val pId = b.parent?.takeIf { it in worlds }
					if (pId != null) childJointNodes.getOrPut(pId) { ArrayList() } += nodeIdx
					else rigChildren += nodeIdx
				}
				val totalJoints = bones.size + if (needsStaticRootJoint) 1 else 0
				val ibm = FloatArray(totalJoints * 16)
				fun clean(v: Float): Float = if (abs(v) < 1e-7f) 0f else v
				for ((i, b) in bones.withIndex()) {
					val w = worlds.getValue(b.id)
					val pId = b.parent?.takeIf { it in worlds }
					val local = if (pId == null) w else worlds.getValue(pId).inverse() * w
					val tx = clean(local.tx)
					val ty = clean(local.ty)
					val lenX = hypot(local.m00.toDouble(), local.m10.toDouble()).toFloat()
					val lenY = hypot(local.m01.toDouble(), local.m11.toDouble()).toFloat()
					val det = local.m00 * local.m11 - local.m01 * local.m10
					val sx: Float; val sy: Float; val rotRad: Double
					if (det >= 0f) {
						if (b.flipX && b.flipY) {
							sx = -lenX; sy = -lenY; rotRad = atan2(-local.m10.toDouble(), -local.m00.toDouble())
						} else {
							sx = lenX; sy = lenY; rotRad = atan2(local.m10.toDouble(), local.m00.toDouble())
						}
					} else {
						if (b.flipX && !b.flipY) {
							sx = -lenX; sy = lenY; rotRad = atan2(-local.m01.toDouble(), local.m11.toDouble())
						} else {
							sx = lenX; sy = -lenY; rotRad = atan2(local.m10.toDouble(), local.m00.toDouble())
						}
					}
					val sz = sin(rotRad * 0.5).toFloat()
					val cw = cos(rotRad * 0.5).toFloat()
					val kids = childJointNodes[b.id]
					nodes += J.obj(*listOfNotNull(
						"name" to J.Str(b.id),
						if (abs(tx) > 1e-6f || abs(ty) > 1e-6f) "translation" to J.vec(tx, ty, 0f) else null,
						if (abs(sz) > 1e-6f) "rotation" to J.vec(0f, 0f, sz, cw) else null,
						if (abs(sx - 1f) > 1e-6f || abs(sy - 1f) > 1e-6f) "scale" to J.vec(clean(sx), clean(sy), 1f) else null,
						kids?.let { "children" to J.arr(it.map { idx -> J.Num(idx) }) },
					).toTypedArray())

					// Inverse bind matrix (column-major 4x4 in glTF meters)
					val inv = w.inverse()
					val base = i * 16
					ibm[base + 0] = inv.m00; ibm[base + 1] = inv.m10; ibm[base + 4] = inv.m01; ibm[base + 5] = inv.m11
					ibm[base + 10] = 1f; ibm[base + 12] = inv.tx; ibm[base + 13] = inv.ty; ibm[base + 15] = 1f
				}
				if (needsStaticRootJoint) {
					val staticNodeIdx = jointNodeOffset + bones.size
					rigChildren += staticNodeIdx
					nodes += J.obj("name" to J.Str("static_root"))
					val base = bones.size * 16
					ibm[base + 0] = 1f; ibm[base + 5] = 1f; ibm[base + 10] = 1f; ibm[base + 15] = 1f
				}
				val ibmAccessor = floats(ibm, 16, "MAT4", bounds = false, target = null)
				val jointNodes = (0 until totalJoints).map { J.Num(jointNodeOffset + it) }
				skins = listOf(J.obj("name" to J.Str("skeleton"), "joints" to J.arr(jointNodes), "inverseBindMatrices" to J.Num(ibmAccessor)))
			}

			nodes += J.obj("name" to J.Str("rig"), "children" to J.arr(rigChildren.map { J.Num(it) }))
			val animations = clips.mapNotNull { clip -> animation(clip, meshTargets) }
			val parameters = axes.map { axis ->
				J.obj("id" to J.Str(axis.x.id), "name" to J.Str(axis.x.name), "min" to J.Num(axis.x.min), "max" to J.Num(axis.x.max),
					"default" to J.Num(axis.x.default), "keys" to J.floats(axis.xKeys.toFloatArray()))
			}
			while (binary.size() % 4 != 0) binary.write(0)
			val document = J.obj(*listOfNotNull(
				"asset" to J.obj("version" to J.Str("2.0"), "generator" to J.Str("PSD2Live ${Compiler.version}")),
				"extensionsUsed" to J.arr(listOf(J.Str("KHR_materials_unlit"))),
				"scene" to J.Num(0),
				"scenes" to J.arr(listOf(J.obj("nodes" to J.arr(listOf(J.Num(nodes.size - 1)))))),
				"nodes" to J.arr(nodes), "meshes" to J.arr(gltfMeshes), "materials" to J.arr(materials),
				skins?.let { "skins" to J.arr(it) },
				"textures" to J.arr(images.indices.map { J.obj("source" to J.Num(it), "sampler" to J.Num(0)) }),
				"images" to J.arr(images),
				"samplers" to J.arr(listOf(J.obj("magFilter" to J.Num(9729), "minFilter" to J.Num(9729), "wrapS" to J.Num(33071), "wrapT" to J.Num(33071)))),
				animations.takeIf { it.isNotEmpty() }?.let { "animations" to J.arr(it) },
				"accessors" to J.arr(accessors), "bufferViews" to J.arr(bufferViews),
				"buffers" to J.arr(listOf(J.obj("byteLength" to J.Num(binary.size())))),
				"extras" to J.obj("psd2live" to J.obj("parameters" to J.arr(parameters))),
			).toTypedArray())
			return container(StringBuilder().also(document::write).toString().encodeToByteArray(), binary.toByteArray())
		}

		/** A clip as weight animations of the meshes it moves, sampled at [fps] with redundant keys dropped. */
		private fun animation(clip: Clip, meshTargets: List<List<Target>>): J? {
			val times = ClipSampler.frameTimes(clip, fps)
			val poses = times.map { ClipSampler.valuesAt(clip, it) }
			val samplers = ArrayList<J>(); val channels = ArrayList<J>()
			for ((node, targets) in meshTargets.withIndex()) {
				if (targets.isEmpty() || targets.none { axes[it.parameter].x.id in clip.curves.map(Curve::parameter) }) continue
				val frames = poses.map { weights(targets, it) }
				val kept = KeyReduction.reduce(times, frames, 1e-3f)
				val input = floats(FloatArray(kept.size) { times[kept[it]] }, 1, "SCALAR", bounds = true, target = null)
				val output = floats(kept.flatMap { frames[it].asList() }.toFloatArray(), 1, "SCALAR", bounds = false, target = null)
				samplers += J.obj("input" to J.Num(input), "output" to J.Num(output), "interpolation" to J.Str("LINEAR"))
				channels += J.obj("sampler" to J.Num(samplers.size - 1), "target" to J.obj("node" to J.Num(node), "path" to J.Str("weights")))
			}
			if (channels.isEmpty()) return null
			return J.obj("name" to J.Str(clip.name), "samplers" to J.arr(samplers), "channels" to J.arr(channels))
		}
	}

	/** The GLB container: header, JSON chunk padded with spaces, binary chunk padded with zeros. */
	private fun container(json: ByteArray, bin: ByteArray): ByteArray {
		val jsonLength = (json.size + 3) / 4 * 4
		val binLength = (bin.size + 3) / 4 * 4
		val total = 12 + 8 + jsonLength + (if (binLength > 0) 8 + binLength else 0)
		val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
		out.putInt(0x46546C67); out.putInt(2); out.putInt(total)
		out.putInt(jsonLength); out.putInt(0x4E4F534A); out.put(json); repeat(jsonLength - json.size) { out.put(' '.code.toByte()) }
		if (binLength > 0) { out.putInt(binLength); out.putInt(0x004E4942); out.put(bin); repeat(binLength - bin.size) { out.put(0) } }
		return out.array()
	}
}

private fun extraGltfAxes(ir: RigIR, base: List<BakeAxis>): List<BakeAxis> {
	val existing = base.mapTo(HashSet()) { it.x.id }
	val keys = HashMap<String, MutableSet<Float>>()
	fun grid(grid: KeyGrid<*>?) {
		grid?.axes?.forEach { axis ->
			val set = keys.getOrPut(axis.parameter) { HashSet() }
			for (i in 0 until axis.keys.size) set += axis.keys[i]
		}
	}
	fun channels(channels: Channels) = channels.values.forEach(::grid)
	fun shapes(bindings: List<BlendBinding<*>>) = bindings.forEach { b ->
		val set = keys.getOrPut(b.parameter) { HashSet() }
		for (i in 0 until b.keys.size) set += b.keys[i]
		b.limits.forEach { lim ->
			val lset = keys.getOrPut(lim.parameter) { HashSet() }
			lim.points.forEach { pt -> lset += pt.value }
		}
	}
	for (bone in ir.bones) { grid(bone.pivot); shapes(bone.shapes) }
	for (mesh in ir.meshes) for (inf in mesh.influences) {
		inf.intensityChannels.forEach(::grid)
		inf.intensityModulators.forEach { mod -> grid(mod.track); shapes(mod.shapes) }
		grid(inf.localOffsets)
		shapes(inf.localShapes)
	}
	for (slice in ir.surfaceSlices) { channels(slice.channels); shapes(slice.shapes) }
	return ir.parameters.filter { it.id !in existing && it.id in keys && it.max > it.min }.map { p ->
		val ks = (keys[p.id].orEmpty() + listOf(p.min, p.default, p.max)).filter { it in p.min..p.max }.distinct().sorted()
		BakeAxis(p, ks, null, listOf(p.default))
	}
}
