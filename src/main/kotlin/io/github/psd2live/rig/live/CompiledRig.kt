package io.github.psd2live.rig.live

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.RigIR

/**
 * Pre-compiled Structure-of-Arrays (SoA) runtime buffers and evaluation tables for a [RigIR].
 *
 * All vertex, deformer, channel, blend-shape reference, and render-order buffers are pre-allocated
 * once at compile time so [EvaluationGraph] updates the rig in place with zero heap allocations.
 */
public class CompiledRig private constructor(
	public val parameterSlots: ParameterSlotTable,
	public val negateWorldY: Boolean,
	private val meshIds: Array<String>,
	private val meshSlotMap: Map<String, Int>,
	private val deformerIds: Array<String>,
	private val deformerSlotMap: Map<String, Int>,
	private val partIds: Array<String>,
	private val partSlotMap: Map<String, Int>,
	public val meshVertexOffset: IntArray,
	public val meshVertexCount: IntArray,
	public val totalVertexCount: Int,
	public val restVertices: FloatArray,
	public val localVertices: FloatArray,
	public val worldVertices: FloatArray,
	public val meshDrawOrder: FloatArray,
	public val meshOpacity: FloatArray,
	public val meshMultiplyR: FloatArray,
	public val meshMultiplyG: FloatArray,
	public val meshMultiplyB: FloatArray,
	public val meshScreenR: FloatArray,
	public val meshScreenG: FloatArray,
	public val meshScreenB: FloatArray,
	public val meshVisible: BooleanArray,
	public val meshPoseActive: BooleanArray,
	public val meshDirtyFlags: IntArray,
	public val deformerKind: IntArray,
	public val deformerParent: IntArray,
	public val deformerVisible: BooleanArray,
	public val deformerAccY: FloatArray,
	public val deformerOpacity: FloatArray,
	public val deformerMultiplyR: FloatArray,
	public val deformerMultiplyG: FloatArray,
	public val deformerMultiplyB: FloatArray,
	public val deformerScreenR: FloatArray,
	public val deformerScreenG: FloatArray,
	public val deformerScreenB: FloatArray,
	public val warpCols: IntArray,
	public val warpRows: IntArray,
	public val warpBilinear: BooleanArray,
	public val warpCpOffset: IntArray,
	public val warpCpCount: IntArray,
	public val warpControlPoints: FloatArray,
	public val rotC12: FloatArray,
	public val rotC13: FloatArray,
	public val rotC14: FloatArray,
	public val rotC15: FloatArray,
	public val rotOx: FloatArray,
	public val rotOy: FloatArray,
	public val rotWorldAngle: FloatArray,
	public val rotFlipX: BooleanArray,
	public val rotFlipY: BooleanArray,
	public val partDrawOrder: FloatArray,
	public val partHasAnimatedDrawOrder: BooleanArray,
	public val partOpacity: FloatArray,
	public val partMultiplyR: FloatArray,
	public val partMultiplyG: FloatArray,
	public val partMultiplyB: FloatArray,
	public val partScreenR: FloatArray,
	public val partScreenG: FloatArray,
	public val partScreenB: FloatArray,
	public val sortedMeshOrder: IntArray,
	internal val boundParamMask: BooleanArray,
	internal val deformers: Array<CompiledDeformer>,
	internal val meshes: Array<CompiledMesh>,
	internal val parts: Array<CompiledPart>,
	internal val glues: Array<CompiledGlue>,
	internal val renderRoot: CompiledRenderGroup,
	internal val cornerIndicesScratch: IntArray,
	internal val cornerWeightsScratch: FloatArray,
) {
	public val meshCount: Int get() = meshIds.size
	public val deformerCount: Int get() = deformerIds.size
	public val partCount: Int get() = partIds.size
	public val glueCount: Int get() = glues.size

	public var sortedMeshCount: Int = 0
		internal set

	internal var hasEvaluated: Boolean = false
	internal val colorScratch: FloatArray = FloatArray(3)
	internal val probeScratch: FloatArray = FloatArray(2)
	internal val blendKeyIndicesScratch: IntArray = IntArray(2)
	internal val blendWeightsScratch: FloatArray = FloatArray(2)

	public fun meshIdOf(meshIndex: Int): String = meshIds[meshIndex]
	public fun meshSlotOf(meshId: String): Int = meshSlotMap[meshId] ?: INVALID_SLOT

	public fun deformerIdOf(deformerIndex: Int): String = deformerIds[deformerIndex]
	public fun deformerSlotOf(deformerId: String): Int = deformerSlotMap[deformerId] ?: INVALID_SLOT

	public fun partIdOf(partIndex: Int): String = partIds[partIndex]
	public fun partSlotOf(partId: String): Int = partSlotMap[partId] ?: INVALID_SLOT

	public fun isMeshVerticesDirty(meshIndex: Int): Boolean =
		(meshDirtyFlags[meshIndex] and DIRTY_VERTICES) != 0

	public fun clearDirtyFlags() {
		meshDirtyFlags.fill(DIRTY_NONE)
	}

	/** Copies evaluated world `(x, y)` vertices for [meshIndex] into [out] at [outOffset]. */
	public fun copyMeshWorldVertices(meshIndex: Int, out: FloatArray, outOffset: Int = 0) {
		val start = meshVertexOffset[meshIndex] * 2
		val floatCount = meshVertexCount[meshIndex] * 2
		worldVertices.copyInto(out, outOffset, start, start + floatCount)
	}

	/** Marks [LiveParameterBus.FLAG_HAS_BINDINGS] on every parameter slot referenced by this rig. */
	public fun syncBoundParameterFlags(bus: LiveParameterBus) {
		val limit = minOf(bus.count, boundParamMask.size)
		for (slot in 0 until limit) {
			bus.setHasBindings(slot, boundParamMask[slot])
		}
	}

	internal fun applyDeformerWorld(deformerIndex: Int, x: Float, y: Float, out: FloatArray, outIndex: Int) {
		if (deformerKind[deformerIndex] == DEFORMER_WARP) {
			warpApply(
				cp = warpControlPoints,
				cpOffset = warpCpOffset[deformerIndex],
				cols = warpCols[deformerIndex],
				rows = warpRows[deformerIndex],
				bilinear = warpBilinear[deformerIndex],
				u = x,
				v = y,
				out = out,
				outIndex = outIndex,
			)
		} else {
			out[outIndex] = rotC15[deformerIndex] * y + rotC12[deformerIndex] * x + rotOx[deformerIndex]
			out[outIndex + 1] = rotC13[deformerIndex] * y + rotC14[deformerIndex] * x + rotOy[deformerIndex]
		}
	}

	internal sealed interface CompiledDeformer {
		val staticOpacity: Float
		val staticMultiplyR: Float
		val staticMultiplyG: Float
		val staticMultiplyB: Float
		val staticScreenR: Float
		val staticScreenG: Float
		val staticScreenB: Float
		val opacityChannel: CompiledScalarChannel?
		val multiplyChannel: CompiledColorChannel?
		val screenChannel: CompiledColorChannel?
		val refOpacity: Float
		val refMultiplyR: Float
		val refMultiplyG: Float
		val refMultiplyB: Float
		val refScreenR: Float
		val refScreenG: Float
		val refScreenB: Float

		class Warp(
			val latticeHeader: CompiledKeyGridHeader?,
			val latticeCellPoints: Array<FloatArray>?,
			override val staticOpacity: Float,
			override val staticMultiplyR: Float,
			override val staticMultiplyG: Float,
			override val staticMultiplyB: Float,
			override val staticScreenR: Float,
			override val staticScreenG: Float,
			override val staticScreenB: Float,
			override val opacityChannel: CompiledScalarChannel?,
			override val multiplyChannel: CompiledColorChannel?,
			override val screenChannel: CompiledColorChannel?,
			override val refOpacity: Float,
			override val refMultiplyR: Float,
			override val refMultiplyG: Float,
			override val refMultiplyB: Float,
			override val refScreenR: Float,
			override val refScreenG: Float,
			override val refScreenB: Float,
			val refLatticePoints: FloatArray?,
			val blendBindings: Array<CompiledWarpBlend>,
		) : CompiledDeformer

		class Rotation(
			val baseAngle: Float,
			val pivotHeader: CompiledKeyGridHeader?,
			val pivotX: FloatArray?,
			val pivotY: FloatArray?,
			val pivotAngle: FloatArray?,
			val pivotScale: FloatArray?,
			val staticFlipX: Boolean,
			val staticFlipY: Boolean,
			override val staticOpacity: Float,
			override val staticMultiplyR: Float,
			override val staticMultiplyG: Float,
			override val staticMultiplyB: Float,
			override val staticScreenR: Float,
			override val staticScreenG: Float,
			override val staticScreenB: Float,
			override val opacityChannel: CompiledScalarChannel?,
			override val multiplyChannel: CompiledColorChannel?,
			override val screenChannel: CompiledColorChannel?,
			val flipXChannel: CompiledFlagChannel?,
			val flipYChannel: CompiledFlagChannel?,
			override val refOpacity: Float,
			override val refMultiplyR: Float,
			override val refMultiplyG: Float,
			override val refMultiplyB: Float,
			override val refScreenR: Float,
			override val refScreenG: Float,
			override val refScreenB: Float,
			val refPivotX: Float,
			val refPivotY: Float,
			val refPivotAngle: Float,
			val refPivotScale: Float,
			val blendBindings: Array<CompiledRotationBlend>,
		) : CompiledDeformer
	}

	internal class CompiledWarpBlend(
		val paramSlot: Int,
		val keys: FloatArray,
		val neutralIndex: Int,
		val limits: Array<CompiledBlendLimit>,
		val points: Array<FloatArray?>,
		val opacities: FloatArray,
		val multiplyR: FloatArray,
		val multiplyG: FloatArray,
		val multiplyB: FloatArray,
		val screenR: FloatArray,
		val screenG: FloatArray,
		val screenB: FloatArray,
		val hasShape: BooleanArray,
	)

	internal class CompiledRotationBlend(
		val paramSlot: Int,
		val keys: FloatArray,
		val neutralIndex: Int,
		val limits: Array<CompiledBlendLimit>,
		val xs: FloatArray,
		val ys: FloatArray,
		val angles: FloatArray,
		val scales: FloatArray,
		val opacities: FloatArray,
		val multiplyR: FloatArray,
		val multiplyG: FloatArray,
		val multiplyB: FloatArray,
		val screenR: FloatArray,
		val screenG: FloatArray,
		val screenB: FloatArray,
		val hasShape: BooleanArray,
	)

	internal class CompiledMesh(
		val parentDeformerIndex: Int,
		val staticVisible: Boolean,
		val hasGeometry: Boolean,
		val offsetsHeader: CompiledKeyGridHeader?,
		val offsetCellDeltas: Array<FloatArray>?,
		val staticDrawOrder: Float,
		val staticOpacity: Float,
		val staticMultiplyR: Float,
		val staticMultiplyG: Float,
		val staticMultiplyB: Float,
		val staticScreenR: Float,
		val staticScreenG: Float,
		val staticScreenB: Float,
		val drawOrderChannel: CompiledScalarChannel?,
		val opacityChannel: CompiledScalarChannel?,
		val multiplyChannel: CompiledColorChannel?,
		val screenChannel: CompiledColorChannel?,
		val refDeltas: FloatArray?,
		val refDrawOrder: Float,
		val refOpacity: Float,
		val refMultiplyR: Float,
		val refMultiplyG: Float,
		val refMultiplyB: Float,
		val refScreenR: Float,
		val refScreenG: Float,
		val refScreenB: Float,
		val blendBindings: Array<CompiledMeshBlend>,
	)

	internal class CompiledMeshBlend(
		val paramSlot: Int,
		val keys: FloatArray,
		val neutralIndex: Int,
		val limits: Array<CompiledBlendLimit>,
		val deltas: Array<FloatArray?>,
		val drawOrders: FloatArray,
		val opacities: FloatArray,
		val multiplyR: FloatArray,
		val multiplyG: FloatArray,
		val multiplyB: FloatArray,
		val screenR: FloatArray,
		val screenG: FloatArray,
		val screenB: FloatArray,
		val hasShape: BooleanArray,
	)

	internal class CompiledPart(
		val staticDrawOrder: Float,
		val drawOrderChannel: CompiledScalarChannel?,
		val refDrawOrder: Float,
		val blendBindings: Array<CompiledPartBlend>,
	)

	internal class CompiledPartBlend(
		val paramSlot: Int,
		val keys: FloatArray,
		val neutralIndex: Int,
		val limits: Array<CompiledBlendLimit>,
		val drawOrders: FloatArray,
		val hasShape: BooleanArray,
	)

	internal class CompiledGlue(
		val meshAIndex: Int,
		val meshBIndex: Int,
		val vertexAIndices: IntArray,
		val vertexBIndices: IntArray,
		val weightsA: FloatArray,
		val weightsB: FloatArray,
		val staticIntensity: Float,
		val intensityChannel: CompiledScalarChannel?,
	)

	internal class CompiledRenderGroup(
		val partIndex: Int,
		val staticDrawOrder: Int,
		val drawOrderChannel: CompiledScalarChannel?,
		val isIsolated: Boolean,
		val staticOpacity: Float,
		val staticMultiplyR: Float,
		val staticMultiplyG: Float,
		val staticMultiplyB: Float,
		val staticScreenR: Float,
		val staticScreenG: Float,
		val staticScreenB: Float,
		val opacityChannel: CompiledScalarChannel?,
		val multiplyChannel: CompiledColorChannel?,
		val screenChannel: CompiledColorChannel?,
		val childIsGroup: BooleanArray,
		val childIndex: IntArray,
		val childGroups: Array<CompiledRenderGroup?>,
		val workOrder: IntArray,
		val workKeys: IntArray,
	)

	public companion object {
		public const val DEFORMER_WARP: Int = 0
		public const val DEFORMER_ROTATION: Int = 1

		public const val DIRTY_NONE: Int = 0
		public const val DIRTY_VERTICES: Int = 1 shl 0
		public const val DIRTY_RENDER_STATE: Int = 1 shl 1
		public const val DIRTY_VISIBILITY: Int = 1 shl 2
		public const val DIRTY_ORDER: Int = 1 shl 3

		public fun compile(
			ir: RigIR,
			parameterSlots: ParameterSlotTable = ParameterSlotTable.fromRig(ir),
			negateWorldY: Boolean = false,
		): CompiledRig {
			val paramCount = parameterSlots.count
			val boundMask = BooleanArray(paramCount)
			val defaultValues = FloatArray(paramCount) { parameterSlots.defaultOf(it) }

			var maxCornerCap = 1
			fun trackGrid(header: CompiledKeyGridHeader?) {
				if (header != null && header.maxCorners > maxCornerCap) {
					maxCornerCap = header.maxCorners
				}
			}

			// First pass over grids to find maxCorners for scratch sizing while compiling.
			val sortedDeformers = topologicalSortDeformers(ir.deformers)
			val deformerCount = sortedDeformers.size
			val deformerIds = Array(deformerCount) { sortedDeformers[it]?.id ?: ir.deformers[it].id }
			val deformerSlotMap = HashMap<String, Int>(deformerCount * 2)
			for (i in 0 until deformerCount) {
				deformerSlotMap[deformerIds[i]] = i
			}

			val deformerKind = IntArray(deformerCount)
			val deformerParent = IntArray(deformerCount) { -1 }
			val deformerVisible = BooleanArray(deformerCount)
			val deformerAccY = FloatArray(deformerCount) { 1f }
			val deformerOpacity = FloatArray(deformerCount) { 1f }
			val deformerMultiplyR = FloatArray(deformerCount) { 1f }
			val deformerMultiplyG = FloatArray(deformerCount) { 1f }
			val deformerMultiplyB = FloatArray(deformerCount) { 1f }
			val deformerScreenR = FloatArray(deformerCount)
			val deformerScreenG = FloatArray(deformerCount)
			val deformerScreenB = FloatArray(deformerCount)

			val warpCols = IntArray(deformerCount)
			val warpRows = IntArray(deformerCount)
			val warpBilinear = BooleanArray(deformerCount)
			val warpCpOffset = IntArray(deformerCount)
			val warpCpCount = IntArray(deformerCount)
			var totalWarpCpFloats = 0
			for (i in 0 until deformerCount) {
				val d = sortedDeformers[i]
				if (d is Deformer.Warp) {
					val pts = (d.rows + 1) * (d.columns + 1)
					warpCols[i] = d.columns
					warpRows[i] = d.rows
					warpBilinear[i] = d.isQuadTransformCompatible()
					warpCpOffset[i] = totalWarpCpFloats
					warpCpCount[i] = pts
					totalWarpCpFloats += pts * 2
				}
			}
			val warpControlPoints = FloatArray(totalWarpCpFloats)

			val rotC12 = FloatArray(deformerCount)
			val rotC13 = FloatArray(deformerCount)
			val rotC14 = FloatArray(deformerCount)
			val rotC15 = FloatArray(deformerCount)
			val rotOx = FloatArray(deformerCount)
			val rotOy = FloatArray(deformerCount)
			val rotWorldAngle = FloatArray(deformerCount)
			val rotFlipX = BooleanArray(deformerCount)
			val rotFlipY = BooleanArray(deformerCount)

			// Compute maxCorners across the rig first so default-pose reference evaluation shares scratch safely.
			var scratchMax = 16
			fun noteAxisCount(count: Int) {
				val c = if (count >= 30) 1 shl 20 else (1 shl count)
				if (c > scratchMax) scratchMax = c
			}
			for (d in ir.deformers) {
				when (d) {
					is Deformer.Warp -> d.lattice?.let { noteAxisCount(it.axes.size) }
					is Deformer.Rotation -> d.pivot?.let { noteAxisCount(it.axes.size) }
				}
				d.channels.values.forEach { noteAxisCount(it.axes.size) }
			}
			for (m in ir.meshes) {
				m.offsets?.let { noteAxisCount(it.axes.size) }
				m.channels.values.forEach { noteAxisCount(it.axes.size) }
			}
			for (p in ir.parts) p.channels.values.forEach { noteAxisCount(it.axes.size) }
			for (g in ir.glues) g.channels.values.forEach { noteAxisCount(it.axes.size) }
			fun scanRenderGroup(group: RenderGroup) {
				group.channels.values.forEach { noteAxisCount(it.axes.size) }
				for (child in group.children) if (child is RenderGroup) scanRenderGroup(child)
			}
			scanRenderGroup(ir.renderRoot)

			val cornerIdxScratch = IntArray(scratchMax)
			val cornerWeightScratch = FloatArray(scratchMax)
			val colorScratch = FloatArray(3)

			val compiledDeformers = Array<CompiledDeformer>(deformerCount) { i ->
				val d = sortedDeformers[i]
				if (d == null) {
					// Cyclic/orphaned deformer sentinel; remains permanently hidden.
					return@Array CompiledDeformer.Rotation(
						baseAngle = 0f, pivotHeader = null, pivotX = null, pivotY = null, pivotAngle = null, pivotScale = null,
						staticFlipX = false, staticFlipY = false, staticOpacity = 1f,
						staticMultiplyR = 1f, staticMultiplyG = 1f, staticMultiplyB = 1f,
						staticScreenR = 0f, staticScreenG = 0f, staticScreenB = 0f,
						opacityChannel = null, multiplyChannel = null, screenChannel = null,
						flipXChannel = null, flipYChannel = null,
						refOpacity = 1f, refMultiplyR = 1f, refMultiplyG = 1f, refMultiplyB = 1f,
						refScreenR = 0f, refScreenG = 0f, refScreenB = 0f,
						refPivotX = 0f, refPivotY = 0f, refPivotAngle = 0f, refPivotScale = 1f,
						blendBindings = emptyArray(),
					)
				}
				deformerParent[i] = d.parent?.let { deformerSlotMap[it] } ?: -1
				val opacityCh = CompiledScalarChannel.compile(d.channels[Channel.OPACITY], parameterSlots, boundMask)
				val multCh = CompiledColorChannel.compile(d.channels[Channel.MULTIPLY_COLOR], parameterSlots, boundMask)
				val screenCh = CompiledColorChannel.compile(d.channels[Channel.SCREEN_COLOR], parameterSlots, boundMask)
				trackGrid(opacityCh?.header); trackGrid(multCh?.header); trackGrid(screenCh?.header)

				val refOpacity = opacityCh?.sampleOrStatic(d.opacity, defaultValues, cornerIdxScratch, cornerWeightScratch) ?: d.opacity
				if (multCh != null) {
					multCh.sampleInto(d.multiply.red, d.multiply.green, d.multiply.blue, defaultValues, cornerIdxScratch, cornerWeightScratch, colorScratch, 0)
				} else {
					colorScratch[0] = d.multiply.red; colorScratch[1] = d.multiply.green; colorScratch[2] = d.multiply.blue
				}
				val refMultR = colorScratch[0]; val refMultG = colorScratch[1]; val refMultB = colorScratch[2]
				if (screenCh != null) {
					screenCh.sampleInto(d.screen.red, d.screen.green, d.screen.blue, defaultValues, cornerIdxScratch, cornerWeightScratch, colorScratch, 0)
				} else {
					colorScratch[0] = d.screen.red; colorScratch[1] = d.screen.green; colorScratch[2] = d.screen.blue
				}
				val refScrR = colorScratch[0]; val refScrG = colorScratch[1]; val refScrB = colorScratch[2]

				when (d) {
					is Deformer.Warp -> {
						deformerKind[i] = DEFORMER_WARP
						val latHeader = d.lattice?.let { CompiledKeyGridHeader.compile(it, parameterSlots, boundMask) }
						trackGrid(latHeader)
						val latPoints = d.lattice?.let { g -> Array(g.cells.size) { c -> g.cells[c].form.points.shared() } }
						val ptFloatCount = ((d.rows + 1) * (d.columns + 1)) * 2
						val refLat = if (d.shapes.isNotEmpty()) {
							computeDefaultWarpPoints(latHeader, latPoints, ptFloatCount, defaultValues, cornerIdxScratch, cornerWeightScratch)
						} else {
							null
						}
						CompiledDeformer.Warp(
							latticeHeader = latHeader,
							latticeCellPoints = latPoints,
							staticOpacity = d.opacity,
							staticMultiplyR = d.multiply.red, staticMultiplyG = d.multiply.green, staticMultiplyB = d.multiply.blue,
							staticScreenR = d.screen.red, staticScreenG = d.screen.green, staticScreenB = d.screen.blue,
							opacityChannel = opacityCh, multiplyChannel = multCh, screenChannel = screenCh,
							refOpacity = refOpacity,
							refMultiplyR = refMultR, refMultiplyG = refMultG, refMultiplyB = refMultB,
							refScreenR = refScrR, refScreenG = refScrG, refScreenB = refScrB,
							refLatticePoints = refLat,
							blendBindings = compileWarpBlends(d.shapes, parameterSlots, boundMask),
						)
					}
					is Deformer.Rotation -> {
						deformerKind[i] = DEFORMER_ROTATION
						val pivHeader = d.pivot?.let { CompiledKeyGridHeader.compile(it, parameterSlots, boundMask) }
						trackGrid(pivHeader)
						val cells = d.pivot?.cells
						val pivX = cells?.let { FloatArray(it.size) { c -> it[c].form.x } }
						val pivY = cells?.let { FloatArray(it.size) { c -> it[c].form.y } }
						val pivAngle = cells?.let { FloatArray(it.size) { c -> it[c].form.angle } }
						val pivScale = cells?.let { FloatArray(it.size) { c -> it[c].form.scale } }
						val flipXCh = CompiledFlagChannel.compile(d.channels[Channel.FLIP_X], parameterSlots, boundMask)
						val flipYCh = CompiledFlagChannel.compile(d.channels[Channel.FLIP_Y], parameterSlots, boundMask)
						trackGrid(flipXCh?.header); trackGrid(flipYCh?.header)

						var refPx = 0f; var refPy = 0f; var refPA = 0f; var refPS = 1f
						if (d.shapes.isNotEmpty() && pivHeader != null && pivX != null && pivY != null && pivAngle != null && pivScale != null) {
							val cc = pivHeader.resolveCorners(defaultValues, cornerIdxScratch, cornerWeightScratch)
							if (cc > 0) {
								var sx = 0f; var sy = 0f; var sa = 0f; var ss = 0f; var any = false
								for (ci in 0 until cc) {
									val cs = pivHeader.lookupCellSlot(cornerIdxScratch[ci])
									if (cs < 0) continue
									any = true
									val w = cornerWeightScratch[ci]
									sx += w * pivX[cs]; sy += w * pivY[cs]; sa += w * pivAngle[cs]; ss += w * pivScale[cs]
								}
								if (any) {
									refPx = sx; refPy = sy; refPA = sa; refPS = ss
								}
							}
						}

						CompiledDeformer.Rotation(
							baseAngle = d.baseAngle,
							pivotHeader = pivHeader,
							pivotX = pivX, pivotY = pivY, pivotAngle = pivAngle, pivotScale = pivScale,
							staticFlipX = d.flipX, staticFlipY = d.flipY,
							staticOpacity = d.opacity,
							staticMultiplyR = d.multiply.red, staticMultiplyG = d.multiply.green, staticMultiplyB = d.multiply.blue,
							staticScreenR = d.screen.red, staticScreenG = d.screen.green, staticScreenB = d.screen.blue,
							opacityChannel = opacityCh, multiplyChannel = multCh, screenChannel = screenCh,
							flipXChannel = flipXCh, flipYChannel = flipYCh,
							refOpacity = refOpacity,
							refMultiplyR = refMultR, refMultiplyG = refMultG, refMultiplyB = refMultB,
							refScreenR = refScrR, refScreenG = refScrG, refScreenB = refScrB,
							refPivotX = refPx, refPivotY = refPy, refPivotAngle = refPA, refPivotScale = refPS,
							blendBindings = compileRotationBlends(d.shapes, parameterSlots, boundMask),
						)
					}
				}
			}

			val hiddenMeshesByPart = computeHiddenMeshesByPart(ir)

			val meshCount = ir.meshes.size
			val meshIds = Array(meshCount) { ir.meshes[it].id }
			val meshSlotMap = HashMap<String, Int>(meshCount * 2)
			for (i in 0 until meshCount) meshSlotMap[meshIds[i]] = i

			val meshVertexOffset = IntArray(meshCount)
			val meshVertexCount = IntArray(meshCount)
			var totalVerts = 0
			for (i in 0 until meshCount) {
				val vCount = (ir.meshes[i].geometry?.positions?.size ?: 0) / 2
				meshVertexOffset[i] = totalVerts
				meshVertexCount[i] = vCount
				totalVerts += vCount
			}
			val restVertices = FloatArray(totalVerts * 2)
			val localVertices = FloatArray(totalVerts * 2)
			val worldVertices = FloatArray(totalVerts * 2)
			for (i in 0 until meshCount) {
				val pos = ir.meshes[i].geometry?.positions?.shared() ?: continue
				val floatOffset = meshVertexOffset[i] * 2
				val floatCount = meshVertexCount[i] * 2
				pos.copyInto(restVertices, floatOffset, 0, floatCount)
				pos.copyInto(localVertices, floatOffset, 0, floatCount)
				pos.copyInto(worldVertices, floatOffset, 0, floatCount)
			}

			val meshDrawOrder = FloatArray(meshCount) { ir.meshes[it].drawOrder }
			val meshOpacity = FloatArray(meshCount) { ir.meshes[it].opacity }
			val meshMultiplyR = FloatArray(meshCount) { ir.meshes[it].multiply.red }
			val meshMultiplyG = FloatArray(meshCount) { ir.meshes[it].multiply.green }
			val meshMultiplyB = FloatArray(meshCount) { ir.meshes[it].multiply.blue }
			val meshScreenR = FloatArray(meshCount) { ir.meshes[it].screen.red }
			val meshScreenG = FloatArray(meshCount) { ir.meshes[it].screen.green }
			val meshScreenB = FloatArray(meshCount) { ir.meshes[it].screen.blue }
			val meshVisible = BooleanArray(meshCount)
			val meshPoseActive = BooleanArray(meshCount)
			val meshDirtyFlags = IntArray(meshCount)

			val compiledMeshes = Array(meshCount) { i ->
				val m = ir.meshes[i]
				val parentIdx = m.parent?.let { deformerSlotMap[it] } ?: -1
				val offsetsHeader = m.offsets?.let { CompiledKeyGridHeader.compile(it, parameterSlots, boundMask) }
				trackGrid(offsetsHeader)
				val cellDeltas = m.offsets?.let { g -> Array(g.cells.size) { c -> g.cells[c].form.deltas.shared() } }

				val doCh = CompiledScalarChannel.compile(m.channels[Channel.DRAW_ORDER], parameterSlots, boundMask)
				val opCh = CompiledScalarChannel.compile(m.channels[Channel.OPACITY], parameterSlots, boundMask)
				val muCh = CompiledColorChannel.compile(m.channels[Channel.MULTIPLY_COLOR], parameterSlots, boundMask)
				val scCh = CompiledColorChannel.compile(m.channels[Channel.SCREEN_COLOR], parameterSlots, boundMask)
				trackGrid(doCh?.header); trackGrid(opCh?.header); trackGrid(muCh?.header); trackGrid(scCh?.header)

				val hasBlends = m.shapes.isNotEmpty()
				val refDeltas = if (hasBlends && offsetsHeader != null && cellDeltas != null) {
					computeDefaultMeshDeltas(offsetsHeader, cellDeltas, defaultValues, cornerIdxScratch, cornerWeightScratch)
				} else {
					null
				}
				val refDo = if (hasBlends) {
					doCh?.sampleOrStatic(m.drawOrder, defaultValues, cornerIdxScratch, cornerWeightScratch) ?: m.drawOrder
				} else m.drawOrder
				val refOp = if (hasBlends) {
					opCh?.sampleOrStatic(m.opacity, defaultValues, cornerIdxScratch, cornerWeightScratch) ?: m.opacity
				} else m.opacity
				var refMR = m.multiply.red; var refMG = m.multiply.green; var refMB = m.multiply.blue
				if (hasBlends && muCh != null) {
					muCh.sampleInto(refMR, refMG, refMB, defaultValues, cornerIdxScratch, cornerWeightScratch, colorScratch, 0)
					refMR = colorScratch[0]; refMG = colorScratch[1]; refMB = colorScratch[2]
				}
				var refSR = m.screen.red; var refSG = m.screen.green; var refSB = m.screen.blue
				if (hasBlends && scCh != null) {
					scCh.sampleInto(refSR, refSG, refSB, defaultValues, cornerIdxScratch, cornerWeightScratch, colorScratch, 0)
					refSR = colorScratch[0]; refSG = colorScratch[1]; refSB = colorScratch[2]
				}

				CompiledMesh(
					parentDeformerIndex = if (m.parent != null && parentIdx < 0) -2 else parentIdx,
					staticVisible = m.visible && m.id !in hiddenMeshesByPart,
					hasGeometry = m.geometry != null,
					offsetsHeader = offsetsHeader,
					offsetCellDeltas = cellDeltas,
					staticDrawOrder = m.drawOrder,
					staticOpacity = m.opacity,
					staticMultiplyR = m.multiply.red, staticMultiplyG = m.multiply.green, staticMultiplyB = m.multiply.blue,
					staticScreenR = m.screen.red, staticScreenG = m.screen.green, staticScreenB = m.screen.blue,
					drawOrderChannel = doCh, opacityChannel = opCh, multiplyChannel = muCh, screenChannel = scCh,
					refDeltas = refDeltas,
					refDrawOrder = refDo, refOpacity = refOp,
					refMultiplyR = refMR, refMultiplyG = refMG, refMultiplyB = refMB,
					refScreenR = refSR, refScreenG = refSG, refScreenB = refSB,
					blendBindings = compileMeshBlends(m.shapes, parameterSlots, boundMask),
				)
			}

			val partCount = ir.parts.size
			val partIds = Array(partCount) { ir.parts[it].id }
			val partSlotMap = HashMap<String, Int>(partCount * 2)
			for (i in 0 until partCount) partSlotMap[partIds[i]] = i

			val partDrawOrder = FloatArray(partCount) { ir.parts[it].drawOrder.toFloat() }
			val partHasAnimatedDrawOrder = BooleanArray(partCount)
			val partOpacity = FloatArray(partCount) { ir.parts[it].composite.opacity }
			val partMultiplyR = FloatArray(partCount) { ir.parts[it].composite.multiply.red }
			val partMultiplyG = FloatArray(partCount) { ir.parts[it].composite.multiply.green }
			val partMultiplyB = FloatArray(partCount) { ir.parts[it].composite.multiply.blue }
			val partScreenR = FloatArray(partCount) { ir.parts[it].composite.screen.red }
			val partScreenG = FloatArray(partCount) { ir.parts[it].composite.screen.green }
			val partScreenB = FloatArray(partCount) { ir.parts[it].composite.screen.blue }

			val compiledParts = Array(partCount) { i ->
				val p = ir.parts[i]
				val doCh = CompiledScalarChannel.compile(p.channels[Channel.DRAW_ORDER], parameterSlots, boundMask)
				trackGrid(doCh?.header)
				val refDo = if (p.shapes.isNotEmpty()) {
					doCh?.sampleOrStatic(p.drawOrder.toFloat(), defaultValues, cornerIdxScratch, cornerWeightScratch)
						?: p.drawOrder.toFloat()
				} else p.drawOrder.toFloat()
				CompiledPart(
					staticDrawOrder = p.drawOrder.toFloat(),
					drawOrderChannel = doCh,
					refDrawOrder = refDo,
					blendBindings = compilePartBlends(p.shapes, parameterSlots, boundMask),
				)
			}

			val compiledGlues = Array(ir.glues.size) { i ->
				val g = ir.glues[i]
				val intensityCh = CompiledScalarChannel.compile(g.channels[Channel.GLUE_INTENSITY], parameterSlots, boundMask)
				trackGrid(intensityCh?.header)
				val pairs = g.pairs
				CompiledGlue(
					meshAIndex = meshSlotMap[g.meshA] ?: -1,
					meshBIndex = meshSlotMap[g.meshB] ?: -1,
					vertexAIndices = IntArray(pairs.size) { pairs[it].a },
					vertexBIndices = IntArray(pairs.size) { pairs[it].b },
					weightsA = FloatArray(pairs.size) { pairs[it].weightA },
					weightsB = FloatArray(pairs.size) { pairs[it].weightB },
					staticIntensity = g.intensity,
					intensityChannel = intensityCh,
				)
			}

			val placedMeshes = HashSet<String>(meshCount * 2)
			fun collectPlaced(group: RenderGroup) {
				for (child in group.children) {
					when (child) {
						is RenderMesh -> placedMeshes.add(child.id)
						is RenderGroup -> collectPlaced(child)
					}
				}
			}
			collectPlaced(ir.renderRoot)
			val missingRootMeshes = ir.meshes.filter { it.id !in placedMeshes }.map { RenderMesh(it.id) }
			val fullRenderRoot = if (missingRootMeshes.isEmpty()) {
				ir.renderRoot
			} else {
				ir.renderRoot.copy(children = ir.renderRoot.children + missingRootMeshes)
			}
			val compiledRenderRoot = compileRenderGroup(
				group = fullRenderRoot,
				meshSlotMap = meshSlotMap,
				partSlotMap = partSlotMap,
				partById = ir.parts.associateBy { it.id },
				slots = parameterSlots,
				boundParamMask = boundMask,
				trackGrid = ::trackGrid,
			)

			return CompiledRig(
				parameterSlots = parameterSlots,
				negateWorldY = negateWorldY,
				meshIds = meshIds,
				meshSlotMap = meshSlotMap,
				deformerIds = deformerIds,
				deformerSlotMap = deformerSlotMap,
				partIds = partIds,
				partSlotMap = partSlotMap,
				meshVertexOffset = meshVertexOffset,
				meshVertexCount = meshVertexCount,
				totalVertexCount = totalVerts,
				restVertices = restVertices,
				localVertices = localVertices,
				worldVertices = worldVertices,
				meshDrawOrder = meshDrawOrder,
				meshOpacity = meshOpacity,
				meshMultiplyR = meshMultiplyR, meshMultiplyG = meshMultiplyG, meshMultiplyB = meshMultiplyB,
				meshScreenR = meshScreenR, meshScreenG = meshScreenG, meshScreenB = meshScreenB,
				meshVisible = meshVisible,
				meshPoseActive = meshPoseActive,
				meshDirtyFlags = meshDirtyFlags,
				deformerKind = deformerKind,
				deformerParent = deformerParent,
				deformerVisible = deformerVisible,
				deformerAccY = deformerAccY,
				deformerOpacity = deformerOpacity,
				deformerMultiplyR = deformerMultiplyR, deformerMultiplyG = deformerMultiplyG, deformerMultiplyB = deformerMultiplyB,
				deformerScreenR = deformerScreenR, deformerScreenG = deformerScreenG, deformerScreenB = deformerScreenB,
				warpCols = warpCols,
				warpRows = warpRows,
				warpBilinear = warpBilinear,
				warpCpOffset = warpCpOffset,
				warpCpCount = warpCpCount,
				warpControlPoints = warpControlPoints,
				rotC12 = rotC12, rotC13 = rotC13, rotC14 = rotC14, rotC15 = rotC15, rotOx = rotOx, rotOy = rotOy,
				rotWorldAngle = rotWorldAngle,
				rotFlipX = rotFlipX, rotFlipY = rotFlipY,
				partDrawOrder = partDrawOrder,
				partHasAnimatedDrawOrder = partHasAnimatedDrawOrder,
				partOpacity = partOpacity,
				partMultiplyR = partMultiplyR, partMultiplyG = partMultiplyG, partMultiplyB = partMultiplyB,
				partScreenR = partScreenR, partScreenG = partScreenG, partScreenB = partScreenB,
				sortedMeshOrder = IntArray(meshCount),
				boundParamMask = boundMask,
				deformers = compiledDeformers,
				meshes = compiledMeshes,
				parts = compiledParts,
				glues = compiledGlues,
				renderRoot = compiledRenderRoot,
				cornerIndicesScratch = IntArray(maxCornerCap),
				cornerWeightsScratch = FloatArray(maxCornerCap),
			)
		}

		private fun Deformer.Warp.isQuadTransformCompatible(): Boolean = bilinear

		/**
		 * Topologically sorts deformers so every parent precedes its children; cycles or unresolvable
		 * parents produce `null` slots so they remain deterministically inactive.
		 */
		private fun topologicalSortDeformers(deformers: List<Deformer>): Array<Deformer?> {
			val n = deformers.size
			if (n == 0) return emptyArray()
			val idToInput = HashMap<String, Int>(n * 2)
			for (i in 0 until n) idToInput[deformers[i].id] = i

			val children = Array(n) { ArrayList<Int>(2) }
			val inDegree = IntArray(n)
			for (i in 0 until n) {
				val pid = deformers[i].parent ?: continue
				val pIdx = idToInput[pid] ?: continue
				children[pIdx].add(i)
				inDegree[i]++
			}

			val queue = IntArray(n)
			var head = 0
			var tail = 0
			for (i in 0 until n) {
				if (inDegree[i] == 0) queue[tail++] = i
			}

			val result = Array<Deformer?>(n) { null }
			var outIdx = 0
			while (head < tail) {
				val cur = queue[head++]
				result[outIdx++] = deformers[cur]
				for (child in children[cur]) {
					if (--inDegree[child] == 0) {
						queue[tail++] = child
					}
				}
			}
			return result
		}

		private fun computeHiddenMeshesByPart(ir: RigIR): Set<String> {
			val hidden = HashSet<String>()
			val partById = ir.parts.associateBy { it.id }
			fun hide(part: Part) {
				for (child in part.children) {
					when (child) {
						is ChildRef.MeshRef -> hidden.add(child.id)
						is ChildRef.PartRef -> partById[child.id]?.let(::hide)
					}
				}
			}
			for (part in ir.parts) {
				if (!part.visible) hide(part)
			}
			return hidden
		}

		private fun computeDefaultWarpPoints(
			header: CompiledKeyGridHeader?,
			cellPoints: Array<FloatArray>?,
			floatCount: Int,
			defaultValues: FloatArray,
			cornerIdx: IntArray,
			cornerWeights: FloatArray,
		): FloatArray {
			val out = FloatArray(floatCount)
			if (header == null || cellPoints == null) return out
			val cc = header.resolveCorners(defaultValues, cornerIdx, cornerWeights)
			if (cc == 0) return out
			for (ci in 0 until cc) {
				val cs = header.lookupCellSlot(cornerIdx[ci])
				if (cs < 0) continue
				val pts = cellPoints[cs]
				val w = cornerWeights[ci]
				val lim = minOf(out.size, pts.size)
				for (k in 0 until lim) out[k] += w * pts[k]
			}
			return out
		}

		private fun computeDefaultMeshDeltas(
			header: CompiledKeyGridHeader,
			cellDeltas: Array<FloatArray>,
			defaultValues: FloatArray,
			cornerIdx: IntArray,
			cornerWeights: FloatArray,
		): FloatArray? {
			val cc = header.resolveCorners(defaultValues, cornerIdx, cornerWeights)
			if (cc == 0) return null
			val len = cellDeltas.firstOrNull()?.size ?: 0
			val out = FloatArray(len)
			for (ci in 0 until cc) {
				val cs = header.lookupCellSlot(cornerIdx[ci])
				if (cs < 0) continue
				val d = cellDeltas[cs]
				val w = cornerWeights[ci]
				val lim = minOf(out.size, d.size)
				for (k in 0 until lim) out[k] += w * d[k]
			}
			return out
		}

		private fun compileWarpBlends(
			bindings: List<BlendBinding<LatticeShape>>,
			slots: ParameterSlotTable,
			boundMask: BooleanArray,
		): Array<CompiledWarpBlend> = Array(bindings.size) { bi ->
			val b = bindings[bi]
			val pSlot = slots.slotOf(b.parameter)
			if (pSlot >= 0) boundMask[pSlot] = true
			val kCount = b.shapes.size
			val points = Array<FloatArray?>(kCount) { k -> b.shapes[k]?.points?.shared() }
			val op = FloatArray(kCount) { k -> b.shapes[k]?.opacity ?: 0f }
			val mr = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.red ?: 0f }
			val mg = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.green ?: 0f }
			val mb = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.blue ?: 0f }
			val sr = FloatArray(kCount) { k -> b.shapes[k]?.screen?.red ?: 0f }
			val sg = FloatArray(kCount) { k -> b.shapes[k]?.screen?.green ?: 0f }
			val sb = FloatArray(kCount) { k -> b.shapes[k]?.screen?.blue ?: 0f }
			val has = BooleanArray(kCount) { k -> b.shapes[k] != null }
			CompiledWarpBlend(
				paramSlot = pSlot,
				keys = b.keys.shared(),
				neutralIndex = b.neutralIndex,
				limits = CompiledBlendLimit.compileAll(b.limits, slots, boundMask),
				points = points,
				opacities = op,
				multiplyR = mr, multiplyG = mg, multiplyB = mb,
				screenR = sr, screenG = sg, screenB = sb,
				hasShape = has,
			)
		}

		private fun compileRotationBlends(
			bindings: List<BlendBinding<PivotShape>>,
			slots: ParameterSlotTable,
			boundMask: BooleanArray,
		): Array<CompiledRotationBlend> = Array(bindings.size) { bi ->
			val b = bindings[bi]
			val pSlot = slots.slotOf(b.parameter)
			if (pSlot >= 0) boundMask[pSlot] = true
			val kCount = b.shapes.size
			CompiledRotationBlend(
				paramSlot = pSlot,
				keys = b.keys.shared(),
				neutralIndex = b.neutralIndex,
				limits = CompiledBlendLimit.compileAll(b.limits, slots, boundMask),
				xs = FloatArray(kCount) { k -> b.shapes[k]?.x ?: 0f },
				ys = FloatArray(kCount) { k -> b.shapes[k]?.y ?: 0f },
				angles = FloatArray(kCount) { k -> b.shapes[k]?.angle ?: 0f },
				scales = FloatArray(kCount) { k -> b.shapes[k]?.scale ?: 0f },
				opacities = FloatArray(kCount) { k -> b.shapes[k]?.opacity ?: 0f },
				multiplyR = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.red ?: 0f },
				multiplyG = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.green ?: 0f },
				multiplyB = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.blue ?: 0f },
				screenR = FloatArray(kCount) { k -> b.shapes[k]?.screen?.red ?: 0f },
				screenG = FloatArray(kCount) { k -> b.shapes[k]?.screen?.green ?: 0f },
				screenB = FloatArray(kCount) { k -> b.shapes[k]?.screen?.blue ?: 0f },
				hasShape = BooleanArray(kCount) { k -> b.shapes[k] != null },
			)
		}

		private fun compileMeshBlends(
			bindings: List<BlendBinding<MeshShape>>,
			slots: ParameterSlotTable,
			boundMask: BooleanArray,
		): Array<CompiledMeshBlend> = Array(bindings.size) { bi ->
			val b = bindings[bi]
			val pSlot = slots.slotOf(b.parameter)
			if (pSlot >= 0) boundMask[pSlot] = true
			val kCount = b.shapes.size
			CompiledMeshBlend(
				paramSlot = pSlot,
				keys = b.keys.shared(),
				neutralIndex = b.neutralIndex,
				limits = CompiledBlendLimit.compileAll(b.limits, slots, boundMask),
				deltas = Array(kCount) { k -> b.shapes[k]?.deltas?.shared() },
				drawOrders = FloatArray(kCount) { k -> b.shapes[k]?.drawOrder ?: 0f },
				opacities = FloatArray(kCount) { k -> b.shapes[k]?.opacity ?: 0f },
				multiplyR = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.red ?: 0f },
				multiplyG = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.green ?: 0f },
				multiplyB = FloatArray(kCount) { k -> b.shapes[k]?.multiply?.blue ?: 0f },
				screenR = FloatArray(kCount) { k -> b.shapes[k]?.screen?.red ?: 0f },
				screenG = FloatArray(kCount) { k -> b.shapes[k]?.screen?.green ?: 0f },
				screenB = FloatArray(kCount) { k -> b.shapes[k]?.screen?.blue ?: 0f },
				hasShape = BooleanArray(kCount) { k -> b.shapes[k] != null },
			)
		}

		private fun compilePartBlends(
			bindings: List<BlendBinding<PartShape>>,
			slots: ParameterSlotTable,
			boundMask: BooleanArray,
		): Array<CompiledPartBlend> = Array(bindings.size) { bi ->
			val b = bindings[bi]
			val pSlot = slots.slotOf(b.parameter)
			if (pSlot >= 0) boundMask[pSlot] = true
			val kCount = b.shapes.size
			CompiledPartBlend(
				paramSlot = pSlot,
				keys = b.keys.shared(),
				neutralIndex = b.neutralIndex,
				limits = CompiledBlendLimit.compileAll(b.limits, slots, boundMask),
				drawOrders = FloatArray(kCount) { k -> b.shapes[k]?.drawOrder ?: 0f },
				hasShape = BooleanArray(kCount) { k -> b.shapes[k] != null },
			)
		}

		private fun compileRenderGroup(
			group: RenderGroup,
			meshSlotMap: Map<String, Int>,
			partSlotMap: Map<String, Int>,
			partById: Map<String, Part>,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray,
			trackGrid: (CompiledKeyGridHeader?) -> Unit,
		): CompiledRenderGroup {
			val partId = group.part
			val partIndex = partId?.let { partSlotMap[it] } ?: -1
			val doCh = CompiledScalarChannel.compile(group.channels[Channel.DRAW_ORDER], slots, boundParamMask)
			trackGrid(doCh?.header)

			val composite = group.composite
			val isIsolated = partId != null && (composite != null || partById[partId]?.groupMode == GroupMode.ISOLATED)
			val opCh = if (isIsolated) CompiledScalarChannel.compile(group.channels[Channel.OPACITY], slots, boundParamMask) else null
			val muCh = if (isIsolated) CompiledColorChannel.compile(group.channels[Channel.MULTIPLY_COLOR], slots, boundParamMask) else null
			val scCh = if (isIsolated) CompiledColorChannel.compile(group.channels[Channel.SCREEN_COLOR], slots, boundParamMask) else null
			trackGrid(opCh?.header); trackGrid(muCh?.header); trackGrid(scCh?.header)

			val cCount = group.children.size
			val childIsGroup = BooleanArray(cCount)
			val childIndex = IntArray(cCount) { -1 }
			val childGroups = arrayOfNulls<CompiledRenderGroup>(cCount)
			for (i in 0 until cCount) {
				when (val child = group.children[i]) {
					is RenderMesh -> {
						childIsGroup[i] = false
						childIndex[i] = meshSlotMap[child.id] ?: -1
					}
					is RenderGroup -> {
						childIsGroup[i] = true
						childGroups[i] = compileRenderGroup(child, meshSlotMap, partSlotMap, partById, slots, boundParamMask, trackGrid)
					}
				}
			}
			return CompiledRenderGroup(
				partIndex = partIndex,
				staticDrawOrder = group.drawOrder,
				drawOrderChannel = doCh,
				isIsolated = isIsolated,
				staticOpacity = composite?.opacity ?: 1f,
				staticMultiplyR = composite?.multiply?.red ?: 1f,
				staticMultiplyG = composite?.multiply?.green ?: 1f,
				staticMultiplyB = composite?.multiply?.blue ?: 1f,
				staticScreenR = composite?.screen?.red ?: 0f,
				staticScreenG = composite?.screen?.green ?: 0f,
				staticScreenB = composite?.screen?.blue ?: 0f,
				opacityChannel = opCh,
				multiplyChannel = muCh,
				screenChannel = scCh,
				childIsGroup = childIsGroup,
				childIndex = childIndex,
				childGroups = childGroups,
				workOrder = IntArray(cCount) { it },
				workKeys = IntArray(cCount),
			)
		}
	}
}
