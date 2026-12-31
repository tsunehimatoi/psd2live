package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.spatial.RelativeLayoutBounds
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.render.CompositedView
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.WindowGpu
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.jetbrains.skia.TextBlob
import org.jetbrains.skia.TextBlobBuilder
import org.jetbrains.skia.TextLine
import org.jetbrains.skia.Typeface
import kotlin.math.abs
import kotlin.math.roundToLong

/** Packed 32-bit ARGB color value class for zero-allocation hot-path compositing. */
@JvmInline
internal value class ArgbColor(val raw: Int) {
	inline fun over(bg: ArgbColor): ArgbColor = ArgbColor(compositeOverArgb(raw, bg.raw))
}

/** Packed parameter slot index value class (`-1` when unbound) for zero-boxing array lookups. */
@JvmInline
internal value class ParamSlot(val index: Int) {
	inline val isValid: Boolean get() = index >= 0
}

/** Resolves the current window's [WindowGpu] once per panel without per-row snapshot subscriptions. */
@Composable
internal fun rememberWindowGpu(): WindowGpu? {
	val awtWindow = LocalAwtWindow.current
	val gpuPrimary by SkiaGpu.primaryFlow.collectAsState()
	val gpuContextChanges by SkiaGpu.contextChanges.collectAsState()
	return remember(gpuPrimary, gpuContextChanges, awtWindow) {
		if (awtWindow != null) SkiaGpu.of(awtWindow) else gpuPrimary
	}
}

/**
 * Exact Porter-Duff SrcOver blend of two sRGB ARGB colors (`fg` over `bg`).
 * Used so composited holes fill the exact pre-composited background of stacked Compose rows.
 */
internal fun compositeOverArgb(fg: Int, bg: Int): Int {
	val fa = (fg ushr 24) and 0xFF
	if (fa == 0xFF) return fg
	if (fa == 0) return bg
	val ba = (bg ushr 24) and 0xFF
	if (ba == 0) return fg
	val fr = (fg ushr 16) and 0xFF
	val fgC = (fg ushr 8) and 0xFF
	val fb = fg and 0xFF
	val br = (bg ushr 16) and 0xFF
	val bgC = (bg ushr 8) and 0xFF
	val bb = bg and 0xFF
	if (ba == 0xFF) {
		val invFa = 255 - fa
		val outR = (fr * fa + br * invFa + 127) / 255
		val outG = (fgC * fa + bgC * invFa + 127) / 255
		val outB = (fb * fa + bb * invFa + 127) / 255
		return (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
	}
	val faF = fa / 255f
	val baF = ba / 255f
	val invFaF = 1f - faF
	val outAF = faF + baF * invFaF
	if (outAF <= 1e-6f) return 0
	val outR = ((fr * faF + br * baF * invFaF) / outAF).toInt().coerceIn(0, 255)
	val outG = ((fgC * faF + bgC * baF * invFaF) / outAF).toInt().coerceIn(0, 255)
	val outB = ((fb * faF + bb * baF * invFaF) / outAF).toInt().coerceIn(0, 255)
	val outA = (outAF * 255f + 0.5f).toInt().coerceIn(0, 255)
	return (outA shl 24) or (outR shl 16) or (outG shl 8) or outB
}

internal inline fun Color.toSkiaArgb(): Int = toArgb()

/**
 * Punches a transparent hole in Compose's cached GPU picture when [gpu] is actively compositing and draws directly
 * onto the Skia [Canvas] during `WindowCompositor.render`, avoiding `PictureRecorder` allocations and
 * `SnapshotInvalidationTracker` churn on 60-240 Hz live updates.
 *
 * Scroll clipping (from `LazyColumn`, `verticalScroll`, splitters) is preserved accurately using `boundsInWindow()`
 * for the hole clip and `positionInWindow()` for the unclipped origin translation.
 */
@Composable
internal fun LiveCompositedHole(
	modifier: Modifier,
	gpu: WindowGpu?,
	viewId: String,
	enabled: Boolean = true,
	order: Int = 0,
	clear: Boolean = true,
	abovePicture: Boolean = false,
	layer: String? = null,
	stale: (() -> Boolean)? = null,
	skipClipWhenUnclipped: Boolean = false,
	incrementalDirty: Boolean = false,
	closeables: AutoCloseable? = null,
	onFallbackDraw: DrawScope.() -> Unit,
	onSkiaDraw: (canvas: Canvas, width: Float, height: Float, density: Float, fontScale: Float) -> Unit,
) {
	val fallbackState = rememberUpdatedState(onFallbackDraw)
	val skiaDrawState = rememberUpdatedState(onSkiaDraw)
	val enabledState = rememberUpdatedState(enabled)
	val staleState = rememberUpdatedState(stale)
	val holder = remember(gpu, viewId, order, clear, abovePicture, layer, skipClipWhenUnclipped, incrementalDirty) {
		LiveHoleHolder(
			gpu = gpu,
			viewId = viewId,
			order = order,
			clear = clear,
			abovePicture = abovePicture,
			enabled = enabledState,
			onFallbackDraw = fallbackState,
			onSkiaDraw = skiaDrawState,
			layer = layer,
			staleCheck = staleState,
			skipClipWhenUnclipped = skipClipWhenUnclipped,
			incrementalDirty = incrementalDirty,
		)
	}
	DisposableEffect(closeables) {
		onDispose { runCatching { closeables?.close() } }
	}
	DisposableEffect(holder) {
		onDispose { holder.dispose() }
	}
	Spacer(
		modifier
			.onGloballyPositioned(holder.onPositioned)
			.onLayoutRectChanged(throttleMillis = 0, debounceMillis = 0, callback = holder.onRectChanged)
			.drawBehind(holder.composeDraw),
	)
}

internal class LiveHoleHolder(
	private val gpu: WindowGpu?,
	private val viewId: String,
	private val order: Int,
	private val clear: Boolean,
	private val abovePicture: Boolean,
	private val enabled: androidx.compose.runtime.State<Boolean>,
	private val onFallbackDraw: androidx.compose.runtime.State<DrawScope.() -> Unit>,
	private val onSkiaDraw: androidx.compose.runtime.State<(Canvas, Float, Float, Float, Float) -> Unit>,
	private val layer: String? = null,
	private val staleCheck: androidx.compose.runtime.State<(() -> Boolean)?>? = null,
	private val skipClipWhenUnclipped: Boolean = false,
	private val incrementalDirty: Boolean = false,
) {
	private val staleCallback: () -> Boolean = {
		val originMoved = unclippedX != paintedUnclippedX || unclippedY != paintedUnclippedY
		val userStale = staleCheck?.value?.invoke() ?: true
		originMoved || userStale
	}
	private var lastClipEnabled: Boolean = true

	private fun computeNeedsClip(): Boolean {
		if (!skipClipWhenUnclipped) return true
		return abs(clipLeft - unclippedX) > 0.5f ||
			abs(clipTop - unclippedY) > 0.5f ||
			abs(clipWidth - fullWidth) > 0.5f ||
			abs(clipHeight - fullHeight) > 0.5f
	}
	private var disposed = false
	private var drawTrigger by mutableIntStateOf(0)
	private var needsDrawSync = true
	private var attached = false
	private var unclippedX = 0f
	private var unclippedY = 0f
	private var clipLeft = 0f
	private var clipTop = 0f
	private var clipWidth = 0f
	private var clipHeight = 0f
	private var fullWidth = 0f
	private var fullHeight = 0f
	private var lastDensity = 1f
	private var lastFontScale = 1f

	private var shown = false
	private var lastUnclippedX = Float.NaN
	private var lastUnclippedY = Float.NaN
	private var paintedUnclippedX = Float.NaN
	private var paintedUnclippedY = Float.NaN
	private var lastClipLeft = Float.NaN
	private var lastClipTop = Float.NaN
	private var lastClipWidth = Float.NaN
	private var lastClipHeight = Float.NaN
	private var cachedView: CompositedView? = null
	private var lastCoords: LayoutCoordinates? = null

	private val paintCallback: (Canvas, io.github.psd2live.render.GpuFrame?) -> Unit = { target, _ ->
		if (!disposed) {
			paintedUnclippedX = unclippedX
			paintedUnclippedY = unclippedY
			val dx = unclippedX - clipLeft
			val dy = unclippedY - clipTop
			val shifted = abs(dx) > 0.01f || abs(dy) > 0.01f
			if (shifted) {
				target.save()
				target.translate(dx, dy)
			}
			try {
				onSkiaDraw.value(target, fullWidth, fullHeight, lastDensity, lastFontScale)
			} finally {
				if (shifted) target.restore()
			}
		}
	}

	internal fun updatePositionedBounds(
		isAttached: Boolean,
		posX: Float,
		posY: Float,
		boundsLeft: Float,
		boundsTop: Float,
		boundsWidth: Float,
		boundsHeight: Float,
		nodeWidth: Float,
		nodeHeight: Float,
	) {
		if (disposed) return
		val windowGpu = gpu
		if (isAttached) {
			attached = true
			unclippedX = posX
			unclippedY = posY
			clipLeft = boundsLeft
			clipTop = boundsTop
			clipWidth = boundsWidth
			clipHeight = boundsHeight
			fullWidth = nodeWidth
			fullHeight = nodeHeight
			val validBounds = clipWidth > 0.5f && clipHeight > 0.5f && fullWidth > 0.5f && fullHeight > 0.5f
			if (shown) {
				val needsClip = computeNeedsClip()
				if (!validBounds) {
					hide()
					needsDrawSync = true
					drawTrigger++
					if (windowGpu != null && !windowGpu.compositing) windowGpu.requestRedraw()
				} else if (clipLeft != lastClipLeft ||
					clipTop != lastClipTop ||
					clipWidth != lastClipWidth ||
					clipHeight != lastClipHeight ||
					needsClip != lastClipEnabled
				) {
					lastUnclippedX = unclippedX
					lastUnclippedY = unclippedY
					lastClipLeft = clipLeft
					lastClipTop = clipTop
					lastClipWidth = clipWidth
					lastClipHeight = clipHeight
					lastClipEnabled = needsClip
					val view = CompositedView(
						left = clipLeft,
						top = clipTop,
						width = clipWidth,
						height = clipHeight,
						order = order,
						layer = layer,
						stale = staleCallback,
						abovePicture = abovePicture,
						clip = needsClip,
						incrementalDirty = incrementalDirty,
						paint = paintCallback,
					)
					cachedView = view
					windowGpu?.showView(viewId, view)
					// Do NOT mutate `drawTrigger` (`SnapshotState`) here: the node's local `BlendMode.Clear`
					// command in `0..size` is unchanged while a parent scroll container translates/clips its layer,
					// and `showView` already marks `WindowCompositor` invalidated for the current render pass.
					if (windowGpu != null && !windowGpu.compositing) windowGpu.requestRedraw()
				} else if (unclippedX != lastUnclippedX || unclippedY != lastUnclippedY) {
					// Clipped scroll containers can keep clipTop/clipHeight fixed while unclipped origin moves.
					lastUnclippedX = unclippedX
					lastUnclippedY = unclippedY
					val view = CompositedView(
						left = clipLeft,
						top = clipTop,
						width = clipWidth,
						height = clipHeight,
						order = order,
						layer = layer,
						stale = staleCallback,
						abovePicture = abovePicture,
						clip = needsClip,
						incrementalDirty = incrementalDirty,
						paint = paintCallback,
					)
					cachedView = view
					windowGpu?.showView(viewId, view)
					if (windowGpu != null && !windowGpu.compositing) windowGpu.requestRedraw()
				}
			} else if (validBounds && needsDrawSync && enabled.value && windowGpu?.composited?.value == true) {
				needsDrawSync = false
				drawTrigger++
				if (!windowGpu.compositing) windowGpu.requestRedraw()
			}
		} else {
			attached = false
			clipWidth = 0f
			clipHeight = 0f
			needsDrawSync = true
			if (shown) {
				hide()
				drawTrigger++
				if (windowGpu != null && !windowGpu.compositing) windowGpu.requestRedraw()
			}
		}
	}

	val onPositioned: (LayoutCoordinates) -> Unit = { coords ->
		if (!disposed) {
			if (coords.isAttached) {
				lastCoords = coords
				val pos = coords.positionInWindow()
				val bounds = coords.boundsInWindow()
				updatePositionedBounds(
					isAttached = true,
					posX = pos.x,
					posY = pos.y,
					boundsLeft = bounds.left,
					boundsTop = bounds.top,
					boundsWidth = bounds.width,
					boundsHeight = bounds.height,
					nodeWidth = coords.size.width.toFloat(),
					nodeHeight = coords.size.height.toFloat(),
				)
			} else {
				lastCoords = null
				updatePositionedBounds(
					isAttached = false,
					posX = 0f,
					posY = 0f,
					boundsLeft = 0f,
					boundsTop = 0f,
					boundsWidth = 0f,
					boundsHeight = 0f,
					nodeWidth = 0f,
					nodeHeight = 0f,
				)
			}
		}
	}

	/**
	 * Catches ancestor `RenderNode` (`Modifier.graphicsLayer`) translations (`OwnedLayer.move`) where Compose shifts an
	 * enclosing dock panel without re-measuring or dispatching `onGloballyPositioned` on its descendants.
	 */
	val onRectChanged: (RelativeLayoutBounds) -> Unit = { rect ->
		if (!disposed) {
			val coords = lastCoords
			if (coords != null && coords.isAttached) {
				val pos = rect.positionInWindow
				if (!attached ||
					abs(pos.x - unclippedX) > 0.5f ||
					abs(pos.y - unclippedY) > 0.5f ||
					abs(rect.width - fullWidth) > 0.5f ||
					abs(rect.height - fullHeight) > 0.5f
				) {
					onPositioned(coords)
				}
			}
		}
	}

	val composeDraw: DrawScope.() -> Unit = {
		@Suppress("UNUSED_VARIABLE")
		val trigger = drawTrigger
		if (!disposed) {
			val windowGpu = gpu
			if (windowGpu != null &&
				enabled.value &&
				windowGpu.composited.value &&
				windowGpu.compositing &&
				attached &&
				clipWidth > 0.5f &&
				clipHeight > 0.5f &&
				fullWidth > 0.5f &&
				fullHeight > 0.5f
			) {
				lastDensity = density
				lastFontScale = fontScale
				needsDrawSync = false
				val needsClip = computeNeedsClip()
				val geomChanged = !shown ||
					unclippedX != lastUnclippedX ||
					unclippedY != lastUnclippedY ||
					clipLeft != lastClipLeft ||
					clipTop != lastClipTop ||
					clipWidth != lastClipWidth ||
					clipHeight != lastClipHeight ||
					needsClip != lastClipEnabled
				if (geomChanged) {
					lastUnclippedX = unclippedX
					lastUnclippedY = unclippedY
					lastClipLeft = clipLeft
					lastClipTop = clipTop
					lastClipWidth = clipWidth
					lastClipHeight = clipHeight
					lastClipEnabled = needsClip
					val view = CompositedView(
						left = clipLeft,
						top = clipTop,
						width = clipWidth,
						height = clipHeight,
						order = order,
						layer = layer,
						stale = staleCallback,
						abovePicture = abovePicture,
						clip = needsClip,
						incrementalDirty = incrementalDirty,
						paint = paintCallback,
					)
					cachedView = view
					shown = true
					windowGpu.showView(viewId, view)
				} else {
					cachedView?.let { windowGpu.showView(viewId, it) }
				}
				if (clear) drawRect(Color.Transparent, blendMode = BlendMode.Clear)
			} else {
				hide()
				if (size.width > 0.5f && size.height > 0.5f) {
					onFallbackDraw.value(this)
				}
				needsDrawSync = !attached || clipWidth <= 0.5f || clipHeight <= 0.5f || fullWidth <= 0.5f || fullHeight <= 0.5f
			}
		}
	}

	private fun hide() {
		if (shown) {
			val current = cachedView
			if (current != null) gpu?.hideView(viewId, current) else gpu?.hideView(viewId)
			shown = false
			cachedView = null
			lastUnclippedX = Float.NaN
			lastUnclippedY = Float.NaN
			paintedUnclippedX = Float.NaN
			paintedUnclippedY = Float.NaN
			lastClipLeft = Float.NaN
			lastClipTop = Float.NaN
			lastClipWidth = Float.NaN
			lastClipHeight = Float.NaN
		}
	}

	fun dispose() {
		disposed = true
		lastCoords = null
		val wasShown = shown
		hide()
		if (wasShown) gpu?.requestRedraw()
	}
}

/**
 * Records static Compose `DrawScope` instructions once into a cached Skia [Picture] and replays it directly
 * onto a [Canvas] with zero allocations until size, density, or [structuralKey] changes.
 */
internal class SkiaStaticLayerCache : AutoCloseable {
	@PublishedApi internal val recorder = PictureRecorder()
	@PublishedApi internal val drawScope = CanvasDrawScope()
	@PublishedApi internal var picture: Picture? = null
	@PublishedApi internal var cachedKey: Any? = null
	@PublishedApi internal var cachedWidth = -1f
	@PublishedApi internal var cachedHeight = -1f
	@PublishedApi internal var cachedDensity = -1f
	@PublishedApi internal var cachedFontScale = -1f

	inline fun draw(
		canvas: Canvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		structuralKey: Any?,
		crossinline record: DrawScope.() -> Unit,
	) {
		val pic = ensurePicture(width, height, density, fontScale, structuralKey, record)
		pic?.let(canvas::drawPicture)
	}

	inline fun ensurePicture(
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		structuralKey: Any?,
		crossinline record: DrawScope.() -> Unit,
	): Picture? {
		if (width <= 0f || height <= 0f) return null
		if (picture != null &&
			width == cachedWidth &&
			height == cachedHeight &&
			density == cachedDensity &&
			fontScale == cachedFontScale &&
			structuralKey == cachedKey
		) {
			return picture
		}
		picture?.close()
		picture = null
		val bounds = Rect.makeWH(width, height)
		val recording = recorder.beginRecording(bounds)
		var succeeded = false
		try {
			drawScope.draw(
				Density(density, fontScale),
				LayoutDirection.Ltr,
				recording.asComposeCanvas(),
				androidx.compose.ui.geometry.Size(width, height),
			) {
				record()
			}
			succeeded = true
		} finally {
			val finished = recorder.finishRecordingAsPicture()
			if (succeeded) {
				picture = finished
				cachedWidth = width
				cachedHeight = height
				cachedDensity = density
				cachedFontScale = fontScale
				cachedKey = structuralKey
			} else {
				finished.close()
				cachedKey = null
				cachedWidth = -1f
				cachedHeight = -1f
			}
		}
		return picture
	}

	fun invalidate() {
		picture?.close()
		picture = null
		cachedKey = null
	}

	override fun close() {
		picture?.close()
		picture = null
		cachedKey = null
		recorder.close()
	}
}

/** Formats parameter value identically to `ParametersPanelView.formatParamValue`. */
internal fun formatCompactParamValue(value: Float): String {
	if (!value.isFinite()) return "—"
	return if (abs(value) >= 10f) "%.1f".format(value) else "%.2f".format(value)
}

internal fun formatFixedDecimalValue(value: Float, decimals: Int, suffix: String): String {
	if (!value.isFinite()) return "—"
	val core = "%.${decimals}f".format(value)
	return if (suffix.isEmpty()) core else core + suffix
}

/**
 * Draws cached monospace numeric readouts onto a Skia [Canvas] with zero allocations while the quantized value
 * and styling stay unchanged.
 */
internal class SkiaMonoValuePainter(
	private val fontSizeSp: Float,
	private val fixedDecimals: Int = -1,
	private val suffix: String = "",
	private val alignEnd: Boolean = false,
) : AutoCloseable {
	private val paint = Paint().apply { isAntiAlias = true }
	private val blobBuilder = TextBlobBuilder()
	private var font: Font? = null
	private var fontSizePx = -1f
	private var textBlob: TextBlob? = null
	private var textLine: TextLine? = null
	private var textWidth = 0f
	private var baselineOffset = 0f
	private var lastQuantized = Long.MIN_VALUE
	private var lastModeTag = -1
	private var lastColorArgb = 0
	private var lastNonFinite = false

	private val asciiGlyphs = ShortArray(128)
	private val asciiWidths = FloatArray(128)
	private var asciiReady = false
	private val glyphBuckets = arrayOfNulls<ShortArray>(24)
	private val xposBuckets = arrayOfNulls<FloatArray>(24)

	/** Computes the displayed quantized key for [value] so callers can skip redraws when formatted text is unchanged. */
	fun quantizedKey(value: Float): Long {
		if (!value.isFinite()) return Long.MIN_VALUE + 1L
		return if (fixedDecimals < 0) {
			val tenPlus = abs(value) >= 10f
			val scale = if (tenPlus) 10.0 else 100.0
			val q = (value.toDouble() * scale).roundToLong()
			(if (tenPlus) 1L else 2L) or (q shl 2)
		} else {
			val q = (value.toDouble() * pow10(fixedDecimals)).roundToLong()
			((10L + fixedDecimals) shl 56) xor q
		}
	}

	fun draw(
		canvas: Canvas,
		value: Float,
		colorArgb: Int,
		xPadPx: Float,
		widthPx: Float,
		heightPx: Float,
		density: Float,
		fontScale: Float,
	) {
		val targetPx = fontSizeSp * density * fontScale
		val f = ensureFont(targetPx)
		val nonFinite = !value.isFinite()
		val modeTag: Int
		val quantized: Long
		if (nonFinite) {
			modeTag = 0
			quantized = 0L
		} else if (fixedDecimals < 0) {
			val tenPlus = abs(value) >= 10f
			val scale = if (tenPlus) 10.0 else 100.0
			modeTag = if (tenPlus) 1 else 2
			quantized = (value.toDouble() * scale).roundToLong()
		} else {
			modeTag = 10 + fixedDecimals
			val scale = pow10(fixedDecimals)
			quantized = (value.toDouble() * scale).roundToLong()
		}

		if ((textBlob == null && textLine == null) ||
			nonFinite != lastNonFinite ||
			quantized != lastQuantized ||
			modeTag != lastModeTag
		) {
			textBlob?.close()
			textBlob = null
			textLine?.close()
			textLine = null
			val text = if (fixedDecimals < 0) {
				formatCompactParamValue(value)
			} else {
				formatFixedDecimalValue(value, fixedDecimals, suffix)
			}
			val len = text.length
			var useAscii = asciiReady && len in 1 until glyphBuckets.size
			if (useAscii) {
				for (i in 0 until len) {
					val ch = text[i].code
					if (ch !in 32..126 || asciiGlyphs[ch] == 0.toShort()) {
						useAscii = false
						break
					}
				}
			}
			if (useAscii) {
				val glyphs = glyphBuckets[len] ?: ShortArray(len).also { glyphBuckets[len] = it }
				val xpos = xposBuckets[len] ?: FloatArray(len).also { xposBuckets[len] = it }
				var x = 0f
				for (i in 0 until len) {
					val ch = text[i].code
					glyphs[i] = asciiGlyphs[ch]
					xpos[i] = x
					x += asciiWidths[ch]
				}
				textBlob = blobBuilder.appendRunPosH(f, glyphs, xpos, 0f).build()
				textWidth = x
			} else {
				val line = TextLine.make(text, f)
				textWidth = line.width
				textLine = line
			}
			lastNonFinite = nonFinite
			lastQuantized = quantized
			lastModeTag = modeTag
		}

		if (colorArgb != lastColorArgb) {
			paint.color = colorArgb
			lastColorArgb = colorArgb
		}
		val drawX = if (alignEnd) widthPx - xPadPx - textWidth else xPadPx
		val baselineY = heightPx * 0.5f + baselineOffset
		textBlob?.let { canvas.drawTextBlob(it, drawX, baselineY, paint) }
			?: textLine?.let { canvas.drawTextLine(it, drawX, baselineY, paint) }
	}

	private fun ensureFont(sizePx: Float): Font {
		val existing = font
		if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val created = Font(LiveSkiaFonts.monospaceTypeface, sizePx).apply {
			edging = FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		for (c in 32..126) {
			asciiGlyphs[c] = created.getUTF32Glyph(c)
		}
		val measured = created.getWidths(asciiGlyphs)
		System.arraycopy(measured, 0, asciiWidths, 0, 128)
		asciiReady = true
		font = created
		fontSizePx = sizePx
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		lastQuantized = Long.MIN_VALUE
		return created
	}

	override fun close() {
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		blobBuilder.close()
		font?.close()
		font = null
		paint.close()
	}

	companion object {
		private fun pow10(n: Int): Double {
			var acc = 1.0
			for (i in 0 until n) acc *= 10.0
			return acc
		}
	}
}

/** Pre-shaped monospace axis tick label (`TextBlob` for ASCII numbers, `TextLine` fallback) reusable across all rows. */
internal class PreparedSkiaAxisLabel(
	val text: String,
	val blob: TextBlob?,
	val line: TextLine?,
	val width: Float,
	val height: Float,
	val topBaselineOffset: Float,
) : AutoCloseable {
	fun draw(canvas: Canvas, left: Float, top: Float, paint: Paint) {
		val baselineY = top + topBaselineOffset
		if (blob != null) {
			canvas.drawTextBlob(blob, left, baselineY, paint)
		} else if (line != null) {
			canvas.drawTextLine(line, left, baselineY, paint)
		}
	}

	override fun close() {
		blob?.close()
		line?.close()
	}
}

/**
 * Zero-HarfBuzz ASCII glyph-table cache for parameter track & 2D pad axis labels (`"-30"`, `"0"`, `"30"`, etc.).
 * Eliminates per-row `rememberTextMeasurer()` Paragraph shaping on scroll and `PictureRecorder` rebuilds on width resize.
 */
internal class SkiaAxisFontCache(
	private val bold: Boolean = false,
	private val maxEntries: Int = 256,
) : AutoCloseable {
	private val blobBuilder = TextBlobBuilder()
	private var font: Font? = null
	private var quantizedSize = -1
	private var lineHeight = 0f
	private var topBaseline = 0f
	private val asciiGlyphs = ShortArray(128)
	private val asciiWidths = FloatArray(128)
	private var asciiReady = false
	private val glyphScratch = arrayOfNulls<ShortArray>(32)
	private val xposScratch = arrayOfNulls<FloatArray>(32)
	private val entries = object : LinkedHashMap<String, PreparedSkiaAxisLabel>(64, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PreparedSkiaAxisLabel>?): Boolean {
			if (size > maxEntries) {
				eldest?.value?.close()
				return true
			}
			return false
		}
	}

	fun get(text: String, fontSizePx: Float): PreparedSkiaAxisLabel {
		val qSize = (fontSizePx * 20f + 0.5f).toInt().coerceAtLeast(1)
		val activeFont = ensureFont(qSize, qSize / 20f)
		entries[text]?.let { return it }
		val len = text.length
		var useAscii = asciiReady && len in 1 until glyphScratch.size
		if (useAscii) {
			for (i in 0 until len) {
				val ch = text[i].code
				if (ch !in 32..126 || asciiGlyphs[ch] == 0.toShort()) {
					useAscii = false
					break
				}
			}
		}
		val created = if (useAscii) {
			val glyphs = glyphScratch[len] ?: ShortArray(len).also { glyphScratch[len] = it }
			val xpos = xposScratch[len] ?: FloatArray(len).also { xposScratch[len] = it }
			var x = 0f
			for (i in 0 until len) {
				val ch = text[i].code
				glyphs[i] = asciiGlyphs[ch]
				xpos[i] = x
				x += asciiWidths[ch]
			}
			val blob = blobBuilder.appendRunPosH(activeFont, glyphs, xpos, 0f).build()
			PreparedSkiaAxisLabel(text, blob, null, x, lineHeight, topBaseline)
		} else {
			val line = TextLine.make(text, activeFont)
			PreparedSkiaAxisLabel(text, null, line, line.width, lineHeight, topBaseline)
		}
		entries[text] = created
		return created
	}

	internal fun cachedCountForTest(): Int = entries.size

	private fun ensureFont(qSize: Int, sizePx: Float): Font {
		val existing = font
		if (existing != null && qSize == quantizedSize) return existing
		clearEntries()
		existing?.close()
		val typeface = if (bold) LiveSkiaFonts.monospaceBoldTypeface else LiveSkiaFonts.monospaceTypeface
		val created = Font(typeface, sizePx).apply {
			edging = FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
			if (bold && typeface === LiveSkiaFonts.monospaceTypeface) isEmboldened = true
		}
		val metrics = created.metrics
		topBaseline = -metrics.ascent
		lineHeight = (-metrics.ascent + metrics.descent).coerceAtLeast(sizePx)
		for (c in 32..126) {
			asciiGlyphs[c] = created.getUTF32Glyph(c)
		}
		val measured = created.getWidths(asciiGlyphs)
		System.arraycopy(measured, 0, asciiWidths, 0, 128)
		asciiReady = true
		font = created
		quantizedSize = qSize
		return created
	}

	private fun clearEntries() {
		for (entry in entries.values) entry.close()
		entries.clear()
	}

	override fun close() {
		clearEntries()
		blobBuilder.close()
		font?.close()
		font = null
		quantizedSize = -1
	}
}

/** Thread-local shared axis label caches so all parameter tracks and 2D pads share pre-built `TextBlob`s lock-free. */
internal object SharedSkiaAxisLabels {
	private val normalLocal = ThreadLocal.withInitial { SkiaAxisFontCache(bold = false) }
	private val boldLocal = ThreadLocal.withInitial { SkiaAxisFontCache(bold = true) }

	fun get(text: String, fontSizePx: Float, highlighted: Boolean): PreparedSkiaAxisLabel =
		(if (highlighted) boldLocal.get() else normalLocal.get()).get(text, fontSizePx)
}

/** Provides shared monospace / sans fonts for direct Skia painting helpers (like PendulumCanvas). */
internal object LiveSkiaFonts {
	val monospaceTypeface: Typeface by lazy {
		val mgr = FontMgr.default
		mgr.matchFamilyStyle("Consolas", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("Menlo", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("DejaVu Sans Mono", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("monospace", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("Courier New", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle(null, FontStyle.NORMAL)
			?: Typeface.makeEmpty()
	}

	val monospaceBoldTypeface: Typeface by lazy {
		val mgr = FontMgr.default
		mgr.matchFamilyStyle("Consolas", FontStyle.BOLD)
			?: mgr.matchFamilyStyle("Menlo", FontStyle.BOLD)
			?: mgr.matchFamilyStyle("DejaVu Sans Mono", FontStyle.BOLD)
			?: mgr.matchFamilyStyle("monospace", FontStyle.BOLD)
			?: mgr.matchFamilyStyle("Courier New", FontStyle.BOLD)
			?: monospaceTypeface
	}

	val uiTypeface: Typeface by lazy {
		val mgr = FontMgr.default
		mgr.matchFamilyStyle("Microsoft YaHei UI", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("PingFang SC", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("Noto Sans CJK SC", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle("Segoe UI", FontStyle.NORMAL)
			?: mgr.matchFamilyStyle(null, FontStyle.NORMAL)
			?: Typeface.makeEmpty()
	}
}
