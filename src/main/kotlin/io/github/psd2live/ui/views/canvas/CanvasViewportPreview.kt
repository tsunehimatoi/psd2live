/**
 * Preview-mode composited hole holder, live FPS and physics-rate chips, cached Skia FPS label
 * painter, and asynchronous hit-area highlight overlay for the canvas viewport.
 */
package io.github.psd2live.ui.views



import io.github.psd2live.render.GpuFrame
import io.github.psd2live.ui.state.AppSettings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.rig.model.ParameterId
import androidx.compose.ui.graphics.asComposeCanvas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.psd2live.ui.state.CanvasBackgroundKind
import io.github.psd2live.ui.state.LiveCanvasCamera
import io.github.psd2live.ui.theme.LocalToolColors
import kotlinx.coroutines.flow.collectLatest

/** How long a paused preview keeps rendering after a pointer change, so the eased follow settles. */
internal const val PAUSED_TRACKING_SETTLE_NANOS = 750_000_000L

/** A restarted paused-physics pump renders at least this long before it may sleep on a settled model. */
internal const val PAUSED_PHYSICS_WARMUP_NANOS = 400_000_000L

/** How often a paused-physics pump at rest looks for a new pose or a swing. */
internal const val PAUSED_PHYSICS_POLL_MILLIS = 16L

/**
 * Owns the single registered [io.github.psd2live.render.CompositedView] for a native Preview hole.
 * Camera pan/zoom updates read [LiveCanvasCamera] dynamically inside [paint] without re-registering the view
 * or invalidating Compose's cached window picture.
 */
internal class PreviewHoleHolder {
	private val drawScope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
	private var camera: LiveCanvasCamera? = null
	private var model: RigPreviewModel? = null
	private var backgroundKind: CanvasBackgroundKind = CanvasBackgroundKind.CHECKER
	private var checkerboardBrush: Brush? = null
	private var solidBackground: Color = Color.Black
	private var drawDensity: androidx.compose.ui.unit.Density = androidx.compose.ui.unit.Density(1f, 1f)
	private var drawDirection: androidx.compose.ui.unit.LayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr
	private var holeSize: Size = Size.Zero
	private var presentationOrigin: Offset = Offset.Zero

	private var registeredOrigin: Offset = Offset(Float.NaN, Float.NaN)
	private var registeredSize: Size = Size(Float.NaN, Float.NaN)
	private var cachedView: io.github.psd2live.render.CompositedView? = null

	private val paintCallback: (org.jetbrains.skia.Canvas, GpuFrame?) -> Unit = { target, frame ->
		val cam = camera
		val m = model
		val sz = holeSize
		val origin = presentationOrigin
		if (cam != null && m != null && sz.width > 0f && sz.height > 0f) {
			val vp = cam.viewport(m, IntSize(sz.width.toInt().coerceAtLeast(1), sz.height.toInt().coerceAtLeast(1)))
			drawScope.draw(drawDensity, drawDirection, target.asComposeCanvas(), sz) {
				checkerboardBrush?.let { drawCanvasBackground(backgroundKind, it, solidBackground) } ?: when (backgroundKind) {
					CanvasBackgroundKind.SOLID -> drawRect(color = solidBackground)
					CanvasBackgroundKind.TRANSPARENT -> drawRect(color = TransparentCanvasFill, blendMode = BlendMode.Src)
					CanvasBackgroundKind.CHECKER -> Unit
				}
				drawCrispCanvasBoundary(vp)
				frame?.let { drawGpuFrame(it, presentationOrigin = origin) }
			}
		}
	}

	fun updateAndShow(
		gpu: io.github.psd2live.render.WindowGpu,
		viewId: String,
		forceShow: Boolean,
		camera: LiveCanvasCamera,
		model: RigPreviewModel,
		background: io.github.psd2live.ui.state.CanvasBackground,
		checkerboardBrush: Brush,
		solidBackground: Color,
		drawDensity: androidx.compose.ui.unit.Density,
		drawDirection: androidx.compose.ui.unit.LayoutDirection,
		holeSize: Size,
		presentationOrigin: Offset,
	) {
		this.camera = camera
		this.model = model
		this.backgroundKind = background.kind
		this.checkerboardBrush = checkerboardBrush
		this.solidBackground = solidBackground
		this.drawDensity = drawDensity
		this.drawDirection = drawDirection
		this.holeSize = holeSize
		this.presentationOrigin = presentationOrigin
		val geomChanged = forceShow || cachedView == null ||
			registeredOrigin != presentationOrigin || registeredSize != holeSize
		if (geomChanged) {
			registeredOrigin = presentationOrigin
			registeredSize = holeSize
			val view = io.github.psd2live.render.CompositedView(
				left = presentationOrigin.x,
				top = presentationOrigin.y,
				width = holeSize.width,
				height = holeSize.height,
				paint = paintCallback,
			)
			cachedView = view
			gpu.showView(viewId, view)
		} else {
			cachedView?.let { gpu.showView(viewId, it) }
		}
	}

	fun hide(gpu: io.github.psd2live.render.WindowGpu?, viewId: String) {
		val current = cachedView
		cachedView = null
		registeredOrigin = Offset(Float.NaN, Float.NaN)
		registeredSize = Size(Float.NaN, Float.NaN)
		if (current != null) {
			gpu?.hideView(viewId, current)
			gpu?.requestRedraw()
		} else {
			gpu?.hideView(viewId)
		}
	}
}

/**
 * Standard [BarChip] showing live real-time Preview FPS inside [PreviewModeBar]'s single [FloatingBar];
 * uses a fixed-width [LiveCompositedHole] (`abovePicture = true, clear = false`) so 4 Hz FPS updates neither
 * invalidate Compose's cached window picture nor trigger `FloatingBar.animateContentSize` layout passes.
 */
@Composable
internal fun PreviewFpsChip(
	camera: LiveCanvasCamera,
	previewFrameRate: Int,
	gpu: io.github.psd2live.render.WindowGpu?,
	viewId: String,
	holeEnabled: Boolean,
	onMenuDismiss: () -> Unit,
) {
	var fpsMenu by remember { mutableStateOf(false) }
	val painter = remember { PreviewFpsLabelPainter() }
	val useLiveHole = gpu != null && holeEnabled && !fpsMenu
	Box {
		io.github.psd2live.ui.views.texture.BarChip(
			label = null,
			selected = false,
			open = fpsMenu,
			chevron = true,
			onClick = { fpsMenu = !fpsMenu },
			labelSlot = { tint ->
				val tintArgb = tint.toArgb()
				val currentTintArgb by rememberUpdatedState(tintArgb)
				SideEffect {
					if (useLiveHole && gpu.composited.value) gpu.requestRedraw()
				}
				LiveCompositedHole(
					modifier = Modifier.size(width = 62.dp, height = 24.dp),
					gpu = gpu,
					viewId = viewId,
					enabled = useLiveHole,
					order = 20,
					clear = false,
					abovePicture = true,
					closeables = painter,
					onFallbackDraw = {
						camera.observeFpsFallback()
						drawIntoCanvas { canvas ->
							painter.draw(
								canvas = canvas.skiaCanvas,
								fps = camera.liveFps,
								colorArgb = currentTintArgb,
								widthPx = size.width,
								heightPx = size.height,
								density = density,
								fontScale = fontScale,
							)
						}
					},
					onSkiaDraw = { skiaCanvas, widthPx, heightPx, density, fontScale ->
						painter.draw(
							canvas = skiaCanvas,
							fps = camera.liveFps,
							colorArgb = currentTintArgb,
							widthPx = widthPx,
							heightPx = heightPx,
							density = density,
							fontScale = fontScale,
						)
					},
				)
			},
		)
		io.github.psd2live.ui.views.texture.FloatingMenu(
			expanded = fpsMenu,
			onDismiss = { fpsMenu = false; onMenuDismiss() },
			width = 180.dp,
			alignment = Alignment.TopStart,
			rise = false,
		) {
			io.github.psd2live.ui.views.texture.FloatingMenuSection(tr("preview.menu.frameRate"))
			for (rate in AppSettings.previewFrameRates) {
				io.github.psd2live.ui.views.texture.FloatingMenuRadio(
					label = if (rate == 0) tr("preview.menu.frameRate.display") else tr("preview.menu.frameRate.fps", rate),
					selected = previewFrameRate == rate,
					onSelect = {
						AppSettings.previewFrameRate = rate
						fpsMenu = false
						onMenuDismiss()
					},
				)
			}
		}
	}
}

/**
 * Zero-allocation cached ClearType Skia painter for [PreviewFpsChip] (`"1111.8 FPS"` / `"-- FPS"`).
 */
internal class PreviewFpsLabelPainter : AutoCloseable {
	private val paint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private var font: org.jetbrains.skia.Font? = null
	private var fontSizePx = -1f
	private var baselineOffset = 0f
	private var textLine: org.jetbrains.skia.TextLine? = null
	private var textBlob: org.jetbrains.skia.TextBlob? = null
	private var textWidth = 0f
	private var lastTenths = Int.MIN_VALUE
	private var lastColorArgb = 0

	fun draw(
		canvas: org.jetbrains.skia.Canvas,
		fps: Float,
		colorArgb: Int,
		widthPx: Float,
		heightPx: Float,
		density: Float,
		fontScale: Float,
	) {
		val f = ensureFont(11f * density * fontScale)
		val tenths = if (fps.isFinite() && fps > 0.05f) (fps * 10f).roundToInt() else -1
		if ((textBlob == null && textLine == null) || tenths != lastTenths) {
			textBlob?.close()
			textBlob = null
			textLine?.close()
			textLine = null
			val label = if (tenths >= 0) {
				"${tenths / 10}.${tenths % 10} FPS"
			} else {
				"-- FPS"
			}
			val shaped = org.jetbrains.skia.TextLine.make(label, f)
			textWidth = shaped.width
			val blob = shaped.textBlob
			if (blob != null) {
				textBlob = blob
				shaped.close()
			} else {
				textLine = shaped
			}
			lastTenths = tenths
		}
		if (colorArgb != lastColorArgb) {
			paint.color = colorArgb
			lastColorArgb = colorArgb
		}
		val drawX = kotlin.math.round(((widthPx - textWidth) * 0.5f).coerceAtLeast(0f))
		val baselineY = kotlin.math.round(heightPx * 0.5f + baselineOffset)
		textBlob?.let { canvas.drawTextBlob(it, drawX, baselineY, paint) }
			?: textLine?.let { canvas.drawTextLine(it, drawX, baselineY, paint) }
	}

	private fun ensureFont(sizePx: Float): org.jetbrains.skia.Font {
		val existing = font
		if (existing != null && kotlin.math.abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val mediumStyle = org.jetbrains.skia.FontStyle(org.jetbrains.skia.FontWeight.MEDIUM, org.jetbrains.skia.FontWidth.NORMAL, org.jetbrains.skia.FontSlant.UPRIGHT)
		val typeface = org.jetbrains.skia.FontMgr.default.matchFamilyStyle("Microsoft YaHei UI", mediumStyle)
			?: org.jetbrains.skia.FontMgr.default.matchFamilyStyle("Segoe UI", mediumStyle)
			?: LiveSkiaFonts.uiTypeface
		val created = org.jetbrains.skia.Font(typeface, sizePx).apply {
			edging = org.jetbrains.skia.FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		font = created
		fontSizePx = sizePx
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		lastTenths = Int.MIN_VALUE
		return created
	}

	override fun close() {
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		font?.close()
		font = null
		paint.close()
	}
}

/**
 * Standard [BarChip] for Physics simulation rate placed right beside [PreviewFpsChip] in [PreviewModeBar].
 */
@Composable
internal fun PreviewPhysicsFpsChip(
	fps: Int,
	onSelectFps: (Int) -> Unit,
	onMenuDismiss: () -> Unit,
) {
	var physicsFpsMenu by remember { mutableStateOf(false) }
	val label = tr("preview.fps", if (fps > 0) "$fps" else tr("preview.fps.unlimited"))
	Box {
		io.github.psd2live.ui.views.texture.BarChip(
			label = label,
			selected = false,
			open = physicsFpsMenu,
			chevron = true,
			onClick = { physicsFpsMenu = !physicsFpsMenu },
		)
		io.github.psd2live.ui.views.texture.FloatingMenu(
			expanded = physicsFpsMenu,
			onDismiss = { physicsFpsMenu = false; onMenuDismiss() },
			width = 160.dp,
			alignment = Alignment.TopStart,
			rise = false,
		) {
			for (choice in (io.github.psd2live.document.RigEditOverlay.FPS_CHOICES + fps).distinct()) {
				val itemText = if (choice > 0) "$choice FPS" else tr("preview.fps.unlimited")
				io.github.psd2live.ui.views.texture.FloatingMenuRadio(
					label = itemText,
					selected = choice == fps,
					onSelect = {
						physicsFpsMenu = false
						onSelectFps(choice)
					},
				)
			}
		}
	}
}

/**
 * The hit area the last preview click hit, drawn over the preview as it plays: the meshes of it that count for a hit,
 * evaluated off the UI thread for each frame. Composited over the live Preview hole so pan/zoom and frame updates
 * never invalidate Compose's cached window picture.
 */
@Composable
internal fun HitAreaHighlight(
	area: io.github.psd2live.document.RigHitArea,
	model: RigPreviewModel,
	frames: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.core.PreviewFrame?>,
	pose: (io.github.psd2live.core.PreviewFrame?) -> Map<io.github.psd2live.rig.model.ParameterId, Float>,
	viewport: () -> CanvasViewport,
	alpha: () -> Float,
	gpu: io.github.psd2live.render.WindowGpu? = null,
	gpuViewId: String = "",
	composited: Boolean = false,
	placementOriginState: State<Offset> = rememberUpdatedState(Offset.Zero),
	cameraVersion: () -> Long = { 0L },
	observeFallback: () -> Unit = {},
) {
	val fill = LocalToolColors.current.accent
	val currentPose by rememberUpdatedState(pose)
	val holder = remember(area, model) { HitAreaDrawnHolder() }
	val fallbackTick = remember(area, model) { androidx.compose.runtime.mutableIntStateOf(0) }
	val compositedState by rememberUpdatedState(composited)
	LaunchedEffect(area, model, frames) {
		withContext(Dispatchers.Main.immediate) {
			frames.collectLatest { frame ->
				val values = currentPose(frame)
				val next = withContext(Dispatchers.Default) {
					io.github.psd2live.core.RigHitAreas.drawn(listOf(area), model.rig.puppet, RigCanvasSupport.evaluateExact(model, values))
				}
				holder.drawn = next
				holder.version++
				if (compositedState && gpu != null && gpu.composited.value) {
					gpu.requestRedraw()
				} else {
					fallbackTick.intValue++
				}
			}
		}
	}
	CompositedCanvas(
		modifier = Modifier.fillMaxSize(),
		gpu = gpu,
		viewId = gpuViewId,
		enabled = composited,
		origin = placementOriginState,
		order = 3,
		clear = false,
		liveVersion = { cameraVersion() + holder.version },
	) {
		if (!composited) {
			observeFallback()
			fallbackTick.intValue
		}
		val view = viewport()
		val path = androidx.compose.ui.graphics.Path()
		for ((positions, indices) in holder.drawn.values) {
			for (offset in 0 until indices.size - 2 step 3) {
				val a = indices[offset]
				// Every triangle wound the same way, so overlapping ones never cancel under the non-zero fill.
				val ab = (positions[indices[offset + 1] * 2] - positions[a * 2]) * (positions[indices[offset + 2] * 2 + 1] - positions[a * 2 + 1]) -
					(positions[indices[offset + 1] * 2 + 1] - positions[a * 2 + 1]) * (positions[indices[offset + 2] * 2] - positions[a * 2])
				val b = indices[if (ab >= 0f) offset + 1 else offset + 2]; val c = indices[if (ab >= 0f) offset + 2 else offset + 1]
				path.moveTo(view.x(positions[a * 2]).toFloat(), view.yFromWorld(positions[a * 2 + 1]).toFloat())
				path.lineTo(view.x(positions[b * 2]).toFloat(), view.yFromWorld(positions[b * 2 + 1]).toFloat())
				path.lineTo(view.x(positions[c * 2]).toFloat(), view.yFromWorld(positions[c * 2 + 1]).toFloat())
				path.close()
			}
		}
		drawPath(path, fill.copy(alpha = HIT_HIGHLIGHT_ALPHA * alpha()))
	}
}

internal class HitAreaDrawnHolder {
	@Volatile var drawn: Map<String, Pair<FloatArray, IntArray>> = emptyMap()
	@Volatile var version: Long = 0L
}

/** How far a preview press may move, in dp, and still count as a hit-test click rather than a pan. */
internal const val HIT_CLICK_SLOP = 4f

/** The hit-area highlight: the accent's pressed strength. */
internal const val HIT_HIGHLIGHT_ALPHA = 0.30f
