package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*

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
	 * Resolves omitted parts, meshes, and surface slices according to [options], retaining any
	 * hidden mesh still referenced as a clip mask or as the host mesh of a surviving slice, and
	 * compacts [RigIR] so no dangling references or completely unused texture pages remain.
	 */
	public fun filter(ir: RigIR, options: Options): Result {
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

		// Retain hidden meshes (never guide/hidden-part meshes) that still serve as clip masks
		// for surviving drawables/parts or as vertex hosts for surviving surface slices.
		if (omittedMeshes.isNotEmpty() || omittedSlices.isNotEmpty()) {
			var changed = true
			while (changed) {
				changed = false
				for (slice in ir.surfaceSlices) {
					if (slice.id in omittedSlices) continue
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
					if (mesh.id !in omittedMeshes) neededMasks.addAll(mesh.maskedBy)
				}
				for (slice in ir.surfaceSlices) {
					if (slice.id !in omittedSlices) neededMasks.addAll(slice.maskedBy)
				}
				for (part in ir.parts) {
					if (part.id in keptParts) neededMasks.addAll(part.composite.maskedBy)
				}
				for (maskId in neededMasks) {
					if (omittedMeshes[maskId] == OmissionReason.HIDDEN_MESH) {
						omittedMeshes.remove(maskId)
						changed = true
					}
					if (omittedSlices[maskId] == OmissionReason.HIDDEN_MESH) {
						omittedSlices.remove(maskId)
						changed = true
					}
				}
			}
		}

		val keptMeshes = ir.meshes.mapNotNullTo(LinkedHashSet()) { it.id.takeIf { id -> id !in omittedMeshes } }
		val keptSlices = ir.surfaceSlices.mapNotNullTo(LinkedHashSet()) { it.id.takeIf { id -> id !in omittedSlices } }
		if (omittedParts.isEmpty() && omittedMeshes.isEmpty() && omittedSlices.isEmpty()) {
			return Result(ir, keptParts, keptMeshes, keptSlices, omittedParts, omittedMeshes, omittedSlices)
		}

		val keptDrawables = LinkedHashSet<String>(keptMeshes.size + keptSlices.size).apply {
			addAll(keptMeshes)
			addAll(keptSlices)
		}

		// Determine referenced texture pages among surviving drawables and drop completely unused pages.
		val rawMeshes = ir.meshes.filter { it.id in keptMeshes }
		val rawSlices = ir.surfaceSlices.filter { it.id in keptSlices }
		val usedPages = LinkedHashSet<Int>()
		for (mesh in rawMeshes) {
			val page = ir.textures.bindings[mesh.id] ?: mesh.page
			if (page in ir.textures.pages.indices) usedPages += page
		}
		for (slice in rawSlices) {
			val page = ir.textures.bindings[slice.id] ?: slice.page
			if (page in ir.textures.pages.indices) usedPages += page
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
			val texSource = mesh.textureSource?.takeIf { it in keptMeshes }
			if (masks == mesh.maskedBy && page == mesh.page && texSource == mesh.textureSource) mesh
			else mesh.copy(maskedBy = masks, page = page, textureSource = texSource)
		}
		val prunedSlices = rawSlices.map { slice ->
			val masks = slice.maskedBy.filter { it in keptDrawables }
			val page = mapPage(slice.page)
			val part = slice.part?.takeIf { it in keptParts }
			val texSource = slice.textureSource?.takeIf { it in keptMeshes }
			if (masks == slice.maskedBy && page == slice.page && part == slice.part && texSource == slice.textureSource) slice
			else slice.copy(maskedBy = masks, page = page, part = part, textureSource = texSource)
		}

		fun pruneChildren(children: List<ChildRef>): List<ChildRef> = children.filter { child ->
			when (child) {
				is ChildRef.PartRef -> child.id in keptParts
				is ChildRef.MeshRef -> child.id in keptDrawables
			}
		}

		fun pruneComposite(c: Composite): Composite {
			val masks = c.maskedBy.filter { it in keptDrawables }
			val maskParts = c.maskedByParts.filter { it in keptParts }
			return if (masks == c.maskedBy && maskParts == c.maskedByParts) c
			else c.copy(maskedBy = masks, maskedByParts = maskParts)
		}

		val prunedParts = ir.parts.filter { it.id in keptParts }.map { part ->
			val children = pruneChildren(part.children)
			val composite = pruneComposite(part.composite)
			if (children == part.children && composite == part.composite) part
			else part.copy(children = children, composite = composite)
		}

		fun pruneRenderGroup(group: RenderGroup): RenderGroup? {
			if (group.part != null && group.part !in keptParts) return null
			val children = group.children.mapNotNull { node ->
				when (node) {
					is RenderMesh -> node.takeIf { it.id in keptDrawables }
					is RenderGroup -> pruneRenderGroup(node)
				}
			}
			val composite = group.composite?.let(::pruneComposite)
			return if (children == group.children && composite == group.composite) group
			else group.copy(children = children, composite = composite)
		}

		val prunedDeformers = ir.deformers.map { d ->
			if (d.part == null || d.part in keptParts) d else when (d) {
				is Deformer.Warp -> d.copy(part = null)
				is Deformer.Rotation -> d.copy(part = null)
			}
		}
		val prunedBones = ir.bones.map { b ->
			if (b.part == null || b.part in keptParts) b else b.copy(part = null)
		}
		val prunedGlues = ir.glues.filter { it.meshA in keptMeshes && it.meshB in keptMeshes }
		val prunedBindings = buildMap<String, Int> {
			for ((id, page) in ir.textures.bindings) {
				if (id !in keptDrawables) continue
				val mapped = mapPage(page)
				if (mapped >= 0) put(id, mapped)
			}
		}
		val prunedPages = if (remapPages) ir.textures.pages.filterIndexed { i, _ -> i in usedPages } else ir.textures.pages
		val prunedTextures = ir.textures.copy(pages = prunedPages, bindings = prunedBindings)
		val prunedRenderRoot = pruneRenderGroup(ir.renderRoot) ?: RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, emptyList())
		val prunedIr = ir.copy(
			parts = prunedParts,
			rootChildren = pruneChildren(ir.rootChildren),
			rootPart = ir.rootPart?.takeIf { it in keptParts },
			deformers = prunedDeformers,
			bones = prunedBones,
			meshes = prunedMeshes,
			surfaceSlices = prunedSlices,
			glues = prunedGlues,
			renderRoot = prunedRenderRoot,
			textures = prunedTextures,
		)
		return Result(prunedIr, keptParts, keptMeshes, keptSlices, omittedParts, omittedMeshes, omittedSlices)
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
