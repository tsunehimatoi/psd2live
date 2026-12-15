package io.github.psd2live.core

import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.eval.NativeGeometryEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.visibleDrawableIds
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The software preview's deformation through the Rust runtime: one runtime session per preview model,
 * compiled in the background the first time the model is evaluated (the engine answers meanwhile, so
 * transient drag previews never wait) and kept while the model lives. Results come back in the engine's
 * form (world y up, visible drawables only), pose for pose the engine's evaluation.
 * Without the runtime library, or when a rig fails to compile, callers keep
 * the engine; `-Dpsd2live.preview.runtime=false` turns it off.
 */
internal object NativePreview {
	private val runtime: P2lRuntime? by lazy {
		if (System.getProperty("psd2live.preview.runtime") == "false") null
		else runCatching { P2lRuntime.load() }.getOrNull()
	}

	private class Session(val geometry: GeometrySession, val visible: Set<DrawableId>)

	/** Sessions by puppet; a failed compile is remembered as null so it is not retried. */
	private val sessions: MutableMap<PuppetModel, Session?> = Collections.synchronizedMap(WeakHashMap())
	/**
	 * The puppet evaluated last and its session, matched by identity: the map hashes and compares the whole puppet,
	 * which every frame of a drag would otherwise pay.
	 */
	@Volatile private var last: Pair<WeakReference<PuppetModel>, Session>? = null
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
		val session = last?.takeIf { it.first.get() === puppet }?.second ?: synchronized(sessions) {
			if (puppet in sessions) sessions[puppet] else null.also { if (allowSchedule) schedule(runtime, model) }
		}?.also { last = WeakReference(puppet) to it } ?: return null
		val pose = synchronized(session) {
			runCatching { session.geometry.evaluate(parameters.mapKeys { it.key.raw }) }.getOrNull()
		} ?: return null
		val positions = HashMap<DrawableId, FloatArray>()
		val opacity = HashMap<DrawableId, Float>()
		val drawOrder = HashMap<DrawableId, Float>()
		val multiply = HashMap<DrawableId, ColorRgb>()
		val screen = HashMap<DrawableId, ColorRgb>()
		for ((id, points) in pose.positions) {
			val drawable = DrawableId(id)
			if (drawable !in session.visible) continue
			// The engine's world space negates canvas y.
			positions[drawable] = FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] }
			pose.opacity[id]?.let { opacity[drawable] = it }
			pose.drawOrder[id]?.let { drawOrder[drawable] = it }
			pose.multiplyColor[id]?.let { multiply[drawable] = ColorRgb(it[0], it[1], it[2]) }
			pose.screenColor[id]?.let { screen[drawable] = ColorRgb(it[0], it[1], it[2]) }
		}
		return RigDeformedGeometry(positions, drawOrder, opacity, multiply, screen)
	}

	/** Compiles [model] in the background unless a compile is already running. */
	private fun schedule(runtime: P2lRuntime, model: RigPreviewModel) {
		if (!compiling.compareAndSet(false, true)) return
		compiler.execute {
			try {
				val puppet = model.rig.puppet
				val session = runCatching {
					Session(NativeGeometryEvaluator(runtime).open(RigIrCompiler.compile(model)), puppet.visibleDrawableIds())
				}.getOrNull()
				sessions[puppet] = session
			} finally {
				compiling.set(false)
			}
		}
	}

	/** Waits for a background compile, for tests. */
	internal fun awaitIdle() {
		while (compiling.get()) Thread.sleep(5)
	}
}
