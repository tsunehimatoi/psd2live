/** Internal RigIR helpers for render-root derivation, UV affines, KeyGrid indexing, interpolation, and channel compaction. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.eval.CompactionResult
import io.github.psd2live.format.eval.activeComposite as irActiveComposite
import io.github.psd2live.format.eval.axisIndexOf as irAxisIndexOf
import io.github.psd2live.format.eval.cellCount as irCellCount
import io.github.psd2live.format.eval.colorOr as irColorOr
import io.github.psd2live.format.eval.compacted as irCompacted
import io.github.psd2live.format.eval.deriveRenderRoot as irDeriveRenderRoot
import io.github.psd2live.format.eval.flagOr as irFlagOr
import io.github.psd2live.format.eval.flattenedMasks as irFlattenedMasks
import io.github.psd2live.format.eval.hasFractionalDrawOrder as irHasFractionalDrawOrder
import io.github.psd2live.format.eval.integralDrawOrderOrNull as irIntegralDrawOrderOrNull
import io.github.psd2live.format.eval.inversePlacementAffine as irInversePlacementAffine
import io.github.psd2live.format.eval.isDense as irIsDense
import io.github.psd2live.format.eval.keyIndexAt as irKeyIndexAt
import io.github.psd2live.format.eval.linearIndexOf as irLinearIndexOf
import io.github.psd2live.format.eval.meshesByPartSubtree as irMeshesByPartSubtree
import io.github.psd2live.format.eval.refinedToUnion as irRefinedToUnion
import io.github.psd2live.format.eval.scalarOr as irScalarOr
import io.github.psd2live.format.eval.strides as irStrides
import io.github.psd2live.format.eval.withDerivedRenderRoot as irWithDerivedRenderRoot
import io.github.psd2live.format.eval.withKeyInserted as irWithKeyInserted
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.Textures
import io.github.psd2live.format.model.TilePlacement
import kotlin.math.PI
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

internal val Part.activeComposite: Composite? get() = irActiveComposite

internal fun RigIR.partByMesh(): Map<String, String> {
	val ownerByMesh = HashMap<String, String>()
	for (part in parts) {
		for (child in part.children) {
			if (child is ChildRef.MeshRef) ownerByMesh[child.id] = part.id
		}
	}
	return ownerByMesh
}

internal fun RigIR.drawablesByPartSubtree(): Map<String, List<String>> = irMeshesByPartSubtree()

internal fun flattenedMasks(composite: Composite, subtrees: Map<String, List<String>>): List<String> =
	irFlattenedMasks(composite, subtrees)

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

internal fun RigIR.withDerivedRenderRoot(): RigIR = irWithDerivedRenderRoot()

internal fun RigIR.deriveRenderRoot(): RenderGroup = irDeriveRenderRoot()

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

internal fun inversePlacementAffine(placement: TilePlacement): FloatArray? = irInversePlacementAffine(placement)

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

// --- KeyGrid shape & linear index (delegating to MIT :format-eval) ---

internal fun KeyGrid<*>.strides(): IntArray = irStrides()

internal fun KeyGrid<*>.linearIndexOf(coordinate: Ints): Int = irLinearIndexOf(coordinate)

internal fun KeyGrid<*>.linearIndexOf(coordinate: IntArray): Int = irLinearIndexOf(coordinate)

internal val KeyGrid<*>.cellCount: Int get() = irCellCount

internal val KeyGrid<*>.isDense: Boolean get() = irIsDense

internal fun KeyGrid<*>.axisIndexOf(parameter: String): Int = irAxisIndexOf(parameter)

internal fun KeyGrid<*>.keyIndexAt(parameter: String, value: Float): Int = irKeyIndexAt(parameter, value, epsKey = EPS_KEY)

internal fun <F> cellsByLinearIndex(grid: KeyGrid<F>): Map<Int, KeyCell<F>> {
	val byIndex = HashMap<Int, KeyCell<F>>(grid.cells.size)
	for (cell in grid.cells) {
		val index = grid.linearIndexOf(cell.coordinate)
		val prev = byIndex.put(index, cell)
		if (prev != null) throw IllegalArgumentException("keyform grid has two cells at linear index $index")
	}
	return byIndex
}

// --- FormInterpolators & KeyGrid algebra (delegating to MIT :format-eval) ---

internal typealias FormInterpolator<F> = io.github.psd2live.format.eval.FormInterpolator<F>
internal val MeshOffsetsInterpolator: io.github.psd2live.format.eval.MeshOffsetsInterpolator
	get() = io.github.psd2live.format.eval.MeshOffsetsInterpolator
internal val LatticePointsInterpolator: io.github.psd2live.format.eval.LatticePointsInterpolator
	get() = io.github.psd2live.format.eval.LatticePointsInterpolator
internal val PivotInterpolator: io.github.psd2live.format.eval.PivotInterpolator
	get() = io.github.psd2live.format.eval.PivotInterpolator
internal val ChannelValueInterpolator: io.github.psd2live.format.eval.ChannelValueInterpolator
	get() = io.github.psd2live.format.eval.ChannelValueInterpolator
internal typealias OutOfSpanKeyPolicy = io.github.psd2live.format.eval.OutOfSpanKeyPolicy

internal fun <F> KeyGrid<F>.withKeyInserted(
	parameter: String,
	keyValue: Float,
	interpolator: FormInterpolator<F>,
	outOfSpan: OutOfSpanKeyPolicy = OutOfSpanKeyPolicy.Extend,
): KeyGrid<F> = irWithKeyInserted(parameter, keyValue, interpolator, outOfSpan, epsKey = EPS_KEY, epsSpan = EPS_SPAN)

internal fun <F> KeyGrid<F>.refinedToUnion(
	unionKeysByParameter: Map<String, FloatArray>,
	parameterRanges: Map<String, ClosedFloatingPointRange<Float>>,
	interpolator: FormInterpolator<F>,
): KeyGrid<F> = irRefinedToUnion(unionKeysByParameter, parameterRanges, interpolator, epsKey = EPS_KEY, epsSpan = EPS_SPAN)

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
	irScalarOr(channel, fallback)

internal fun Map<Channel, ChannelValue>.colorOr(channel: Channel, fallback: Rgb): Rgb =
	irColorOr(channel, fallback)

internal fun Map<Channel, ChannelValue>.flagOr(channel: Channel, fallback: Boolean): Boolean =
	irFlagOr(channel, fallback)

internal fun Map<Channel, ChannelValue>.integralDrawOrderOrNull(): Int? =
	irIntegralDrawOrderOrNull()

internal fun Map<Channel, ChannelValue>.hasFractionalDrawOrder(): Boolean =
	irHasFractionalDrawOrder()

// --- Channel compaction (delegating to MIT :format-eval) ---

internal fun <F> KeyGrid<F>.compacted(
	interpolator: FormInterpolator<F>,
	valueKind: ChannelValueKind? = null,
	axisSpansRange: (KeyAxis) -> Boolean = { true },
): CompactionResult<F> = irCompacted(
	interpolator = interpolator,
	isFlag = valueKind == ChannelValueKind.FLAG,
	axisSpansRange = axisSpansRange,
	epsKey = EPS_KEY,
	epsSpan = EPS_SPAN,
)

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
