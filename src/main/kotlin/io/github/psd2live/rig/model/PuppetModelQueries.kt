package io.github.psd2live.rig.model

fun PuppetModel.pickableIndicesByDrawable(): Map<DrawableId, IntArray> =
	visibleDrawableIds().let { shownIds ->
		drawables
			.filter { drawable -> drawable.id in shownIds }
			.mapNotNull { drawable ->
				drawable.mesh?.takeIf { it.indices.isNotEmpty() }?.let { drawable.id to it.indices }
			}
			.toMap()
	}

fun PuppetModel.pickableUvsByDrawable(): Map<DrawableId, FloatArray> =
	visibleDrawableIds().let { shownIds ->
		drawables
			.filter { drawable -> drawable.id in shownIds }
			.mapNotNull { drawable ->
				drawable.mesh?.takeIf { it.indices.isNotEmpty() }?.let { drawable.id to it.uvs }
			}
			.toMap()
	}

fun PuppetModel.partNameByDrawable(): Map<DrawableId, String> =
	parts.associate { part -> part.id to part.name }.let { partNameById ->
		val ownerByDrawable = partByDrawable()
		drawables
			.mapNotNull { drawable ->
				ownerByDrawable[drawable.id]?.let { partId -> partNameById[partId]?.let { name -> drawable.id to name } }
			}
			.toMap()
	}

fun PuppetModel.atlasKeyByDrawable(): Map<DrawableId, String> =
	drawables.associate { drawable -> drawable.id to (drawable.textureSourceId ?: drawable.id).raw }

fun PuppetModel.atlasBindingFor(drawable: Drawable): DrawableLayerBinding? =
	drawable.atlasTileId?.let { tileId -> atlasBindingForTile(tileId) }

fun PuppetModel.drawableIdsByAtlasTile(): Map<AtlasTileId, List<DrawableId>> {
	val byTile = LinkedHashMap<AtlasTileId, MutableList<DrawableId>>()
	for (drawable in drawables) {
		val tileId = drawable.atlasTileId ?: continue
		byTile.getOrPut(tileId) { ArrayList() }.add(drawable.id)
	}
	return byTile
}

fun PuppetModel.atlasBindingForTile(tileId: AtlasTileId): DrawableLayerBinding? = atlas.bindingForTile(tileId)

fun PuppetAtlas.bindingForTile(tileId: AtlasTileId): DrawableLayerBinding? {
	val tile = tileById[tileId] ?: return null
	val placement = tile.placement?.takeIf { storedUvsAddressPages }
	val page = placement?.let { packed -> pages.getOrNull(packed.pageIndex) }
	if (placement != null && page == null) {
		return null
	}
	return DrawableLayerBinding(tile.id.raw, placement, page?.width ?: 0, page?.height ?: 0)
}

fun PuppetAtlas.storedToArtAffineForTile(tileId: AtlasTileId): FloatArray? {
	val tile = tileById[tileId] ?: return null
	val binding = bindingForTile(tileId) ?: return null
	return layerUvAffineOf(binding, tile.width, tile.height)
}

fun PuppetModel.drawablesByPartSubtree(): Map<PartId, List<DrawableId>> {
	val partById = parts.associateBy { part -> part.id }
	val collected = HashMap<PartId, List<DrawableId>>(parts.size)

	fun collect(partId: PartId, guard: MutableSet<PartId>): List<DrawableId> {
		collected[partId]?.let { return it }
		if (!guard.add(partId)) {
			return emptyList()
		}
		val part = partById[partId]
		val gathered =
			if (part == null) {
				emptyList()
			} else {
				val into = ArrayList<DrawableId>()
				for (child in part.children) {
					when (child) {
						is OrgChild.Drawable -> into.add(child.id)
						is OrgChild.Part -> into.addAll(collect(child.id, guard))
					}
				}
				into
			}
		guard.remove(partId)
		collected[partId] = gathered
		return gathered
	}

	for (part in parts) {
		collect(part.id, mutableSetOf())
	}
	return collected
}

fun PuppetModel.parentPartByPart(): Map<PartId, PartId> {
	val parentOf = HashMap<PartId, PartId>(parts.size)
	for (part in parts) {
		for (child in part.children) {
			if (child is OrgChild.Part) {
				parentOf[child.id] = part.id
			}
		}
	}
	return parentOf
}

fun PuppetModel.partSelfAndDescendants(id: PartId): Set<PartId> {
	val partById = parts.associateBy { part -> part.id }
	val collected = LinkedHashSet<PartId>()

	fun walk(current: PartId) {
		if (!collected.add(current)) {
			return
		}
		partById[current]?.children?.forEach { child ->
			if (child is OrgChild.Part) {
				walk(child.id)
			}
		}
	}
	walk(id)
	return collected
}

fun PuppetModel.deformerSelfAndDescendants(id: DeformerId): Set<DeformerId> {
	val childrenByParent = deformers.groupBy { deformer -> deformer.parent }
	val collected = LinkedHashSet<DeformerId>()

	fun walk(current: DeformerId) {
		if (!collected.add(current)) {
			return
		}
		childrenByParent[current]?.forEach { child -> walk(child.id) }
	}
	walk(id)
	return collected
}

fun flattenedMasks(composite: PartComposite, subtrees: Map<PartId, List<DrawableId>>): List<DrawableId> {
	if (composite.maskedByParts.isEmpty()) {
		return composite.maskedBy
	}
	val expanded = composite.maskedByParts.flatMap { maskPartId -> subtrees[maskPartId].orEmpty() }
	return (composite.maskedBy + expanded).distinct()
}

fun PuppetModel.withPartMasksFlattened(): PuppetModel {
	if (parts.none { part -> part.composite.maskedByParts.isNotEmpty() }) {
		return this
	}
	val subtrees = drawablesByPartSubtree()
	val flattened =
		parts.map { part ->
			val composite = part.composite
			if (composite.maskedByParts.isEmpty()) {
				part
			} else {
				part.copy(
					composite = composite.copy(maskedBy = flattenedMasks(composite, subtrees), maskedByParts = emptyList()),
				)
			}
		}
	return copy(parts = flattened).withDerivedRenderRoot()
}

fun Drawable.displayMultiplyColor(): ColorRgb = multiplyColor

fun Drawable.displayScreenColor(): ColorRgb = screenColor
