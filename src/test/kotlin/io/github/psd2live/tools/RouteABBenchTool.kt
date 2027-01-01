/**
 * Standardized AWT UI and compositor benchmark measuring frame intervals, render latency, replay counts,
 * and GC pressure across live playback, parameter scrub, scroll, and hover scenarios.
 */
package io.github.psd2live.tools

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.LocalAwtWindow
import io.github.psd2live.ui.views.PSD2LiveApp
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test

/**
 * Standardized AWT UI & compositor benchmark runnable identically on baseline (`01e16069a`) and optimized worktrees.
 *
 * Environment variables:
 * - PSD2LIVE_TOOLS=1 (required)
 * - PSD2LIVE_COMPOSITOR=0|1 (default 1)
 * - PSD2LIVE_VSYNC=0|1 (default 0)
 * - PSD2LIVE_RENDER_API=OPENGL|DIRECT3D (default OPENGL for apples-to-apples GLFW comparison)
 * - PSD2LIVE_SECONDS=4 (seconds per scenario)
 * - PSD2LIVE_TAG=baseline-awt|routeA-awt
 */
class RouteABBenchTool {

	private class FrameRecorder {
		private val stamps = ConcurrentLinkedQueue<Long>()
		private val renderNanos = ConcurrentLinkedQueue<Long>()
		private val recording = AtomicBoolean(false)

		fun install(window: java.awt.Window) {
			val layer = findSkiaLayer(window) ?: error("No SkiaLayer found")
			val inner = layer.renderDelegate ?: error("No renderDelegate on SkiaLayer")
			layer.renderDelegate = object : SkikoRenderDelegate {
				override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) {
					val t0 = System.nanoTime()
					try {
						inner.onRender(canvas, width, height, nanoTime)
					} finally {
						val t1 = System.nanoTime()
						if (recording.get()) {
							stamps.add(t1)
							renderNanos.add(t1 - t0)
						}
					}
				}
			}
		}

		fun start() {
			stamps.clear()
			renderNanos.clear()
			recording.set(true)
		}

		fun stop(): Pair<List<Long>, List<Long>> {
			recording.set(false)
			val s = ArrayList<Long>()
			val r = ArrayList<Long>()
			while (true) {
				val v = stamps.poll() ?: break
				s.add(v)
			}
			while (true) {
				val v = renderNanos.poll() ?: break
				r.add(v)
			}
			return s to r
		}

		private fun findSkiaLayer(c: Component): SkiaLayer? {
			if (c is SkiaLayer) return c
			if (c is Container) {
				for (child in c.components) findSkiaLayer(child)?.let { return it }
			}
			return null
		}
	}

	private fun gcSnapshot(): Pair<Long, Long> {
		var count = 0L
		var ms = 0L
		for (bean in ManagementFactory.getGarbageCollectorMXBeans()) {
			if (bean.collectionCount >= 0) count += bean.collectionCount
			if (bean.collectionTime >= 0) ms += bean.collectionTime
		}
		return count to ms
	}

	private fun summarize(
		scenario: String,
		stamps: List<Long>,
		renderNanos: List<Long>,
		compBefore: Pair<Long, Long>,
		compAfter: Pair<Long, Long>,
		gcBefore: Pair<Long, Long>,
		gcAfter: Pair<Long, Long>,
	): String {
		val intervals = stamps.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
		val renders = renderNanos.map { it / 1e6 }.sorted()
		fun pct(xs: List<Double>, p: Double): Double = xs.getOrNull(((xs.size - 1) * p).toInt()) ?: 0.0
		val fps = if (stamps.size > 1) (stamps.size - 1) / ((stamps.last() - stamps.first()) / 1e9) else 0.0
		val p50 = pct(intervals, 0.50)
		val p99 = pct(intervals, 0.99)
		val p999 = pct(intervals, 0.999)
		val maxMs = intervals.lastOrNull() ?: 0.0
		val low1 = if (p99 > 0.001) 1000.0 / p99 else 0.0
		val low01 = if (p999 > 0.001) 1000.0 / p999 else 0.0
		val r50 = pct(renders, 0.50)
		val r99 = pct(renders, 0.99)
		val compFrames = compAfter.first - compBefore.first
		val picReplays = compAfter.second - compBefore.second
		val gcCnt = gcAfter.first - gcBefore.first
		val gcMs = gcAfter.second - gcBefore.second
		return "BENCH|%s|fps=%.1f|low1=%.1f|low01=%.1f|p50=%.2f|p99=%.2f|p999=%.2f|max=%.2f|renderP50=%.2f|renderP99=%.2f|frames=%d|replays=%d/%d|gc=%d(%dms)"
			.format(
				scenario, fps, low1, low01, p50, p99, p999, maxMs,
				r50, r99, stamps.size, picReplays, compFrames, gcCnt, gcMs,
			)
	}

	@Test
	fun benchmarkAwt() {
		requireTools()
		val renderApi = setting("PSD2LIVE_RENDER_API", "OPENGL")
		System.setProperty("skiko.renderApi", renderApi)
		if (setting("PSD2LIVE_VSYNC", "0") == "0") System.setProperty("skiko.vsync.enabled", "false")
		val compEnabled = setting("PSD2LIVE_COMPOSITOR", "1") != "0"
		if (!compEnabled) System.setProperty("psd2live.compositor", "false")
		SkiaGpu.requestOpenGl()

		val seconds = setting("PSD2LIVE_SECONDS", "4").toInt()
		val tag = setting("PSD2LIVE_TAG", if (compEnabled) "awt-cached" else "awt-uncached")
		val sample = Sample.fromEnvironment()
		val out = output("route-ab-bench")
		val report = StringBuilder()

		val vm = PSD2LiveViewModel()
		val workspace = io.github.psd2live.ui.state.DesktopWorkspace(vm, out.resolve("ws-$tag").toPath())
		vm.attachWorkspace(workspace)
		val windowRef = AtomicReference<java.awt.Window?>()
		val appThread = Thread {
			application(exitProcessOnExit = false) {
				Window(
					onCloseRequest = ::exitApplication,
					state = rememberWindowState(size = DpSize(1400.dp, 900.dp)),
					undecorated = true,
				) {
					windowRef.set(this.window)
					CompositionLocalProvider(LocalAwtWindow provides this.window) {
						PSD2LiveApp(viewModel = vm, window = this.window)
					}
				}
			}
		}.apply { isDaemon = true; start() }

		fun waitFor(maxSec: Int, what: String, cond: () -> Boolean) {
			val deadline = System.nanoTime() + maxSec * 1_000_000_000L
			while (!cond()) {
				require(System.nanoTime() < deadline) { "Timed out waiting for $what" }
				Thread.sleep(20)
			}
		}

		try {
			waitFor(60, "window") { windowRef.get()?.isShowing == true }
			waitFor(30, "GPU") { SkiaGpu.status.value !is SkiaGpu.Status.Starting }
			kotlinx.coroutines.runBlocking {
				val path = sample.path.toAbsolutePath()
				if (path.fileName.toString().endsWith(".psd2live", true)) workspace.openProjectAt(path, true)
				else workspace.importPsd(path.toString(), true)
			}
			waitFor(60, "model") { vm.state.value.previewModel != null && !vm.state.value.isBusy }
			val win = windowRef.get()!!
			val recorder = FrameRecorder()
			SwingUtilities.invokeAndWait {
				recorder.install(win)
				vm.leaveStartPage()
				vm.dismissMeshSplitBatch()
				vm.setCanvasMode(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
				vm.selectPreviewBackend(PreviewBackend.P2LRT)
				vm.setAnimationEnabled(true)
			}
			val key = vm.canvasRenderKey(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
			val flow = vm.sdkFrameFor(key)
			waitFor(30, "P2LRT first frame") { flow.value?.backend == PreviewBackend.P2LRT }
			// Warmup JIT & GPU pipelines before measuring.
			Thread.sleep(1500)
			val skiaLayer = findSkiaLayer(win)
			report.appendLine("TAG=$tag|API=$renderApi|COMPOSITOR=$compEnabled|GPU=${SkiaGpu.status.value}|MODEL=${sample.name}")

			fun runScenario(name: String, driver: ((elapsedSec: Double) -> Unit)? = null) {
				SwingUtilities.invokeAndWait {
					win.toFront()
					win.requestFocus()
					vm.setAnimationEnabled(true)
					skiaLayer?.needRender()
				}
				Thread.sleep(300)
				val compBefore = SkiaGpu.primary?.compositorFrames ?: (0L to 0L)
				val gcBefore = gcSnapshot()
				recorder.start()
				val t0 = System.nanoTime()
				val durationNs = seconds * 1_000_000_000L
				var nextTick = t0
				val tickIntervalNs = 8_333_333L // ~120 Hz synthetic driver
				while (true) {
					val now = System.nanoTime()
					val elapsed = now - t0
					if (elapsed >= durationNs) break
					if (driver != null && now >= nextTick) {
						nextTick += tickIntervalNs
						driver(elapsed / 1e9)
					} else {
						Thread.onSpinWait()
					}
				}
				val (stamps, renders) = recorder.stop()
				val compAfter = SkiaGpu.primary?.compositorFrames ?: (0L to 0L)
				val gcAfter = gcSnapshot()
				val line = summarize(name, stamps, renders, compBefore, compAfter, gcBefore, gcAfter)
				report.appendLine(line)
				println(line)
			}

			// 1. Steady live preview playback with Parameters + Hierarchy open.
			runScenario("playback_live")

			// 2. 10% active parameter scrub (3 parameters oscillating continuously).
			val params = vm.state.value.previewModel!!.rig.puppet.parameters.take(3)
			SwingUtilities.invokeAndWait { vm.beginParameterScrub() }
			try {
				runScenario("param_scrub_10pct") { sec ->
					if (params.isNotEmpty()) {
						val map = LinkedHashMap<io.github.psd2live.rig.model.ParameterId, Float>(params.size)
						for (idx in params.indices) {
							val p = params[idx]
							val mid = (p.min + p.max) * 0.5f
							val amp = (p.max - p.min) * 0.4f
							map[p.id] = mid + amp * sin(sec * (2.5 + idx) * PI).toFloat()
						}
						SwingUtilities.invokeLater { vm.setParameterValuesFromPanel(map) }
					}
				}
			} finally {
				SwingUtilities.invokeAndWait { vm.endParameterScrub() }
			}

			// 3. Hierarchy Tree continuous 120 Hz mouse-wheel scroll (left dock panel).
			var scrollStep = 0
			runScenario("hierarchy_scroll") { _ ->
				val dir = if ((scrollStep++ / 45) % 2 == 0) 1 else -1
				SwingUtilities.invokeLater { dispatchWheel(win, 120, 420, dir) }
			}

			// 4. Hierarchy Tree continuous 120 Hz hover sweep across rows.
			runScenario("hierarchy_hover") { sec ->
				val y = (180 + ((sin(sec * 2.0 * PI) * 0.5 + 0.5) * 520.0)).toInt()
				SwingUtilities.invokeLater { dispatchMouse(win, MouseEvent.MOUSE_MOVED, 120, y) }
			}

			val reportFile = File(out, "report-$tag.txt")
			reportFile.writeText(report.toString())
			println("WROTE ${reportFile.absolutePath}")
		} finally {
			runCatching { SwingUtilities.invokeAndWait { vm.close(); windowRef.get()?.dispose() } }
			appThread.interrupt()
		}
	}

	private fun findSkiaLayer(c: Component): SkiaLayer? {
		if (c is SkiaLayer) return c
		if (c is Container) for (ch in c.components) findSkiaLayer(ch)?.let { return it }
		return null
	}

	private fun dispatchMouse(win: java.awt.Window, id: Int, x: Int, y: Int) {
		val pt = java.awt.Point(x, y)
		val target = SwingUtilities.getDeepestComponentAt(win, pt.x, pt.y) ?: return
		val p = SwingUtilities.convertPoint(win, pt, target)
		target.dispatchEvent(MouseEvent(target, id, System.currentTimeMillis(), 0, p.x, p.y, 0, false, MouseEvent.NOBUTTON))
	}

	private fun dispatchWheel(win: java.awt.Window, x: Int, y: Int, dir: Int) {
		val pt = java.awt.Point(x, y)
		val target = SwingUtilities.getDeepestComponentAt(win, pt.x, pt.y) ?: return
		val p = SwingUtilities.convertPoint(win, pt, target)
		target.dispatchEvent(
			MouseWheelEvent(
				target,
				MouseEvent.MOUSE_WHEEL,
				System.currentTimeMillis(),
				0,
				p.x,
				p.y,
				pt.x,
				pt.y,
				0,
				false,
				MouseWheelEvent.WHEEL_UNIT_SCROLL,
				1,
				dir,
				dir.toDouble(),
			),
		)
	}
}
