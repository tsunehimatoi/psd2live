package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import io.github.psd2live.targets.cubism.internal.partByMesh
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot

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
			val hostPartId = ownerPartByMesh[mesh.id]
			val hostPage = existingBindings[mesh.id] ?: mesh.page

			for (slice in slices) {
				val slicePage = if (slice.page >= 0) slice.page else hostPage
				if (slicePage >= 0) existingBindings[slice.id] = slicePage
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
					visible = slice.visible && mesh.visible,
					selectable = slice.selectable,
					textureSource = slice.textureSource ?: mesh.textureSource,
					page = slicePage,
					tile = slice.tile ?: mesh.tile,
					shapes = mesh.shapes,
					userData = slice.userData.ifEmpty { mesh.userData },
					influences = mesh.influences,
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

		val updatedParts = ir.parts.map { part: Part ->
			val extras = extraChildrenByPart[part.id].orEmpty()
			val hasHost = part.children.any { it is ChildRef.MeshRef && it.id in replacedHosts }
			if (!hasHost && extras.isEmpty()) part
			else part.copy(children = rewriteChildren(part.children, extras))
		}
		val updatedRootChildren = rewriteChildren(ir.rootChildren, extraRootChildren)

		// Rewrite maskedBy references pointing to a replaced host mesh to point to its slices.
		val sliceIdsByHost = slicesByHost.mapValues { (_, list) -> list.map { it.id } }
		val finalMeshes = expandedMeshes.map { m ->
			if (m.maskedBy.none { it in replacedHosts }) m
			else m.copy(maskedBy = m.maskedBy.flatMap { id -> sliceIdsByHost[id] ?: listOf(id) }.distinct())
		}

		return ir.copy(
			meshes = finalMeshes,
			parts = updatedParts,
			rootChildren = updatedRootChildren,
			surfaceSlices = emptyList(),
			textures = ir.textures.copy(bindings = existingBindings),
		).withDerivedRenderRoot()
	}
}
