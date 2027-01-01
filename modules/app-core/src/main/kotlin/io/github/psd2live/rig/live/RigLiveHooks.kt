/**
 * Zero-allocation motion clip playback hook and Cubism-compatible pendulum physics hook
 * compiled for EvaluationGraph.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.CurveSegment
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsSource
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-allocation motion hook compiled from a [Clip] against a [ParameterSlotTable].
 *
 * Advances an internal clock by `dt` (wrapping when [Clip.loop] is true) and writes sampled curve
 * values into [LiveParameterBus.drivenValues] while respecting [LiveParameterBus.FLAG_LOCKED].
 */
public class RigClipMotionHook private constructor(
	public val clipId: String,
	public val duration: Float,
	public val loop: Boolean,
	private val curves: Array<CompiledCurve>,
) : EvaluationGraph.MotionHook {
	public var time: Float = 0f
	public var playing: Boolean = true
	public var weight: Float = 1f

	private class CompiledCurve(
		val paramSlot: Int,
		val startTime: Float,
		val startValue: Float,
		val segCount: Int,
		val segKind: ByteArray,
		val endTime: FloatArray,
		val endValue: FloatArray,
		val c1Time: FloatArray,
		val c1Value: FloatArray,
		val c2Time: FloatArray,
		val c2Value: FloatArray,
	) {
		fun sample(t: Float): Float {
			if (segCount == 0 || t <= startTime) return startValue
			val lastIdx = segCount - 1
			if (t >= endTime[lastIdx]) return endValue[lastIdx]

			var seg = 0
			while (seg < lastIdx && endTime[seg] < t) {
				seg++
			}
			val t0 = if (seg == 0) startTime else endTime[seg - 1]
			val v0 = if (seg == 0) startValue else endValue[seg - 1]
			val t1 = endTime[seg]
			val v1 = endValue[seg]
			val span = t1 - t0
			if (span <= 1e-6f) return v1

			return when (segKind[seg]) {
				KIND_STEPPED -> v0
				KIND_INVERSE_STEPPED -> v1
				KIND_LINEAR -> {
					val u = (t - t0) / span
					v0 + (v1 - v0) * u
				}
				KIND_BEZIER -> {
					val c1t = c1Time[seg]
					val c2t = c2Time[seg]
					var lo = 0f
					var hi = 1f
					for (iter in 0 until 28) {
						val mid = (lo + hi) * 0.5f
						if (cubic(t0, c1t, c2t, t1, mid) < t) lo = mid else hi = mid
					}
					val s = (lo + hi) * 0.5f
					cubic(v0, c1Value[seg], c2Value[seg], v1, s)
				}
				else -> v1
			}
		}
	}

	public fun reset() {
		time = 0f
	}

	override fun apply(bus: LiveParameterBus, rig: CompiledRig?, dt: Float) {
		if (!playing || weight <= 0f) return
		if (dt > 0f) {
			time += dt
			if (duration > 1e-6f) {
				if (loop) {
					time %= duration
					if (time < 0f) time += duration
				} else if (time > duration) {
					time = duration
				}
			}
		}
		val t = time
		val w = weight.coerceIn(0f, 1f)
		for (i in curves.indices) {
			val curve = curves[i]
			val slot = curve.paramSlot
			if (slot !in 0 until bus.count || bus.isLocked(slot)) continue
			val sampled = curve.sample(t)
			val value = if (w >= 1f) sampled else bus.drivenValues[slot] * (1f - w) + sampled * w
			bus.writeDriven(slot, value)
		}
	}

	public companion object {
		private const val KIND_LINEAR: Byte = 0
		private const val KIND_BEZIER: Byte = 1
		private const val KIND_STEPPED: Byte = 2
		private const val KIND_INVERSE_STEPPED: Byte = 3

		private fun cubic(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
			val u = 1f - t
			return u * u * u * p0 + 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t * p3
		}

		public fun compile(clip: Clip, slots: ParameterSlotTable): RigClipMotionHook {
			val compiledCurves = ArrayList<CompiledCurve>(clip.curves.size)
			for (curve in clip.curves) {
				val slot = slots.slotOf(curve.parameter)
				if (slot < 0) continue
				val n = curve.segments.size
				val kinds = ByteArray(n)
				val endT = FloatArray(n)
				val endV = FloatArray(n)
				val c1t = FloatArray(n)
				val c1v = FloatArray(n)
				val c2t = FloatArray(n)
				val c2v = FloatArray(n)
				for (i in 0 until n) {
					val seg = curve.segments[i]
					endT[i] = seg.time
					endV[i] = seg.value
					when (seg) {
						is CurveSegment.Linear -> kinds[i] = KIND_LINEAR
						is CurveSegment.Stepped -> kinds[i] = KIND_STEPPED
						is CurveSegment.InverseStepped -> kinds[i] = KIND_INVERSE_STEPPED
						is CurveSegment.Bezier -> {
							kinds[i] = KIND_BEZIER
							c1t[i] = seg.c1Time
							c1v[i] = seg.c1Value
							c2t[i] = seg.c2Time
							c2v[i] = seg.c2Value
						}
					}
				}
				compiledCurves.add(
					CompiledCurve(
						paramSlot = slot,
						startTime = curve.startTime,
						startValue = curve.startValue,
						segCount = n,
						segKind = kinds,
						endTime = endT,
						endValue = endV,
						c1Time = c1t,
						c1Value = c1v,
						c2Time = c2t,
						c2Value = c2v,
					),
				)
			}
			return RigClipMotionHook(clip.id, clip.duration, clip.loop, compiledCurves.toTypedArray())
		}
	}
}

/**
 * Zero-allocation Cubism-compatible pendulum physics hook compiled directly from [Physics].
 *
 * Groups are topologically ordered when one group's output parameter feeds another's input, and all
 * strand state and parameter caches reside in flat primitive arrays.
 */
public class RigPendulumPhysicsHook private constructor(
	private val fps: Float?,
	private val baseGravityX: Float,
	private val baseGravityY: Float,
	private val windX: Float,
	private val windY: Float,
	private val touchedSlots: IntArray,
	private val strands: Array<Strand>,
) : EvaluationGraph.PhysicsHook {
	private val fixedStep: Float = fps?.takeIf { it > 0f }?.let { 1f / it } ?: 0f
	private val inputCaches: FloatArray = FloatArray(touchedSlots.size)
	private val stepCaches: FloatArray = FloatArray(touchedSlots.size)
	private var seenFirstFrame: Boolean = false
	private var remain: Float = 0f

	private class Strand(
		val segmentCount: Int,
		val length: FloatArray,
		val mobility: FloatArray,
		val delay: FloatArray,
		val acceleration: FloatArray,
		val posMin: Float,
		val posDefault: Float,
		val posMax: Float,
		val angMin: Float,
		val angDefault: Float,
		val angMax: Float,
		val inputCacheIdx: IntArray,
		val inputBusSlot: IntArray,
		val inputWeight: FloatArray,
		val inputSource: IntArray,
		val inputReflect: BooleanArray,
		val outputBusSlot: IntArray,
		val outputCacheIdx: IntArray,
		val outputVertex: IntArray,
		val outputScale: FloatArray,
		val outputWeight: FloatArray,
		val outputSource: IntArray,
		val outputReflect: BooleanArray,
		val restGravityX: Float,
		val restGravityY: Float,
	) {
		val n: Int = segmentCount + 1
		val x: FloatArray = FloatArray(n)
		val y: FloatArray = FloatArray(n)
		val lastX: FloatArray = FloatArray(n)
		val lastY: FloatArray = FloatArray(n)
		val vx: FloatArray = FloatArray(n)
		val vy: FloatArray = FloatArray(n)
		var gravityX: Float = restGravityX
		var gravityY: Float = restGravityY
		val current: FloatArray = FloatArray(outputBusSlot.size)
		val previous: FloatArray = FloatArray(outputBusSlot.size)

		init {
			reset()
		}

		fun reset() {
			gravityX = restGravityX
			gravityY = restGravityY
			var ax = 0f
			var ay = 0f
			for (i in 0 until n) {
				if (i > 0) {
					ax += restGravityX * length[i - 1]
					ay += restGravityY * length[i - 1]
				}
				x[i] = ax; y[i] = ay
				lastX[i] = ax; lastY[i] = ay
				vx[i] = 0f; vy[i] = 0f
			}
			current.fill(0f)
			previous.fill(0f)
		}
	}

	public fun reset() {
		for (i in strands.indices) strands[i].reset()
		seenFirstFrame = false
		remain = 0f
	}

	override fun step(bus: LiveParameterBus, rig: CompiledRig?, dt: Float) {
		if (dt <= 0f || strands.isEmpty()) return
		remain += dt
		if (remain > MAX_DELTA_TIME) remain = 0f

		val driven = bus.drivenValues
		if (!seenFirstFrame) {
			for (i in touchedSlots.indices) {
				inputCaches[i] = driven[touchedSlots[i]]
			}
			seenFirstFrame = true
		}

		val h = if (fixedStep > 0f) fixedStep else dt
		while (remain >= h) {
			for (si in strands.indices) {
				val s = strands[si]
				s.current.copyInto(s.previous)
			}
			val w = h / remain
			for (i in touchedSlots.indices) {
				val slot = touchedSlots[i]
				val v = inputCaches[i] * (1f - w) + driven[slot] * w
				stepCaches[i] = v
				inputCaches[i] = v
			}
			for (si in strands.indices) {
				val s = strands[si]
				advanceStrand(s, bus, h)
				for (k in s.outputBusSlot.indices) {
					val outSlot = s.outputBusSlot[k]
					if (outSlot < 0 || s.outputVertex[k] !in 1 until s.n) continue
					val raw = computeOutput(s, k)
					s.current[k] = raw
					val cIdx = s.outputCacheIdx[k]
					if (cIdx >= 0) {
						stepCaches[cIdx] = blendOutput(
							current = stepCaches[cIdx],
							raw = raw,
							scale = s.outputScale[k],
							weight = s.outputWeight[k],
							minV = bus.minValues[outSlot],
							maxV = bus.maxValues[outSlot],
						)
					}
				}
			}
			remain -= h
		}

		val alpha = remain / h
		for (si in strands.indices) {
			val s = strands[si]
			for (k in s.outputBusSlot.indices) {
				val outSlot = s.outputBusSlot[k]
				if (outSlot < 0 || s.outputVertex[k] !in 1 until s.n) continue
				if (bus.isLocked(outSlot)) continue
				val interp = s.previous[k] * (1f - alpha) + s.current[k] * alpha
				val blended = blendOutput(
					current = driven[outSlot],
					raw = interp,
					scale = s.outputScale[k],
					weight = s.outputWeight[k],
					minV = bus.minValues[outSlot],
					maxV = bus.maxValues[outSlot],
				)
				bus.writeDriven(outSlot, blended)
			}
		}
	}

	private fun advanceStrand(s: Strand, bus: LiveParameterBus, dt: Float) {
		var tx = 0f
		var ty = 0f
		var angle = 0f
		for (j in s.inputCacheIdx.indices) {
			val cIdx = s.inputCacheIdx[j]
			if (cIdx < 0) continue
			val slot = s.inputBusSlot[j]
			val v = stepCaches[cIdx]
			val weight = s.inputWeight[j]
			val minV = bus.minValues[slot]
			val maxV = bus.maxValues[slot]
			when (s.inputSource[j]) {
				SOURCE_X -> tx += normalizeInput(v, minV, maxV, s.posMin, s.posMax, s.posDefault, s.inputReflect[j]) * weight
				SOURCE_ANGLE -> angle += normalizeInput(v, minV, maxV, s.angMin, s.angMax, s.angDefault, s.inputReflect[j]) * weight
				SOURCE_Y -> ty += normalizeInput(v, minV, maxV, s.posMin, s.posMax, s.posDefault, s.inputReflect[j]) * weight
			}
		}
		val radian = -angle / 180f * PI_F
		val cosAngle = cos(radian.toDouble()).toFloat()
		val sinAngle = sin(radian.toDouble()).toFloat()
		tx = tx * cosAngle - ty * sinAngle
		ty = tx * sinAngle + ty * cosAngle
		updateParticles(s, tx, ty, angle, MOVEMENT_THRESHOLD * s.posMax, dt)
	}

	private fun updateParticles(s: Strand, tx: Float, ty: Float, totalAngle: Float, threshold: Float, dt: Float) {
		s.x[0] = tx
		s.y[0] = ty
		val totalRadian = (totalAngle / 180f * PI_F).toDouble()
		val sinA = sin(totalRadian).toFloat()
		val cosA = cos(totalRadian).toFloat()
		val bgx = if (baseGravityX == 0f && baseGravityY == 0f) 0f else baseGravityX
		val bgy = if (baseGravityX == 0f && baseGravityY == 0f) 1f else baseGravityY
		var gx = bgx * cosA + bgy * sinA
		var gy = -bgx * sinA + bgy * cosA
		val gl = sqrt(gx * gx + gy * gy)
		if (gl > 1e-9f) {
			gx /= gl
			gy /= gl
		} else {
			gx = 0f
			gy = 1f
		}
		val turn = directionToRadian(s.gravityX, s.gravityY, gx, gy) / AIR_RESISTANCE
		val cosTurn = cos(turn.toDouble()).toFloat()
		val sinTurn = sin(turn.toDouble()).toFloat()
		for (i in 1 until s.n) {
			val forceX = gx * s.acceleration[i - 1] + windX
			val forceY = gy * s.acceleration[i - 1] + windY
			s.lastX[i] = s.x[i]
			s.lastY[i] = s.y[i]
			val delay = s.delay[i - 1] * dt * 30f
			var dx = s.x[i] - s.x[i - 1]
			var dy = s.y[i] - s.y[i - 1]
			dx = cosTurn * dx - dy * sinTurn
			dy = sinTurn * dx + dy * cosTurn
			var px = s.x[i - 1] + dx + s.vx[i] * delay + forceX * delay * delay
			var py = s.y[i - 1] + dy + s.vy[i] * delay + forceY * delay * delay
			var nx = px - s.x[i - 1]
			var ny = py - s.y[i - 1]
			val len = sqrt(nx * nx + ny * ny)
			if (len > 1e-9f) {
				nx /= len
				ny /= len
			} else {
				nx = 0f
				ny = 0f
			}
			px = s.x[i - 1] + nx * s.length[i - 1]
			py = s.y[i - 1] + ny * s.length[i - 1]
			if (abs(px) < threshold) px = 0f
			s.x[i] = px
			s.y[i] = py
			if (delay != 0f) {
				s.vx[i] = (px - s.lastX[i]) / delay * s.mobility[i - 1]
				s.vy[i] = (py - s.lastY[i]) / delay * s.mobility[i - 1]
			}
		}
		s.gravityX = gx
		s.gravityY = gy
	}

	private fun computeOutput(s: Strand, k: Int): Float {
		val i = s.outputVertex[k]
		val raw = when (s.outputSource[k]) {
			SOURCE_X -> s.x[i] - s.x[i - 1]
			SOURCE_Y -> s.y[i] - s.y[i - 1]
			else -> {
				val fx = if (i >= 2) s.x[i - 1] - s.x[i - 2] else 0f
				val fy = if (i >= 2) s.y[i - 1] - s.y[i - 2] else 1f
				directionToRadian(fx, fy, s.x[i] - s.x[i - 1], s.y[i] - s.y[i - 1])
			}
		}
		return if (s.outputReflect[k]) -raw else raw
	}

	public companion object {
		private const val AIR_RESISTANCE = 5f
		private const val MAXIMUM_WEIGHT = 100f
		private const val MOVEMENT_THRESHOLD = 0.001f
		private const val MAX_DELTA_TIME = 5f
		private const val SOURCE_X = 0
		private const val SOURCE_ANGLE = 1
		private const val SOURCE_Y = 2

		private fun sourceCode(source: PhysicsSource): Int = when (source) {
			PhysicsSource.X -> SOURCE_X
			PhysicsSource.ANGLE -> SOURCE_ANGLE
			PhysicsSource.Y -> SOURCE_Y
		}

		private fun normalizeInput(
			value: Float,
			rangeMin: Float,
			rangeMax: Float,
			normMin: Float,
			normMax: Float,
			normDefault: Float,
			inverted: Boolean,
		): Float {
			val maxValue = maxOf(rangeMax, rangeMin)
			val minValue = minOf(rangeMax, rangeMin)
			val v = value.coerceIn(minValue, maxValue)
			val minNorm = minOf(normMin, normMax)
			val maxNorm = maxOf(normMin, normMax)
			val middle = minValue + (maxValue - minValue) * 0.5f
			val offset = v - middle
			val result = when {
				offset > 0f -> if (maxValue - middle != 0f) offset * ((maxNorm - normDefault) / (maxValue - middle)) + normDefault else 0f
				offset < 0f -> if (minValue - middle != 0f) offset * ((minNorm - normDefault) / (minValue - middle)) + normDefault else 0f
				else -> normDefault
			}
			return if (inverted) result else -result
		}

		private fun directionToRadian(fromX: Float, fromY: Float, toX: Float, toY: Float): Float {
			var r = atan2f(toY, toX) - atan2f(fromY, fromX)
			while (r < -PI_F) r += PI_F * 2f
			while (r > PI_F) r -= PI_F * 2f
			return r
		}

		private fun blendOutput(
			current: Float,
			raw: Float,
			scale: Float,
			weight: Float,
			minV: Float,
			maxV: Float,
		): Float {
			val value = (raw * scale).coerceIn(minOf(minV, maxV), maxOf(minV, maxV))
			val w = weight / MAXIMUM_WEIGHT
			return if (w >= 1f) value else current * (1f - w) + value * w
		}

		public fun compile(physics: Physics, slots: ParameterSlotTable): RigPendulumPhysicsHook {
			val orderedGroups = topologicalOrderGroups(physics.groups)
			val busSlotToCache = IntArray(slots.count) { -1 }
			val touchedList = ArrayList<Int>()
			fun ensureTouched(paramId: String): Int {
				val slot = slots.slotOf(paramId)
				if (slot < 0) return -1
				if (busSlotToCache[slot] < 0) {
					busSlotToCache[slot] = touchedList.size
					touchedList.add(slot)
				}
				return busSlotToCache[slot]
			}

			val strands = ArrayList<Strand>(orderedGroups.size)
			for (group in orderedGroups) {
				if (group.segments.isEmpty()) continue
				val validInputs = group.inputs.filter { slots.slotOf(it.parameter) >= 0 }
				val inCacheIdx = IntArray(validInputs.size)
				val inBusSlot = IntArray(validInputs.size)
				val inWeight = FloatArray(validInputs.size)
				val inSource = IntArray(validInputs.size)
				val inReflect = BooleanArray(validInputs.size)
				for (i in validInputs.indices) {
					val inp = validInputs[i]
					val slot = slots.slotOf(inp.parameter)
					inBusSlot[i] = slot
					inCacheIdx[i] = ensureTouched(inp.parameter)
					inWeight[i] = inp.weight / MAXIMUM_WEIGHT
					inSource[i] = sourceCode(inp.source)
					inReflect[i] = inp.reflect
				}

				val outCount = group.outputs.size
				val outBusSlot = IntArray(outCount) { -1 }
				val outCacheIdx = IntArray(outCount) { -1 }
				val outVertex = IntArray(outCount)
				val outScale = FloatArray(outCount)
				val outWeight = FloatArray(outCount)
				val outSource = IntArray(outCount)
				val outReflect = BooleanArray(outCount)
				for (k in 0 until outCount) {
					val o = group.outputs[k]
					val slot = slots.slotOf(o.parameter)
					outBusSlot[k] = slot
					outCacheIdx[k] = if (slot >= 0) ensureTouched(o.parameter) else -1
					outVertex[k] = o.vertex
					outScale[k] = if (o.source == PhysicsSource.ANGLE) o.scale else 0f
					outWeight[k] = o.weight
					outSource[k] = sourceCode(o.source)
					outReflect[k] = o.reflect
				}

				val segCount = group.segments.size
				val n = group.normalization
				val rawGx = physics.gravityX
				val rawGy = -physics.gravityY
				val rawGLen = sqrt(rawGx * rawGx + rawGy * rawGy)
				val restGx = if (rawGLen > 1e-9f) rawGx / rawGLen else 0f
				val restGy = if (rawGLen > 1e-9f) rawGy / rawGLen else 1f
				strands.add(
					Strand(
						segmentCount = segCount,
						length = FloatArray(segCount) { group.segments[it].length },
						mobility = FloatArray(segCount) { group.segments[it].mobility },
						delay = FloatArray(segCount) { group.segments[it].delay },
						acceleration = FloatArray(segCount) { group.segments[it].acceleration },
						posMin = n.positionMin,
						posDefault = n.positionDefault,
						posMax = n.positionMax,
						angMin = n.angleMin,
						angDefault = n.angleDefault,
						angMax = n.angleMax,
						inputCacheIdx = inCacheIdx,
						inputBusSlot = inBusSlot,
						inputWeight = inWeight,
						inputSource = inSource,
						inputReflect = inReflect,
						outputBusSlot = outBusSlot,
						outputCacheIdx = outCacheIdx,
						outputVertex = outVertex,
						outputScale = outScale,
						outputWeight = outWeight,
						outputSource = outSource,
						outputReflect = outReflect,
						restGravityX = restGx,
						restGravityY = restGy,
					),
				)
			}

			return RigPendulumPhysicsHook(
				fps = physics.fps,
				baseGravityX = physics.gravityX,
				baseGravityY = -physics.gravityY,
				windX = physics.windX,
				windY = -physics.windY,
				touchedSlots = touchedList.toIntArray(),
				strands = strands.toTypedArray(),
			)
		}

		private fun topologicalOrderGroups(groups: List<PhysicsGroup>): List<PhysicsGroup> {
			val n = groups.size
			if (n <= 1) return groups
			val producerByParam = HashMap<String, Int>()
			for (i in 0 until n) {
				for (o in groups[i].outputs) {
					producerByParam.putIfAbsent(o.parameter, i)
				}
			}
			val adj = Array(n) { ArrayList<Int>(2) }
			val inDegree = IntArray(n)
			for (i in 0 until n) {
				for (inp in groups[i].inputs) {
					val prod = producerByParam[inp.parameter] ?: continue
					if (prod != i && i !in adj[prod]) {
						adj[prod].add(i)
						inDegree[i]++
					}
				}
			}
			val ready = java.util.PriorityQueue<Int>()
			for (i in 0 until n) if (inDegree[i] == 0) ready.add(i)
			val ordered = ArrayList<PhysicsGroup>(n)
			val visited = BooleanArray(n)
			while (ready.isNotEmpty()) {
				val cur = ready.poll()
				visited[cur] = true
				ordered.add(groups[cur])
				for (next in adj[cur]) {
					if (--inDegree[next] == 0) ready.add(next)
				}
			}
			// Append any remaining cyclic groups in declaration order.
			for (i in 0 until n) {
				if (!visited[i]) ordered.add(groups[i])
			}
			return ordered
		}
	}
}
