/** Interactive preview sandbox commands, telemetry snapshots, and per-view native controller. */
package io.github.psd2live.core

import io.github.psd2live.format.eval.P2lRuntime
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/** Interactive testing sub-mode inside the Preview canvas. */
enum class PreviewInteractiveTool {
	/** Automatically grabs live cloth, hits dynamic surfaces, or strokes/taps hit areas. */
	SMART,
	/** Pulls live XPBD cloth/hair with soft Marvelous-Designer-style grab constraints. */
	GRAB,
	/** Strokes and taps depth-ordered hit areas with 1-bit alpha mask & occluder testing. */
	PET,
}

/** Commands sent from the Preview canvas UI to the native `p2lrt` view session. */
sealed interface PreviewInteractiveCommand {
	data class Hover(val canvasX: Float, val canvasY: Float) : PreviewInteractiveCommand
	/** [grabRadius]: `0f` = single nearest vertex (default); `> 0f` = brush radius in canvas px. */
	data class Press(val canvasX: Float, val canvasY: Float, val tool: PreviewInteractiveTool, val grabRadius: Float = 0f) : PreviewInteractiveCommand
	data class Drag(val canvasX: Float, val canvasY: Float, val dx: Float, val dy: Float, val tool: PreviewInteractiveTool) : PreviewInteractiveCommand
	data class Release(val canvasX: Float, val canvasY: Float) : PreviewInteractiveCommand
	/** Canvas displacement (in canvas pixels) from middle-mouse panning while Shake Inertia is enabled. */
	data class CanvasPan(val dx: Float, val dy: Float) : PreviewInteractiveCommand
	/** Middle-mouse canvas pan ended (or Shake Inertia toggled off). */
	data object CanvasPanEnd : PreviewInteractiveCommand
	data class WindGust(val direction: Float = 1f, val strength: Float = 1f) : PreviewInteractiveCommand
	data object PokeImpulse : PreviewInteractiveCommand
	data object ResetPhysics : PreviewInteractiveCommand
	data class SetGraphInput(val name: String, val value: Float?) : PreviewInteractiveCommand
	data class SetExpression(val id: String?) : PreviewInteractiveCommand
	data class SetOverlayFlags(val showColliders: Boolean, val showBounds: Boolean) : PreviewInteractiveCommand
}

/** Live per-frame snapshot read back from `p2lrt` ABI 1.6 while Interactive Preview is active. */
data class PreviewInteractiveSnapshot(
	val hoveredHitAreaId: String? = null,
	val hoveredHitAreaName: String? = null,
	val hoveredMeshId: String? = null,
	val hoveredTouchPolicy: Int = P2lRuntime.TOUCH_PASSTHROUGH,
	val hoveredOccluded: Boolean = false,
	val hoveredMeshBounds: FloatArray? = null,
	val grabActive: Boolean = false,
	val grabTension: Float = 0f,
	val grabCanvasX: Float = 0f,
	val grabCanvasY: Float = 0f,
	val surfaceId: String? = null,
	val surfaceUvX: Float = -1f,
	val surfaceUvY: Float = -1f,
	val surfaceOccluded: Boolean = false,
	val surfaceClicks: Int = 0,
	val colliders: FloatArray = FloatArray(0),
	val occupiedRects: FloatArray = FloatArray(0),
	val graphInputs: Map<String, Float> = emptyMap(),
	val stateMachines: Map<String, String> = emptyMap(),
	val settled: Boolean = true,
	val nextWakeupMs: Long = -1L,
	val eventLabel: String? = null,
)

/**
 * Per-view native interactive controller owned inside [P2lrtPreviewSession].
 * All methods execute under the view's native lock with zero UI-thread FFI contention.
 */
class PreviewInteractiveController {
	val queue = ConcurrentLinkedQueue<PreviewInteractiveCommand>()

	private var alphaTexturesUploaded = false
	private var activeGrabId = 0
	private var grabX = 0f
	private var grabY = 0f
	private var pointerDown = false
	private var panActive = false
	private var pressX = 0f
	private var pressY = 0f
	private var lastX = Float.NaN
	private var lastY = Float.NaN

	private var strokeEnergy = 0f
	private var tapTimer = 0f
	private var eyeTapTimer = 0f
	private var landingTimer = 0f
	private var gustEnergy = 0f
	private var gustDir = 1f
	/** Smoothed middle-mouse canvas pan velocity in normalized canvas heights / second. */
	private var panVx = 0f
	private var panVy = 0f
	private var surfaceClicks = 0
	private var surfaceBlocked = false
	private var surfaceUv: Pair<Float, Float>? = null
	private var lastEventLabel: String? = null
	private var eventLabelTimer = 0f

	private var showColliders = false
	private var showBounds = false
	private val manualInputs = LinkedHashMap<String, Float>()
	private var lastHit: P2lRuntime.HitResult? = null

	fun ensureAlphaTextures(rig: P2lRuntime.Rig, pages: List<BufferedImage>) {
		if (alphaTexturesUploaded) return
		alphaTexturesUploaded = true
		for ((i, img) in pages.withIndex()) {
			val w = img.width
			val h = img.height
			if (w <= 0 || h <= 0) continue
			val argb = img.getRGB(0, 0, w, h, null, 0, w)
			val rgba = ByteArray(w * h * 4)
			var k = 0
			for (px in argb) {
				rgba[k++] = ((px ushr 16) and 0xFF).toByte()
				rgba[k++] = ((px ushr 8) and 0xFF).toByte()
				rgba[k++] = (px and 0xFF).toByte()
				rgba[k++] = ((px ushr 24) and 0xFF).toByte()
			}
			rig.renderTexture(i, rgba, w, h)
		}
	}

	fun processCommands(rig: P2lRuntime.Rig, dt: Float) {
		val (canvasW, canvasH) = rig.canvas
		var framePanDx = 0f
		var framePanDy = 0f

		while (true) {
			val cmd = queue.poll() ?: break
			when (cmd) {
				is PreviewInteractiveCommand.SetOverlayFlags -> {
					showColliders = cmd.showColliders
					showBounds = cmd.showBounds
				}
				is PreviewInteractiveCommand.Hover -> {
					lastX = cmd.canvasX
					lastY = cmd.canvasY
					updateSurfaceHover(rig, cmd.canvasX, cmd.canvasY)
				}
				is PreviewInteractiveCommand.Press -> {
					pointerDown = true
					pressX = cmd.canvasX
					pressY = cmd.canvasY
					lastX = cmd.canvasX
					lastY = cmd.canvasY
					if (activeGrabId != 0) {
						rig.simGrabEnd(activeGrabId)
						activeGrabId = 0
					}

					// 1. Dynamic surface perspective click test
					if (cmd.tool == PreviewInteractiveTool.SMART && rig.surfaceCount > 0) {
						val uv = rig.surfaceScreenToUv(0, cmd.canvasX, cmd.canvasY, P2lRuntime.HIT_ALPHA_MASK or P2lRuntime.HIT_OCCLUDERS)
						if (uv != null) {
							surfaceUv = uv
							surfaceBlocked = false
							surfaceClicks++
							tapTimer = 0.45f
							setEvent("Surface #${surfaceClicks} (${"%.2f".format(uv.first)}, ${"%.2f".format(uv.second)})")
							continue
						} else if (rig.surfaceScreenToUv(0, cmd.canvasX, cmd.canvasY, P2lRuntime.HIT_ALPHA_MASK) != null) {
							surfaceBlocked = true
							setEvent("Surface occluded")
							continue
						}
					}

					// 2. Critically-damped cloth/hair grab (0f = fingertip pinch with 1-ring cushion, > 0f = brush radius)
					if (cmd.tool == PreviewInteractiveTool.SMART || cmd.tool == PreviewInteractiveTool.GRAB) {
						val id = rig.simGrabBegin(cmd.canvasX, cmd.canvasY, cmd.grabRadius.coerceAtLeast(0f), 0.0012f, 18000f)
						if (id != 0) {
							activeGrabId = id
							grabX = cmd.canvasX
							grabY = cmd.canvasY
							setEvent("Grabbing cloth")
							continue
						}
					}
				}
				is PreviewInteractiveCommand.Drag -> {
					lastX = cmd.canvasX
					lastY = cmd.canvasY
					if (activeGrabId != 0) {
						rig.simGrabMove(activeGrabId, cmd.canvasX, cmd.canvasY)
						grabX = cmd.canvasX
						grabY = cmd.canvasY
					} else if (lastHit?.hit == true && lastHit?.occluded != true) {
						val speed = hypot(cmd.dx, cmd.dy) / (canvasW * 0.025f).coerceAtLeast(12f)
						strokeEnergy = (strokeEnergy + speed * 0.14f).coerceIn(0f, 1f)
						val name = lastHit?.hitAreaName ?: lastHit?.meshId ?: "Area"
						setEvent("Petting $name")
					}
				}
				is PreviewInteractiveCommand.Release -> {
					pointerDown = false
					if (activeGrabId != 0) {
						rig.simGrabEnd(activeGrabId)
						activeGrabId = 0
					} else if (hypot(cmd.canvasX - pressX, cmd.canvasY - pressY) < (canvasW * 0.018f).coerceAtLeast(12f)) {
						val hit = rig.hitTestEx(cmd.canvasX, cmd.canvasY, P2lRuntime.HIT_ALPHA_MASK or P2lRuntime.HIT_OCCLUDERS)
						lastHit = hit
						if (hit.hit && !hit.occluded) {
							val label = hit.hitAreaName ?: hit.hitAreaId ?: hit.meshId ?: "Mesh"
							if (label.contains("eye", ignoreCase = true)) {
								eyeTapTimer = 0.65f
							} else {
								tapTimer = 0.55f
							}
							setEvent("Tap: $label")
						} else if (hit.occluded) {
							setEvent("Occluded: ${hit.meshId ?: "Mesh"}")
						}
					}
				}
				is PreviewInteractiveCommand.CanvasPan -> {
					panActive = true
					framePanDx += cmd.dx
					framePanDy += cmd.dy
				}
				is PreviewInteractiveCommand.CanvasPanEnd -> {
					if (panActive) {
						panActive = false
						if (hypot(panVx, panVy) > 0.45f) {
							landingTimer = 0.45f
						}
					}
				}
				is PreviewInteractiveCommand.WindGust -> {
					gustDir = if (cmd.direction == 0f) -gustDir else cmd.direction
					gustEnergy = cmd.strength.coerceIn(0.1f, 2f)
					setEvent(if (gustDir >= 0f) "Wind Gust →" else "Wind Gust ←")
				}
				is PreviewInteractiveCommand.PokeImpulse -> {
					tapTimer = 0.6f
					gustEnergy = 0.4f
					gustDir = -gustDir
					rig.injectExternalForce(gustDir * 1.6f, -1.2f, gustDir * 0.9f, 1.4f)
					setEvent("Poke impulse")
				}
				is PreviewInteractiveCommand.ResetPhysics -> {
					if (activeGrabId != 0) {
						rig.simGrabEnd(activeGrabId)
						activeGrabId = 0
					}
					panActive = false
					strokeEnergy = 0f; tapTimer = 0f; eyeTapTimer = 0f; landingTimer = 0f
					gustEnergy = 0f; panVx = 0f; panVy = 0f
					rig.simWind(0f, 0f)
					rig.physicsWind(0f, 0f)
					rig.resetSimulation()
					rig.resetPhysics()
					setEvent("Physics reset")
				}
				is PreviewInteractiveCommand.SetGraphInput -> {
					if (cmd.value == null) manualInputs.remove(cmd.name) else manualInputs[cmd.name] = cmd.value
				}
				is PreviewInteractiveCommand.SetExpression -> {
					if (cmd.id.isNullOrBlank()) {
						rig.setExpression(-1)
					} else {
						val idx = rig.expressionIds.indexOf(cmd.id)
						if (idx >= 0) rig.setExpression(idx)
					}
				}
			}
		}

		// Middle-mouse canvas pan -> smooth physical inertia (both acceleration while shaking and deceleration on stop)
		val safeDt = dt.coerceIn(0.004f, 0.05f)
		val scaleH = canvasH.coerceAtLeast(1f)
		val rawVx = if (panActive) (framePanDx / (safeDt * scaleH)).coerceIn(-6f, 6f) else 0f
		val rawVy = if (panActive) (framePanDy / (safeDt * scaleH)).coerceIn(-6f, 6f) else 0f
		val velAlpha = 1f - exp(-safeDt / 0.045f)
		val nextVx = panVx + (rawVx - panVx) * velAlpha
		val nextVy = panVy + (rawVy - panVy) * velAlpha
		val ax = ((nextVx - panVx) / safeDt).coerceIn(-5.5f, 5.5f)
		val ay = ((nextVy - panVy) / safeDt).coerceIn(-5.5f, 5.5f)
		panVx = if (abs(nextVx) < 1e-4f) 0f else nextVx
		panVy = if (abs(nextVy) < 1e-4f) 0f else nextVy
		if (abs(ax) > 0.04f || abs(ay) > 0.04f) {
			rig.injectExternalForce(ax, ay, 0f, 0f)
		}

		// One-shot decaying gust impulse
		if (gustEnergy > 0.008f) {
			rig.simWind(gustDir * gustEnergy * canvasW * 1.6f, 0f)
			rig.physicsWind(gustDir * gustEnergy * 0.85f, 0f)
			gustEnergy *= exp(-3.2f * dt.coerceAtLeast(0f))
		} else if (gustEnergy != 0f) {
			gustEnergy = 0f
			rig.simWind(0f, 0f)
			rig.physicsWind(0f, 0f)
		}

		// Decay interaction timers
		if (!pointerDown) strokeEnergy = (strokeEnergy - dt * 1.8f).coerceAtLeast(0f)
		if (tapTimer > 0f) tapTimer = (tapTimer - dt).coerceAtLeast(0f)
		if (eyeTapTimer > 0f) eyeTapTimer = (eyeTapTimer - dt).coerceAtLeast(0f)
		if (landingTimer > 0f) landingTimer = (landingTimer - dt).coerceAtLeast(0f)
		if (eventLabelTimer > 0f) {
			eventLabelTimer = (eventLabelTimer - dt).coerceAtLeast(0f)
			if (eventLabelTimer <= 0f) lastEventLabel = null
		}

		// Push live inputs into compiled GRPH logic graph
		val tension = if (activeGrabId != 0) rig.simGrabTension(activeGrabId) else 0f
		val autoInputs = mapOf(
			"stroke_speed" to strokeEnergy,
			"tap_pulse" to if (tapTimer > 0f) 1f else 0f,
			"eye_tap" to if (eyeTapTimer > 0f) 1f else 0f,
			"cloth_tension" to tension,
			"landing_impact" to if (landingTimer > 0.2f) 2f else 0f,
		)
		val names = rig.graphInputNames
		for ((idx, name) in names.withIndex()) {
			val v = manualInputs[name] ?: autoInputs[name]
			if (v != null) rig.graphSetInput(idx, v)
		}
	}

	fun captureSnapshot(rig: P2lRuntime.Rig): PreviewInteractiveSnapshot {
		val hit = if (lastX.isFinite() && lastY.isFinite()) {
			rig.hitTestEx(lastX, lastY, P2lRuntime.HIT_ALPHA_MASK or P2lRuntime.HIT_OCCLUDERS).also { lastHit = it }
		} else lastHit
		val meshBounds = if (showBounds && hit != null && hit.meshIndex >= 0) rig.meshBounds(hit.meshIndex) else null
		val colliders = if (showColliders) rig.simColliders(64) else FloatArray(0)
		val rects = if (showBounds) rig.occupiedRects(12) else FloatArray(0)
		val inputNames = rig.graphInputNames
		val inputs = if (inputNames.isEmpty()) emptyMap() else LinkedHashMap<String, Float>(inputNames.size).apply {
			for ((i, name) in inputNames.withIndex()) put(name, rig.graphInput(i))
		}
		val machines = rig.stateMachineStates()
		val telemetry = rig.frameTelemetry()
		val tension = if (activeGrabId != 0) rig.simGrabTension(activeGrabId) else 0f
		return PreviewInteractiveSnapshot(
			hoveredHitAreaId = hit?.hitAreaId,
			hoveredHitAreaName = hit?.hitAreaName,
			hoveredMeshId = hit?.meshId,
			hoveredTouchPolicy = hit?.touchPolicy ?: P2lRuntime.TOUCH_PASSTHROUGH,
			hoveredOccluded = hit?.occluded == true,
			hoveredMeshBounds = meshBounds,
			grabActive = activeGrabId != 0,
			grabTension = tension,
			grabCanvasX = grabX,
			grabCanvasY = grabY,
			surfaceId = if (rig.surfaceCount > 0) rig.surfaceId(0) else null,
			surfaceUvX = surfaceUv?.first ?: -1f,
			surfaceUvY = surfaceUv?.second ?: -1f,
			surfaceOccluded = surfaceBlocked,
			surfaceClicks = surfaceClicks,
			colliders = colliders,
			occupiedRects = rects,
			graphInputs = inputs,
			stateMachines = machines,
			settled = telemetry.settled,
			nextWakeupMs = telemetry.nextWakeupMs,
			eventLabel = lastEventLabel,
		)
	}

	private fun updateSurfaceHover(rig: P2lRuntime.Rig, x: Float, y: Float) {
		if (rig.surfaceCount <= 0) {
			surfaceUv = null
			surfaceBlocked = false
			return
		}
		val uv = rig.surfaceScreenToUv(0, x, y, P2lRuntime.HIT_ALPHA_MASK or P2lRuntime.HIT_OCCLUDERS)
		if (uv != null) {
			surfaceUv = uv
			surfaceBlocked = false
		} else {
			val uvNoOcc = rig.surfaceScreenToUv(0, x, y, P2lRuntime.HIT_ALPHA_MASK)
			surfaceBlocked = uvNoOcc != null
			if (uvNoOcc == null) surfaceUv = null
		}
	}

	private fun setEvent(label: String) {
		lastEventLabel = label
		eventLabelTimer = 1.8f
	}
}
