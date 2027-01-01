/**
 * Late-lowers native surface slices into matching-topology Cubism ArtMeshes after
 * bone lowering so shared skinning stays aligned.
 */
package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.targets.cubism.internal.partByMesh
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import kotlin.math.abs

/**
 * Late-lowers native [RigIR.surfaceSlices] (`SLCE`) into matching-topology Cubism ArtMeshes.
 *
 * Runs AFTER [CubismBoneLowering] so shared-surface bone skinning is solved once on the host mesh
 * and cloned identically to every expanded slice ArtMesh (zero inter-slice drift).
 */
internal object CubismSliceLowering {
	fun lower(ir: RigIR): RigIR {
		if (ir.surfaceSlices.isEmpty()) return ir

		val slicesByHost = ir.surfaceSlices.groupBy { it.meshId }
		val ownerPartByMesh = ir.partByMesh()
		val existingBindings = ir.textures.bindings.toMutableMap()
		val defaults = ir.parameters.associate { it.id to it.default }
		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }

		val expandedMeshes = ArrayList<Mesh>(ir.meshes.size + ir.surfaceSlices.size)
		val replacedHosts = HashSet<String>()
		val extraChildrenByPart = HashMap<String, MutableList<String>>()
		val extraRootChildren = ArrayList<String>()

		// Track which slice IDs are already explicitly placed in parts/rootChildren.
		val placedRefs = HashSet<String>()
		for (child in ir.rootChildren) if (child is ChildRef.MeshRef) placedRefs.add(child.id)
		for (part in ir.parts) for (child in part.children) if (child is ChildRef.MeshRef) placedRefs.add(child.id)

		for (mesh in ir.meshes) {
			val slices = slicesByHost[mesh.id]
			if (slices.isNullOrEmpty()) {
				expandedMeshes.add(mesh)
				continue
			}
			val hostGeo = mesh.geometry
			if (hostGeo == null) {
				expandedMeshes.add(mesh)
				continue
			}
			val hostIsRendered = mesh.id in placedRefs && hostGeo.indices.size > 0
			if (hostIsRendered) {
				expandedMeshes.add(mesh)
			} else {
				replacedHosts.add(mesh.id)
			}
			val disambiguateInfluences = hostIsRendered || slices.size > 1
			val hostPartId = ownerPartByMesh[mesh.id]
			val hostPage = existingBindings[mesh.id] ?: mesh.page
			val hostDefaultDeltas = meshGridDefaultDeltas(mesh, defaultValue) ?: FloatArray(hostGeo.positions.size)

			for (slice in slices) {
				val slicePage = if (slice.page >= 0) slice.page else (existingBindings[slice.id]?.takeIf { it >= 0 } ?: hostPage)
				if (slicePage >= 0) existingBindings[slice.id] = slicePage
				val sliceShapes = combineSliceShapes(mesh, slice, hostDefaultDeltas, defaultValue)
				val sliceInfluences = if (!disambiguateInfluences || mesh.influences.isEmpty()) {
					mesh.influences
				} else {
					mesh.influences.map { inf ->
						inf.copy(
							id = inf.id?.let { "$it#slice:${slice.id}" },
							groupId = inf.groupId?.let { "$it#slice:${slice.id}" },
						)
					}
				}
				val sliceMesh = Mesh(
					id = slice.id,
					name = slice.name,
					parent = mesh.parent,
					blend = slice.blend,
					alphaBlend = slice.alphaBlend,
					maskedBy = slice.maskedBy,
					invertMask = slice.invertMask,
					geometry = MeshGeometry(
						positions = hostGeo.positions,
						uvs = slice.uvs ?: hostGeo.uvs,
						indices = slice.indices,
					),
					offsets = mesh.offsets,
					channels = slice.channels,
					drawOrder = slice.drawOrder,
					opacity = slice.opacity,
					multiply = slice.multiply,
					screen = slice.screen,
					culling = slice.culling,
					visible = slice.visible,
					selectable = slice.selectable,
					textureSource = slice.textureSource ?: mesh.textureSource,
					page = slicePage,
					tile = slice.tile ?: mesh.tile,
					shapes = sliceShapes,
					userData = slice.userData.ifEmpty { mesh.userData },
					influences = sliceInfluences,
				)
				expandedMeshes.add(sliceMesh)

				if (slice.id !in placedRefs) {
					val targetPart = slice.part ?: hostPartId
					if (targetPart != null) {
						extraChildrenByPart.getOrPut(targetPart) { ArrayList() }.add(slice.id)
					} else {
						extraRootChildren.add(slice.id)
					}
					placedRefs.add(slice.id)
				}
			}
		}

		// Replace host MeshRef entries in parts/rootChildren with expanded slice IDs if needed.
		fun rewriteChildren(children: List<ChildRef>, extraForThisContainer: List<String>): List<ChildRef> {
			val out = ArrayList<ChildRef>(children.size + extraForThisContainer.size)
			val emitted = HashSet<String>()
			for (child in children) {
				if (child is ChildRef.MeshRef && child.id in replacedHosts) {
					// If slices weren't placed elsewhere, substitute them inline at the host's slot.
					for (s in slicesByHost[child.id].orEmpty()) {
						if (s.id in extraForThisContainer && emitted.add(s.id)) {
							out.add(ChildRef.MeshRef(s.id))
						}
					}
				} else {
					out.add(child)
				}
			}
			for (extraId in extraForThisContainer) {
				if (emitted.add(extraId)) out.add(ChildRef.MeshRef(extraId))
			}
			return out
		}

		val sliceIdsByHost = slicesByHost.mapValues { (_, list) -> list.map { it.id } }
		fun rewriteMeshIds(ids: List<String>): List<String> =
			if (ids.none { it in replacedHosts }) ids
			else ids.flatMap { id -> if (id in replacedHosts) sliceIdsByHost[id].orEmpty() else listOf(id) }.distinct()

		val updatedParts = ir.parts.map { part: Part ->
			val extras = extraChildrenByPart[part.id].orEmpty()
			val hasHost = part.children.any { it is ChildRef.MeshRef && it.id in replacedHosts }
			val nextChildren = if (!hasHost && extras.isEmpty()) part.children else rewriteChildren(part.children, extras)
			val nextMaskedBy = rewriteMeshIds(part.composite.maskedBy)
			if (nextChildren === part.children && nextMaskedBy === part.composite.maskedBy) {
				part
			} else {
				part.copy(
					children = nextChildren,
					composite = if (nextMaskedBy === part.composite.maskedBy) part.composite else part.composite.copy(maskedBy = nextMaskedBy),
				)
			}
		}
		val updatedRootChildren = rewriteChildren(ir.rootChildren, extraRootChildren)

		// Rewrite maskedBy and hit-area references pointing to a replaced host mesh to point to its slices.
		val finalMeshes = expandedMeshes.map { m ->
			val nextMaskedBy = rewriteMeshIds(m.maskedBy)
			if (nextMaskedBy === m.maskedBy) m else m.copy(maskedBy = nextMaskedBy)
		}
		val updatedHitAreas = if (ir.hitAreas.none { ha -> ha.meshes.any { it in replacedHosts } }) {
			ir.hitAreas
		} else {
			ir.hitAreas.map { ha ->
				val nextMeshes = rewriteMeshIds(ha.meshes)
				if (nextMeshes === ha.meshes) ha else ha.copy(meshes = nextMeshes)
			}
		}
		val updatedAdvanced = if (ir.advanced.hitAreas.none { ha -> ha.meshes.any { it in replacedHosts } }) {
			ir.advanced
		} else {
			ir.advanced.copy(
				hitAreas = ir.advanced.hitAreas.map { ha ->
					val nextMeshes = rewriteMeshIds(ha.meshes)
					if (nextMeshes === ha.meshes) ha else ha.copy(meshes = nextMeshes)
				},
			)
		}

		val updatedGlues = if (ir.glues.none { g -> g.meshA in replacedHosts || g.meshB in replacedHosts }) {
			ir.glues
		} else {
			ir.glues.flatMap { glue ->
				val targetsA = if (glue.meshA in replacedHosts) sliceIdsByHost[glue.meshA].orEmpty() else listOf(glue.meshA)
				val targetsB = if (glue.meshB in replacedHosts) sliceIdsByHost[glue.meshB].orEmpty() else listOf(glue.meshB)
				val single = targetsA.size == 1 && targetsB.size == 1
				buildList {
					for (a in targetsA) {
						for (b in targetsB) {
							if (a == b && glue.meshA != glue.meshB) continue
							val newId = if (single) glue.id else glue.id?.let { "$it#$a:$b" }
							add(glue.copy(id = newId, meshA = a, meshB = b))
						}
					}
				}
			}
		}

		return ir.copy(
			meshes = finalMeshes,
			glues = updatedGlues,
			parts = updatedParts,
			rootChildren = updatedRootChildren,
			hitAreas = updatedHitAreas,
			advanced = updatedAdvanced,
			surfaceSlices = emptyList(),
			textures = ir.textures.copy(bindings = existingBindings),
		).withDerivedRenderRoot()
	}

	private fun combineSliceShapes(
		host: Mesh,
		slice: SurfaceSlice,
		hostDefaultDeltas: FloatArray,
		defaultValue: (String) -> Float,
	): List<BlendBinding<MeshShape>> {
		if (host.shapes.isEmpty() && slice.shapes.isEmpty()) return emptyList()
		val refDrawOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, defaultValue)
		val refOpacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, defaultValue)
		val refMultiply = slice.channels.colorAt(Channel.MULTIPLY_COLOR, slice.multiply, defaultValue)
		val refScreen = slice.channels.colorAt(Channel.SCREEN_COLOR, slice.screen, defaultValue)

		val sliceByParam = slice.shapes.associateBy { it.parameter }
		val handledParams = HashSet<String>(host.shapes.size)
		val out = ArrayList<BlendBinding<MeshShape>>(host.shapes.size + slice.shapes.size)

		for (meshBinding in host.shapes) {
			handledParams.add(meshBinding.parameter)
			val partBinding = sliceByParam[meshBinding.parameter]
			if (partBinding == null) {
				out.add(
					meshBinding.copy(
						shapes = meshBinding.shapes.map { ms ->
							ms?.copy(
								drawOrder = refDrawOrder,
								opacity = refOpacity,
								multiply = refMultiply,
								screen = refScreen,
							)
						},
					),
				)
			} else {
				val mergedKeys = (meshBinding.keys.shared().toList() + partBinding.keys.shared().toList())
					.distinct()
					.sorted()
					.toFloatArray()
				val neutralVal = meshBinding.keys.shared().getOrNull(meshBinding.neutralIndex)
					?: partBinding.keys.shared().getOrNull(partBinding.neutralIndex)
					?: defaultValue(meshBinding.parameter)
				val neutralIdx = mergedKeys.indexOfFirst { abs(it - neutralVal) < 1e-4f }.takeIf { it >= 0 } ?: 0
				val mergedShapes = mergedKeys.indices.map { idx ->
					if (idx == neutralIdx) {
						null
					} else {
						val value = mergedKeys[idx]
						val deltas = sampleMeshDeltas(meshBinding, value, hostDefaultDeltas)
						val part = samplePartShape(partBinding, value, refDrawOrder, refOpacity, refMultiply, refScreen)
						MeshShape(
							deltas = Floats.wrap(deltas),
							drawOrder = part.drawOrder,
							opacity = part.opacity,
							multiply = part.multiply,
							screen = part.screen,
						)
					}
				}
				out.add(
					BlendBinding(
						parameter = meshBinding.parameter,
						keys = Floats.wrap(mergedKeys),
						neutralIndex = neutralIdx,
						shapes = mergedShapes,
						limits = (meshBinding.limits + partBinding.limits).distinct(),
					),
				)
			}
		}

		for (partBinding in slice.shapes) {
			if (partBinding.parameter in handledParams) continue
			out.add(
				BlendBinding(
					parameter = partBinding.parameter,
					keys = partBinding.keys,
					neutralIndex = partBinding.neutralIndex,
					shapes = partBinding.shapes.map { ps ->
						ps?.let {
							MeshShape(
								deltas = Floats.wrap(hostDefaultDeltas.copyOf()),
								drawOrder = it.drawOrder,
								opacity = it.opacity,
								multiply = it.multiply,
								screen = it.screen,
							)
						}
					},
					limits = partBinding.limits,
				),
			)
		}
		return out
	}

	private fun sampleWeights(binding: BlendBinding<*>, value: Float): List<Pair<Int, Float>> {
		val keys = binding.keys.shared()
		if (keys.size < 2) return emptyList()
		var lo = 0
		while (lo + 1 < keys.size && keys[lo + 1] <= value) lo++
		val span = if (lo + 1 < keys.size) keys[lo + 1] - keys[lo] else 0f
		val frac = when {
			value <= keys[0] -> 0f
			lo + 1 >= keys.size -> 0f
			span > 0f -> (value - keys[lo]) / span
			else -> 0f
		}
		val out = ArrayList<Pair<Int, Float>>(2)
		if (lo != binding.neutralIndex && 1f - frac > 0f) out.add(lo to (1f - frac))
		if (frac > 0f && lo + 1 != binding.neutralIndex) out.add((lo + 1) to frac)
		return out
	}

	private fun sampleMeshDeltas(
		binding: BlendBinding<MeshShape>,
		value: Float,
		refDeltas: FloatArray,
	): FloatArray {
		val out = refDeltas.copyOf()
		for ((idx, w) in sampleWeights(binding, value)) {
			val form = binding.shapes.getOrNull(idx) ?: continue
			val deltas = form.deltas.shared()
			val count = minOf(out.size, deltas.size)
			for (i in 0 until count) out[i] += w * (deltas[i] - refDeltas[i])
		}
		return out
	}

	private fun samplePartShape(
		binding: BlendBinding<PartShape>,
		value: Float,
		refDrawOrder: Float,
		refOpacity: Float,
		refMultiply: Rgb,
		refScreen: Rgb,
	): PartShape {
		var drawOrder = refDrawOrder
		var opacity = refOpacity
		var mr = refMultiply.red
		var mg = refMultiply.green
		var mb = refMultiply.blue
		var sr = refScreen.red
		var sg = refScreen.green
		var sb = refScreen.blue
		for ((idx, w) in sampleWeights(binding, value)) {
			val form = binding.shapes.getOrNull(idx) ?: continue
			drawOrder += w * (form.drawOrder - refDrawOrder)
			opacity += w * (form.opacity - refOpacity)
			mr += w * (form.multiply.red - refMultiply.red)
			mg += w * (form.multiply.green - refMultiply.green)
			mb += w * (form.multiply.blue - refMultiply.blue)
			sr += w * (form.screen.red - refScreen.red)
			sg += w * (form.screen.green - refScreen.green)
			sb += w * (form.screen.blue - refScreen.blue)
		}
		return PartShape(drawOrder, opacity, Rgb(mr, mg, mb), Rgb(sr, sg, sb))
	}
}
