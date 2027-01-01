/** Internal RigIR helpers for render-root derivation, UV affines, KeyGrid indexing, interpolation, and channel compaction. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.model.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal const val EPS_KEY: Float = 1e-5f
internal const val EPS_SPAN: Float = 1.5e-5f

internal enum class ChannelValueKind { SCALAR, COLOR, FLAG }

internal val Channel.valueKind: ChannelValueKind
	get() = when (this) {
		Channel.DRAW_ORDER, Channel.OPACITY, Channel.GLUE_INTENSITY -> ChannelValueKind.SCALAR
		Channel.MULTIPLY_COLOR, Channel.SCREEN_COLOR -> ChannelValueKind.COLOR
		Channel.FLIP_X, Channel.FLIP_Y -> ChannelValueKind.FLAG
	}

internal val ColorBlend.isLegacy: Boolean
	get() = this == ColorBlend.NORMAL || this == ColorBlend.ADD_PREMULTIPLIED || this == ColorBlend.MULTIPLY_PREMULTIPLIED

internal fun Rgb.coerceToUnit(): Rgb = Rgb(red.coerceIn(0f, 1f), green.coerceIn(0f, 1f), blue.coerceIn(0f, 1f))

internal val Mesh.vertexCount: Int get() = geometry?.let { it.positions.size / 2 } ?: 0

internal val Part.isIsolated: Boolean get() = groupMode == GroupMode.ISOLATED

internal val Part.activeComposite: Composite? get() = composite.takeIf { isIsolated }

internal fun RigIR.partByMesh(): Map<String, String> {
	val ownerByMesh = HashMap<String, String>()
	for (part in parts) {
		for (child in part.children) {
			if (child is ChildRef.MeshRef) ownerByMesh[child.id] = part.id
		}
	}
	return ownerByMesh
}

internal fun RigIR.drawablesByPartSubtree(): Map<String, List<String>> {
	val partById = parts.associateBy { it.id }
	val collected = HashMap<String, List<String>>(parts.size)
	fun collect(partId: String, guard: MutableSet<String>): List<String> {
		collected[partId]?.let { return it }
		if (!guard.add(partId)) return emptyList()
		val part = partById[partId]
		val gathered = if (part == null) emptyList() else buildList {
			for (child in part.children) {
				when (child) {
					is ChildRef.MeshRef -> add(child.id)
					is ChildRef.PartRef -> addAll(collect(child.id, guard))
				}
			}
		}
		guard.remove(partId)
		collected[partId] = gathered
		return gathered
	}
	for (part in parts) collect(part.id, mutableSetOf())
	return collected
}

internal fun flattenedMasks(composite: Composite, subtrees: Map<String, List<String>>): List<String> {
	if (composite.maskedByParts.isEmpty()) return composite.maskedBy
	val expanded = composite.maskedByParts.flatMap { subtrees[it].orEmpty() }
	return (composite.maskedBy + expanded).distinct()
}

internal fun RigIR.withPartMasksFlattened(): RigIR {
	if (parts.none { it.composite.maskedByParts.isNotEmpty() }) return this
	val subtrees = drawablesByPartSubtree()
	val flattened = parts.map { part ->
		val composite = part.composite
		if (composite.maskedByParts.isEmpty()) part
		else part.copy(composite = composite.copy(maskedBy = flattenedMasks(composite, subtrees), maskedByParts = emptyList()))
	}
	return copy(parts = flattened).withDerivedRenderRoot()
}

internal fun RigIR.withDerivedRenderRoot(): RigIR = copy(renderRoot = deriveRenderRoot())

internal fun RigIR.deriveRenderRoot(): RenderGroup {
	val partById = parts.associateBy { it.id }
	val meshIds = HashSet<String>(meshes.size + surfaceSlices.size).apply {
		meshes.forEach { add(it.id) }
		surfaceSlices.forEach { add(it.id) }
	}
	val maskSubtrees by lazy { drawablesByPartSubtree() }

	fun resolvedComposite(part: Part): Composite? {
		val composite = part.activeComposite ?: return null
		if (composite.maskedByParts.isEmpty()) return composite
		return composite.copy(maskedBy = flattenedMasks(composite, maskSubtrees), maskedByParts = emptyList())
	}

	fun collect(children: List<ChildRef>, into: ArrayList<RenderNode>) {
		for (child in children.asReversed()) {
			when (child) {
				is ChildRef.MeshRef -> if (child.id in meshIds) into.add(RenderMesh(child.id))
				is ChildRef.PartRef -> {
					val part = partById[child.id] ?: continue
					if (part.groupMode == GroupMode.PASS_THROUGH) {
						collect(part.children, into)
					} else {
						val groupChildren = ArrayList<RenderNode>()
						collect(part.children, groupChildren)
						into.add(RenderGroup(part.id, part.drawOrder, groupChildren, part.channels, resolvedComposite(part)))
					}
				}
			}
		}
	}

	val rootNodes = ArrayList<RenderNode>()
	collect(rootChildren, rootNodes)
	val root = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, rootNodes)
	val placed = HashSet<String>()
	fun collectPlaced(node: RenderNode) {
		when (node) {
			is RenderMesh -> placed.add(node.id)
			is RenderGroup -> node.children.forEach(::collectPlaced)
		}
	}
	collectPlaced(root)
	val slicedHosts = surfaceSlices.mapTo(HashSet()) { it.meshId }
	val missingMeshes = meshes.map { it.id }.filter { it !in placed && it !in slicedHosts }.map { RenderMesh(it) }
	val missingSlices = surfaceSlices.map { it.id }.filter { it !in placed }.map { RenderMesh(it) }
	val missing = missingMeshes + missingSlices
	return if (missing.isEmpty()) root else root.copy(children = root.children + missing)
}

internal fun tileLineageRoot(tileId: String): String {
	val separator = tileId.lastIndexOf('~')
	if (separator <= 0 || tileId.substring(separator + 1).toIntOrNull() == null) return tileId
	return tileId.substring(0, separator)
}

internal data class DrawableLayerBinding(
	val layerKey: String,
	val placement: TilePlacement?,
	val pageWidth: Int,
	val pageHeight: Int,
)

internal fun Textures.bindingForTile(tileId: String): DrawableLayerBinding? {
	val tile = tiles.firstOrNull { it.id == tileId } ?: return null
	val placement = tile.placement?.takeIf { uvsAddressPages }
	val page = placement?.let { tilePages.getOrNull(it.page) }
	if (placement != null && page == null) return null
	return DrawableLayerBinding(tile.id, placement, page?.width ?: 0, page?.height ?: 0)
}

internal fun Textures.storedToArtAffineForTile(tileId: String): FloatArray? {
	val tile = tiles.firstOrNull { it.id == tileId } ?: return null
	val binding = bindingForTile(tileId) ?: return null
	return layerUvAffineOf(binding, tile.width, tile.height)
}

internal fun inversePlacementAffine(placement: TilePlacement): FloatArray? {
	if (placement.scaleX == 0f || placement.scaleY == 0f) return null
	val radians = placement.rotation.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	val m00 = (cosine / placement.scaleX).toFloat()
	val m01 = (sine / placement.scaleX).toFloat()
	val m10 = (-sine / placement.scaleY).toFloat()
	val m11 = (cosine / placement.scaleY).toFloat()
	return floatArrayOf(
		m00, m01, -(m00 * placement.x + m01 * placement.y),
		m10, m11, -(m10 * placement.x + m11 * placement.y),
	)
}

internal fun placementAffine(placement: TilePlacement): FloatArray {
	val radians = placement.rotation.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	return floatArrayOf(
		(cosine * placement.scaleX).toFloat(),
		(-sine * placement.scaleY).toFloat(),
		placement.x,
		(sine * placement.scaleX).toFloat(),
		(cosine * placement.scaleY).toFloat(),
		placement.y,
	)
}

internal fun composeAffine(outer: FloatArray, inner: FloatArray): FloatArray = floatArrayOf(
	outer[0] * inner[0] + outer[1] * inner[3],
	outer[0] * inner[1] + outer[1] * inner[4],
	outer[0] * inner[2] + outer[1] * inner[5] + outer[2],
	outer[3] * inner[0] + outer[4] * inner[3],
	outer[3] * inner[1] + outer[4] * inner[4],
	outer[3] * inner[2] + outer[4] * inner[5] + outer[5],
)

internal fun layerUvAffineOf(binding: DrawableLayerBinding, layerWidth: Int, layerHeight: Int): FloatArray? {
	val placement = binding.placement ?: return identityUvAffine()
	if (layerWidth <= 0 || layerHeight <= 0) return null
	val inverse = inversePlacementAffine(placement) ?: return null
	return floatArrayOf(
		inverse[0] * binding.pageWidth / layerWidth,
		inverse[1] * binding.pageHeight / layerWidth,
		inverse[2] / layerWidth,
		inverse[3] * binding.pageWidth / layerHeight,
		inverse[4] * binding.pageHeight / layerHeight,
		inverse[5] / layerHeight,
	)
}

internal fun identityUvAffine(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)

internal fun invertUvAffine(affine: FloatArray): FloatArray? {
	if (affine.size < 6) return null
	val det = affine[0] * affine[4] - affine[1] * affine[3]
	if (det == 0f) return null
	val m00 = affine[4] / det
	val m01 = -affine[1] / det
	val m10 = -affine[3] / det
	val m11 = affine[0] / det
	return floatArrayOf(m00, m01, -(m00 * affine[2] + m01 * affine[5]), m10, m11, -(m10 * affine[2] + m11 * affine[5]))
}

internal fun applyUvAffine(uvs: FloatArray, affine: FloatArray): FloatArray {
	val mapped = FloatArray(uvs.size)
	var i = 0
	while (i + 1 < uvs.size) {
		val u = uvs[i]
		val v = uvs[i + 1]
		mapped[i] = affine[0] * u + affine[1] * v + affine[2]
		mapped[i + 1] = affine[3] * u + affine[4] * v + affine[5]
		i += 2
	}
	return mapped
}

// --- KeyGrid shape & linear index ---

internal fun KeyGrid<*>.strides(): IntArray {
	val strides = IntArray(axes.size)
	var stride = 1
	for (i in axes.indices) {
		strides[i] = stride
		stride *= axes[i].keys.size
	}
	return strides
}

internal fun KeyGrid<*>.linearIndexOf(coordinate: Ints): Int = linearIndexOf(coordinate.shared())

internal fun KeyGrid<*>.linearIndexOf(coordinate: IntArray): Int {
	val strides = strides()
	var index = 0
	val count = minOf(coordinate.size, strides.size)
	for (i in 0 until count) index += coordinate[i] * strides[i]
	return index
}

internal val KeyGrid<*>.cellCount: Int get() = axes.fold(1) { count, axis -> count * axis.keys.size }

internal val KeyGrid<*>.isDense: Boolean
	get() {
		val expected = cellCount
		if (expected <= 0 || cells.size != expected) return false
		val seen = HashSet<Int>(cells.size)
		for (cell in cells) {
			if (cell.coordinate.size != axes.size) return false
			val index = linearIndexOf(cell.coordinate)
			if (index < 0 || index >= expected || !seen.add(index)) return false
		}
		return true
	}

internal fun KeyGrid<*>.axisIndexOf(parameter: String): Int = axes.indexOfFirst { it.parameter == parameter }

internal fun KeyGrid<*>.keyIndexAt(parameter: String, value: Float): Int {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0) return -1
	return axes[axisIndex].keys.shared().indexOfFirst { abs(it - value) < EPS_KEY }
}

internal fun <F> cellsByLinearIndex(grid: KeyGrid<F>): Map<Int, KeyCell<F>> {
	val byIndex = HashMap<Int, KeyCell<F>>(grid.cells.size)
	for (cell in grid.cells) {
		val index = grid.linearIndexOf(cell.coordinate)
		val prev = byIndex.put(index, cell)
		if (prev != null) throw IllegalArgumentException("keyform grid has two cells at linear index $index")
	}
	return byIndex
}

// --- FormInterpolators & KeyGrid algebra ---

internal interface FormInterpolator<F> {
	fun interpolate(lower: F, upper: F, fraction: Float): F
	fun isExactlyEqual(left: F, right: F): Boolean
}

internal fun blendScalar(lower: Float, upper: Float, fraction: Float): Float = (1f - fraction) * lower + fraction * upper

internal fun blendComponents(lower: FloatArray, upper: FloatArray, fraction: Float): FloatArray {
	val length = minOf(lower.size, upper.size)
	return FloatArray(length) { blendScalar(lower[it], upper[it], fraction) }
}

internal object MeshOffsetsInterpolator : FormInterpolator<MeshOffsets> {
	override fun interpolate(lower: MeshOffsets, upper: MeshOffsets, fraction: Float): MeshOffsets =
		MeshOffsets(Floats.wrap(blendComponents(lower.deltas.shared(), upper.deltas.shared(), fraction)))

	override fun isExactlyEqual(left: MeshOffsets, right: MeshOffsets): Boolean = left == right
}

internal object LatticePointsInterpolator : FormInterpolator<LatticePoints> {
	override fun interpolate(lower: LatticePoints, upper: LatticePoints, fraction: Float): LatticePoints =
		LatticePoints(Floats.wrap(blendComponents(lower.points.shared(), upper.points.shared(), fraction)))

	override fun isExactlyEqual(left: LatticePoints, right: LatticePoints): Boolean = left == right
}

internal object PivotInterpolator : FormInterpolator<Pivot> {
	override fun interpolate(lower: Pivot, upper: Pivot, fraction: Float): Pivot = Pivot(
		x = blendScalar(lower.x, upper.x, fraction),
		y = blendScalar(lower.y, upper.y, fraction),
		angle = blendScalar(lower.angle, upper.angle, fraction),
		scale = blendScalar(lower.scale, upper.scale, fraction),
	)

	override fun isExactlyEqual(left: Pivot, right: Pivot): Boolean = left == right
}

internal object ChannelValueInterpolator : FormInterpolator<ChannelValue> {
	override fun interpolate(lower: ChannelValue, upper: ChannelValue, fraction: Float): ChannelValue = when (lower) {
		is ChannelValue.Scalar -> if (upper is ChannelValue.Scalar) ChannelValue.Scalar(blendScalar(lower.value, upper.value, fraction)) else lower
		is ChannelValue.Color -> if (upper is ChannelValue.Color) ChannelValue.Color(
			Rgb(
				blendScalar(lower.color.red, upper.color.red, fraction),
				blendScalar(lower.color.green, upper.color.green, fraction),
				blendScalar(lower.color.blue, upper.color.blue, fraction),
			),
		) else lower
		is ChannelValue.Flag -> lower
	}

	override fun isExactlyEqual(left: ChannelValue, right: ChannelValue): Boolean = left == right
}

internal enum class OutOfSpanKeyPolicy { Extend, Reject }

private fun spansStayResolvable(existingKeys: FloatArray, keyValue: Float, insertPosition: Int): Boolean {
	if (insertPosition > 0 && keyValue - existingKeys[insertPosition - 1] < EPS_SPAN) return false
	if (insertPosition < existingKeys.size && existingKeys[insertPosition] - keyValue < EPS_SPAN) return false
	return true
}

private fun distinctSortedKeys(candidates: FloatArray): FloatArray {
	val sorted = candidates.sortedArray()
	val kept = ArrayList<Float>(sorted.size)
	for (candidate in sorted) {
		if (kept.isEmpty() || abs(kept.last() - candidate) >= EPS_KEY) kept.add(candidate)
	}
	return kept.toFloatArray()
}

internal fun <F> KeyGrid<F>.withKeyInserted(
	parameter: String,
	keyValue: Float,
	interpolator: FormInterpolator<F>,
	outOfSpan: OutOfSpanKeyPolicy = OutOfSpanKeyPolicy.Extend,
): KeyGrid<F> {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0 || !isDense) return this
	val oldKeys = axes[axisIndex].keys.shared()
	if (oldKeys.isEmpty() || keyIndexAt(parameter, keyValue) >= 0) return this
	val insertPosition = oldKeys.count { it < keyValue }
	val isBelowSpan = insertPosition == 0
	val isAboveSpan = insertPosition == oldKeys.size
	if ((isBelowSpan || isAboveSpan) && outOfSpan == OutOfSpanKeyPolicy.Reject) return this
	if (!spansStayResolvable(oldKeys, keyValue, insertPosition)) return this

	val newKeys = FloatArray(oldKeys.size + 1)
	oldKeys.copyInto(newKeys, 0, 0, insertPosition)
	newKeys[insertPosition] = keyValue
	oldKeys.copyInto(newKeys, insertPosition + 1, insertPosition, oldKeys.size)

	val formByOldIndex = cells.associate { linearIndexOf(it.coordinate) to it.form }
	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyAxis(parameter, Floats.wrap(newKeys))

	val lowerSource = if (isBelowSpan) 0 else insertPosition - 1
	val upperSource = if (isAboveSpan) oldKeys.size - 1 else insertPosition
	val fraction = if (isBelowSpan || isAboveSpan) 0f else {
		val span = oldKeys[upperSource] - oldKeys[lowerSource]
		if (span >= EPS_SPAN) (keyValue - oldKeys[lowerSource]) / span else 0f
	}

	val newCells = ArrayList<KeyCell<F>>(cells.size + cells.size / maxOf(1, oldKeys.size) + 1)
	for (cell in cells) {
		val shifted = cell.coordinate.toArray()
		if (shifted[axisIndex] >= insertPosition) shifted[axisIndex] += 1
		newCells.add(KeyCell(Ints.wrap(shifted), cell.form))
	}
	for (cell in cells) {
		if (cell.coordinate[axisIndex] != 0) continue
		val lowerCoord = cell.coordinate.toArray().also { it[axisIndex] = lowerSource }
		val upperCoord = cell.coordinate.toArray().also { it[axisIndex] = upperSource }
		val lowerForm = formByOldIndex[linearIndexOf(lowerCoord)] ?: continue
		val upperForm = formByOldIndex[linearIndexOf(upperCoord)] ?: continue
		val insertedForm = if (lowerSource == upperSource) lowerForm else interpolator.interpolate(lowerForm, upperForm, fraction)
		val insertedCoord = cell.coordinate.toArray().also { it[axisIndex] = insertPosition }
		newCells.add(KeyCell(Ints.wrap(insertedCoord), insertedForm))
	}
	return KeyGrid(newAxes.toList(), newCells)
}

internal fun <F> KeyGrid<F>.refinedToUnion(
	unionKeysByParameter: Map<String, FloatArray>,
	parameterRanges: Map<String, ClosedFloatingPointRange<Float>>,
	interpolator: FormInterpolator<F>,
): KeyGrid<F> {
	if (!isDense) return this
	var working = this
	for ((parameter, unionKeys) in unionKeysByParameter) {
		val axisIndex = working.axisIndexOf(parameter)
		if (axisIndex >= 0) {
			val ownKeys = working.axes[axisIndex].keys.shared()
			if (ownKeys.isEmpty()) continue
			val spanStart = ownKeys.first()
			val spanEnd = ownKeys.last()
			for (unionKey in unionKeys.sortedArray()) {
				if (unionKey > spanStart && unionKey < spanEnd) {
					working = working.withKeyInserted(parameter, unionKey, interpolator, OutOfSpanKeyPolicy.Reject)
				}
			}
		} else {
			val range = parameterRanges[parameter] ?: continue
			val appendedKeys = distinctSortedKeys(unionKeys + range.start + range.endInclusive)
			if (appendedKeys.size < 2) continue
			val newAxis = KeyAxis(parameter, Floats.wrap(appendedKeys))
			val replicated = buildList {
				for (keyIndex in appendedKeys.indices) {
					for (cell in working.cells) add(KeyCell(Ints.wrap(cell.coordinate.toArray() + keyIndex), cell.form))
				}
			}
			working = KeyGrid(working.axes + newAxis, replicated)
		}
	}
	return working
}

// --- Fan-out & compaction ---

internal class BundledMeshForm(
	val deltas: Floats,
	val drawOrder: Float = RigIR.DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
)

internal class BundledWarpForm(
	val points: Floats,
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
)

internal class BundledRotationForm(
	val x: Float,
	val y: Float,
	val angle: Float,
	val scale: Float,
	val flipX: Boolean,
	val flipY: Boolean,
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
)

internal class BundledPartForm(
	val drawOrder: Float,
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
)

internal class FannedDeformer<G>(val geometry: KeyGrid<G>, val channels: Channels)

internal fun <F> KeyGrid<F>.asChannelTrack(valueOf: (F) -> ChannelValue): KeyGrid<ChannelValue> =
	KeyGrid(axes, cells.map { KeyCell(it.coordinate, valueOf(it.form)) })

internal fun <F, G> KeyGrid<F>.asGeometryGrid(geometryOf: (F) -> G): KeyGrid<G> =
	KeyGrid(axes, cells.map { KeyCell(it.coordinate, geometryOf(it.form)) })

internal fun channelsOf(vararg tracks: Pair<Channel, KeyGrid<ChannelValue>?>): Channels =
	buildMap {
		for ((channel, grid) in tracks) if (grid != null) put(channel, grid)
	}

internal fun KeyGrid<BundledWarpForm>.fanOutWarp(): FannedDeformer<LatticePoints> = FannedDeformer(
	asGeometryGrid { LatticePoints(it.points) },
	channelsOf(
		Channel.OPACITY to asChannelTrack { ChannelValue.Scalar(it.opacity) },
		Channel.MULTIPLY_COLOR to asChannelTrack { ChannelValue.Color(it.multiply) },
		Channel.SCREEN_COLOR to asChannelTrack { ChannelValue.Color(it.screen) },
	),
)

internal fun KeyGrid<BundledRotationForm>.fanOutRotation(): FannedDeformer<Pivot> = FannedDeformer(
	asGeometryGrid { Pivot(it.x, it.y, it.angle, it.scale) },
	channelsOf(
		Channel.OPACITY to asChannelTrack { ChannelValue.Scalar(it.opacity) },
		Channel.MULTIPLY_COLOR to asChannelTrack { ChannelValue.Color(it.multiply) },
		Channel.SCREEN_COLOR to asChannelTrack { ChannelValue.Color(it.screen) },
		Channel.FLIP_X to asChannelTrack { ChannelValue.Flag(it.flipX) },
		Channel.FLIP_Y to asChannelTrack { ChannelValue.Flag(it.flipY) },
	),
)

internal fun KeyGrid<BundledMeshForm>.fanOutMesh(): FannedDeformer<MeshOffsets> = FannedDeformer(
	asGeometryGrid { MeshOffsets(it.deltas) },
	channelsOf(
		Channel.DRAW_ORDER to asChannelTrack { ChannelValue.Scalar(it.drawOrder) },
		Channel.OPACITY to asChannelTrack { ChannelValue.Scalar(it.opacity) },
		Channel.MULTIPLY_COLOR to asChannelTrack { ChannelValue.Color(it.multiply) },
		Channel.SCREEN_COLOR to asChannelTrack { ChannelValue.Color(it.screen) },
	),
)

internal fun Channels.varies(channel: Channel, identity: ChannelValue): Boolean =
	this[channel]?.cells?.any { it.form != identity } ?: false

internal fun Channels.without(channel: Channel): Channels =
	if (channel !in this) this else this - channel

internal fun Map<Channel, ChannelValue>.scalarOr(channel: Channel, fallback: Float): Float =
	(this[channel] as? ChannelValue.Scalar)?.value ?: fallback

internal fun Map<Channel, ChannelValue>.colorOr(channel: Channel, fallback: Rgb): Rgb =
	(this[channel] as? ChannelValue.Color)?.color ?: fallback

internal fun Map<Channel, ChannelValue>.flagOr(channel: Channel, fallback: Boolean): Boolean =
	(this[channel] as? ChannelValue.Flag)?.value ?: fallback

internal fun Map<Channel, ChannelValue>.integralDrawOrderOrNull(): Int? {
	val lifted = (this[Channel.DRAW_ORDER] as? ChannelValue.Scalar) ?: return null
	return lifted.value.toInt().takeIf { it.toFloat() == lifted.value }
}

internal fun Map<Channel, ChannelValue>.hasFractionalDrawOrder(): Boolean =
	this[Channel.DRAW_ORDER] is ChannelValue.Scalar && integralDrawOrderOrNull() == null

// --- Channel compaction ---

internal sealed interface CompactionResult<F> {
	class Constant<F>(val form: F) : CompactionResult<F>
	class Reduced<F>(val grid: KeyGrid<F>) : CompactionResult<F>
}

internal fun <F> KeyGrid<F>.compacted(
	interpolator: FormInterpolator<F>,
	valueKind: ChannelValueKind? = null,
	axisSpansRange: (KeyAxis) -> Boolean = { true },
): CompactionResult<F> {
	if (!isDense) return CompactionResult.Reduced(this)
	val allowsInteriorKeyDrop = valueKind != ChannelValueKind.FLAG
	var working = this
	var axisIndex = 0
	while (axisIndex < working.axes.size) {
		if (working.axes.size > 1 && axisSpansRange(working.axes[axisIndex]) && working.isConstantAlong(axisIndex, interpolator)) {
			working = working.withAxisDropped(axisIndex)
		} else {
			axisIndex++
		}
	}
	if (working.axes.size == 1 && axisSpansRange(working.axes[0]) && working.isConstantAlong(0, interpolator)) {
		val sole = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(sole)
	}
	if (working.axes.isEmpty()) {
		val sole = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(sole)
	}
	if (!allowsInteriorKeyDrop) return CompactionResult.Reduced(working)
	return CompactionResult.Reduced(working.withVerifiedInteriorKeyDrops(interpolator))
}

private fun <F> KeyGrid<F>.isConstantAlong(axisIndex: Int, interpolator: FormInterpolator<F>): Boolean {
	val keyCount = axes[axisIndex].keys.size
	if (keyCount <= 1) return true
	val formByIndex = cells.associate { linearIndexOf(it.coordinate) to it.form }
	for (cell in cells) {
		if (cell.coordinate[axisIndex] == 0) continue
		val baseCoord = cell.coordinate.toArray().also { it[axisIndex] = 0 }
		val baseForm = formByIndex[linearIndexOf(baseCoord)] ?: return false
		if (!interpolator.isExactlyEqual(baseForm, cell.form)) return false
	}
	return true
}

private fun <F> KeyGrid<F>.withAxisDropped(axisIndex: Int): KeyGrid<F> {
	val newAxes = axes.filterIndexed { index, _ -> index != axisIndex }
	val newCells = cells.filter { it.coordinate[axisIndex] == 0 }.map { cell ->
		val reduced = IntArray(cell.coordinate.size - 1)
		var w = 0
		for (r in 0 until cell.coordinate.size) {
			if (r != axisIndex) reduced[w++] = cell.coordinate[r]
		}
		KeyCell(Ints.wrap(reduced), cell.form)
	}
	return KeyGrid(newAxes, newCells)
}

private enum class Verification { Restored, Retry, Stuck }

private fun <F> KeyGrid<F>.withVerifiedInteriorKeyDrops(interpolator: FormInterpolator<F>): KeyGrid<F> {
	if (axes.distinctBy { it.parameter }.size != axes.size || axes.any { !it.keys.shared().isStrictlyAscending() }) {
		return this
	}
	val dense = DenseKeyforms(this)
	val mustKeep = axes.map { BooleanArray(it.keys.size) }
	while (true) {
		val kept = dense.greedyKeptKeys(interpolator, mustKeep)
		if (kept.all { mask -> mask.all { it } }) return this
		val restored = dense.restoredForms(kept, interpolator)
		when (dense.keepMismatchedKeys(restored, kept, mustKeep, interpolator)) {
			Verification.Restored -> return withOnlyKeptKeys(kept)
			Verification.Retry -> continue
			Verification.Stuck -> return this
		}
	}
}

private fun FloatArray.isStrictlyAscending(): Boolean = (0 until size - 1).all { this[it] < this[it + 1] }

private fun <F> KeyGrid<F>.withOnlyKeptKeys(kept: List<BooleanArray>): KeyGrid<F> {
	val newKeyIndex = kept.map { mask ->
		var next = 0
		IntArray(mask.size) { if (mask[it]) next++ else -1 }
	}
	val newAxes = axes.mapIndexed { axisIndex, axis ->
		KeyAxis(axis.parameter, Floats.wrap(axis.keys.shared().filterIndexed { k, _ -> kept[axisIndex][k] }.toFloatArray()))
	}
	val newCells = cells.mapNotNull { cell ->
		val coord = IntArray(cell.coordinate.size) { a -> newKeyIndex[a][cell.coordinate[a]] }
		when {
			coord.any { it < 0 } -> null
			coord.contentEquals(cell.coordinate.shared()) -> cell
			else -> KeyCell(Ints.wrap(coord), cell.form)
		}
	}
	return KeyGrid(newAxes, newCells)
}

private class DenseKeyforms<F>(grid: KeyGrid<F>) {
	val keys: List<FloatArray> = grid.axes.map { it.keys.shared() }
	val strides: IntArray = grid.strides()
	private val forms: Array<Any?> = arrayOfNulls(grid.cells.size)

	init {
		for (cell in grid.cells) forms[grid.linearIndexOf(cell.coordinate)] = cell.form
	}

	fun greedyKeptKeys(interpolator: FormInterpolator<F>, mustKeep: List<BooleanArray>): List<BooleanArray> {
		val kept = keys.map { BooleanArray(it.size) { true } }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			if (axisKeys.size < 3) continue
			val starts = lineStarts(axisIndex, List(keys.size) { other -> if (other < axisIndex) kept[other] else null })
			var lowerKeyIndex = 0
			for (keyIndex in 1 until axisKeys.size - 1) {
				if (!mustKeep[axisIndex][keyIndex] && isPlateau(axisIndex, starts, lowerKeyIndex, keyIndex, interpolator)) {
					kept[axisIndex][keyIndex] = false
				} else {
					lowerKeyIndex = keyIndex
				}
			}
		}
		return kept
	}

	fun restoredForms(kept: List<BooleanArray>, interpolator: FormInterpolator<F>): Array<Any?> {
		val restored = arrayOfNulls<Any?>(forms.size)
		forEachCell { linearIndex, coordinate ->
			if (coordinate.indices.all { kept[it][coordinate[it]] }) restored[linearIndex] = forms[linearIndex]
		}
		val present = kept.map { it.copyOf() }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			val axisPresent = present[axisIndex]
			if (axisPresent.all { it }) continue
			val starts = lineStarts(axisIndex, present)
			val stride = strides[axisIndex]
			for (keyIndex in axisKeys.indices) {
				if (axisPresent[keyIndex]) continue
				val keyValue = axisKeys[keyIndex]
				val lowerKeyIndex = (keyIndex - 1 downTo 0).first { axisPresent[it] }
				val upperKeyIndex = (keyIndex + 1 until axisKeys.size).first { axisPresent[it] }
				val lowerKey = axisKeys[lowerKeyIndex]
				val upperKey = axisKeys[upperKeyIndex]
				if (abs(lowerKey - keyValue) < EPS_KEY || abs(upperKey - keyValue) < EPS_KEY) continue
				if (keyValue - lowerKey < EPS_SPAN || upperKey - keyValue < EPS_SPAN) continue
				val span = upperKey - lowerKey
				val fraction = if (span >= EPS_SPAN) (keyValue - lowerKey) / span else 0f
				for (start in starts) {
					val lowerForm = restored.formAt(start + lowerKeyIndex * stride) ?: continue
					val upperForm = restored.formAt(start + upperKeyIndex * stride) ?: continue
					restored[start + keyIndex * stride] = interpolator.interpolate(lowerForm, upperForm, fraction)
				}
				axisPresent[keyIndex] = true
			}
		}
		return restored
	}

	fun keepMismatchedKeys(
		restored: Array<Any?>,
		kept: List<BooleanArray>,
		mustKeep: List<BooleanArray>,
		interpolator: FormInterpolator<F>,
	): Verification {
		var mismatched = false
		var keptADroppedKey = false
		forEachCell { linearIndex, coordinate ->
			val restoredForm = restored.formAt(linearIndex)
			if (restoredForm == null || !interpolator.isExactlyEqual(restoredForm, forms.formAt(linearIndex)!!)) {
				mismatched = true
				for (axisIndex in coordinate.indices) {
					val keyIndex = coordinate[axisIndex]
					if (!mustKeep[axisIndex][keyIndex]) {
						mustKeep[axisIndex][keyIndex] = true
						keptADroppedKey = keptADroppedKey || !kept[axisIndex][keyIndex]
					}
				}
			}
		}
		return when {
			!mismatched -> Verification.Restored
			keptADroppedKey -> Verification.Retry
			else -> Verification.Stuck
		}
	}

	private fun isPlateau(axisIndex: Int, starts: IntArray, lowerKeyIndex: Int, keyIndex: Int, interpolator: FormInterpolator<F>): Boolean {
		val axisKeys = keys[axisIndex]
		val upperKeyIndex = keyIndex + 1
		val span = axisKeys[upperKeyIndex] - axisKeys[lowerKeyIndex]
		if (span < EPS_SPAN) return false
		val fraction = (axisKeys[keyIndex] - axisKeys[lowerKeyIndex]) / span
		val stride = strides[axisIndex]
		for (start in starts) {
			val form = forms.formAt(start + keyIndex * stride)!!
			val lowerForm = forms.formAt(start + lowerKeyIndex * stride)!!
			val upperForm = forms.formAt(start + upperKeyIndex * stride)!!
			if (!interpolator.isExactlyEqual(lowerForm, form) ||
				!interpolator.isExactlyEqual(upperForm, form) ||
				!interpolator.isExactlyEqual(interpolator.interpolate(lowerForm, upperForm, fraction), form)
			) return false
		}
		return true
	}

	private fun lineStarts(axisIndex: Int, allowed: List<BooleanArray?>): IntArray {
		var starts = intArrayOf(0)
		for (otherAxis in keys.indices) {
			if (otherAxis == axisIndex) continue
			val mask = allowed[otherAxis]
			val keyIndices = keys[otherAxis].indices.filter { mask == null || mask[it] }
			val next = IntArray(starts.size * keyIndices.size)
			var writeIndex = 0
			for (keyIndex in keyIndices) {
				val offset = keyIndex * strides[otherAxis]
				for (start in starts) next[writeIndex++] = start + offset
			}
			starts = next
		}
		return starts
	}

	private inline fun forEachCell(action: (Int, IntArray) -> Unit) {
		val coordinate = IntArray(keys.size)
		for (linearIndex in forms.indices) {
			action(linearIndex, coordinate)
			var axisIndex = 0
			while (axisIndex < coordinate.size) {
				coordinate[axisIndex]++
				if (coordinate[axisIndex] < keys[axisIndex].size) break
				coordinate[axisIndex] = 0
				axisIndex++
			}
		}
	}

	@Suppress("UNCHECKED_CAST")
	private fun Array<Any?>.formAt(linearIndex: Int): F? = this[linearIndex] as F?
}

private class CompactedChannels(val channels: Channels, val constants: Map<Channel, ChannelValue>)

private fun Channels.compactedTracks(axisSpansRange: (KeyAxis) -> Boolean): CompactedChannels {
	if (isEmpty()) return CompactedChannels(this, emptyMap())
	val surviving = LinkedHashMap<Channel, KeyGrid<ChannelValue>>(size)
	val constants = LinkedHashMap<Channel, ChannelValue>()
	for ((channel, grid) in this) {
		when (val result = grid.compacted(ChannelValueInterpolator, channel.valueKind, axisSpansRange)) {
			is CompactionResult.Constant -> constants[channel] = result.form
			is CompactionResult.Reduced -> surviving[channel] = result.grid
		}
	}
	return CompactedChannels(surviving, constants)
}

private class LiftedDrawOrder(val staticDrawOrder: Int?, val channels: Channels)

private fun liftedDrawOrder(constants: Map<Channel, ChannelValue>, compacted: Channels, original: Channels): LiftedDrawOrder {
	if (constants.hasFractionalDrawOrder()) {
		return LiftedDrawOrder(null, compacted + (Channel.DRAW_ORDER to original.getValue(Channel.DRAW_ORDER)))
	}
	return LiftedDrawOrder(constants.integralDrawOrderOrNull(), compacted)
}

internal fun RigIR.withChannelsCompacted(): RigIR {
	val rangeByParameter = parameters.associate { it.id to (minOf(it.min, it.max) to maxOf(it.min, it.max)) }
	val axisSpansRange: (KeyAxis) -> Boolean = { axis ->
		val range = rangeByParameter[axis.parameter]
		range != null && axis.keys.size > 0 && axis.keys[0] <= range.first + EPS_KEY &&
			axis.keys[axis.keys.size - 1] >= range.second - EPS_KEY
	}
	return copy(
		meshes = meshes.map { mesh ->
			val compacted = mesh.channels.compactedTracks(axisSpansRange)
			val compactedInfluences = mesh.influences.map { inf ->
				if (inf.intensityChannels.isEmpty()) inf
				else {
					var scale = inf.intensity
					val kept = ArrayList<KeyGrid<ChannelValue>>(inf.intensityChannels.size)
					for (track in inf.intensityChannels) {
						when (val res = track.compacted(ChannelValueInterpolator, ChannelValueKind.SCALAR, axisSpansRange)) {
							is CompactionResult.Constant -> scale *= (res.form as? ChannelValue.Scalar)?.value ?: 1f
							is CompactionResult.Reduced -> kept.add(res.grid)
						}
					}
					if (kept.size == inf.intensityChannels.size && scale == inf.intensity) inf
					else inf.copy(intensity = scale, intensityChannels = kept)
				}
			}
			val channelsUnchanged = compacted.constants.isEmpty() && compacted.channels === mesh.channels
			val influencesUnchanged = compactedInfluences == mesh.influences
			if (channelsUnchanged && influencesUnchanged) mesh
			else mesh.copy(
				channels = compacted.channels,
				drawOrder = compacted.constants.scalarOr(Channel.DRAW_ORDER, mesh.drawOrder),
				opacity = compacted.constants.scalarOr(Channel.OPACITY, mesh.opacity),
				multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, mesh.multiply),
				screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, mesh.screen),
				influences = compactedInfluences,
			)
		},
		surfaceSlices = surfaceSlices.map { slice ->
			val compacted = slice.channels.compactedTracks(axisSpansRange)
			if (compacted.constants.isEmpty() && compacted.channels === slice.channels) slice
			else slice.copy(
				channels = compacted.channels,
				drawOrder = compacted.constants.scalarOr(Channel.DRAW_ORDER, slice.drawOrder),
				opacity = compacted.constants.scalarOr(Channel.OPACITY, slice.opacity),
				multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, slice.multiply),
				screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, slice.screen),
			)
		},
		deformers = deformers.map { it.withChannelsCompacted(axisSpansRange) },
		parts = parts.map { it.withChannelsCompacted(axisSpansRange) },
		glues = glues.map { glue ->
			val compacted = glue.channels.compactedTracks(axisSpansRange)
			if (compacted.constants.isEmpty() && compacted.channels === glue.channels) glue
			else glue.copy(channels = compacted.channels, intensity = compacted.constants.scalarOr(Channel.GLUE_INTENSITY, glue.intensity))
		},
		renderRoot = renderRoot.withChannelsCompacted(axisSpansRange),
	)
}

private fun Deformer.withChannelsCompacted(axisSpansRange: (KeyAxis) -> Boolean): Deformer {
	val compacted = channels.compactedTracks(axisSpansRange)
	if (compacted.constants.isEmpty() && compacted.channels === channels) return this
	return when (this) {
		is Deformer.Warp -> copy(
			channels = compacted.channels,
			opacity = compacted.constants.scalarOr(Channel.OPACITY, opacity),
			multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, multiply),
			screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, screen),
		)
		is Deformer.Rotation -> copy(
			channels = compacted.channels,
			opacity = compacted.constants.scalarOr(Channel.OPACITY, opacity),
			multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, multiply),
			screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, screen),
			flipX = compacted.constants.flagOr(Channel.FLIP_X, flipX),
			flipY = compacted.constants.flagOr(Channel.FLIP_Y, flipY),
		)
	}
}

private fun Part.withChannelsCompacted(axisSpansRange: (KeyAxis) -> Boolean): Part {
	val compacted = channels.compactedTracks(axisSpansRange)
	if (compacted.constants.isEmpty() && compacted.channels === channels) return this
	val lifted = liftedDrawOrder(compacted.constants, compacted.channels, channels)
	return copy(
		channels = lifted.channels,
		drawOrder = lifted.staticDrawOrder ?: drawOrder,
		composite = composite.copy(
			opacity = compacted.constants.scalarOr(Channel.OPACITY, composite.opacity),
			multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, composite.multiply),
			screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, composite.screen),
		),
	)
}

private fun RenderGroup.withChannelsCompacted(axisSpansRange: (KeyAxis) -> Boolean): RenderGroup {
	val compacted = channels.compactedTracks(axisSpansRange)
	val lifted = liftedDrawOrder(compacted.constants, compacted.channels, channels)
	return copy(
		drawOrder = lifted.staticDrawOrder ?: drawOrder,
		children = children.map { if (it is RenderGroup) it.withChannelsCompacted(axisSpansRange) else it },
		channels = lifted.channels,
		composite = composite?.copy(
			opacity = compacted.constants.scalarOr(Channel.OPACITY, composite!!.opacity),
			multiply = compacted.constants.colorOr(Channel.MULTIPLY_COLOR, composite!!.multiply),
			screen = compacted.constants.colorOr(Channel.SCREEN_COLOR, composite!!.screen),
		),
	)
}
