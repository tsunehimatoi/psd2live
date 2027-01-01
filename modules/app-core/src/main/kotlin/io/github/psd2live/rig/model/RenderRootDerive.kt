/** Derives the flattened RenderGroup tree from PuppetModel organization hierarchy and part composites. */
package io.github.psd2live.rig.model

fun PuppetModel.withDerivedRenderRoot(): PuppetModel = copy(renderRoot = deriveRenderRoot())

fun PuppetModel.deriveRenderRoot(): RenderGroup {
	val partById = parts.associateBy { it.id }
	val drawableIds = HashSet<DrawableId>(drawables.size + surfaceSlices.size).apply {
		for (d in drawables) add(d.id)
		for (s in surfaceSlices) add(s.id)
	}
	val maskSubtrees by lazy { drawablesByPartSubtree() }

	fun resolvedComposite(part: Part): PartComposite? {
		val composite = part.activeComposite ?: return null
		if (composite.maskedByParts.isEmpty()) {
			return composite
		}
		return composite.copy(maskedBy = flattenedMasks(composite, maskSubtrees), maskedByParts = emptyList())
	}

	fun collect(children: List<OrgChild>, into: ArrayList<RenderNode>) {
		for (child in children.asReversed()) {
			when (child) {
				is OrgChild.Drawable ->
					if (child.id in drawableIds) {
						into.add(RenderDrawable(child.id))
					}

				is OrgChild.Part -> {
					val part = partById[child.id] ?: continue
					if (part.groupMode is PartGroupMode.PassThrough) {
						collect(part.children, into)
					} else {
						val groupChildren = ArrayList<RenderNode>()
						collect(part.children, groupChildren)
						into.add(
							RenderGroup(
								part.id,
								part.drawOrder,
								groupChildren,
								part.channelGrids,
								resolvedComposite(part),
							),
						)
					}
				}
			}
		}
	}

	val rootNodes = ArrayList<RenderNode>()
	collect(rootChildren, rootNodes)
	val root = RenderGroup(null, DEFAULT_DRAW_ORDER, rootNodes)

	val placed = HashSet<DrawableId>()

	fun collectPlaced(node: RenderNode) {
		when (node) {
			is RenderDrawable -> placed.add(node.id)
			is RenderGroup -> node.children.forEach(::collectPlaced)
		}
	}
	collectPlaced(root)
	val missing = (drawables.map { it.id } + surfaceSlices.map { it.id }).filter { it !in placed }.map { RenderDrawable(it) }
	return if (missing.isEmpty()) {
		root
	} else {
		root.copy(children = root.children + missing)
	}
}
