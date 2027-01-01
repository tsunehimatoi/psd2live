/**
 * Deterministic, topologically sorted, zero-allocation frame evaluation pipeline
 * covering motion, physics, parameter links/constraints, deformers, meshes, and render order.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.eval.probeInheritedAngleRadians
import io.github.psd2live.format.model.ExpressionBlend
import io.github.psd2live.format.model.RigIR
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.floor

/**
 * Deterministic, topologically sorted, zero-allocation frame evaluation pipeline:
 *
 * `input -> motion hook -> physics hook -> parameter links/constraints -> normalize/lock -> blendshapes & rig deform -> driven outputs`
 */
public class EvaluationGraph private constructor(
	public val parameterSlots: ParameterSlotTable,
	public val motionHook: MotionHook?,
	public val physicsHook: PhysicsHook?,
	public val outputHook: OutputHook?,
	private val compiledOps: Array<CompiledOp>,
	public val hasLinkCycle: Boolean,
	private val opDescriptions: Array<String>,
) {
	/** Hook invoked during stage 2 to apply motion curves, auto-blink, breathing, or gaze. */
	public fun interface MotionHook {
		public fun apply(bus: LiveParameterBus, rig: CompiledRig?, dt: Float)
	}

	/** Hook invoked during stage 3 to step secondary pendulum/spring physics into [LiveParameterBus]. */
	public fun interface PhysicsHook {
		public fun step(bus: LiveParameterBus, rig: CompiledRig?, dt: Float)
	}

	/** Hook invoked after stage 6 once [LiveParameterBus.drivenValues] and [CompiledRig] buffers are finalized. */
	public fun interface OutputHook {
		public fun onEvaluated(bus: LiveParameterBus, rig: CompiledRig?)
	}

	public enum class CyclePolicy {
		THROW,
		BREAK_DETERMINISTICALLY,
	}

	public data class WeightedSource(val parameter: String, val weight: Float)

	/** Declarative parameter link or constraint compiled into the topological evaluation graph. */
	public sealed interface ParameterLinkOp {
		public data class LinearLink(
			val sourceParam: String,
			val targetParam: String,
			val scale: Float = 1f,
			val bias: Float = 0f,
			val additive: Boolean = false,
		) : ParameterLinkOp

		public data class WeightedSumLink(
			val targetParam: String,
			val sources: List<WeightedSource>,
			val bias: Float = 0f,
			val additive: Boolean = false,
		) : ParameterLinkOp

		public data class ExpressionDriver(
			val targetParam: String,
			val blend: ExpressionBlend,
			val value: Float,
			val weight: Float = 1f,
			val sourceParam: String? = null,
		) : ParameterLinkOp

		public data class ClampConstraint(
			val targetParam: String,
			val min: Float,
			val max: Float,
		) : ParameterLinkOp

		public data class SnapToKeysConstraint(
			val targetParam: String,
		) : ParameterLinkOp

		public data class RangeOrderConstraint(
			val lowerParam: String,
			val upperParam: String,
			val minGap: Float = 0f,
		) : ParameterLinkOp
	}

	private sealed interface CompiledOp {
		class Linear(
			val sourceSlot: Int,
			val targetSlot: Int,
			val scale: Float,
			val bias: Float,
			val additive: Boolean,
		) : CompiledOp

		class WeightedSum(
			val targetSlot: Int,
			val sourceSlots: IntArray,
			val weights: FloatArray,
			val bias: Float,
			val additive: Boolean,
		) : CompiledOp

		class Expression(
			val targetSlot: Int,
			val sourceSlot: Int,
			val blend: ExpressionBlend,
			val value: Float,
			val weight: Float,
		) : CompiledOp

		class Clamp(
			val targetSlot: Int,
			val min: Float,
			val max: Float,
		) : CompiledOp

		class SnapToKeys(
			val targetSlot: Int,
			val keys: FloatArray,
		) : CompiledOp

		class RangeOrder(
			val lowerSlot: Int,
			val upperSlot: Int,
			val minGap: Float,
		) : CompiledOp
	}

	public val compiledOpCount: Int get() = compiledOps.size

	/** Cold-path diagnostic returning the compiled topological execution order of link/constraint ops. */
	public fun executionOrderDiagnostics(): List<String> = opDescriptions.toList()

	/**
	 * Executes the full zero-allocation evaluation pipeline for one frame of [dt] seconds.
	 */
	public fun evaluate(bus: LiveParameterBus, rig: CompiledRig? = null, dt: Float = 0f) {
		evaluateParameters(bus, rig, dt)
		if (rig != null) {
			evaluateRig(bus, rig)
		}
		outputHook?.onEvaluated(bus, rig)
	}

	/**
	 * Executes stages 1..4 (`input -> motion -> physics -> links/constraints -> normalize/lock`)
	 * without deforming mesh vertices.
	 */
	public fun evaluateParameters(bus: LiveParameterBus, rig: CompiledRig? = null, dt: Float = 0f) {
		// 1. Input: copy authored (or preview-override) base pose into drivenValues.
		bus.prepareDrivenFromAuthored()

		// 2. Motion hook (curves, blink, breathing, gaze).
		motionHook?.apply(bus, rig, dt)

		// 3. Physics hook (pendulum / spring follow-through).
		physicsHook?.step(bus, rig, dt)

		// 4. Topologically sorted parameter links & constraints.
		evaluateLinksAndConstraints(bus)

		// 5. Final parameter normalization & lock enforcement.
		finalizeDrivenParameters(bus)
	}

	private fun evaluateLinksAndConstraints(bus: LiveParameterBus) {
		val driven = bus.drivenValues
		for (i in compiledOps.indices) {
			when (val op = compiledOps[i]) {
				is CompiledOp.Linear -> {
					if (bus.isLocked(op.targetSlot)) continue
					val src = driven[op.sourceSlot]
					val out = src * op.scale + op.bias
					if (op.additive) {
						bus.writeDrivenAdditive(op.targetSlot, out)
					} else {
						bus.writeDriven(op.targetSlot, out)
					}
				}
				is CompiledOp.WeightedSum -> {
					if (bus.isLocked(op.targetSlot)) continue
					var sum = op.bias
					for (k in op.sourceSlots.indices) {
						sum += driven[op.sourceSlots[k]] * op.weights[k]
					}
					if (op.additive) {
						bus.writeDrivenAdditive(op.targetSlot, sum)
					} else {
						bus.writeDriven(op.targetSlot, sum)
					}
				}
				is CompiledOp.Expression -> {
					if (bus.isLocked(op.targetSlot)) continue
					val w = op.weight.coerceIn(0f, 1f)
					if (w <= 0f) continue
					val exprVal = if (op.sourceSlot >= 0) driven[op.sourceSlot] * op.value else op.value
					val cur = driven[op.targetSlot]
					val targetVal = when (op.blend) {
						ExpressionBlend.ADD -> cur + exprVal * w
						ExpressionBlend.MULTIPLY -> cur * (1f - w + exprVal * w)
						ExpressionBlend.OVERWRITE -> cur * (1f - w) + exprVal * w
					}
					bus.writeDriven(op.targetSlot, targetVal)
				}
				is CompiledOp.Clamp -> {
					if (bus.isLocked(op.targetSlot)) continue
					val clamped = driven[op.targetSlot].coerceIn(op.min, op.max)
					bus.writeDriven(op.targetSlot, clamped)
				}
				is CompiledOp.SnapToKeys -> {
					if (bus.isLocked(op.targetSlot)) continue
					val cur = driven[op.targetSlot]
					val keys = op.keys
					var best = keys[0]
					var bestDist = abs(cur - best)
					for (k in 1 until keys.size) {
						val dist = abs(cur - keys[k])
						if (dist < bestDist) {
							bestDist = dist
							best = keys[k]
						}
					}
					bus.writeDriven(op.targetSlot, best)
				}
				is CompiledOp.RangeOrder -> {
					val lo = driven[op.lowerSlot]
					val hi = driven[op.upperSlot]
					if (lo + op.minGap > hi) {
						if (!bus.isLocked(op.upperSlot)) {
							bus.writeDriven(op.upperSlot, lo + op.minGap)
						} else if (!bus.isLocked(op.lowerSlot)) {
							bus.writeDriven(op.lowerSlot, hi - op.minGap)
						}
					}
				}
			}
		}
	}

	private fun finalizeDrivenParameters(bus: LiveParameterBus) {
		val driven = bus.drivenValues
		for (slot in 0 until bus.count) {
			driven[slot] = if (bus.isLocked(slot)) {
				bus.effectiveBaseValue(slot)
			} else {
				bus.normalizeValue(slot, driven[slot])
			}
		}
	}

	/**
	 * Executes stage 5b..6: evaluates deformer cascade, blend shapes, mesh vertex deformation,
	 * glue seam-welding, part channels, back-to-front render order, and dirty VBO flags into [rig].
	 */
	public fun evaluateRig(bus: LiveParameterBus, rig: CompiledRig) {
		val values = bus.drivenValues
		val firstEval = !rig.hasEvaluated

		evaluateDeformers(values, rig)
		evaluateMeshes(values, rig, firstEval)
		applyGlues(values, rig)
		evaluateRenderOrderAndParts(values, rig)

		rig.hasEvaluated = true
	}

	private fun evaluateDeformers(values: FloatArray, rig: CompiledRig) {
		val cornerIdx = rig.cornerIndicesScratch
		val cornerWeights = rig.cornerWeightsScratch
		val colorScratch = rig.colorScratch
		val probeScratch = rig.probeScratch
		val blendKeys = rig.blendKeyIndicesScratch
		val blendWeights = rig.blendWeightsScratch

		for (dIdx in 0 until rig.deformerCount) {
			val parentIdx = rig.deformerParent[dIdx]
			if (parentIdx >= 0 && !rig.deformerVisible[parentIdx]) {
				rig.deformerVisible[dIdx] = false
				continue
			}
			when (val d = rig.deformers[dIdx]) {
				is CompiledRig.CompiledDeformer.Warp -> {
					val latHeader = d.latticeHeader
					val latCells = d.latticeCellPoints
					if (latHeader == null || latCells == null) {
						rig.deformerVisible[dIdx] = false
						continue
					}
					val cc = latHeader.resolveCorners(values, cornerIdx, cornerWeights)
					if (cc == 0) {
						rig.deformerVisible[dIdx] = false
						continue
					}
					rig.deformerVisible[dIdx] = true

					val cpOffset = rig.warpCpOffset[dIdx]
					val cpFloatCount = rig.warpCpCount[dIdx] * 2
					val cp = rig.warpControlPoints
					cp.fill(0f, cpOffset, cpOffset + cpFloatCount)
					for (ci in 0 until cc) {
						val cs = latHeader.lookupCellSlot(cornerIdx[ci])
						if (cs < 0) continue
						val src = latCells[cs]
						val w = cornerWeights[ci]
						val lim = minOf(cpFloatCount, src.size)
						for (k in 0 until lim) {
							cp[cpOffset + k] += w * src[k]
						}
					}

					val opCh = d.opacityChannel
					var opacity = if (opCh != null) opCh.sampleOrStatic(d.staticOpacity, values, cornerIdx, cornerWeights) else d.staticOpacity
					if (d.multiplyChannel != null) {
						d.multiplyChannel.sampleInto(d.staticMultiplyR, d.staticMultiplyG, d.staticMultiplyB, values, cornerIdx, cornerWeights, colorScratch, 0)
					} else {
						colorScratch[0] = d.staticMultiplyR; colorScratch[1] = d.staticMultiplyG; colorScratch[2] = d.staticMultiplyB
					}
					var multR = colorScratch[0]; var multG = colorScratch[1]; var multB = colorScratch[2]
					if (d.screenChannel != null) {
						d.screenChannel.sampleInto(d.staticScreenR, d.staticScreenG, d.staticScreenB, values, cornerIdx, cornerWeights, colorScratch, 0)
					} else {
						colorScratch[0] = d.staticScreenR; colorScratch[1] = d.staticScreenG; colorScratch[2] = d.staticScreenB
					}
					var scrR = colorScratch[0]; var scrG = colorScratch[1]; var scrB = colorScratch[2]

					if (d.blendBindings.isNotEmpty()) {
						var blendOp = 0f
						var blendMR = 0f; var blendMG = 0f; var blendMB = 0f
						var blendSR = 0f; var blendSG = 0f; var blendSB = 0f
						var contributed = false
						val refPts = d.refLatticePoints
						for (bi in d.blendBindings.indices) {
							val b = d.blendBindings[bi]
							val lim = evaluateLimitMultiplier(b.limits, values)
							val act = resolveActiveBlendKeys(b.paramSlot, b.keys, b.neutralIndex, lim, values, blendKeys, blendWeights)
							for (ai in 0 until act) {
								val ki = blendKeys[ai]
								if (!b.hasShape[ki]) continue
								val w = blendWeights[ai]
								val pts = b.points[ki]
								if (pts != null && refPts != null) {
									val nFloats = minOf(cpFloatCount, minOf(pts.size, refPts.size))
									for (k in 0 until nFloats) {
										cp[cpOffset + k] += w * (pts[k] - refPts[k])
									}
								}
								contributed = true
								blendOp += w * (b.opacities[ki] - d.refOpacity)
								blendMR += w * (b.multiplyR[ki] - d.refMultiplyR)
								blendMG += w * (b.multiplyG[ki] - d.refMultiplyG)
								blendMB += w * (b.multiplyB[ki] - d.refMultiplyB)
								blendSR += w * (b.screenR[ki] - d.refScreenR)
								blendSG += w * (b.screenG[ki] - d.refScreenG)
								blendSB += w * (b.screenB[ki] - d.refScreenB)
							}
						}
						if (contributed) {
							opacity = (opacity + blendOp).coerceIn(0f, 1f)
							multR = (multR + blendMR).coerceIn(0f, 1f)
							multG = (multG + blendMG).coerceIn(0f, 1f)
							multB = (multB + blendMB).coerceIn(0f, 1f)
							scrR = (scrR + blendSR).coerceIn(0f, 1f)
							scrG = (scrG + blendSG).coerceIn(0f, 1f)
							scrB = (scrB + blendSB).coerceIn(0f, 1f)
						} else {
							opacity = opacity.coerceIn(0f, 1f)
						}
					} else {
						opacity = opacity.coerceAtLeast(0f)
					}

					if (parentIdx >= 0) {
						opacity *= rig.deformerOpacity[parentIdx]
						multR = (multR.coerceIn(0f, 1f) * rig.deformerMultiplyR[parentIdx]).coerceIn(0f, 1f)
						multG = (multG.coerceIn(0f, 1f) * rig.deformerMultiplyG[parentIdx]).coerceIn(0f, 1f)
						multB = (multB.coerceIn(0f, 1f) * rig.deformerMultiplyB[parentIdx]).coerceIn(0f, 1f)
						scrR = screenCompose(scrR.coerceIn(0f, 1f), rig.deformerScreenR[parentIdx]).coerceIn(0f, 1f)
						scrG = screenCompose(scrG.coerceIn(0f, 1f), rig.deformerScreenG[parentIdx]).coerceIn(0f, 1f)
						scrB = screenCompose(scrB.coerceIn(0f, 1f), rig.deformerScreenB[parentIdx]).coerceIn(0f, 1f)

						val ptCount = rig.warpCpCount[dIdx]
						for (pi in 0 until ptCount) {
							val idx = cpOffset + pi * 2
							rig.applyDeformerWorld(parentIdx, cp[idx], cp[idx + 1], cp, idx)
						}
						rig.deformerAccY[dIdx] = rig.deformerAccY[parentIdx]
					} else {
						multR = multR.coerceIn(0f, 1f); multG = multG.coerceIn(0f, 1f); multB = multB.coerceIn(0f, 1f)
						scrR = scrR.coerceIn(0f, 1f); scrG = scrG.coerceIn(0f, 1f); scrB = scrB.coerceIn(0f, 1f)
						rig.deformerAccY[dIdx] = 1f
					}

					rig.deformerOpacity[dIdx] = opacity
					rig.deformerMultiplyR[dIdx] = multR; rig.deformerMultiplyG[dIdx] = multG; rig.deformerMultiplyB[dIdx] = multB
					rig.deformerScreenR[dIdx] = scrR; rig.deformerScreenG[dIdx] = scrG; rig.deformerScreenB[dIdx] = scrB
				}

				is CompiledRig.CompiledDeformer.Rotation -> {
					val pivHeader = d.pivotHeader
					val pivX = d.pivotX; val pivY = d.pivotY
					val pivAngle = d.pivotAngle; val pivScale = d.pivotScale
					if (pivHeader == null || pivX == null || pivY == null || pivAngle == null || pivScale == null) {
						rig.deformerVisible[dIdx] = false
						continue
					}
					val cc = pivHeader.resolveCorners(values, cornerIdx, cornerWeights)
					if (cc == 0) {
						rig.deformerVisible[dIdx] = false
						continue
					}
					rig.deformerVisible[dIdx] = true

					var originX = 0f
					var originY = 0f
					var scaleAccum = 0f
					var angleAccum = 0f
					for (ci in 0 until cc) {
						val cs = pivHeader.lookupCellSlot(cornerIdx[ci])
						if (cs < 0) continue
						val w = cornerWeights[ci]
						originX += w * pivX[cs]
						originY += w * pivY[cs]
						scaleAccum += w * pivScale[cs]
						angleAccum += w * pivAngle[cs]
					}

					val opCh = d.opacityChannel
					var opacity = if (opCh != null) opCh.sampleOrStatic(d.staticOpacity, values, cornerIdx, cornerWeights) else d.staticOpacity
					if (d.multiplyChannel != null) {
						d.multiplyChannel.sampleInto(d.staticMultiplyR, d.staticMultiplyG, d.staticMultiplyB, values, cornerIdx, cornerWeights, colorScratch, 0)
					} else {
						colorScratch[0] = d.staticMultiplyR; colorScratch[1] = d.staticMultiplyG; colorScratch[2] = d.staticMultiplyB
					}
					var multR = colorScratch[0]; var multG = colorScratch[1]; var multB = colorScratch[2]
					if (d.screenChannel != null) {
						d.screenChannel.sampleInto(d.staticScreenR, d.staticScreenG, d.staticScreenB, values, cornerIdx, cornerWeights, colorScratch, 0)
					} else {
						colorScratch[0] = d.staticScreenR; colorScratch[1] = d.staticScreenG; colorScratch[2] = d.staticScreenB
					}
					var scrR = colorScratch[0]; var scrG = colorScratch[1]; var scrB = colorScratch[2]

					if (d.blendBindings.isNotEmpty()) {
						var blendOp = 0f
						var blendMR = 0f; var blendMG = 0f; var blendMB = 0f
						var blendSR = 0f; var blendSG = 0f; var blendSB = 0f
						var contributed = false
						for (bi in d.blendBindings.indices) {
							val b = d.blendBindings[bi]
							val lim = evaluateLimitMultiplier(b.limits, values)
							val act = resolveActiveBlendKeys(b.paramSlot, b.keys, b.neutralIndex, lim, values, blendKeys, blendWeights)
							for (ai in 0 until act) {
								val ki = blendKeys[ai]
								if (!b.hasShape[ki]) continue
								val w = blendWeights[ai]
								originX += w * (b.xs[ki] - d.refPivotX)
								originY += w * (b.ys[ki] - d.refPivotY)
								angleAccum += w * (b.angles[ki] - d.refPivotAngle)
								scaleAccum += w * (b.scales[ki] - d.refPivotScale)
								contributed = true
								blendOp += w * (b.opacities[ki] - d.refOpacity)
								blendMR += w * (b.multiplyR[ki] - d.refMultiplyR)
								blendMG += w * (b.multiplyG[ki] - d.refMultiplyG)
								blendMB += w * (b.multiplyB[ki] - d.refMultiplyB)
								blendSR += w * (b.screenR[ki] - d.refScreenR)
								blendSG += w * (b.screenG[ki] - d.refScreenG)
								blendSB += w * (b.screenB[ki] - d.refScreenB)
							}
						}
						if (contributed) {
							opacity = (opacity + blendOp).coerceIn(0f, 1f)
							multR = (multR + blendMR).coerceIn(0f, 1f)
							multG = (multG + blendMG).coerceIn(0f, 1f)
							multB = (multB + blendMB).coerceIn(0f, 1f)
							scrR = (scrR + blendSR).coerceIn(0f, 1f)
							scrG = (scrG + blendSG).coerceIn(0f, 1f)
							scrB = (scrB + blendSB).coerceIn(0f, 1f)
						} else {
							opacity = opacity.coerceIn(0f, 1f)
						}
					} else {
						opacity = opacity.coerceAtLeast(0f)
					}

					val fxCh = d.flipXChannel
					val fyCh = d.flipYChannel
					val flipX = if (fxCh != null) fxCh.sampleOrStatic(d.staticFlipX, values, cornerIdx, cornerWeights) else d.staticFlipX
					val flipY = if (fyCh != null) fyCh.sampleOrStatic(d.staticFlipY, values, cornerIdx, cornerWeights) else d.staticFlipY
					rig.rotFlipX[dIdx] = flipX
					rig.rotFlipY[dIdx] = flipY

					val angleDegrees = d.baseAngle + angleAccum
					val parentAccY = if (parentIdx >= 0) rig.deformerAccY[parentIdx] else 1f
					val scale = parentAccY * scaleAccum

					val worldOriginX: Float
					val worldOriginY: Float
					val worldAngle: Float
					if (parentIdx < 0) {
						multR = multR.coerceIn(0f, 1f); multG = multG.coerceIn(0f, 1f); multB = multB.coerceIn(0f, 1f)
						scrR = scrR.coerceIn(0f, 1f); scrG = scrG.coerceIn(0f, 1f); scrB = scrB.coerceIn(0f, 1f)
						worldOriginX = originX
						worldOriginY = originY
						worldAngle = angleDegrees
					} else {
						opacity *= rig.deformerOpacity[parentIdx]
						multR = (multR.coerceIn(0f, 1f) * rig.deformerMultiplyR[parentIdx]).coerceIn(0f, 1f)
						multG = (multG.coerceIn(0f, 1f) * rig.deformerMultiplyG[parentIdx]).coerceIn(0f, 1f)
						multB = (multB.coerceIn(0f, 1f) * rig.deformerMultiplyB[parentIdx]).coerceIn(0f, 1f)
						scrR = screenCompose(scrR.coerceIn(0f, 1f), rig.deformerScreenR[parentIdx]).coerceIn(0f, 1f)
						scrG = screenCompose(scrG, rig.deformerScreenG[parentIdx]).coerceIn(0f, 1f)
						scrB = screenCompose(scrB, rig.deformerScreenB[parentIdx]).coerceIn(0f, 1f)

						rig.applyDeformerWorld(parentIdx, originX, originY, probeScratch, 0)
						val worldPosX = probeScratch[0]
						val worldPosY = probeScratch[1]
						worldOriginX = worldPosX
						worldOriginY = worldPosY
						worldAngle = if (rig.deformerKind[parentIdx] == CompiledRig.DEFORMER_ROTATION) {
							val half = (if (rig.rotFlipY[parentIdx]) 180f else 0f) + (if (rig.deformerAccY[parentIdx] < 0f) 180f else 0f)
							rig.rotWorldAngle[parentIdx] + angleDegrees + half
						} else {
							val inherited = probeInheritedAngleRadians(
								originX,
								originY,
								worldPosX,
								worldPosY,
								-0.1f,
								probeScratch,
							) { px, py, out, outIdx -> rig.applyDeformerWorld(parentIdx, px, py, out, outIdx) }
							angleDegrees - inherited * 180f / PI_F
						}
					}

					rig.deformerOpacity[dIdx] = opacity
					rig.deformerMultiplyR[dIdx] = multR; rig.deformerMultiplyG[dIdx] = multG; rig.deformerMultiplyB[dIdx] = multB
					rig.deformerScreenR[dIdx] = scrR; rig.deformerScreenG[dIdx] = scrG; rig.deformerScreenB[dIdx] = scrB
					rig.deformerAccY[dIdx] = scale
					rig.rotWorldAngle[dIdx] = worldAngle
					writeRotationXform(
						angleDegrees = worldAngle,
						scale = scale,
						flipX = flipX,
						flipY = flipY,
						ox = worldOriginX,
						oy = worldOriginY,
						outC12 = rig.rotC12,
						outC13 = rig.rotC13,
						outC14 = rig.rotC14,
						outC15 = rig.rotC15,
						outOx = rig.rotOx,
						outOy = rig.rotOy,
						index = dIdx,
					)
				}
			}
		}
	}

	private fun evaluateMeshes(values: FloatArray, rig: CompiledRig, firstEval: Boolean) {
		val cornerIdx = rig.cornerIndicesScratch
		val cornerWeights = rig.cornerWeightsScratch
		val colorScratch = rig.colorScratch
		val probeScratch = rig.probeScratch
		val blendKeys = rig.blendKeyIndicesScratch
		val blendWeights = rig.blendWeightsScratch
		val rest = rig.restVertices
		val local = rig.localVertices
		val posed = rig.meshScratch
		val world = rig.worldVertices
		val negateY = rig.negateWorldY

		for (mIdx in 0 until rig.meshCount) {
			val m = rig.meshes[mIdx]
			val parentIdx = m.parentDeformerIndex
			val parentMissingOrHidden = parentIdx == -2 || (parentIdx >= 0 && !rig.deformerVisible[parentIdx])
			var cornerCount = 0
			val poseActive = if (!m.hasGeometry || parentMissingOrHidden) {
				false
			} else if (m.offsetsHeader != null) {
				cornerCount = m.offsetsHeader.resolveCorners(values, cornerIdx, cornerWeights)
				cornerCount > 0
			} else {
				true
			}

			rig.meshPoseActive[mIdx] = poseActive
			val newVisible = poseActive && m.staticVisible
			var dirty = CompiledRig.DIRTY_NONE
			if (firstEval || rig.meshVisible[mIdx] != newVisible) {
				dirty = dirty or CompiledRig.DIRTY_VISIBILITY
			}
			rig.meshVisible[mIdx] = newVisible
			if (!poseActive) {
				rig.meshDirtyFlags[mIdx] = rig.meshDirtyFlags[mIdx] or dirty
				continue
			}

			val vCount = rig.meshVertexCount[mIdx]
			val floatStart = rig.meshVertexOffset[mIdx] * 2
			val floatCount = vCount * 2
			rest.copyInto(posed, 0, floatStart, floatStart + floatCount)

			val offsets = rig.offsetSum.start(posed, floatCount)
			if (m.offsetsHeader != null && m.offsetCellDeltas != null) {
				for (ci in 0 until cornerCount) {
					offsets.add(m.offsetCellDeltas.getOrNull(m.offsetsHeader.lookupCellSlot(cornerIdx[ci])), cornerWeights[ci])
				}
			} else {
				offsets.add(null, 1f)
			}

			val doCh = m.drawOrderChannel
			val opCh = m.opacityChannel
			var drawOrder = if (doCh != null) doCh.sampleOrStatic(m.staticDrawOrder, values, cornerIdx, cornerWeights) else m.staticDrawOrder
			var opacity = if (opCh != null) opCh.sampleOrStatic(m.staticOpacity, values, cornerIdx, cornerWeights) else m.staticOpacity
			if (m.multiplyChannel != null) {
				m.multiplyChannel.sampleInto(m.staticMultiplyR, m.staticMultiplyG, m.staticMultiplyB, values, cornerIdx, cornerWeights, colorScratch, 0)
			} else {
				colorScratch[0] = m.staticMultiplyR; colorScratch[1] = m.staticMultiplyG; colorScratch[2] = m.staticMultiplyB
			}
			var multR = colorScratch[0]; var multG = colorScratch[1]; var multB = colorScratch[2]
			if (m.screenChannel != null) {
				m.screenChannel.sampleInto(m.staticScreenR, m.staticScreenG, m.staticScreenB, values, cornerIdx, cornerWeights, colorScratch, 0)
			} else {
				colorScratch[0] = m.staticScreenR; colorScratch[1] = m.staticScreenG; colorScratch[2] = m.staticScreenB
			}
			var scrR = colorScratch[0]; var scrG = colorScratch[1]; var scrB = colorScratch[2]

			if (m.blendBindings.isNotEmpty()) {
				var shaped = 0f
				for (bi in m.blendBindings.indices) {
					val b = m.blendBindings[bi]
					val lim = evaluateLimitMultiplier(b.limits, values)
					val act = resolveActiveBlendKeys(b.paramSlot, b.keys, b.neutralIndex, lim, values, blendKeys, blendWeights)
					for (ai in 0 until act) {
						val ki = blendKeys[ai]
						if (!b.hasShape[ki]) continue
						val w = blendWeights[ai]
						val deltas = b.deltas[ki]
						if (deltas != null) {
							offsets.add(deltas, w)
							shaped += w
						}
						drawOrder += w * (b.drawOrders[ki] - m.refDrawOrder)
						opacity += w * (b.opacities[ki] - m.refOpacity)
						multR += w * (b.multiplyR[ki] - m.refMultiplyR)
						multG += w * (b.multiplyG[ki] - m.refMultiplyG)
						multB += w * (b.multiplyB[ki] - m.refMultiplyB)
						scrR += w * (b.screenR[ki] - m.refScreenR)
						scrG += w * (b.screenG[ki] - m.refScreenG)
						scrB += w * (b.screenB[ki] - m.refScreenB)
					}
				}
				// Shape deltas are targets: they replace the ones the default pose has.
				if (shaped != 0f) {
					if (m.refCells.isEmpty()) offsets.add(null, -shaped)
					for (ri in m.refCells.indices) {
						offsets.add(m.offsetCellDeltas?.getOrNull(m.refCells[ri]), -shaped * m.refCellWeights[ri])
					}
				}
				opacity = opacity.coerceIn(0f, 1f)
				multR = multR.coerceIn(0f, 1f); multG = multG.coerceIn(0f, 1f); multB = multB.coerceIn(0f, 1f)
				scrR = scrR.coerceIn(0f, 1f); scrG = scrG.coerceIn(0f, 1f); scrB = scrB.coerceIn(0f, 1f)
			}
			offsets.finish()
			posed.copyInto(local, floatStart, 0, floatCount)

			opacity = opacity.coerceAtLeast(0f)
			multR = multR.coerceIn(0f, 1f); multG = multG.coerceIn(0f, 1f); multB = multB.coerceIn(0f, 1f)
			scrR = scrR.coerceIn(0f, 1f); scrG = scrG.coerceIn(0f, 1f); scrB = scrB.coerceIn(0f, 1f)
			if (parentIdx >= 0) {
				opacity = (opacity * rig.deformerOpacity[parentIdx]).coerceIn(0f, 1f)
				multR = (multR * rig.deformerMultiplyR[parentIdx]).coerceIn(0f, 1f)
				multG = (multG * rig.deformerMultiplyG[parentIdx]).coerceIn(0f, 1f)
				multB = (multB * rig.deformerMultiplyB[parentIdx]).coerceIn(0f, 1f)
				scrR = screenCompose(scrR, rig.deformerScreenR[parentIdx]).coerceIn(0f, 1f)
				scrG = screenCompose(scrG, rig.deformerScreenG[parentIdx]).coerceIn(0f, 1f)
				scrB = screenCompose(scrB, rig.deformerScreenB[parentIdx]).coerceIn(0f, 1f)
			}
			opacity = opacity.coerceIn(0f, 1f)

			var vertsChanged = firstEval
			if (parentIdx >= 0) {
				for (vi in 0 until vCount) {
					val idx = floatStart + vi * 2
					rig.applyDeformerWorld(parentIdx, local[idx], local[idx + 1], probeScratch, 0)
					val wx = probeScratch[0]
					val wy = if (negateY) -probeScratch[1] else probeScratch[1]
					if (world[idx] != wx || world[idx + 1] != wy) {
						world[idx] = wx
						world[idx + 1] = wy
						vertsChanged = true
					}
				}
			} else {
				for (vi in 0 until vCount) {
					val idx = floatStart + vi * 2
					val wx = local[idx]
					val wy = if (negateY) -local[idx + 1] else local[idx + 1]
					if (world[idx] != wx || world[idx + 1] != wy) {
						world[idx] = wx
						world[idx + 1] = wy
						vertsChanged = true
					}
				}
			}
			if (vertsChanged) dirty = dirty or CompiledRig.DIRTY_VERTICES

			if (firstEval || rig.meshDrawOrder[mIdx] != drawOrder || rig.meshOpacity[mIdx] != opacity ||
				rig.meshMultiplyR[mIdx] != multR || rig.meshMultiplyG[mIdx] != multG || rig.meshMultiplyB[mIdx] != multB ||
				rig.meshScreenR[mIdx] != scrR || rig.meshScreenG[mIdx] != scrG || rig.meshScreenB[mIdx] != scrB
			) {
				dirty = dirty or CompiledRig.DIRTY_RENDER_STATE
			}
			rig.meshDrawOrder[mIdx] = drawOrder
			rig.meshOpacity[mIdx] = opacity
			rig.meshMultiplyR[mIdx] = multR; rig.meshMultiplyG[mIdx] = multG; rig.meshMultiplyB[mIdx] = multB
			rig.meshScreenR[mIdx] = scrR; rig.meshScreenG[mIdx] = scrG; rig.meshScreenB[mIdx] = scrB
			rig.meshDirtyFlags[mIdx] = rig.meshDirtyFlags[mIdx] or dirty
		}
	}

	private fun applyGlues(values: FloatArray, rig: CompiledRig) {
		val cornerIdx = rig.cornerIndicesScratch
		val cornerWeights = rig.cornerWeightsScratch
		val world = rig.worldVertices

		for (gi in rig.glues.indices) {
			val g = rig.glues[gi]
			val mA = g.meshAIndex
			val mB = g.meshBIndex
			if (mA < 0 || mB < 0 || !rig.meshPoseActive[mA] || !rig.meshPoseActive[mB]) continue

			val intCh = g.intensityChannel
			val intensity = if (intCh != null) intCh.sampleOrStatic(g.staticIntensity, values, cornerIdx, cornerWeights) else g.staticIntensity
			val baseA = rig.meshVertexOffset[mA] * 2
			val countA = rig.meshVertexCount[mA] * 2
			val baseB = rig.meshVertexOffset[mB] * 2
			val countB = rig.meshVertexCount[mB] * 2

			var changedA = false
			var changedB = false
			for (pi in g.vertexAIndices.indices) {
				val vA = g.vertexAIndices[pi] * 2
				val vB = g.vertexBIndices[pi] * 2
				if (vA < 0 || vA + 1 >= countA || vB < 0 || vB + 1 >= countB) continue
				val idxA = baseA + vA
				val idxB = baseB + vB
				val ax = world[idxA]; val ay = world[idxA + 1]
				val bx = world[idxB]; val by = world[idxB + 1]
				val nax = (bx - ax) * g.weightsA[pi] * intensity + ax
				val nay = (by - ay) * g.weightsA[pi] * intensity + ay
				val nbx = (ax - bx) * g.weightsB[pi] * intensity + bx
				val nby = (ay - by) * g.weightsB[pi] * intensity + by
				if (nax != ax || nay != ay) {
					world[idxA] = nax; world[idxA + 1] = nay
					changedA = true
				}
				if (nbx != bx || nby != by) {
					world[idxB] = nbx; world[idxB + 1] = nby
					changedB = true
				}
			}
			if (changedA) rig.meshDirtyFlags[mA] = rig.meshDirtyFlags[mA] or CompiledRig.DIRTY_VERTICES
			if (changedB) rig.meshDirtyFlags[mB] = rig.meshDirtyFlags[mB] or CompiledRig.DIRTY_VERTICES
		}
	}

	private fun evaluateRenderOrderAndParts(values: FloatArray, rig: CompiledRig) {
		val cornerIdx = rig.cornerIndicesScratch
		val cornerWeights = rig.cornerWeightsScratch
		val blendKeys = rig.blendKeyIndicesScratch
		val blendWeights = rig.blendWeightsScratch
		val colorScratch = rig.colorScratch

		for (pIdx in 0 until rig.partCount) {
			val part = rig.parts[pIdx]
			val doCh = part.drawOrderChannel
			val tracked = if (doCh != null) doCh.sampleOrNaN(values, cornerIdx, cornerWeights) else Float.NaN
			var blendDelta = 0f
			var hasBlendDelta = false
			for (bi in part.blendBindings.indices) {
				val b = part.blendBindings[bi]
				val lim = evaluateLimitMultiplier(b.limits, values)
				val act = resolveActiveBlendKeys(b.paramSlot, b.keys, b.neutralIndex, lim, values, blendKeys, blendWeights)
				for (ai in 0 until act) {
					val ki = blendKeys[ai]
					if (!b.hasShape[ki]) continue
					hasBlendDelta = true
					blendDelta += blendWeights[ai] * (b.drawOrders[ki] - part.refDrawOrder)
				}
			}
			if (!tracked.isNaN() || hasBlendDelta) {
				val base = if (!tracked.isNaN()) tracked else part.staticDrawOrder
				rig.partDrawOrder[pIdx] = base + blendDelta
				rig.partHasAnimatedDrawOrder[pIdx] = true
			} else {
				rig.partDrawOrder[pIdx] = part.staticDrawOrder
				rig.partHasAnimatedDrawOrder[pIdx] = false
			}
		}

		rig.sortedMeshCount = 0
		emitSortedRenderGroup(rig.renderRoot, values, rig, cornerIdx, cornerWeights, colorScratch)
	}

	private fun emitSortedRenderGroup(
		group: CompiledRig.CompiledRenderGroup,
		values: FloatArray,
		rig: CompiledRig,
		cornerIdx: IntArray,
		cornerWeights: FloatArray,
		colorScratch: FloatArray,
	) {
		val pIdx = group.partIndex
		if (group.isIsolated && pIdx >= 0) {
			val opCh = group.opacityChannel
			rig.partOpacity[pIdx] = if (opCh != null) opCh.sampleOrStatic(group.staticOpacity, values, cornerIdx, cornerWeights)
				else group.staticOpacity
			if (group.multiplyChannel != null) {
				group.multiplyChannel.sampleInto(group.staticMultiplyR, group.staticMultiplyG, group.staticMultiplyB, values, cornerIdx, cornerWeights, colorScratch, 0)
				rig.partMultiplyR[pIdx] = colorScratch[0]; rig.partMultiplyG[pIdx] = colorScratch[1]; rig.partMultiplyB[pIdx] = colorScratch[2]
			} else {
				rig.partMultiplyR[pIdx] = group.staticMultiplyR; rig.partMultiplyG[pIdx] = group.staticMultiplyG; rig.partMultiplyB[pIdx] = group.staticMultiplyB
			}
			if (group.screenChannel != null) {
				group.screenChannel.sampleInto(group.staticScreenR, group.staticScreenG, group.staticScreenB, values, cornerIdx, cornerWeights, colorScratch, 0)
				rig.partScreenR[pIdx] = colorScratch[0]; rig.partScreenG[pIdx] = colorScratch[1]; rig.partScreenB[pIdx] = colorScratch[2]
			} else {
				rig.partScreenR[pIdx] = group.staticScreenR; rig.partScreenG[pIdx] = group.staticScreenG; rig.partScreenB[pIdx] = group.staticScreenB
			}
		}

		val cCount = group.childIsGroup.size
		if (cCount == 0) return

		val order = group.workOrder
		val keys = group.workKeys
		for (i in 0 until cCount) {
			order[i] = i
			keys[i] = if (!group.childIsGroup[i]) {
				val mIdx = group.childIndex[i]
				val doVal = if (mIdx >= 0) rig.meshDrawOrder[mIdx] else RigIR.DEFAULT_DRAW_ORDER.toFloat()
				floor((doVal + 0.001f).toDouble()).toInt()
			} else {
				val cg = group.childGroups[i]!!
				val cPartIdx = cg.partIndex
				if (cPartIdx >= 0 && rig.partHasAnimatedDrawOrder[cPartIdx]) {
					floor((rig.partDrawOrder[cPartIdx] + 0.001f).toDouble()).toInt()
				} else {
					cg.staticDrawOrder
				}
			}
		}

		// Stable in-place insertion sort preserving declaration order on ties.
		for (i in 1 until cCount) {
			val curIdx = order[i]
			val curKey = keys[curIdx]
			var j = i - 1
			while (j >= 0 && keys[order[j]] > curKey) {
				order[j + 1] = order[j]
				j--
			}
			order[j + 1] = curIdx
		}

		for (i in 0 until cCount) {
			val childPos = order[i]
			if (!group.childIsGroup[childPos]) {
				val mIdx = group.childIndex[childPos]
				if (mIdx >= 0 && rig.sortedMeshCount < rig.sortedMeshOrder.size) {
					rig.sortedMeshOrder[rig.sortedMeshCount++] = mIdx
				}
			} else {
				val cg = group.childGroups[childPos]!!
				emitSortedRenderGroup(cg, values, rig, cornerIdx, cornerWeights, colorScratch)
			}
		}
	}

	public class Builder(public val parameterSlots: ParameterSlotTable) {
		private val linkOps = ArrayList<ParameterLinkOp>()
		public var motionHook: MotionHook? = null
		public var physicsHook: PhysicsHook? = null
		public var outputHook: OutputHook? = null
		public var cyclePolicy: CyclePolicy = CyclePolicy.THROW

		public fun addLink(op: ParameterLinkOp): Builder = apply {
			linkOps.add(op)
		}

		public fun addLinks(ops: Iterable<ParameterLinkOp>): Builder = apply {
			linkOps.addAll(ops)
		}

		public fun build(): EvaluationGraph = compile(
			parameterSlots = parameterSlots,
			links = linkOps,
			motionHook = motionHook,
			physicsHook = physicsHook,
			outputHook = outputHook,
			cyclePolicy = cyclePolicy,
		)
	}

	public companion object {
		public fun builder(parameterSlots: ParameterSlotTable): Builder = Builder(parameterSlots)

		/**
		 * Builds an [EvaluationGraph] from a [RigIR], optionally compiling built-in pendulum physics
		 * from [RigIR.physics].
		 */
		public fun fromRig(
			ir: RigIR,
			parameterSlots: ParameterSlotTable = ParameterSlotTable.fromRig(ir),
			enableBuiltInPhysics: Boolean = true,
			links: List<ParameterLinkOp> = emptyList(),
			motionHook: MotionHook? = null,
			physicsHook: PhysicsHook? = if (enableBuiltInPhysics && ir.physics.groups.isNotEmpty()) {
				RigPendulumPhysicsHook.compile(ir.physics, parameterSlots)
			} else {
				null
			},
			outputHook: OutputHook? = null,
			cyclePolicy: CyclePolicy = CyclePolicy.THROW,
		): EvaluationGraph = compile(
			parameterSlots = parameterSlots,
			links = links,
			motionHook = motionHook,
			physicsHook = physicsHook,
			outputHook = outputHook,
			cyclePolicy = cyclePolicy,
		)

		public fun compile(
			parameterSlots: ParameterSlotTable,
			links: List<ParameterLinkOp> = emptyList(),
			motionHook: MotionHook? = null,
			physicsHook: PhysicsHook? = null,
			outputHook: OutputHook? = null,
			cyclePolicy: CyclePolicy = CyclePolicy.THROW,
		): EvaluationGraph {
			if (links.isEmpty()) {
				return EvaluationGraph(
					parameterSlots = parameterSlots,
					motionHook = motionHook,
					physicsHook = physicsHook,
					outputHook = outputHook,
					compiledOps = emptyArray(),
					hasLinkCycle = false,
					opDescriptions = emptyArray(),
				)
			}

			val count = links.size
			val compiled = ArrayList<CompiledOp>(count)
			val descriptions = ArrayList<String>(count)
			val isConstraint = ArrayList<Boolean>(count)
			val readSlotsList = ArrayList<IntArray>(count)
			val writeSlotsList = ArrayList<IntArray>(count)

			for (op in links) {
				when (op) {
					is ParameterLinkOp.LinearLink -> {
						val src = parameterSlots.slotOf(op.sourceParam)
						val dst = parameterSlots.slotOf(op.targetParam)
						if (src < 0 || dst < 0) continue
						compiled.add(CompiledOp.Linear(src, dst, op.scale, op.bias, op.additive))
						descriptions.add("Linear(${op.sourceParam} -> ${op.targetParam})")
						isConstraint.add(false)
						readSlotsList.add(intArrayOf(src))
						writeSlotsList.add(intArrayOf(dst))
					}
					is ParameterLinkOp.WeightedSumLink -> {
						val dst = parameterSlots.slotOf(op.targetParam)
						if (dst < 0) continue
						val srcSlots = ArrayList<Int>(op.sources.size)
						val weights = ArrayList<Float>(op.sources.size)
						for (s in op.sources) {
							val sl = parameterSlots.slotOf(s.parameter)
							if (sl >= 0) {
								srcSlots.add(sl)
								weights.add(s.weight)
							}
						}
						if (srcSlots.isEmpty()) continue
						compiled.add(CompiledOp.WeightedSum(dst, srcSlots.toIntArray(), weights.toFloatArray(), op.bias, op.additive))
						descriptions.add("WeightedSum(${op.sources.joinToString { it.parameter }} -> ${op.targetParam})")
						isConstraint.add(false)
						readSlotsList.add(srcSlots.toIntArray())
						writeSlotsList.add(intArrayOf(dst))
					}
					is ParameterLinkOp.ExpressionDriver -> {
						val dst = parameterSlots.slotOf(op.targetParam)
						if (dst < 0) continue
						val src = op.sourceParam?.let { parameterSlots.slotOf(it) } ?: INVALID_SLOT
						if (op.sourceParam != null && src < 0) continue
						compiled.add(CompiledOp.Expression(dst, src, op.blend, op.value, op.weight))
						descriptions.add("Expression(${op.sourceParam ?: "const"} -> ${op.targetParam})")
						isConstraint.add(false)
						readSlotsList.add(if (src >= 0) intArrayOf(src) else IntArray(0))
						writeSlotsList.add(intArrayOf(dst))
					}
					is ParameterLinkOp.ClampConstraint -> {
						val dst = parameterSlots.slotOf(op.targetParam)
						if (dst < 0) continue
						val lo = minOf(op.min, op.max)
						val hi = maxOf(op.min, op.max)
						compiled.add(CompiledOp.Clamp(dst, lo, hi))
						descriptions.add("Clamp(${op.targetParam} in $lo..$hi)")
						isConstraint.add(true)
						readSlotsList.add(intArrayOf(dst))
						writeSlotsList.add(intArrayOf(dst))
					}
					is ParameterLinkOp.SnapToKeysConstraint -> {
						val dst = parameterSlots.slotOf(op.targetParam)
						if (dst < 0) continue
						val stops = parameterSlots.rawKeyStops(dst)
						if (stops == null || stops.isEmpty()) continue
						compiled.add(CompiledOp.SnapToKeys(dst, stops))
						descriptions.add("SnapToKeys(${op.targetParam})")
						isConstraint.add(true)
						readSlotsList.add(intArrayOf(dst))
						writeSlotsList.add(intArrayOf(dst))
					}
					is ParameterLinkOp.RangeOrderConstraint -> {
						val loSlot = parameterSlots.slotOf(op.lowerParam)
						val hiSlot = parameterSlots.slotOf(op.upperParam)
						if (loSlot < 0 || hiSlot < 0 || loSlot == hiSlot) continue
						compiled.add(CompiledOp.RangeOrder(loSlot, hiSlot, op.minGap))
						descriptions.add("RangeOrder(${op.lowerParam} + ${op.minGap} <= ${op.upperParam})")
						isConstraint.add(true)
						readSlotsList.add(intArrayOf(loSlot, hiSlot))
						writeSlotsList.add(intArrayOf(loSlot, hiSlot))
					}
				}
			}

			val n = compiled.size
			val adj = Array(n) { ArrayList<Int>(2) }
			val inDegree = IntArray(n)
			fun addEdge(from: Int, to: Int) {
				if (from != to && to !in adj[from]) {
					adj[from].add(to)
					inDegree[to]++
				}
			}

			for (a in 0 until n) {
				val writesA = writeSlotsList[a]
				for (b in 0 until n) {
					if (a == b) continue
					val readsB = readSlotsList[b]
					var shares = false
					for (wa in writesA) {
						for (rb in readsB) {
							if (wa == rb) {
								shares = true
								break
							}
						}
						if (shares) break
					}
					if (!shares) continue
					if (!isConstraint[a] && !isConstraint[b]) {
						// Driver A writes a parameter that Driver B reads.
						addEdge(a, b)
					} else if (!isConstraint[a] && isConstraint[b]) {
						// Driver A writes a parameter that Constraint B refines.
						addEdge(a, b)
					} else if (isConstraint[a] && !isConstraint[b]) {
						// Constraint A refines a parameter before Driver B reads it.
						addEdge(a, b)
					}
				}
			}

			val ready = PriorityQueue<Int>()
			for (i in 0 until n) if (inDegree[i] == 0) ready.add(i)

			val orderedOps = ArrayList<CompiledOp>(n)
			val orderedDesc = ArrayList<String>(n)
			val visited = BooleanArray(n)
			while (ready.isNotEmpty()) {
				val cur = ready.poll()
				visited[cur] = true
				orderedOps.add(compiled[cur])
				orderedDesc.add(descriptions[cur])
				for (next in adj[cur]) {
					if (--inDegree[next] == 0) {
						ready.add(next)
					}
				}
			}

			val hasCycle = orderedOps.size < n
			if (hasCycle) {
				if (cyclePolicy == CyclePolicy.THROW) {
					val cyclic = (0 until n).filter { !visited[it] }.map { descriptions[it] }
					throw IllegalArgumentException("Cyclic parameter dependency detected: $cyclic")
				}
				for (i in 0 until n) {
					if (!visited[i]) {
						orderedOps.add(compiled[i])
						orderedDesc.add(descriptions[i])
					}
				}
			}

			return EvaluationGraph(
				parameterSlots = parameterSlots,
				motionHook = motionHook,
				physicsHook = physicsHook,
				outputHook = outputHook,
				compiledOps = orderedOps.toTypedArray(),
				hasLinkCycle = hasCycle,
				opDescriptions = orderedDesc.toTypedArray(),
			)
		}
	}
}
