/** Structural diff between a baseline and edited RigIR for incremental export. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.internal.tileLineageRoot
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord

internal enum class ParameterField { NAME, RANGE, KIND, REPEAT }

internal enum class ParameterGroupField { NAME, INITIALLY_OPEN, CHILDREN, LABEL_COLOR }

internal enum class PartField { NAME, VISIBLE, SKETCH, SELECTABLE, GROUP_MODE, DRAW_ORDER, CHILDREN, CHANNELS, COMPOSITE, SHAPES }

internal enum class DeformerField {
	KIND, NAME, PARENT, PART, VISIBLE, SELECTABLE, LATTICE, QUAD_TRANSFORM, BASE_ANGLE, HANDLE_LENGTH,
	GEOMETRY, CHANNELS, STATICS, BLEND_SHAPES,
}

internal enum class DrawableField {
	NAME, PARENT_DEFORMER, BLEND_MODE, ALPHA_BLEND_MODE, MASKED_BY, INVERT_MASK, CULLING, VISIBLE,
	SELECTABLE, USER_DATA, TEXTURE_SOURCE, ATLAS_TILE, MESH_TOPOLOGY, MESH_POSITIONS, MESH_UVS,
	GEOMETRY, CHANNELS, STATICS, BLEND_SHAPES,
}

internal enum class GlueField { PAIRS, CHANNELS, INTENSITY, SHAPES }

internal enum class AtlasTileField { PLACEMENT, METADATA }

internal enum class DocumentField {
	CANVAS_SIZE, WORLD_ORIGIN, PIXELS_PER_UNIT, RUNTIME_TARGET, SOURCE_LAYER_DISPLAY, PARAMETER_ORDER,
	PARAMETER_LINKS, PARAMETER_TREE, ROOT_CHILDREN, ATLAS_PAGES, SOURCE_FILES,
}

internal sealed interface EntityDiff<out TId, out TField> {
	val id: TId
	data class Created<out TId>(override val id: TId) : EntityDiff<TId, Nothing>
	data class Deleted<out TId>(override val id: TId) : EntityDiff<TId, Nothing>
	data class Changed<out TId, TField>(override val id: TId, val fields: Set<TField>) : EntityDiff<TId, TField>
}

internal sealed interface GlueDiff {
	val meshA: String
	val meshB: String
	val ordinal: Int

	data class Created(override val meshA: String, override val meshB: String, override val ordinal: Int) : GlueDiff
	data class Deleted(override val meshA: String, override val meshB: String, override val ordinal: Int) : GlueDiff
	data class Changed(
		override val meshA: String,
		override val meshB: String,
		override val ordinal: Int,
		val fields: Set<GlueField>,
	) : GlueDiff
}

internal data class RigDiff(
	val parameters: List<EntityDiff<String, ParameterField>>,
	val parameterGroups: List<EntityDiff<String, ParameterGroupField>>,
	val parts: List<EntityDiff<String, PartField>>,
	val deformers: List<EntityDiff<String, DeformerField>>,
	val drawables: List<EntityDiff<String, DrawableField>>,
	val glues: List<GlueDiff>,
	val atlasTiles: List<EntityDiff<String, AtlasTileField>>,
	val document: Set<DocumentField>,
) {
	val isEmpty: Boolean
		get() =
			parameters.isEmpty() &&
				parameterGroups.isEmpty() &&
				parts.isEmpty() &&
				deformers.isEmpty() &&
				drawables.isEmpty() &&
				glues.isEmpty() &&
				atlasTiles.isEmpty() &&
				document.isEmpty()
}

internal fun diffRigs(
	baseline: RigIR,
	edited: RigIR,
	baselineSeams: List<CubismSeamRecord> = baseline.glues.map(CubismSeamRecord::fromLegacyGlue),
	editedSeams: List<CubismSeamRecord> = edited.glues.map(CubismSeamRecord::fromLegacyGlue),
): RigDiff =
	RigDiff(
		parameters = diffEntities(baseline.parameters, edited.parameters, Parameter::id, ::parameterFields),
		parameterGroups = diffEntities(
			flattenGroups(baseline.parameterTree),
			flattenGroups(edited.parameterTree),
			ParameterNode.Group::id,
			::parameterGroupFields,
		),
		parts = diffEntities(baseline.parts, edited.parts, Part::id, ::partFields),
		deformers = diffEntities(baseline.deformers, edited.deformers, Deformer::id, ::deformerFields),
		drawables = diffEntities(baseline.meshes, edited.meshes, Mesh::id, ::meshEntityFields),
		glues = diffSeams(baselineSeams, editedSeams),
		atlasTiles = diffAtlasTiles(baseline.textures.tiles, edited.textures.tiles),
		document = documentFields(baseline, edited),
	)

private inline fun <TEntity, TId, TField> diffEntities(
	baselineEntities: List<TEntity>,
	editedEntities: List<TEntity>,
	idOf: (TEntity) -> TId,
	changedFields: (TEntity, TEntity) -> Set<TField>,
): List<EntityDiff<TId, TField>> {
	val baselineById = baselineEntities.associateBy(idOf)
	val editedById = editedEntities.associateBy(idOf)
	val diffs = ArrayList<EntityDiff<TId, TField>>()
	for (baselineEntity in baselineEntities) {
		val entityId = idOf(baselineEntity)
		val editedEntity = editedById[entityId]
		if (editedEntity == null) {
			diffs.add(EntityDiff.Deleted(entityId))
			continue
		}
		if (baselineEntity === editedEntity) continue
		val fields = changedFields(baselineEntity, editedEntity)
		if (fields.isNotEmpty()) diffs.add(EntityDiff.Changed(entityId, fields))
	}
	for (editedEntity in editedEntities) {
		val entityId = idOf(editedEntity)
		if (entityId !in baselineById) diffs.add(EntityDiff.Created(entityId))
	}
	return diffs
}

private fun parameterFields(baseline: Parameter, edited: Parameter): Set<ParameterField> = buildSet {
	if (baseline.name != edited.name) add(ParameterField.NAME)
	if (!floatEq(baseline.min, edited.min) || !floatEq(baseline.max, edited.max) || !floatEq(baseline.default, edited.default)) {
		add(ParameterField.RANGE)
	}
	if (baseline.blend != edited.blend) add(ParameterField.KIND)
	if (baseline.repeat != edited.repeat) add(ParameterField.REPEAT)
}

private fun parameterGroupFields(baseline: ParameterNode.Group, edited: ParameterNode.Group): Set<ParameterGroupField> = buildSet {
	if (baseline.name != edited.name) add(ParameterGroupField.NAME)
	if (baseline.open != edited.open) add(ParameterGroupField.INITIALLY_OPEN)
	if (nodeIdentities(baseline.children) != nodeIdentities(edited.children)) add(ParameterGroupField.CHILDREN)
	if (baseline.label != edited.label) add(ParameterGroupField.LABEL_COLOR)
}

private fun partFields(baseline: Part, edited: Part): Set<PartField> = buildSet {
	if (baseline.name != edited.name) add(PartField.NAME)
	if (baseline.visible != edited.visible) add(PartField.VISIBLE)
	if (baseline.sketch != edited.sketch) add(PartField.SKETCH)
	if (baseline.selectable != edited.selectable) add(PartField.SELECTABLE)
	if (baseline.groupMode != edited.groupMode) add(PartField.GROUP_MODE)
	if (baseline.drawOrder != edited.drawOrder) add(PartField.DRAW_ORDER)
	if (baseline.children != edited.children) add(PartField.CHILDREN)
	if (!channelsEqual(baseline.channels, edited.channels)) add(PartField.CHANNELS)
	if (baseline.composite != edited.composite) add(PartField.COMPOSITE)
	if (!blendShapesEqual(baseline.shapes, edited.shapes, ::partShapeEqual)) add(PartField.SHAPES)
}

private fun deformerFields(baseline: Deformer, edited: Deformer): Set<DeformerField> = buildSet {
	if (baseline::class != edited::class) {
		add(DeformerField.KIND)
		return@buildSet
	}
	if (baseline.name != edited.name) add(DeformerField.NAME)
	if (baseline.parent != edited.parent) add(DeformerField.PARENT)
	if (baseline.part != edited.part) add(DeformerField.PART)
	if (baseline.visible != edited.visible) add(DeformerField.VISIBLE)
	if (baseline.selectable != edited.selectable) add(DeformerField.SELECTABLE)
	when (baseline) {
		is Deformer.Warp -> {
			val editedWarp = edited as Deformer.Warp
			if (baseline.rows != editedWarp.rows || baseline.columns != editedWarp.columns) add(DeformerField.LATTICE)
			if (baseline.bilinear != editedWarp.bilinear) add(DeformerField.QUAD_TRANSFORM)
			if (!gridEquals(baseline.lattice, editedWarp.lattice, ::latticePointsEqual)) add(DeformerField.GEOMETRY)
			if (!floatEq(baseline.opacity, editedWarp.opacity) || baseline.multiply != editedWarp.multiply || baseline.screen != editedWarp.screen) {
				add(DeformerField.STATICS)
			}
			if (!blendShapesEqual(baseline.shapes, editedWarp.shapes, ::latticeShapeEqual)) add(DeformerField.BLEND_SHAPES)
		}
		is Deformer.Rotation -> {
			val editedRotation = edited as Deformer.Rotation
			if (!floatEq(baseline.baseAngle, editedRotation.baseAngle)) add(DeformerField.BASE_ANGLE)
			if (baseline.handleLength != editedRotation.handleLength) add(DeformerField.HANDLE_LENGTH)
			if (!gridEquals(baseline.pivot, editedRotation.pivot, ::pivotEqual)) add(DeformerField.GEOMETRY)
			if (!floatEq(baseline.opacity, editedRotation.opacity) ||
				baseline.multiply != editedRotation.multiply ||
				baseline.screen != editedRotation.screen ||
				baseline.flipX != editedRotation.flipX ||
				baseline.flipY != editedRotation.flipY
			) add(DeformerField.STATICS)
			if (!blendShapesEqual(baseline.shapes, editedRotation.shapes, ::pivotShapeEqual)) add(DeformerField.BLEND_SHAPES)
		}
	}
	if (!channelsEqual(baseline.channels, edited.channels)) add(DeformerField.CHANNELS)
}

private fun diffAtlasTiles(baseline: List<TextureTile>, edited: List<TextureTile>): List<EntityDiff<String, AtlasTileField>> {
	val editedById = edited.associateBy { it.id }
	val editedByRoot = edited.filter { it.replaces != null }.associateBy { tileLineageRoot(it.id) }
	return baseline.mapNotNull { baselineTile ->
		val editedTile = editedById[baselineTile.id] ?: editedByRoot[baselineTile.id] ?: return@mapNotNull null
		val fields = atlasTileFields(baselineTile, editedTile)
		if (fields.isEmpty()) null else EntityDiff.Changed(baselineTile.id, fields)
	}
}

private fun atlasTileFields(baseline: TextureTile, edited: TextureTile): Set<AtlasTileField> = buildSet {
	if (baseline.placement != edited.placement) add(AtlasTileField.PLACEMENT)
	if (baseline.name != edited.name || baseline.width != edited.width || baseline.height != edited.height || baseline.source != edited.source) {
		add(AtlasTileField.METADATA)
	}
}

private fun meshEntityFields(baseline: Mesh, edited: Mesh): Set<DrawableField> = buildSet {
	if (baseline.name != edited.name) add(DrawableField.NAME)
	if (baseline.parent != edited.parent) add(DrawableField.PARENT_DEFORMER)
	if (baseline.blend != edited.blend) add(DrawableField.BLEND_MODE)
	if (baseline.alphaBlend != edited.alphaBlend) add(DrawableField.ALPHA_BLEND_MODE)
	if (baseline.maskedBy != edited.maskedBy) add(DrawableField.MASKED_BY)
	if (baseline.invertMask != edited.invertMask) add(DrawableField.INVERT_MASK)
	if (baseline.culling != edited.culling) add(DrawableField.CULLING)
	if (baseline.visible != edited.visible) add(DrawableField.VISIBLE)
	if (baseline.selectable != edited.selectable) add(DrawableField.SELECTABLE)
	if (baseline.userData != edited.userData) add(DrawableField.USER_DATA)
	if (baseline.textureSource != edited.textureSource) add(DrawableField.TEXTURE_SOURCE)
	val editedTileId = edited.tile
	if (editedTileId != null && baseline.tile?.let(::tileLineageRoot) != tileLineageRoot(editedTileId)) {
		add(DrawableField.ATLAS_TILE)
	}
	addAll(geometryFields(baseline.geometry, edited.geometry))
	if (!gridEquals(restOnlyAsUnkeyed(baseline.offsets), restOnlyAsUnkeyed(edited.offsets), ::meshOffsetsEqual)) {
		add(DrawableField.GEOMETRY)
	}
	if (!channelsEqual(baseline.channels, edited.channels)) add(DrawableField.CHANNELS)
	if (!floatEq(baseline.drawOrder, edited.drawOrder) ||
		!floatEq(baseline.opacity, edited.opacity) ||
		baseline.multiply != edited.multiply ||
		baseline.screen != edited.screen
	) add(DrawableField.STATICS)
	if (!blendShapesEqual(baseline.shapes, edited.shapes, ::meshShapeEqual)) add(DrawableField.BLEND_SHAPES)
}

private fun geometryFields(baseline: MeshGeometry?, edited: MeshGeometry?): Set<DrawableField> {
	if (baseline === edited) return emptySet()
	if (baseline == null || edited == null) return setOf(DrawableField.MESH_TOPOLOGY)
	if (baseline.positions.size / 2 != edited.positions.size / 2 || !baseline.indices.shared().contentEquals(edited.indices.shared())) {
		return setOf(DrawableField.MESH_TOPOLOGY)
	}
	return buildSet {
		if (!baseline.positions.shared().contentEquals(edited.positions.shared())) add(DrawableField.MESH_POSITIONS)
		if (!baseline.uvs.shared().contentEquals(edited.uvs.shared())) add(DrawableField.MESH_UVS)
	}
}

private fun diffSeams(baselineSeams: List<CubismSeamRecord>, editedSeams: List<CubismSeamRecord>): List<GlueDiff> {
	if (baselineSeams === editedSeams) return emptyList()
	val baselineByPair = baselineSeams.groupBy { it.meshA to it.meshB }
	val editedByPair = editedSeams.groupBy { it.meshA to it.meshB }
	val diffs = ArrayList<GlueDiff>()
	for ((pair, baselineList) in baselineByPair) {
		val editedList = editedByPair[pair].orEmpty()
		for (ordinal in baselineList.indices) {
			val editedSeam = editedList.getOrNull(ordinal)
			if (editedSeam == null) {
				diffs.add(GlueDiff.Deleted(pair.first, pair.second, ordinal))
				continue
			}
			val fields = seamFields(baselineList[ordinal], editedSeam)
			if (fields.isNotEmpty()) diffs.add(GlueDiff.Changed(pair.first, pair.second, ordinal, fields))
		}
	}
	for ((pair, editedList) in editedByPair) {
		val baselineCount = baselineByPair[pair].orEmpty().size
		for (ordinal in baselineCount until editedList.size) {
			diffs.add(GlueDiff.Created(pair.first, pair.second, ordinal))
		}
	}
	return diffs
}

private fun seamFields(baseline: CubismSeamRecord, edited: CubismSeamRecord): Set<GlueField> {
	if (baseline === edited) return emptySet()
	return buildSet {
		val pairsEqual = baseline.pairs.size == edited.pairs.size && baseline.pairs.indices.all { i ->
			val b = baseline.pairs[i]; val e = edited.pairs[i]
			b.vertexA == e.vertexA && b.vertexB == e.vertexB && floatEq(b.weightA, e.weightA) && floatEq(b.weightB, e.weightB)
		}
		if (!pairsEqual) add(GlueField.PAIRS)
		if (!channelsEqual(baseline.channels, edited.channels)) add(GlueField.CHANNELS)
		if (!floatEq(baseline.intensity, edited.intensity)) add(GlueField.INTENSITY)
		if (!blendShapesEqual(baseline.shapes, edited.shapes, ::floatEq)) add(GlueField.SHAPES)
	}
}

private fun documentFields(baseline: RigIR, edited: RigIR): Set<DocumentField> = buildSet {
	if (!floatEq(baseline.canvas.width, edited.canvas.width) || !floatEq(baseline.canvas.height, edited.canvas.height)) {
		add(DocumentField.CANVAS_SIZE)
	}
	if (!floatEq(baseline.canvas.originX, edited.canvas.originX) || !floatEq(baseline.canvas.originY, edited.canvas.originY)) {
		add(DocumentField.WORLD_ORIGIN)
	}
	val editedPpu = edited.canvas.pixelsPerUnit?.takeIf { it.isFinite() && it > 0f }
	if (editedPpu != null) {
		val basePpu = baseline.canvas.pixelsPerUnit
		if (basePpu == null || !floatEq(basePpu, editedPpu)) {
			add(DocumentField.PIXELS_PER_UNIT)
		}
	}
	if (baseline.authoring.runtime != edited.authoring.runtime) add(DocumentField.RUNTIME_TARGET)
	if (baseline.authoring.rendersFromSourceLayers != edited.authoring.rendersFromSourceLayers) add(DocumentField.SOURCE_LAYER_DISPLAY)
	if (edited.textures.tiles.isNotEmpty() && baseline.textures.tilePages != edited.textures.tilePages) add(DocumentField.ATLAS_PAGES)
	if (baseline.parameters.map(Parameter::id) != edited.parameters.map(Parameter::id)) add(DocumentField.PARAMETER_ORDER)
	if (baseline.parameterLinks != edited.parameterLinks) add(DocumentField.PARAMETER_LINKS)
	if (nodeIdentities(baseline.parameterTree) != nodeIdentities(edited.parameterTree)) add(DocumentField.PARAMETER_TREE)
	if (baseline.rootChildren != edited.rootChildren) add(DocumentField.ROOT_CHILDREN)
	if (sourceFilesChanged(baseline, edited)) add(DocumentField.SOURCE_FILES)
}

private fun sourceFilesChanged(baseline: RigIR, edited: RigIR): Boolean {
	val baselineById = baseline.authoring.sources.associateBy { it.id }
	return edited.authoring.sources.any { source ->
		val before = baselineById[source.id] ?: return@any false
		before.name != source.name || before.path != source.path || before.lastModified != source.lastModified
	}
}

private fun nodeIdentities(nodes: List<ParameterNode>): List<String> = nodes.map { node ->
	when (node) {
		is ParameterNode.Param -> "p:${node.id}"
		is ParameterNode.Group -> "g:${node.id}"
	}
}

private fun flattenGroups(tree: List<ParameterNode>): List<ParameterNode.Group> {
	val groups = ArrayList<ParameterNode.Group>()
	fun walk(nodes: List<ParameterNode>) {
		for (node in nodes) {
			if (node is ParameterNode.Group) {
				groups.add(node)
				walk(node.children)
			}
		}
	}
	walk(tree)
	return groups
}

private fun floatEq(baseline: Float, edited: Float): Boolean = baseline.toRawBits() == edited.toRawBits()

private fun restOnlyAsUnkeyed(grid: KeyGrid<MeshOffsets>?): KeyGrid<MeshOffsets>? {
	if (grid == null || grid.axes.isNotEmpty() || grid.cells.size != 1) return grid
	val deltas = grid.cells.single().form.deltas.shared()
	return if (deltas.all { it == 0f }) null else grid
}

private fun <F> gridEquals(baseline: KeyGrid<F>?, edited: KeyGrid<F>?, formEqual: (F, F) -> Boolean): Boolean {
	if (baseline === edited) return true
	if (baseline == null || edited == null) return false
	if (baseline.axes.size != edited.axes.size || baseline.cells.size != edited.cells.size) return false
	for (i in baseline.axes.indices) {
		val ba = baseline.axes[i]; val ea = edited.axes[i]
		if (ba.parameter != ea.parameter || !ba.keys.shared().contentEquals(ea.keys.shared())) return false
	}
	val baselineByCoord = HashMap<List<Int>, F>(baseline.cells.size)
	for (cell in baseline.cells) baselineByCoord[cell.coordinate.shared().toList()] = cell.form
	for (cell in edited.cells) {
		val baseForm = baselineByCoord[cell.coordinate.shared().toList()] ?: return false
		if (!formEqual(baseForm, cell.form)) return false
	}
	return true
}

private fun channelsEqual(baseline: Channels, edited: Channels): Boolean {
	if (baseline === edited) return true
	if (baseline.keys != edited.keys) return false
	for ((ch, bg) in baseline) {
		val eg = edited.getValue(ch)
		if (!gridEquals(bg, eg) { b, e -> b == e }) return false
	}
	return true
}

private fun <S : Any> blendShapesEqual(
	baseline: List<BlendBinding<S>>,
	edited: List<BlendBinding<S>>,
	formEqual: (S, S) -> Boolean,
): Boolean {
	if (baseline === edited) return true
	if (baseline.size != edited.size) return false
	for (i in baseline.indices) {
		val bb = baseline[i]; val eb = edited[i]
		if (bb.parameter != eb.parameter || !bb.keys.shared().contentEquals(eb.keys.shared()) ||
			bb.neutralIndex != eb.neutralIndex || bb.limits != eb.limits || bb.shapes.size != eb.shapes.size
		) return false
		for (j in bb.shapes.indices) {
			val bf = bb.shapes[j]; val ef = eb.shapes[j]
			if (bf == null || ef == null) {
				if (bf !== ef) return false
				continue
			}
			if (!formEqual(bf, ef)) return false
		}
	}
	return true
}

private fun meshOffsetsEqual(baseline: MeshOffsets, edited: MeshOffsets): Boolean =
	baseline === edited || baseline.deltas.shared().contentEquals(edited.deltas.shared())

private fun latticePointsEqual(baseline: LatticePoints, edited: LatticePoints): Boolean =
	baseline === edited || baseline.points.shared().contentEquals(edited.points.shared())

private fun pivotEqual(baseline: Pivot, edited: Pivot): Boolean =
	baseline === edited || (floatEq(baseline.x, edited.x) && floatEq(baseline.y, edited.y) && floatEq(baseline.angle, edited.angle) && floatEq(baseline.scale, edited.scale))

private fun meshShapeEqual(baseline: MeshShape, edited: MeshShape): Boolean =
	baseline === edited || (baseline.deltas.shared().contentEquals(edited.deltas.shared()) &&
		floatEq(baseline.drawOrder, edited.drawOrder) && floatEq(baseline.opacity, edited.opacity) &&
		baseline.multiply == edited.multiply && baseline.screen == edited.screen)

private fun latticeShapeEqual(baseline: LatticeShape, edited: LatticeShape): Boolean =
	baseline === edited || (baseline.points.shared().contentEquals(edited.points.shared()) &&
		floatEq(baseline.opacity, edited.opacity) && baseline.multiply == edited.multiply && baseline.screen == edited.screen)

private fun pivotShapeEqual(baseline: PivotShape, edited: PivotShape): Boolean =
	baseline === edited || (floatEq(baseline.x, edited.x) && floatEq(baseline.y, edited.y) &&
		floatEq(baseline.angle, edited.angle) && floatEq(baseline.scale, edited.scale) &&
		baseline.flipX == edited.flipX && baseline.flipY == edited.flipY &&
		floatEq(baseline.opacity, edited.opacity) && baseline.multiply == edited.multiply && baseline.screen == edited.screen)

private fun partShapeEqual(baseline: PartShape, edited: PartShape): Boolean =
	baseline === edited || (floatEq(baseline.drawOrder, edited.drawOrder) && floatEq(baseline.opacity, edited.opacity) &&
		baseline.multiply == edited.multiply && baseline.screen == edited.screen)
