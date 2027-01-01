/**
 * Standardized GLFW + headless Compose benchmark measuring frame pacing, compositor replays, and GC overhead.
 */
package io.github.psd2live.tools

import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.host.GlfwComposeHost
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.PSD2LiveHeadlessApp
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test

/**
 * Standardized GLFW + Headless `CanvasLayersComposeScene` benchmark executing the exact same 4 scenarios as
 * [RouteABBenchTool] on OpenGL 3.3 with zero AWT/Swing overhead.
 */
class RouteBGlfwBenchTool {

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
	fun benchmarkGlfw() {
		requireTools()
		val compEnabled = setting("PSD2LIVE_COMPOSITOR", "1") != "0"
		if (!compEnabled) System.setProperty("psd2live.compositor", "false")
		val vsync = setting("PSD2LIVE_VSYNC", "0") != "0"
		val seconds = setting("PSD2LIVE_SECONDS", "4").toInt()
		val tag = setting("PSD2LIVE_TAG", if (compEnabled) "glfw-cached" else "glfw-uncached")
		val sample = Sample.fromEnvironment()
		val out = output("route-ab-bench")
		val report = StringBuilder()

		val vm = PSD2LiveViewModel()
		val workspace = io.github.psd2live.ui.state.DesktopWorkspace(vm, out.resolve("ws-$tag").toPath())
		vm.attachWorkspace(workspace)

		// Import model before opening the GLFW render loop (so we don't block the GLFW thread).
		kotlinx.coroutines.runBlocking {
			val path = sample.path.toAbsolutePath()
			if (path.fileName.toString().endsWith(".psd2live", true)) workspace.openProjectAt(path, true)
			else workspace.importPsd(path.toString(), true)
		}
		val waitDeadline = System.nanoTime() + 60_000_000_000L
		while (vm.state.value.previewModel == null || vm.state.value.isBusy) {
			require(System.nanoTime() < waitDeadline) { "Timed out waiting for model load" }
			Thread.sleep(20)
		}

		val session = GlfwComposeHost.openSession(
			width = 1400,
			height = 900,
			title = "PSD2Live GLFW Bench",
			vsync = vsync,
			visible = true,
		) {
			PSD2LiveHeadlessApp(viewModel = vm)
		}

		try {
			vm.leaveStartPage()
			vm.dismissMeshSplitBatch()
			vm.setCanvasMode(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
			vm.selectPreviewBackend(PreviewBackend.P2LRT)
			vm.setAnimationEnabled(true)

			val key = vm.canvasRenderKey(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
			val flow = vm.sdkFrameFor(key)
			val warmupDeadline = System.nanoTime() + 30_000_000_000L
			while (flow.value?.backend != PreviewBackend.P2LRT) {
				require(System.nanoTime() < warmupDeadline) { "Timed out waiting for P2LRT frame on GLFW" }
				session.stepFrame(pollEvents = true, swapBuffers = true)
			}
			// Warmup 1.5s of real frames before recording.
			val warmEnd = System.nanoTime() + 1_500_000_000L
			while (System.nanoTime() < warmEnd) {
				session.stepFrame(pollEvents = true, swapBuffers = true)
			}

			val scale = session.contentScale
			report.appendLine("TAG=$tag|API=GLFW_OPENGL|COMPOSITOR=$compEnabled|GPU=${SkiaGpu.status.value}|MODEL=${sample.name}")

			fun runScenario(name: String, driver: ((elapsedSec: Double) -> Unit)? = null) {
				val settleEnd = System.nanoTime() + 250_000_000L
				while (System.nanoTime() < settleEnd) session.stepFrame(pollEvents = true, swapBuffers = true)

				val compBefore = SkiaGpu.primary?.compositorFrames ?: (0L to 0L)
				val gcBefore = gcSnapshot()
				val stamps = ArrayList<Long>(2048)
				val renders = ArrayList<Long>(2048)
				val t0 = System.nanoTime()
				val durationNs = seconds * 1_000_000_000L
				var nextTick = t0
				val tickIntervalNs = 8_333_333L // ~120 Hz
				while (true) {
					val now = System.nanoTime()
					val elapsed = now - t0
					if (elapsed >= durationNs) break
					if (driver != null && now >= nextTick) {
						nextTick += tickIntervalNs
						driver(elapsed / 1e9)
					}
					val dur = session.stepFrame(pollEvents = true, swapBuffers = true)
					stamps.add(System.nanoTime())
					renders.add(dur)
				}
				val compAfter = SkiaGpu.primary?.compositorFrames ?: (0L to 0L)
				val gcAfter = gcSnapshot()
				val line = summarize(name, stamps, renders, compBefore, compAfter, gcBefore, gcAfter)
				report.appendLine(line)
				println(line)
			}

			runScenario("playback_live")

			val params = vm.state.value.previewModel!!.rig.puppet.parameters.take(3)
			vm.beginParameterScrub()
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
						vm.setParameterValuesFromPanel(map)
					}
				}
			} finally {
				vm.endParameterScrub()
			}

			var scrollStep = 0
			runScenario("hierarchy_scroll") { _ ->
				// GLFW scroll-up is +y; alternate -1 (scroll down) and +1 (scroll up).
				val dir = if ((scrollStep++ / 45) % 2 == 0) -1.0 else 1.0
				session.injectWheel(120f * scale, 420f * scale, dir)
			}

			runScenario("hierarchy_hover") { sec ->
				val y = (180.0 + ((sin(sec * 2.0 * PI) * 0.5 + 0.5) * 520.0)).toFloat()
				session.injectMove(120f * scale, y * scale)
			}

			val reportFile = File(out, "report-$tag.txt")
			reportFile.writeText(report.toString())
			println("WROTE ${reportFile.absolutePath}")
		} finally {
			runCatching { vm.close() }
			session.close()
		}
	}
}
