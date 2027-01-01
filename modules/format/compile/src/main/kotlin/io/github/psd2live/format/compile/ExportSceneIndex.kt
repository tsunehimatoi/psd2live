/** Shared MIT scene indexing, slice filtering, bone ordering, and Y-up export helpers for rig targets. */
package io.github.psd2live.format.compile

import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.RenderNode
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Target-independent view of a [RigIR] for rig export targets (such as glTF and Unity):
 * groups visible textured [SurfaceSlice] entries by host mesh, resolves render-root host
 * retention, filters renderable [meshes], and orders enabled [bones] parents-before-children.
 */
public class ExportSceneIndex private constructor(
	public val ir: RigIR,
	public val meshById: Map<String, Mesh>,
	public val slicesByHost: Map<String, List<SurfaceSlice>>,
	public val explicitRenderIds: Set<String>,
	public val keepHostWithSlices: Set<String>,
	public val meshes: List<Mesh>,
	public val bones: List<Bone>,
) {
	/** Resolved texture page index for [mesh], falling back to its authored page. */
	public fun meshPage(mesh: Mesh): Int = ir.textures.bindings[mesh.id] ?: mesh.page

	/** Resolved texture page index for [slice] under [host]. */
	public fun slicePage(host: Mesh, slice: SurfaceSlice): Int = slicePage(ir, host, slice)

	/** Converts canvas pixel positions (Y down) to centered Y-up world coordinates at depth [z]. */
	public fun place(points: FloatArray, z: Float, scale: Float): FloatArray = FloatArray(points.size / 2 * 3) { i ->
		val v = i / 3
		when (i % 3) {
			0 -> (points[v * 2] - ir.canvas.width / 2f) * scale
			1 -> (ir.canvas.height - points[v * 2 + 1]) * scale
			else -> z
		}
	}

	/** Converts canvas pixel offsets (Y down) to Y-up world delta vectors. */
	public fun delta(offsets: FloatArray, scale: Float): FloatArray = FloatArray(offsets.size / 2 * 3) { i ->
		when (i % 3) {
			0 -> offsets[i / 3 * 2] * scale
			1 -> -offsets[i / 3 * 2 + 1] * scale
			else -> 0f
		}
	}

	/** 2D affine matrix used for rest-pose bone transforms in Y-up export space. */
	public class Affine2D(
		public val m00: Float,
		public val m01: Float,
		public val m10: Float,
		public val m11: Float,
		public val tx: Float,
		public val ty: Float,
	) {
		/** Returns the inverse matrix, or identity when singular. */
		public fun inverse(): Affine2D {
			val det = m00 * m11 - m01 * m10
			if (abs(det) <= 1e-8f) return Affine2D(1f, 0f, 0f, 1f, 0f, 0f)
			val ia = m11 / det
			val ib = -m01 / det
			val ic = -m10 / det
			val id = m00 / det
			return Affine2D(ia, ib, ic, id, -(ia * tx + ib * ty), -(ic * tx + id * ty))
		}

		public operator fun times(o: Affine2D): Affine2D = Affine2D(
			m00 * o.m00 + m01 * o.m10, m00 * o.m01 + m01 * o.m11,
			m10 * o.m00 + m11 * o.m10, m10 * o.m01 + m11 * o.m11,
			m00 * o.tx + m01 * o.ty + tx, m10 * o.tx + m11 * o.ty + ty,
		)
	}

	/** Decomposed local translation, rotation (radians), and scale for a bone transform. */
	public class BoneLocalTransform(
		public val tx: Float,
		public val ty: Float,
		public val rotationRad: Double,
		public val scaleX: Float,
		public val scaleY: Float,
	)

	public companion object {
		/** Builds an [ExportSceneIndex] from [ir] without evaluating poses. */
		public fun build(ir: RigIR): ExportSceneIndex {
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
			val bones = orderedBones(ir)
			return ExportSceneIndex(ir, meshById, slicesByHost, explicitRenderIds, keepHostWithSlices, meshes, bones)
		}

		/** Resolved texture page index for [slice] under [host] in [ir]. */
		public fun slicePage(ir: RigIR, host: Mesh, slice: SurfaceSlice): Int =
			ir.textures.bindings[slice.id]
				?: slice.page.takeIf { it >= 0 }
				?: ir.textures.bindings[host.id]
				?: host.page

		/** Collects all [RenderMesh] ids under [node] into [out]. */
		public fun collectRenderRootIds(node: RenderNode, out: MutableSet<String>) {
			when (node) {
				is RenderMesh -> out += node.id
				is RenderGroup -> node.children.forEach { collectRenderRootIds(it, out) }
			}
		}

		/** Returns enabled bones topologically ordered parents-before-children (cycle-safe). */
		public fun orderedBones(ir: RigIR): List<Bone> {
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

		/** Linear hat weight for [keyIndex] on [axis] when evaluated at [value]. */
		public fun keyWeight(axis: BakeAxis, keyIndex: Int, value: Float): Float {
			val keys = axis.xKeys
			val v = value.coerceIn(keys.first(), keys.last())
			return when {
				keys[keyIndex] == v -> 1f
				keyIndex > 0 && v > keys[keyIndex - 1] && v < keys[keyIndex] ->
					(v - keys[keyIndex - 1]) / (keys[keyIndex] - keys[keyIndex - 1])
				keyIndex < keys.size - 1 && v > keys[keyIndex] && v < keys[keyIndex + 1] ->
					(keys[keyIndex + 1] - v) / (keys[keyIndex + 1] - keys[keyIndex])
				else -> 0f
			}
		}

		/** Decomposes a local 2D affine bone transform into translation, Z rotation (radians), and scale. */
		public fun decomposeBoneLocal(local: Affine2D, flipX: Boolean, flipY: Boolean): BoneLocalTransform {
			val lenX = hypot(local.m00.toDouble(), local.m10.toDouble()).toFloat()
			val lenY = hypot(local.m01.toDouble(), local.m11.toDouble()).toFloat()
			val det = local.m00 * local.m11 - local.m01 * local.m10
			val sx: Float
			val sy: Float
			val rotRad: Double
			if (det >= 0f) {
				if (flipX && flipY) {
					sx = -lenX; sy = -lenY; rotRad = atan2(-local.m10.toDouble(), -local.m00.toDouble())
				} else {
					sx = lenX; sy = lenY; rotRad = atan2(local.m10.toDouble(), local.m00.toDouble())
				}
			} else {
				if (flipX && !flipY) {
					sx = -lenX; sy = lenY; rotRad = atan2(-local.m01.toDouble(), local.m11.toDouble())
				} else {
					sx = lenX; sy = -lenY; rotRad = atan2(local.m10.toDouble(), local.m00.toDouble())
				}
			}
			return BoneLocalTransform(local.tx, local.ty, rotRad, sx, sy)
		}

		/** Clamps near-zero floating point noise to positive zero for deterministic output. */
		public fun cleanZero(v: Float): Float = if (abs(v) < 1e-7f) 0f else v
	}
}
