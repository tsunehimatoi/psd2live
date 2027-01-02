/** Asynchronous Rust runtime (`p2lrt`) deformation session cache for software preview evaluation. */
package io.github.psd2live.core

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.RigPartRenderState
import io.github.psd2live.rig.model.guideDrawableIds
import io.github.psd2live.rig.model.hiddenMaskIds
import io.github.psd2live.rig.model.visibleDrawableIds
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The software preview's deformation through the Rust runtime (`p2lrt`): one runtime session per preview model,
 * compiled in the background the first time the model is evaluated (the engine answers meanwhile, so
 * transient drag previews never wait) and kept while the model lives. Results come back in the engine's
 * form (world y up, visible drawables and hidden masks only, plus grouped part draw orders and isolated composite states),
 * pose for pose matching the engine's evaluation.
 * Without the runtime library, or when a rig fails to compile, callers keep
 * the engine; `-Dpsd2live.preview.runtime=false` turns it off.
 */
object NativePreview {
	private val runtime: P2lRuntime? by lazy {
		if (System.getProperty("psd2live.preview.runtime") == "false") null
		else runCatching { P2lRuntime.load() }.getOrNull()
	}

	private class Session(
		val rig: P2lRuntime.Rig,
		visible: Set<DrawableId>,
		hiddenMasks: Set<DrawableId>,
		val guides: Set<DrawableId>,
		isolatedGroupPartIds: Set<PartId>,
	) : AutoCloseable {
		val defaults: FloatArray = rig.defaults
		val valuesScratch: FloatArray = defaults.copyOf()
		val paramIndex: Map<ParameterId, Int> = rig.parameterIds.withIndex().associate { ParameterId(it.value) to it.index }
		val visibleDrawables: Array<DrawableId?> = Array(rig.meshIds.size) { i ->
			DrawableId(rig.meshIds[i]).takeIf { it in visible }
		}
		val hiddenMasks: List<IndexedValue<DrawableId>> = rig.meshIds.map(::DrawableId).withIndex().filter { it.value in hiddenMasks }
		val partIds: Array<PartId> = Array(rig.partIds.size) { i -> PartId(rig.partIds[i]) }
		val isolatedParts: BooleanArray = BooleanArray(rig.partIds.size) { i ->
			rig.part(i).group == P2lRuntime.GROUP_ISOLATED || partIds[i] in isolatedGroupPartIds
		}
		val mulScratch = FloatArray(3)
		val scrScratch = FloatArray(3)

		override fun close() = rig.close()
	}

	private class SessionSlot(val session: Session?)

	/** Sessions by puppet identity (strict `===`, never structural `PuppetModel.hashCode`/`equals`); failed compiles store null. */
	private val sessions = io.github.psd2live.util.IdentityWeakCache<PuppetModel, SessionSlot>()
	/**
	 * The puppet evaluated last and its session, matched by identity in O(1) without touching the map lock.
	 */
	@Volatile private var last: Pair<WeakReference<PuppetModel>, Session>? = null
	private val pendingModel = AtomicReference<RigPreviewModel?>(null)
	private val compiling = AtomicBoolean(false)
	private val compiler = Executors.newSingleThreadExecutor { Thread(it, "native-preview-compile").apply { isDaemon = true } }

	/** The model at [parameters] through the runtime, or null when the engine should answer. */
	fun evaluate(
		model: RigPreviewModel,
		parameters: Map<ParameterId, Float>,
		allowSchedule: Boolean = true,
	): RigDeformedGeometry? {
		val runtime = runtime ?: return null
		val puppet = model.rig.puppet
		val session = last?.takeIf { it.first.get() === puppet }?.second ?: run {
			val slot = sessions.get(puppet)
			if (slot != null) {
				slot.session?.also { last = WeakReference(puppet) to it }
			} else {
				if (allowSchedule) schedule(runtime, model)
				null
			}
		} ?: return null

		return synchronized(session) {
			runCatching { evaluateSession(session, parameters) }.getOrNull()
		}
	}

	private fun evaluateSession(session: Session, parameters: Map<ParameterId, Float>): RigDeformedGeometry {
		val rig = session.rig
		val values = session.valuesScratch
		System.arraycopy(session.defaults, 0, values, 0, session.defaults.size)
		for ((id, value) in parameters) {
			session.paramIndex[id]?.let { values[it] = value }
		}
		rig.values = values
		rig.evaluate()

		val visibleCount = session.visibleDrawables.size
		val positions = HashMap<DrawableId, FloatArray>(visibleCount * 2)
		val opacity = HashMap<DrawableId, Float>(visibleCount * 2)
		val drawOrder = HashMap<DrawableId, Float>(visibleCount * 2)
		val multiply = HashMap<DrawableId, ColorRgb>()
		val screen = HashMap<DrawableId, ColorRgb>()
		val inactive = HashSet<DrawableId>()
		val mul = session.mulScratch
		val scr = session.scrScratch

		// `rig.vertices(index)` already returns a fresh FloatArray; flip Y in-place for zero extra array GC.
		fun worldVertices(index: Int): FloatArray {
			val pts = rig.vertices(index)
			var i = 1
			while (i < pts.size) {
				pts[i] = -pts[i]
				i += 2
			}
			return pts
		}
		for (index in session.visibleDrawables.indices) {
			val drawable = session.visibleDrawables[index] ?: continue
			positions[drawable] = worldVertices(index)
			if (rig.isInactive(index)) inactive += drawable
			opacity[drawable] = rig.opacity(index)
			drawOrder[drawable] = rig.drawOrder(index)
			rig.colors(index, mul, scr)
			if (mul[0] != 1f || mul[1] != 1f || mul[2] != 1f) {
				multiply[drawable] = ColorRgb(mul[0], mul[1], mul[2])
			}
			if (scr[0] != 0f || scr[1] != 0f || scr[2] != 0f) {
				screen[drawable] = ColorRgb(scr[0], scr[1], scr[2])
			}
		}

		val hiddenMasks = HashMap<DrawableId, FloatArray>()
		for ((index, mask) in session.hiddenMasks) {
			if (rig.isInactive(index)) inactive += mask else hiddenMasks[mask] = worldVertices(index)
		}

		val partCount = session.partIds.size
		val partDrawOrders = if (partCount > 0) HashMap<PartId, Float>(partCount * 2) else emptyMap()
		val partComposites = if (partCount > 0) HashMap<PartId, RigPartRenderState>() else emptyMap()
		if (partDrawOrders is HashMap && partComposites is HashMap) {
			for (p in 0 until partCount) {
				val partId = session.partIds[p]
				val order = rig.partDrawOrder(p)
				if (order.isFinite()) {
					partDrawOrders[partId] = order
				}
				if (session.isolatedParts[p]) {
					val partOpacity = rig.partComposite(p, mul, scr)
					if (partOpacity.isFinite()) {
						partComposites[partId] = RigPartRenderState(
							opacity = partOpacity,
							multiplyColor = ColorRgb(mul[0], mul[1], mul[2]),
							screenColor = ColorRgb(scr[0], scr[1], scr[2]),
						)
					}
				}
			}
		}

		return RigDeformedGeometry(
			worldPositions = positions,
			drawOrder = drawOrder,
			opacity = opacity,
			multiplyColor = multiply,
			screenColor = screen,
			partDrawOrders = partDrawOrders,
			partCompositeStates = partComposites,
			hiddenMasks = hiddenMasks,
			inactive = inactive,
			guides = session.guides,
		)
	}

	/** Coalesces background compile requests so the latest [model] is never dropped while an earlier compile runs. */
	private fun schedule(runtime: P2lRuntime, model: RigPreviewModel) {
		pendingModel.set(model)
		drainPending(runtime)
	}

	private fun drainPending(runtime: P2lRuntime) {
		if (!compiling.compareAndSet(false, true)) return
		compiler.execute {
			try {
				while (true) {
					val next = pendingModel.getAndSet(null) ?: break
					val puppet = next.rig.puppet
					if (sessions.get(puppet) != null) continue
					val session = runCatching {
						val rig = runtime.load(RigIrCompiler.compile(next, includeTexturePngs = false)).also { it.behaviors(0) }
						Session(rig, puppet.visibleDrawableIds(), puppet.hiddenMaskIds(), puppet.guideDrawableIds(), collectIsolatedGroupParts(puppet.renderRoot))
					}.getOrNull()
					sessions.put(puppet, SessionSlot(session))
				}
			} finally {
				compiling.set(false)
				if (pendingModel.get() != null) drainPending(runtime)
			}
		}
	}

	private fun collectIsolatedGroupParts(root: io.github.psd2live.rig.model.RenderGroup): Set<PartId> {
		val out = HashSet<PartId>()
		fun walk(group: io.github.psd2live.rig.model.RenderGroup) {
			if (group.partId != null && group.composite != null) out += group.partId
			for (child in group.children) {
				if (child is io.github.psd2live.rig.model.RenderGroup) walk(child)
			}
		}
		walk(root)
		return out
	}

	/** Waits for a background compile, for tests. */
	fun awaitIdle() {
		while (compiling.get() || pendingModel.get() != null) Thread.sleep(5)
	}
}
