/** Canvas overlay rendering the selected object's sampled motion trajectory and playhead indicator. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.MotionTrajectory
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode

/**
 * The selected object's path through the motion open in the editor, over the preview canvas: a line through every
 * frame, a dot per frame and a ring at the playhead. Shown while the animation editor's Trajectory is on.
 */
@Composable
internal fun MotionTrajectoryOverlay(
	viewModel: PSD2LiveViewModel,
	model: RigPreviewModel,
	pose: Map<ParameterId, Float>,
	locked: Set<ParameterId>,
	selectedLayerIds: Set<String>,
	selectedDeformerId: String?,
	gpu: WindowGpu? = null,
	viewId: String? = null,
	holeEnabled: () -> Boolean = { true },
	viewport: () -> CanvasViewport,
) {
	val editor = viewModel.motionEditor
	if (!editor.showTrajectory) return
	val state by viewModel.uiState
	val clip = viewModel.editingMotionClip(state) ?: return
	val frozen = viewModel.openMotionAids(state).frozen.mapKeys { ParameterId(it.key) }
	val drawables = model.rig.layerIdByDrawableId.filterValues { it in selectedLayerIds }.keys
	if (drawables.isEmpty() && selectedDeformerId == null) return
	val probes = remember(model, drawables, selectedDeformerId) { MotionTrajectory.probes(model.rig.puppet, drawables, selectedDeformerId) } ?: return
	// The motion's own tracks and the frozen ones come from the motion, so only the other parameters move the path;
	// while playing the base is held, the frame changing every tick.
	val driven = clip.curves.mapTo(HashSet()) { ParameterId(it.parameterId) } + frozen.keys
	val current = pose.filterKeys { it !in driven || it in locked }
	// A plain holder, written after composition: holding the base must not itself recompose.
	val held = remember { arrayOf(current) }
	val holdingBase = editor.playing || editor.scrubbing
	SideEffect { if (!holdingBase) held[0] = current }
	val base = if (holdingBase) held[0] else current
	val track by produceState<MotionTrajectory.Track?>(null, probes, clip, base, frozen, locked) {
		value = withContext(Dispatchers.Default) {
			MotionTrajectory.sample(probes, clip, base, frozen, locked) { !coroutineContext.isActiveSafe() }
		}
	}
	val path = track ?: return
	val colors = LocalToolColors.current
	val latestViewport = androidx.compose.runtime.rememberUpdatedState(viewport)

	fun DrawScope.drawTrajectoryStatic(vp: CanvasViewport) {
		fun at(i: Int) = Offset(vp.x(path.points[i * 2]).toFloat(), vp.yFromWorld(path.points[i * 2 + 1]).toFloat())
		val line = Path()
		for (i in 0 until path.size) { val p = at(i); if (i == 0) line.moveTo(p.x, p.y) else line.lineTo(p.x, p.y) }
		drawPath(line, colors.panelBackground.copy(alpha = 0.6f), style = Stroke(3.dp.toPx()))
		drawPath(line, colors.accent, style = Stroke(1.4.dp.toPx()))
		for (i in 0 until path.size) drawCircle(colors.accent, 1.8.dp.toPx(), at(i))
	}

	if (gpu != null && viewId != null && gpu.composited.value) {
		val resources = remember { TrajectorySkiaResources() }
		val panelBgArgb = colors.panelBackground.toSkiaArgb()
		val accentArgb = colors.accent.toSkiaArgb()
		fun drawTrajectory(canvas: org.jetbrains.skia.Canvas, width: Float, height: Float, d: Float, fs: Float) {
			val vp = latestViewport.value()
			val staticKey = TrajectoryStaticKey(path, vp.scale, vp.offsetX, vp.offsetY, colors)
			resources.staticCache.draw(canvas, width, height, d, fs, staticKey) {
				drawTrajectoryStatic(vp)
			}
			val idx = path.indexAt(editor.livePlayhead)
			val cx = vp.x(path.points[idx * 2]).toFloat()
			val cy = vp.yFromWorld(path.points[idx * 2 + 1]).toFloat()
			val r = 5f * d
			resources.ringPaint.color = panelBgArgb
			resources.ringPaint.strokeWidth = 3f * d
			canvas.drawCircle(cx, cy, r, resources.ringPaint)
			resources.ringPaint.color = accentArgb
			resources.ringPaint.strokeWidth = 1.6f * d
			canvas.drawCircle(cx, cy, r, resources.ringPaint)
		}
		LiveCompositedHole(
			modifier = Modifier.fillMaxSize(),
			gpu = gpu,
			viewId = viewId,
			enabled = holeEnabled(),
			order = 2,
			clear = false,
			closeables = resources,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					drawTrajectory(canvas.skiaCanvas, size.width, size.height, density, fontScale)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				drawTrajectory(canvas, w, h, d, fs)
			},
		)
		return
	}

	val playhead = editor.playhead
	Canvas(Modifier.fillMaxSize()) {
		val vp = latestViewport.value()
		drawTrajectoryStatic(vp)
		val idx = path.indexAt(playhead)
		val currentPt = Offset(vp.x(path.points[idx * 2]).toFloat(), vp.yFromWorld(path.points[idx * 2 + 1]).toFloat())
		drawCircle(colors.panelBackground, 5.dp.toPx(), currentPt, style = Stroke(3.dp.toPx()))
		drawCircle(colors.accent, 5.dp.toPx(), currentPt, style = Stroke(1.6.dp.toPx()))
	}
}

private data class TrajectoryStaticKey(
	val track: MotionTrajectory.Track,
	val scale: Double,
	val offsetX: Double,
	val offsetY: Double,
	val colors: io.github.psd2live.ui.theme.ToolColors,
)

private class TrajectorySkiaResources : AutoCloseable {
	val staticCache = SkiaStaticLayerCache()
	val ringPaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}

	override fun close() {
		staticCache.close()
		ringPaint.close()
	}
}

private fun kotlin.coroutines.CoroutineContext.isActiveSafe(): Boolean = this[kotlinx.coroutines.Job]?.isActive != false
