package io.github.psd2live.rig.edit

import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.rig.model.*
import io.github.psd2live.rig.eval.RotationXform
import io.github.psd2live.rig.eval.rotationXform
import io.github.psd2live.rig.eval.warpApply

fun PuppetModel.withPartVisibility(id: PartId, visible: Boolean): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].isVisible == visible) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(isVisible = visible)
	return copy(parts = updated)
}

fun PuppetModel.withDrawableVisibility(id: DrawableId, visible: Boolean): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].isVisible == visible) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(isVisible = visible)
	return copy(drawables = updated)
}

fun PuppetModel.withPartName(id: PartId, name: String): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].name == name) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(name = name)
	return copy(parts = updated)
}

fun PuppetModel.withDrawableName(id: DrawableId, name: String): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].name == name) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(name = name)
	return copy(drawables = updated)
}

fun PuppetModel.withDeformerName(id: DeformerId, name: String): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0 || deformers[index].name == name) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] =
		when (val deformer = updated[index]) {
			is Deformer.Warp -> deformer.copy(name = name)
			is Deformer.Rotation -> deformer.copy(name = name)
		}
	return copy(deformers = updated)
}

fun PuppetModel.withPartSelectable(id: PartId, selectable: Boolean): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].isSelectable == selectable) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(isSelectable = selectable)
	return copy(parts = updated)
}

fun PuppetModel.withDrawableSelectable(id: DrawableId, selectable: Boolean): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].isSelectable == selectable) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(isSelectable = selectable)
	return copy(drawables = updated)
}

fun PuppetModel.withDeformerSelectable(id: DeformerId, selectable: Boolean): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0 || deformers[index].isSelectable == selectable) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] =
		when (val deformer = updated[index]) {
			is Deformer.Warp -> deformer.copy(isSelectable = selectable)
			is Deformer.Rotation -> deformer.copy(isSelectable = selectable)
		}
	return copy(deformers = updated)
}

fun PuppetModel.withMeshPositions(id: DrawableId, newPositions: FloatArray): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0) {
		return this
	}
	val mesh = drawables[index].mesh
	if (mesh == null || newPositions === mesh.positions || newPositions.size != mesh.positions.size) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(mesh = DrawableMesh(newPositions, mesh.uvs, mesh.indices))
	return copy(drawables = updated)
}

fun PuppetModel.withMeshUvs(id: DrawableId, newUvs: FloatArray): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0) {
		return this
	}
	val mesh = drawables[index].mesh
	if (mesh == null || newUvs === mesh.uvs || newUvs.size != mesh.uvs.size) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(mesh = DrawableMesh(mesh.positions, newUvs, mesh.indices))
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableBlendMode(id: DrawableId, mode: BlendMode): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].blendMode == mode) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(blendMode = mode)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableAlphaBlendMode(id: DrawableId, mode: AlphaBlendMode): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].alphaBlendMode == mode) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(alphaBlendMode = mode)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableCulling(id: DrawableId, culling: Boolean): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].culling == culling) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(culling = culling)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableUserData(id: DrawableId, userData: String): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].userData == userData) return this
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(userData = userData)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableOpacity(id: DrawableId, opacity: Float): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].opacity == opacity) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(opacity = opacity)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableDrawOrder(id: DrawableId, drawOrder: Float): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].drawOrder == drawOrder) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(drawOrder = drawOrder)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableMultiplyColor(id: DrawableId, color: ColorRgb): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].multiplyColor == color) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(multiplyColor = color)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableScreenColor(id: DrawableId, color: ColorRgb): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].screenColor == color) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(screenColor = color)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableInvertMask(id: DrawableId, invert: Boolean): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].invertMask == invert) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(invertMask = invert)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableParentDeformer(id: DrawableId, parentDeformerId: DeformerId?): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].parentDeformerId == parentDeformerId) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(parentDeformerId = parentDeformerId)
	return copy(drawables = updated)
}

fun PuppetModel.withDrawableMaskedBy(id: DrawableId, maskedBy: List<DrawableId>): PuppetModel {
	val index = drawables.indexOfFirst { drawable -> drawable.id == id }
	if (index < 0 || drawables[index].maskedBy == maskedBy) {
		return this
	}
	val updated = drawables.toMutableList()
	updated[index] = updated[index].copy(maskedBy = maskedBy)
	return copy(drawables = updated)
}

fun PuppetModel.withDeformerPart(id: DeformerId, partId: PartId?): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0 || deformers[index].partId == partId) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] =
		when (val deformer = updated[index]) {
			is Deformer.Warp -> deformer.copy(partId = partId)
			is Deformer.Rotation -> deformer.copy(partId = partId)
		}
	return copy(deformers = updated)
}

fun PuppetModel.withDeformerOpacity(id: DeformerId, opacity: Float): PuppetModel =
	withDeformerRewritten(id, { deformer -> deformer.opacity == opacity }) { deformer ->
		when (deformer) {
			is Deformer.Warp -> deformer.copy(opacity = opacity)
			is Deformer.Rotation -> deformer.copy(opacity = opacity)
		}
	}

fun PuppetModel.withDeformerMultiplyColor(id: DeformerId, color: ColorRgb): PuppetModel =
	withDeformerRewritten(id, { deformer -> deformer.multiplyColor == color }) { deformer ->
		when (deformer) {
			is Deformer.Warp -> deformer.copy(multiplyColor = color)
			is Deformer.Rotation -> deformer.copy(multiplyColor = color)
		}
	}

fun PuppetModel.withDeformerScreenColor(id: DeformerId, color: ColorRgb): PuppetModel =
	withDeformerRewritten(id, { deformer -> deformer.screenColor == color }) { deformer ->
		when (deformer) {
			is Deformer.Warp -> deformer.copy(screenColor = color)
			is Deformer.Rotation -> deformer.copy(screenColor = color)
		}
	}

fun PuppetModel.withDeformerFlipX(id: DeformerId, flip: Boolean): PuppetModel =
	withDeformerRewritten(id, { deformer -> deformer !is Deformer.Rotation || deformer.flipX == flip }) { deformer ->
		(deformer as Deformer.Rotation).copy(flipX = flip)
	}

fun PuppetModel.withDeformerFlipY(id: DeformerId, flip: Boolean): PuppetModel =
	withDeformerRewritten(id, { deformer -> deformer !is Deformer.Rotation || deformer.flipY == flip }) { deformer ->
		(deformer as Deformer.Rotation).copy(flipY = flip)
	}

private inline fun PuppetModel.withDeformerRewritten(
	id: DeformerId,
	isNoOp: (Deformer) -> Boolean,
	rewrite: (Deformer) -> Deformer,
): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0 || isNoOp(deformers[index])) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] = rewrite(updated[index])
	return copy(deformers = updated)
}

fun PuppetModel.withDeformerBaseAngle(id: DeformerId, angle: Float): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0) {
		return this
	}
	val deformer = deformers[index]
	if (deformer !is Deformer.Rotation || deformer.baseAngle == angle) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] = deformer.copy(baseAngle = angle)
	return copy(deformers = updated)
}

fun PuppetModel.withDeformerQuadTransform(id: DeformerId, quad: Boolean): PuppetModel {
	val index = deformers.indexOfFirst { deformer -> deformer.id == id }
	if (index < 0) {
		return this
	}
	val deformer = deformers[index]
	if (deformer !is Deformer.Warp || deformer.isQuadTransform == quad) {
		return this
	}
	val updated = deformers.toMutableList()
	updated[index] = deformer.copy(isQuadTransform = quad)
	return copy(deformers = updated)
}

fun PuppetModel.withPartSketch(id: PartId, sketch: Boolean): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].isSketch == sketch) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(isSketch = sketch)
	return copy(parts = updated)
}

fun PuppetModel.withPartDrawOrder(id: PartId, order: Int): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].drawOrder == order) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(drawOrder = order)
	return copy(parts = updated).withDerivedRenderRoot()
}

fun PuppetModel.withPartGroupMode(id: PartId, mode: PartGroupMode): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].groupMode == mode) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(groupMode = mode)
	return copy(parts = updated).withDerivedRenderRoot()
}

fun PuppetModel.withPartComposite(id: PartId, composite: PartComposite): PuppetModel {
	val index = parts.indexOfFirst { part -> part.id == id }
	if (index < 0 || parts[index].composite == composite) {
		return this
	}
	val updated = parts.toMutableList()
	updated[index] = updated[index].copy(composite = composite)
	return copy(parts = updated).withDerivedRenderRoot()
}

fun PuppetModel.withCanvasSize(width: Float, height: Float): PuppetModel {
	if (canvasWidth == width && canvasHeight == height) {
		return this
	}
	return copy(canvasWidth = width, canvasHeight = height)
}

fun PuppetModel.withWorldOrigin(x: Float, y: Float): PuppetModel {
	if (worldOriginX == x && worldOriginY == y) {
		return this
	}
	return copy(worldOriginX = x, worldOriginY = y)
}

fun PuppetModel.withRuntimeTarget(target: RuntimeTarget): PuppetModel {
	if (runtimeTarget == target) {
		return this
	}
	return copy(runtimeTarget = target)
}

fun PuppetModel.withSourceLayerDisplay(fromSourceLayers: Boolean): PuppetModel {
	if (rendersFromSourceLayers == fromSourceLayers) {
		return this
	}
	return copy(rendersFromSourceLayers = fromSourceLayers)
}

private fun PuppetModel.containsOrgChild(child: OrgChild): Boolean =
	child in rootChildren || parts.any { child in it.children }

private fun List<OrgChild>.withChildInsertedBefore(child: OrgChild, before: OrgChild?): List<OrgChild> {
	val result = toMutableList()
	val insertAt = before?.let { result.indexOf(it) }?.takeIf { it >= 0 } ?: result.size
	result.add(insertAt, child)
	return result
}

fun PuppetModel.withOrgChildMoved(child: OrgChild, newParentId: PartId?, before: OrgChild?): PuppetModel {
	if (!containsOrgChild(child)) {
		return this
	}
	if (child is OrgChild.Part && newParentId != null && newParentId in partSelfAndDescendants(child.id)) {
		return this
	}
	val detachedRoot = rootChildren.filter { it != child }
	val detachedParts = parts.map { part -> if (child in part.children) part.copy(children = part.children - child) else part }
	val newRoot: List<OrgChild>
	val newParts: List<Part>
	if (newParentId == null) {
		newRoot = detachedRoot.withChildInsertedBefore(child, before)
		newParts = detachedParts
	} else {
		newRoot = detachedRoot
		newParts =
			detachedParts.map { part ->
				if (part.id == newParentId) part.copy(children = part.children.withChildInsertedBefore(child, before)) else part
			}
	}
	if (newRoot == rootChildren && newParts == parts) {
		return this
	}
	return copy(rootChildren = newRoot, parts = newParts).withDerivedRenderRoot()
}

private fun Deformer.withParent(newParent: DeformerId?): Deformer =
	when (this) {
		is Deformer.Warp -> copy(parent = newParent)
		is Deformer.Rotation -> copy(parent = newParent)
	}

fun PuppetModel.withDeformerMoved(id: DeformerId, newParentId: DeformerId?, beforeId: DeformerId?): PuppetModel {
	val deformer = deformers.firstOrNull { it.id == id } ?: return this
	if (newParentId != null && newParentId in deformerSelfAndDescendants(id)) {
		return this
	}
	val moved = deformer.withParent(newParentId)
	val without = deformers.filter { it.id != id }.toMutableList()
	val insertAt = beforeId?.let { target -> without.indexOfFirst { it.id == target } }?.takeIf { it >= 0 } ?: without.size
	without.add(insertAt, moved)
	return copy(deformers = without)
}

private fun Deformer.reparentedTo(newParent: DeformerId?): Deformer =
	when (this) {
		is Deformer.Warp -> copy(parent = newParent)
		is Deformer.Rotation -> copy(parent = newParent)
	}

private fun Deformer.reboundToPart(newPart: PartId?): Deformer =
	when (this) {
		is Deformer.Warp -> copy(partId = newPart)
		is Deformer.Rotation -> copy(partId = newPart)
	}

private fun PuppetModel.removingDrawables(ids: Set<DrawableId>): PuppetModel {
	if (ids.isEmpty()) {
		return this
	}
	val droppedSlices = surfaceSlices.filter { slice -> slice.id in ids || slice.meshId in ids }.mapTo(HashSet()) { it.id }
	val allRemoved = if (droppedSlices.isEmpty()) ids else ids + droppedSlices
	val remaining =
		drawables.filterNot { drawable -> drawable.id in allRemoved }
			.map { drawable ->
				val cleanedMasks = drawable.maskedBy.filterNot { maskId -> maskId in allRemoved }
				if (cleanedMasks.size != drawable.maskedBy.size) drawable.copy(maskedBy = cleanedMasks) else drawable
			}
	val remainingSlices =
		surfaceSlices.filterNot { slice -> slice.id in allRemoved }
			.map { slice ->
				val cleanedMasks = slice.maskedBy.filterNot { maskId -> maskId in allRemoved }
				if (cleanedMasks.size != slice.maskedBy.size) slice.copy(maskedBy = cleanedMasks) else slice
			}
	val cleanedGlues = glues.filterNot { glue -> glue.meshA in allRemoved || glue.meshB in allRemoved }
	val cleanedRoot = rootChildren.filterNot { child -> child is OrgChild.Drawable && child.id in allRemoved }
	val cleanedParts =
		parts.map { part ->
			val kids = part.children.filterNot { child -> child is OrgChild.Drawable && child.id in allRemoved }
			if (kids.size != part.children.size) part.copy(children = kids) else part
		}
	return copy(
		drawables = remaining,
		surfaceSlices = remainingSlices,
		glues = cleanedGlues,
		rootChildren = cleanedRoot,
		parts = cleanedParts,
	)
}

fun PuppetModel.withDrawablesDeleted(ids: Set<DrawableId>): PuppetModel {
	if (drawables.none { it.id in ids } && surfaceSlices.none { it.id in ids || it.meshId in ids }) {
		return this
	}
	return removingDrawables(ids).withDerivedRenderRoot()
}

fun PuppetModel.withDrawableDeleted(id: DrawableId): PuppetModel = withDrawablesDeleted(setOf(id))

private fun interface LocalPointMap {
	fun map(x: Float, y: Float, out: FloatArray)
}

private fun restWarpMapper(warp: Deformer.Warp, defaultValue: (ParameterId) -> Float): LocalPointMap? {
	val points = warpControlPointsAt(warp.geometryGrid, defaultValue) ?: return null
	val cols = warp.columns
	val rows = warp.rows
	val bilinear = warp.isQuadTransform
	val scratch = FloatArray(2)
	return LocalPointMap { x, y, out ->
		warpApply(points, cols, rows, bilinear, x, y, scratch, 0)
		out[0] = scratch[0]
		out[1] = scratch[1]
	}
}

private fun restRotationMapper(rotation: Deformer.Rotation, defaultValue: (ParameterId) -> Float): LocalPointMap? {
	val form = rotationFormAt(rotation.geometryGrid, defaultValue) ?: return null
	val xform: RotationXform = rotationXform(
		rotation.baseAngle + form.angle, form.scale,
		rotation.channelGrids.flagAt(FormChannel.FLIP_X, rotation.flipX, defaultValue),
		rotation.channelGrids.flagAt(FormChannel.FLIP_Y, rotation.flipY, defaultValue), form.originX, form.originY,
	)
	return LocalPointMap { x, y, out -> xform.apply(x, y, out, 0) }
}

private fun restLocalMapper(deformer: Deformer, defaultValue: (ParameterId) -> Float): LocalPointMap? =
	when (deformer) {
		is Deformer.Warp -> restWarpMapper(deformer, defaultValue)
		is Deformer.Rotation -> restRotationMapper(deformer, defaultValue)
	}

private fun mapInterleaved(points: FloatArray, mapper: LocalPointMap): FloatArray {
	val out = FloatArray(points.size)
	val scratch = FloatArray(2)
	for (i in 0 until points.size / 2) {
		mapper.map(points[i * 2], points[i * 2 + 1], scratch)
		out[i * 2] = scratch[0]
		out[i * 2 + 1] = scratch[1]
	}
	return out
}

private fun mapDeltas(base: FloatArray, deltas: FloatArray, mapper: LocalPointMap): FloatArray {
	val out = FloatArray(deltas.size)
	val scratchBase = FloatArray(2)
	val scratchAbs = FloatArray(2)
	val count = minOf(base.size, deltas.size) / 2
	for (i in 0 until count) {
		val bx = base[i * 2]
		val by = base[i * 2 + 1]
		mapper.map(bx, by, scratchBase)
		mapper.map(bx + deltas[i * 2], by + deltas[i * 2 + 1], scratchAbs)
		out[i * 2] = scratchAbs[0] - scratchBase[0]
		out[i * 2 + 1] = scratchAbs[1] - scratchBase[1]
	}
	return out
}

private fun mapDrawableThrough(drawable: Drawable, grandParent: DeformerId?, mapper: LocalPointMap?): Drawable {
	val mesh = drawable.mesh
	if (mapper == null || mesh == null) {
		return drawable.copy(parentDeformerId = grandParent)
	}
	val newBase = mapInterleaved(mesh.positions, mapper)
	val newGrid = drawable.geometryGrid?.let { grid ->
		KeyformGrid(
			grid.axes,
			grid.cells.map { cell ->
				KeyformCell(cell.coordinate, MeshDeltaForm(mapDeltas(mesh.positions, cell.form.positionDeltas, mapper)))
			},
		)
	}
	val newBlends = drawable.blendShapes.map { binding ->
		binding.copy(
			forms = binding.forms.map { form ->
				form?.let {
					MeshForm(
						mapDeltas(mesh.positions, it.positionDeltas, mapper),
						it.drawOrder,
						it.opacity,
						it.multiplyColor,
						it.screenColor,
					)
				}
			},
		)
	}
	return drawable.copy(
		parentDeformerId = grandParent,
		mesh = DrawableMesh(newBase, mesh.uvs, mesh.indices),
		geometryGrid = newGrid,
		blendShapes = newBlends,
	)
}

private fun mapDeformerThrough(
	deformer: Deformer,
	grandParent: DeformerId?,
	mapper: LocalPointMap?,
	deletedRotation: Deformer.Rotation?,
	defaultValue: (ParameterId) -> Float,
): Deformer {
	val reparented = deformer.reparentedTo(grandParent)
	if (mapper == null) return reparented
	return when (reparented) {
		is Deformer.Warp -> {
			val grid = reparented.geometryGrid ?: return reparented
			reparented.copy(
				geometryGrid = KeyformGrid(
					grid.axes,
					grid.cells.map { cell ->
						KeyformCell(cell.coordinate, WarpLatticeForm(mapInterleaved(cell.form.controlPoints, mapper)))
					},
				),
				blendShapes = reparented.blendShapes.map { binding ->
					binding.copy(
						forms = binding.forms.map { form ->
							form?.let {
								WarpForm(
									mapInterleaved(it.controlPoints, mapper),
									it.opacity,
									it.multiplyColor,
									it.screenColor,
								)
							}
						},
					)
				},
			)
		}
		is Deformer.Rotation -> {
			val rest = deletedRotation?.let { rotationFormAt(it.geometryGrid, defaultValue) }
			val parentFlipY = deletedRotation?.let {
				it.channelGrids.flagAt(FormChannel.FLIP_Y, it.flipY, defaultValue)
			} == true
			val parentAngle = (deletedRotation?.baseAngle ?: 0f) + (rest?.angle ?: 0f) + (if (parentFlipY) 180f else 0f)
			val parentScale = rest?.scale ?: 1f
			val grid = reparented.geometryGrid
			reparented.copy(
				baseAngle = parentAngle + reparented.baseAngle,
				geometryGrid = grid?.let {
					KeyformGrid(
						it.axes,
						it.cells.map { cell ->
							val scratch = FloatArray(2)
							mapper.map(cell.form.originX, cell.form.originY, scratch)
							KeyformCell(
								cell.coordinate,
								RotationPivotForm(
									scratch[0],
									scratch[1],
									cell.form.angle,
									cell.form.scale * parentScale,
								),
							)
						},
					)
				},
				blendShapes = reparented.blendShapes.map { binding ->
					binding.copy(
						forms = binding.forms.map { form ->
							form?.let {
								val scratch = FloatArray(2)
								mapper.map(it.originX, it.originY, scratch)
								RotationForm(
									scratch[0],
									scratch[1],
									it.angle,
									it.scale * parentScale,
									it.flipX,
									it.flipY,
									it.opacity,
									it.multiplyColor,
									it.screenColor,
								)
							}
						},
					)
				},
			)
		}
	}
}

fun PuppetModel.withDeformerDeleted(id: DeformerId): PuppetModel {
	val deformer = deformers.firstOrNull { it.id == id } ?: return this
	val grandParent = deformer.parent
	val defaults = parameters.associate { it.id to it.default }
	val defaultValue: (ParameterId) -> Float = { defaults[it] ?: 0f }
	val mapper = restLocalMapper(deformer, defaultValue)
	val deletedRotation = deformer as? Deformer.Rotation
	val updatedDeformers =
		deformers.filter { it.id != id }
			.map { other ->
				if (other.parent == id) mapDeformerThrough(other, grandParent, mapper, deletedRotation, defaultValue) else other
			}
	val updatedDrawables =
		drawables.map { drawable ->
			if (drawable.parentDeformerId == id) mapDrawableThrough(drawable, grandParent, mapper) else drawable
		}
	return copy(deformers = updatedDeformers, drawables = updatedDrawables).withDerivedRenderRoot()
}

private fun PuppetModel.partSubtreeIds(id: PartId): Set<PartId> {
	val partById = parts.associateBy { it.id }
	val subtree = LinkedHashSet<PartId>()
	val stack = ArrayDeque<PartId>()
	stack.add(id)
	while (stack.isNotEmpty()) {
		val next = stack.removeLast()
		if (!subtree.add(next)) {
			continue
		}
		partById[next]?.children?.forEach { child -> if (child is OrgChild.Part) stack.add(child.id) }
	}
	return subtree
}

fun PuppetModel.withPartDeleted(id: PartId, cascade: Boolean): PuppetModel {
	val part = parts.firstOrNull { it.id == id } ?: return this
	val partRef = OrgChild.Part(id)
	val grandParentId = parts.firstOrNull { partRef in it.children }?.id
	return if (cascade) {
		val subtree = partSubtreeIds(id)
		val doomedDrawables =
			parts.filter { it.id in subtree }
				.flatMap { it.children }
				.filterIsInstance<OrgChild.Drawable>()
				.map { it.id }
				.toSet()
		val remainingParts =
			parts.filterNot { it.id in subtree }
				.map { candidate -> if (partRef in candidate.children) candidate.copy(children = candidate.children - partRef) else candidate }
		val cleanedRoot = rootChildren.filter { it != partRef }
		val cleanedDeformers =
			deformers.map { deformer ->
				if (deformer.partId != null && deformer.partId in subtree) deformer.reboundToPart(null) else deformer
			}
		copy(parts = remainingParts, rootChildren = cleanedRoot, deformers = cleanedDeformers)
			.removingDrawables(doomedDrawables)
			.copy(rootPartId = if (rootPartId != null && rootPartId in subtree) null else rootPartId)
			.withDerivedRenderRoot()
	} else {
		fun splice(children: List<OrgChild>): List<OrgChild> = children.flatMap { if (it == partRef) part.children else listOf(it) }
		val cleanedRoot = splice(rootChildren)
		val remainingParts = parts.filterNot { it.id == id }.map { it.copy(children = splice(it.children)) }
		val cleanedDeformers = deformers.map { deformer -> if (deformer.partId == id) deformer.reboundToPart(grandParentId) else deformer }
		copy(
			parts = remainingParts,
			rootChildren = cleanedRoot,
			deformers = cleanedDeformers,
			rootPartId = if (rootPartId == id) grandParentId else rootPartId,
		).withDerivedRenderRoot()
	}
}
