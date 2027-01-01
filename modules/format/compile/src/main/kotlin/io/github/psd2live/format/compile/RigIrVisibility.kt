/** Runtime visibility filtering and compaction of [RigIR] parts, meshes, slices, and atlas pages. */
package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Shared runtime visibility filtering on neutral [RigIR], used by core runtime targets
 * (`.p2lrt`, `.moc3`) and wrapper targets (`web`, `vtube-studio`).
 *
 * Project targets (`.psd2live`, `.cmo3`) keep all authored objects and do not run this filter.
 */
public object RigIrVisibility {
	public data class Options(
		val hiddenParts: Boolean = true,
		val hiddenMeshes: Boolean = true,
		val guideParts: Boolean = false,
	)

	public enum class OmissionReason {
		GUIDE_PART,
		HIDDEN_PART,
		HIDDEN_MESH,
	}

	public data class Resolution(
		val keptParts: Set<String>,
		val keptMeshes: Set<String>,
		val keptSlices: Set<String>,
		val omittedParts: Set<String>,
		val omittedMeshes: Map<String, OmissionReason>,
		val omittedSlices: Map<String, OmissionReason>,
		val partByDrawable: Map<String, String>,
	)

	public data class Result(
		val ir: RigIR,
		val keptParts: Set<String>,
		val keptMeshes: Set<String>,
		val keptSlices: Set<String>,
		val omittedParts: Set<String>,
		val omittedMeshes: Map<String, OmissionReason>,
		val omittedSlices: Map<String, OmissionReason>,
	)

	public fun optionsFrom(exportOptions: ExportOptions): Options = Options(
		hiddenParts = exportOptions.flag("hidden_parts", true),
		hiddenMeshes = exportOptions.flag("hidden_meshes", true),
		guideParts = exportOptions.flag("guide_parts", false),
	)

	/**
	 * Resolves omitted parts, meshes, and surface slices according to [options] without constructing a
	 * pruned [RigIR]. Any mesh in [preExcludedMeshes] is treated as already dropped before retaining
	 * clip masks or slice hosts.
	 */
	public fun resolve(
		ir: RigIR,
		options: Options,
		preExcludedMeshes: Set<String> = emptySet(),
	): Resolution {
		val guideParts = if (options.guideParts) emptySet()
			else partSubtree(ir, ir.parts.filter { it.sketch })
		val hiddenParts = if (options.hiddenParts) emptySet()
			else partSubtree(ir, ir.parts.filter { !it.visible })
		val omittedParts = LinkedHashSet<String>(guideParts.size + hiddenParts.size).apply {
			addAll(guideParts)
			addAll(hiddenParts)
		}
		val keptParts = ir.parts.mapNotNullTo(LinkedHashSet()) { part ->
			part.id.takeIf { it !in omittedParts }
		}
		val partByDrawable = partByDrawable(ir)

		val omittedMeshes = LinkedHashMap<String, OmissionReason>()
		for (mesh in ir.meshes) {
			val part = partByDrawable[mesh.id]
			when {
				part in guideParts -> omittedMeshes[mesh.id] = OmissionReason.GUIDE_PART
				part in hiddenParts -> omittedMeshes[mesh.id] = OmissionReason.HIDDEN_PART
				!options.hiddenMeshes && !mesh.visible -> omittedMeshes[mesh.id] = OmissionReason.HIDDEN_MESH
			}
		}

		val omittedSlices = LinkedHashMap<String, OmissionReason>()
		for (slice in ir.surfaceSlices) {
			val part = slice.part ?: partByDrawable[slice.id]
			when {
				part in guideParts -> omittedSlices[slice.id] = OmissionReason.GUIDE_PART
				part in hiddenParts -> omittedSlices[slice.id] = OmissionReason.HIDDEN_PART
				!options.hiddenMeshes && !slice.visible -> omittedSlices[slice.id] = OmissionReason.HIDDEN_MESH
			}
		}

		val partsById = ir.parts.associateBy { it.id }
		fun collectPartMeshSubtree(partId: String, target: MutableSet<String>, visited: MutableSet<String>) {
			if (!visited.add(partId)) return
			val p = partsById[partId] ?: return
			for (child in p.children) {
				when (child) {
					is ChildRef.MeshRef -> target.add(child.id)
					is ChildRef.PartRef -> collectPartMeshSubtree(child.id, target, visited)
				}
			}
		}

		fun collectRenderGroupMasks(group: RenderGroup, target: MutableSet<String>) {
			if (group.part != null && group.part !in keptParts) return
			group.composite?.maskedBy?.let(target::addAll)
			group.composite?.maskedByParts?.let { maskParts ->
				val visited = HashSet<String>()
				for (mp in maskParts) collectPartMeshSubtree(mp, target, visited)
			}
			for (child in group.children) {
				if (child is RenderGroup) collectRenderGroupMasks(child, target)
			}
		}

		val preExcludedSlices = ir.surfaceSlices.mapNotNullTo(HashSet()) { slice ->
			slice.id.takeIf { slice.meshId in preExcludedMeshes }
		}

		// Retain hidden meshes (never guide/hidden-part or pre-excluded meshes) that still serve as
		// clip masks for surviving drawables/parts/render groups or as vertex hosts for surviving slices.
		if (omittedMeshes.isNotEmpty() || omittedSlices.isNotEmpty()) {
			var changed = true
			while (changed) {
				changed = false
				for (slice in ir.surfaceSlices) {
					if (slice.id in omittedSlices || slice.id in preExcludedSlices) continue
					val hostReason = omittedMeshes[slice.meshId] ?: continue
					if (hostReason == OmissionReason.HIDDEN_MESH) {
						omittedMeshes.remove(slice.meshId)
						changed = true
					} else {
						// Host mesh was omitted by guide/hidden part; the slice cannot render without it.
						omittedSlices[slice.id] = hostReason
						changed = true
					}
				}
				val neededMasks = LinkedHashSet<String>()
				for (mesh in ir.meshes) {
					if (mesh.id !in omittedMeshes && mesh.id !in preExcludedMeshes) neededMasks.addAll(mesh.maskedBy)
				}
				for (slice in ir.surfaceSlices) {
					if (slice.id !in omittedSlices && slice.id !in preExcludedSlices) neededMasks.addAll(slice.maskedBy)
				}
				for (part in ir.parts) {
					if (part.id in keptParts) {
						neededMasks.addAll(part.composite.maskedBy)
						if (part.composite.maskedByParts.isNotEmpty()) {
							val visited = HashSet<String>()
							for (mp in part.composite.maskedByParts) collectPartMeshSubtree(mp, neededMasks, visited)
						}
					}
				}
				collectRenderGroupMasks(ir.renderRoot, neededMasks)
				for (maskId in neededMasks) {
					if (maskId !in preExcludedMeshes && omittedMeshes[maskId] == OmissionReason.HIDDEN_MESH) {
						omittedMeshes.remove(maskId)
						changed = true
					}
					if (maskId !in preExcludedSlices && omittedSlices[maskId] == OmissionReason.HIDDEN_MESH) {
						omittedSlices.remove(maskId)
						changed = true
					}
				}
			}
		}

		val keptMeshes = ir.meshes.mapNotNullTo(LinkedHashSet()) {
			it.id.takeIf { id -> id !in omittedMeshes && id !in preExcludedMeshes }
		}
		val keptSlices = ir.surfaceSlices.mapNotNullTo(LinkedHashSet()) {
			it.id.takeIf { id -> id !in omittedSlices && id !in preExcludedSlices }
		}
		return Resolution(keptParts, keptMeshes, keptSlices, omittedParts, omittedMeshes, omittedSlices, partByDrawable)
	}

	private const val MASK_DILATION_PX: Int = 4

	/**
	 * Resolves omitted parts, meshes, and surface slices according to [options], retaining any
	 * hidden mesh still referenced as a clip mask or as the host mesh of a surviving slice, and
	 * compacts [RigIR] so no dangling references, dead deformers/bones, empty shells, unused texture
	 * pages, or dead pixels on shared atlas pages remain.
	 */
	public fun filter(ir: RigIR, options: Options): Result {
		val initial = resolve(ir, options)
		if (initial.omittedParts.isEmpty() && initial.omittedMeshes.isEmpty() && initial.omittedSlices.isEmpty()) {
			return Result(ir, initial.keptParts, initial.keptMeshes, initial.keptSlices, initial.omittedParts, initial.omittedMeshes, initial.omittedSlices)
		}

		// Drop unreferenced geometry-less mesh shells (never dropping a host of a surviving slice)
		// and re-resolve so hidden masks used only by geometry-less shells are also omitted.
		val survivingSliceHosts = ir.surfaceSlices.mapNotNullTo(HashSet()) { s -> s.meshId.takeIf { s.id in initial.keptSlices } }
		val deadNoGeoMeshes = ir.meshes.mapNotNullTo(HashSet()) { m ->
			m.id.takeIf { it in initial.keptMeshes && m.geometry == null && it !in survivingSliceHosts }
		}
		val resolved = if (deadNoGeoMeshes.isEmpty()) initial else resolve(ir, options, preExcludedMeshes = deadNoGeoMeshes)
		val keptParts = resolved.keptParts
		val finalKeptMeshes = resolved.keptMeshes
		val keptSlices = resolved.keptSlices
		val omittedParts = resolved.omittedParts
		val omittedMeshes = resolved.omittedMeshes
		val omittedSlices = resolved.omittedSlices

		val rawSlices = ir.surfaceSlices.filter { it.id in keptSlices }
		val rawMeshes = ir.meshes.filter { it.id in finalKeptMeshes }
		val keptDrawables = LinkedHashSet<String>(finalKeptMeshes.size + keptSlices.size).apply {
			addAll(finalKeptMeshes)
			addAll(keptSlices)
		}

		// Compute surviving transform subtrees BEFORE empty-part pruning so parts owning live
		// deformers/bones/virtual-bones (e.g. range-gated cross-part deformer owners) are protected.
		val deformersById = ir.deformers.associateBy { it.id }
		val bonesById = ir.bones.associateBy { it.id }
		val virtualBonesById = ir.advanced.virtualBones.associateBy { it.id }
		val liveTransforms = LinkedHashSet<String>()
		for (mesh in rawMeshes) {
			mesh.parent?.let(liveTransforms::add)
			for (inf in mesh.influences) {
				when (val src = inf.source) {
					is InfluenceSource.Bone -> liveTransforms += src.boneId
					is InfluenceSource.DeformerChain -> src.deformerId?.let(liveTransforms::add)
				}
			}
		}
		for (collider in ir.advanced.colliders) {
			if (collider.mesh == null || collider.mesh in finalKeptMeshes) {
				collider.deformer?.let(liveTransforms::add)
			}
		}
		for (vb in ir.advanced.virtualBones) {
			vb.parent?.let(liveTransforms::add)
		}
		val pendingTransforms = ArrayDeque<String>(liveTransforms)
		while (pendingTransforms.isNotEmpty()) {
			val id = pendingTransforms.removeFirst()
			val parent = deformersById[id]?.parent ?: bonesById[id]?.parent ?: virtualBonesById[id]?.parent
			if (parent != null && liveTransforms.add(parent)) {
				pendingTransforms.addLast(parent)
			}
		}

		// Prune empty non-protected parts bottom-up so folders that only held omitted objects do not linger.
		val protectedParts = LinkedHashSet<String>()
		ir.rootPart?.let(protectedParts::add)
		ir.advanced.pose?.groups?.forEach { group ->
			for (entry in group) {
				protectedParts += entry.part
				protectedParts.addAll(entry.links)
			}
		}
		for (clip in ir.clips) {
			for (tc in clip.targetCurves) {
				(tc.target as? CurveTarget.PartOpacity)?.part?.let(protectedParts::add)
			}
		}
		for (slice in rawSlices) {
			slice.part?.let(protectedParts::add)
		}
		for (tId in liveTransforms) {
			deformersById[tId]?.part?.let(protectedParts::add)
			bonesById[tId]?.part?.let(protectedParts::add)
			virtualBonesById[tId]?.part?.let(protectedParts::add)
		}
		for (vb in ir.advanced.virtualBones) {
			vb.part?.let(protectedParts::add)
		}
		for (part in ir.parts) {
			if (part.id in keptParts) protectedParts.addAll(part.composite.maskedByParts)
		}
		fun collectProtectedMaskParts(group: RenderGroup) {
			if (group.part != null && group.part !in keptParts) return
			group.composite?.maskedByParts?.let(protectedParts::addAll)
			for (child in group.children) {
				if (child is RenderGroup) collectProtectedMaskParts(child)
			}
		}
		collectProtectedMaskParts(ir.renderRoot)

		val finalKeptParts = LinkedHashSet(keptParts)
		var partsChanged = true
		while (partsChanged) {
			partsChanged = false
			for (part in ir.parts) {
				if (part.id !in finalKeptParts || part.id in protectedParts) continue
				val hasSurvivingChild = part.children.any { child ->
					when (child) {
						is ChildRef.PartRef -> child.id in finalKeptParts
						is ChildRef.MeshRef -> child.id in keptDrawables
					}
				}
				if (!hasSurvivingChild) {
					finalKeptParts.remove(part.id)
					partsChanged = true
				}
			}
		}

		// Determine referenced texture pages among surviving drawables, drop completely unused pages,
		// and clear dead pixels on shared pages that lost at least one drawable.
		val rawMeshesById = rawMeshes.associateBy { it.id }
		val allMeshesById = ir.meshes.associateBy { it.id }
		fun resolvedMeshPage(mesh: Mesh): Int = ir.textures.bindings[mesh.id] ?: mesh.page
		fun resolvedSlicePage(slice: SurfaceSlice): Int {
			val explicit = ir.textures.bindings[slice.id] ?: slice.page
			if (explicit >= 0) return explicit
			return allMeshesById[slice.meshId]?.let(::resolvedMeshPage) ?: explicit
		}

		val usedPages = LinkedHashSet<Int>()
		for (mesh in rawMeshes) {
			val page = resolvedMeshPage(mesh)
			if (page in ir.textures.pages.indices) usedPages += page
		}
		for (slice in rawSlices) {
			val page = resolvedSlicePage(slice)
			if (page in ir.textures.pages.indices) usedPages += page
		}
		val omittedPages = LinkedHashSet<Int>()
		for (mesh in ir.meshes) {
			if (mesh.id !in finalKeptMeshes) {
				val page = resolvedMeshPage(mesh)
				if (page in ir.textures.pages.indices) omittedPages += page
			}
		}
		for (slice in ir.surfaceSlices) {
			if (slice.id !in keptSlices) {
				val page = resolvedSlicePage(slice)
				if (page in ir.textures.pages.indices) omittedPages += page
			}
		}

		val remapPages = ir.textures.pages.isNotEmpty() && usedPages.size < ir.textures.pages.size
		val pageMap: Map<Int, Int> = if (remapPages) {
			ir.textures.pages.indices.filter { it in usedPages }.withIndex().associate { (next, old) -> old to next }
		} else {
			emptyMap()
		}
		fun mapPage(page: Int): Int = if (!remapPages) page else (pageMap[page] ?: -1)

		val prunedMeshes = rawMeshes.map { mesh ->
			val masks = mesh.maskedBy.filter { it in keptDrawables }
			val page = mapPage(mesh.page)
			val texSource = mesh.textureSource?.takeIf { it in finalKeptMeshes }
			if (masks == mesh.maskedBy && page == mesh.page && texSource == mesh.textureSource) mesh
			else mesh.copy(maskedBy = masks, page = page, textureSource = texSource)
		}
		val prunedSlices = rawSlices.map { slice ->
			val masks = slice.maskedBy.filter { it in keptDrawables }
			val page = mapPage(slice.page)
			val part = slice.part?.takeIf { it in finalKeptParts }
			val texSource = slice.textureSource?.takeIf { it in finalKeptMeshes }
			if (masks == slice.maskedBy && page == slice.page && part == slice.part && texSource == slice.textureSource) slice
			else slice.copy(maskedBy = masks, page = page, part = part, textureSource = texSource)
		}

		fun pruneChildren(children: List<ChildRef>): List<ChildRef> = children.filter { child ->
			when (child) {
				is ChildRef.PartRef -> child.id in finalKeptParts
				is ChildRef.MeshRef -> child.id in keptDrawables
			}
		}

		fun pruneComposite(c: Composite): Composite {
			val masks = c.maskedBy.filter { it in keptDrawables }
			val maskParts = c.maskedByParts.filter { it in finalKeptParts }
			return if (masks == c.maskedBy && maskParts == c.maskedByParts) c
			else c.copy(maskedBy = masks, maskedByParts = maskParts)
		}

		val prunedParts = ir.parts.filter { it.id in finalKeptParts }.map { part ->
			val children = pruneChildren(part.children)
			val composite = pruneComposite(part.composite)
			if (children == part.children && composite == part.composite) part
			else part.copy(children = children, composite = composite)
		}

		fun pruneRenderGroup(group: RenderGroup, isRoot: Boolean): RenderGroup? {
			if (group.part != null && group.part !in finalKeptParts) return null
			val children = group.children.mapNotNull { node ->
				when (node) {
					is RenderMesh -> node.takeIf { it.id in keptDrawables }
					is RenderGroup -> pruneRenderGroup(node, isRoot = false)
				}
			}
			if (!isRoot && children.isEmpty()) return null
			val composite = group.composite?.let(::pruneComposite)
			return if (children == group.children && composite == group.composite) group
			else group.copy(children = children, composite = composite)
		}

		val prunedDeformers = ir.deformers.filter { it.id in liveTransforms }.map { d ->
			if (d.part == null || d.part in finalKeptParts) d else when (d) {
				is Deformer.Warp -> d.copy(part = null)
				is Deformer.Rotation -> d.copy(part = null)
			}
		}
		val prunedBones = ir.bones.filter { it.id in liveTransforms }.map { b ->
			if (b.part == null || b.part in finalKeptParts) b else b.copy(part = null)
		}
		val prunedVirtualBones = ir.advanced.virtualBones.map { vb ->
			if (vb.part == null || vb.part in finalKeptParts) vb else vb.copy(part = null)
		}
		val prunedAdvanced = if (prunedVirtualBones == ir.advanced.virtualBones) ir.advanced
		else ir.advanced.copy(virtualBones = prunedVirtualBones)
		val prunedGlues = ir.glues.filter { it.meshA in finalKeptMeshes && it.meshB in finalKeptMeshes }
		val prunedBindings = buildMap<String, Int> {
			for ((id, page) in ir.textures.bindings) {
				if (id !in keptDrawables) continue
				val mapped = mapPage(page)
				if (mapped >= 0) put(id, mapped)
			}
		}

		val sharedPages = if (ir.textures.uvsAddressPages) {
			usedPages.filterTo(HashSet()) { it in omittedPages }
		} else {
			emptySet()
		}
		val meshesByPage = if (sharedPages.isEmpty()) emptyMap() else buildMap<Int, MutableList<Mesh>> {
			for (mesh in rawMeshes) {
				val p = resolvedMeshPage(mesh)
				if (p in sharedPages) getOrPut(p) { ArrayList() }.add(mesh)
				val srcPage = mesh.textureSource?.let { rawMeshesById[it] }?.let(::resolvedMeshPage)
				if (srcPage != null && srcPage != p && srcPage in sharedPages) {
					getOrPut(srcPage) { ArrayList() }.add(mesh)
				}
			}
		}
		val slicesByPage = if (sharedPages.isEmpty()) emptyMap() else buildMap<Int, MutableList<SurfaceSlice>> {
			for (slice in rawSlices) {
				val p = resolvedSlicePage(slice)
				if (p in sharedPages) getOrPut(p) { ArrayList() }.add(slice)
				val srcPage = slice.textureSource?.let { rawMeshesById[it] }?.let(::resolvedMeshPage)
				if (srcPage != null && srcPage != p && srcPage in sharedPages) {
					getOrPut(srcPage) { ArrayList() }.add(slice)
				}
			}
		}

		val keptOldPageIndices = if (remapPages) ir.textures.pages.indices.filter { it in usedPages } else ir.textures.pages.indices.toList()
		val prunedPages = keptOldPageIndices.map { oldIdx ->
			val page = ir.textures.pages[oldIdx]
			if (oldIdx in sharedPages) {
				clearDeadAtlasPixels(page, meshesByPage[oldIdx].orEmpty(), slicesByPage[oldIdx].orEmpty(), rawMeshesById)
			} else {
				page
			}
		}
		val prunedTilePages = if (remapPages && ir.textures.tilePages.size == ir.textures.pages.size) {
			ir.textures.tilePages.filterIndexed { i, _ -> i in usedPages }
		} else {
			ir.textures.tilePages
		}
		val prunedTiles = if (!remapPages) ir.textures.tiles else ir.textures.tiles.map { tile ->
			val placement = tile.placement ?: return@map tile
			val mapped = mapPage(placement.page)
			if (mapped >= 0) tile.copy(placement = placement.copy(page = mapped)) else tile.copy(placement = null)
		}
		val prunedTextures = ir.textures.copy(pages = prunedPages, bindings = prunedBindings, tilePages = prunedTilePages, tiles = prunedTiles)
		val prunedRenderRoot = pruneRenderGroup(ir.renderRoot, isRoot = true) ?: RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, emptyList())
		val prunedIr = ir.copy(
			parts = prunedParts,
			rootChildren = pruneChildren(ir.rootChildren),
			rootPart = ir.rootPart?.takeIf { it in finalKeptParts },
			deformers = prunedDeformers,
			bones = prunedBones,
			meshes = prunedMeshes,
			surfaceSlices = prunedSlices,
			glues = prunedGlues,
			renderRoot = prunedRenderRoot,
			textures = prunedTextures,
			advanced = prunedAdvanced,
		)
		return Result(prunedIr, finalKeptParts, finalKeptMeshes, keptSlices, omittedParts, omittedMeshes, omittedSlices)
	}

	/**
	 * Zeros pixels outside the dilated UV triangles of surviving drawables on a shared atlas [page]
	 * and re-encodes deterministically via [PngEncoder]. Returns [page] untouched if its bytes are
	 * not a decodable PNG or if no non-zero pixel is cleared.
	 */
	private fun clearDeadAtlasPixels(
		page: TexturePage,
		meshes: List<Mesh>,
		slices: List<SurfaceSlice>,
		meshesById: Map<String, Mesh>,
	): TexturePage {
		val rawBytes = page.png.shared()
		if (rawBytes.isEmpty()) return page
		val image = try {
			ImageIO.read(ByteArrayInputStream(rawBytes))
		} catch (_: Exception) {
			null
		} ?: return page
		val w = image.width
		val h = image.height
		if (w <= 0 || h <= 0) return page

		val mask = BooleanArray(w * h)
		for (mesh in meshes) {
			val geom = mesh.geometry ?: continue
			rasterizeUvTriangles(mask, w, h, geom.uvs, geom.indices)
		}
		for (slice in slices) {
			val uvs = slice.uvs ?: meshesById[slice.meshId]?.geometry?.uvs ?: continue
			rasterizeUvTriangles(mask, w, h, uvs, slice.indices)
		}

		val dilated = dilateMask(mask, w, h, MASK_DILATION_PX)
		val argb = IntArray(w * h)
		image.getRGB(0, 0, w, h, argb, 0, w)
		var cleared = false
		for (i in argb.indices) {
			if (!dilated[i] && argb[i] != 0) {
				argb[i] = 0
				cleared = true
			}
		}
		if (!cleared) return page
		val encoded = PngEncoder.encode(w, h, argb)
		return page.copy(width = w, height = h, png = Bytes.wrap(encoded))
	}

	private fun rasterizeUvTriangles(mask: BooleanArray, w: Int, h: Int, uvs: Floats, indices: Ints) {
		val triCount = indices.size / 3
		val uvVerts = uvs.size / 2
		val wf = w.toFloat()
		val hf = h.toFloat()
		for (t in 0 until triCount) {
			val ia = indices[t * 3]
			val ib = indices[t * 3 + 1]
			val ic = indices[t * 3 + 2]
			if (ia !in 0 until uvVerts || ib !in 0 until uvVerts || ic !in 0 until uvVerts) continue
			val ax = uvs[ia * 2] * wf
			val ay = uvs[ia * 2 + 1] * hf
			val bx = uvs[ib * 2] * wf
			val by = uvs[ib * 2 + 1] * hf
			val cx = uvs[ic * 2] * wf
			val cy = uvs[ic * 2 + 1] * hf
			if (!ax.isFinite() || !ay.isFinite() || !bx.isFinite() || !by.isFinite() || !cx.isFinite() || !cy.isFinite()) continue

			markEdge(mask, w, h, ax, ay, bx, by)
			markEdge(mask, w, h, bx, by, cx, cy)
			markEdge(mask, w, h, cx, cy, ax, ay)

			val area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
			if (abs(area) <= 1e-6f) continue
			val sign = if (area > 0f) 1f else -1f
			val minX = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, w - 1)
			val maxX = floor(max(ax, max(bx, cx))).toInt().coerceIn(0, w - 1)
			val minY = floor(min(ay, min(by, cy))).toInt().coerceIn(0, h - 1)
			val maxY = floor(max(ay, max(by, cy))).toInt().coerceIn(0, h - 1)
			val e0dx = bx - ax
			val e0dy = by - ay
			val e1dx = cx - bx
			val e1dy = cy - by
			val e2dx = ax - cx
			val e2dy = ay - cy
			for (y in minY..maxY) {
				val py = y + 0.5f
				val row = y * w
				for (x in minX..maxX) {
					if (mask[row + x]) continue
					val px = x + 0.5f
					val e0 = (e0dx * (py - ay) - e0dy * (px - ax)) * sign
					val e1 = (e1dx * (py - by) - e1dy * (px - bx)) * sign
					val e2 = (e2dx * (py - cy) - e2dy * (px - cx)) * sign
					if (e0 >= 0f && e1 >= 0f && e2 >= 0f) {
						mask[row + x] = true
					}
				}
			}
		}
	}

	private fun markEdge(mask: BooleanArray, w: Int, h: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
		val dx = x1 - x0
		val dy = y1 - y0
		val steps = max(1, ceil(max(abs(dx), abs(dy))).toInt())
		for (s in 0..steps) {
			val t = s.toFloat() / steps
			val x = floor(x0 + dx * t).toInt().coerceIn(0, w - 1)
			val y = floor(y0 + dy * t).toInt().coerceIn(0, h - 1)
			mask[y * w + x] = true
		}
	}

	/** Separable box dilation of [mask] by [radius] pixels in O(w * h) time. */
	private fun dilateMask(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
		if (radius <= 0) return mask
		val horiz = BooleanArray(w * h)
		for (y in 0 until h) {
			val row = y * w
			var count = 0
			val initEnd = min(w - 1, radius)
			for (x in 0..initEnd) {
				if (mask[row + x]) count++
			}
			for (x in 0 until w) {
				horiz[row + x] = count > 0
				val leave = x - radius
				if (leave >= 0 && mask[row + leave]) count--
				val enter = x + radius + 1
				if (enter < w && mask[row + enter]) count++
			}
		}
		val out = BooleanArray(w * h)
		for (x in 0 until w) {
			var count = 0
			val initEnd = min(h - 1, radius)
			for (y in 0..initEnd) {
				if (horiz[y * w + x]) count++
			}
			for (y in 0 until h) {
				out[y * w + x] = count > 0
				val leave = y - radius
				if (leave >= 0 && horiz[leave * w + x]) count--
				val enter = y + radius + 1
				if (enter < h && horiz[enter * w + x]) count++
			}
		}
		return out
	}

	/** Maps each drawable id (mesh or surface slice) to the part directly containing it. */
	public fun partByDrawable(ir: RigIR): Map<String, String> = buildMap {
		for (part in ir.parts) {
			for (child in part.children) {
				if (child is ChildRef.MeshRef) put(child.id, part.id)
			}
		}
	}

	/** All parts in [roots] and their transitive descendant parts. */
	public fun partSubtree(ir: RigIR, roots: List<Part>): Set<String> {
		if (roots.isEmpty()) return emptySet()
		val partsById = ir.parts.associateBy { it.id }
		val omitted = LinkedHashSet<String>()
		val pending = ArrayDeque(roots.map { it.id })
		while (pending.isNotEmpty()) {
			val partId = pending.removeFirst()
			if (!omitted.add(partId)) continue
			for (child in partsById[partId]?.children.orEmpty()) {
				if (child is ChildRef.PartRef) pending.addLast(child.id)
			}
		}
		return omitted
	}
}
