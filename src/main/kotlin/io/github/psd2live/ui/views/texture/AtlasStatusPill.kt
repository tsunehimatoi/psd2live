/**
 * Composited bottom-left status pill and cursor host for live atlas hover, zoom, and drag feedback.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.BoundingHandle
import io.github.psd2live.ui.CanvasCursors
import io.github.psd2live.ui.state.AtlasWorkspaceController
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.TileDragDraft
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.toSkiaArgb
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.MaskFilter
import org.jetbrains.skia.RRect
import org.jetbrains.skia.TextLine
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/** Isolated hover-icon host so cursor changes recompose only this empty node instead of [AtlasPageView]. */
@Composable
internal fun AtlasCursorHost(cursorState: State<java.awt.Cursor>) {
	Spacer(Modifier.fillMaxSize().pointerHoverIcon(PointerIcon(cursorState.value)))
}

/**
 * Bottom-left frosted status pill rendered via [LiveCompositedHole] (order = 1 over the atlas canvas hole) so
 * live hover, zoom and drag text updates never invalidate Compose's cached window picture.
 */
@Composable
internal fun AtlasStatusPill(
	live: AtlasLiveState,
	snapshot: TextureSnapshot,
	tiles: List<WorkspaceAtlasTile>,
	page: Int,
	pageWidth: Int,
	pageHeight: Int,
	busy: Boolean,
	colors: ToolColors,
	gpu: WindowGpu?,
	viewId: String,
	composited: Boolean,
	modifier: Modifier = Modifier,
	operationLabel: String? = null,
) {
	val painter = remember { AtlasStatusPillPainter() }
	val currentSnapshot by rememberUpdatedState(snapshot)
	val currentTiles by rememberUpdatedState(tiles)
	val currentPage by rememberUpdatedState(page)
	val currentPageWidth by rememberUpdatedState(pageWidth)
	val currentPageHeight by rememberUpdatedState(pageHeight)
	val currentBusy by rememberUpdatedState(busy)
	val currentOperationLabel by rememberUpdatedState(operationLabel)
	val currentColors by rememberUpdatedState(colors)

	fun paintPill(canvas: org.jetbrains.skia.Canvas, width: Float, height: Float, density: Float, fontScale: Float) {
		val snap = currentSnapshot
		val p = currentPage.coerceIn(0, snap.atlas.pages.lastIndex)
		val scale = live.zoom * live.fitScale(currentPageWidth, currentPageHeight)
		val resolvedLabel = currentOperationLabel ?: AtlasWorkspaceController.activeOperationLabel(snap.projectId)
		val (text, warning) = statusText(
			snapshot = snap,
			tiles = currentTiles,
			draft = live.tileDrag,
			scaling = live.densityDrag,
			turning = live.turnDrag,
			hovered = live.hovered,
			page = p,
			scale = scale,
			busy = currentBusy,
			operationLabel = resolvedLabel,
		)
		painter.draw(canvas, width, height, density, fontScale, text, warning, currentColors)
	}

	LiveCompositedHole(
		modifier = modifier,
		gpu = gpu,
		viewId = viewId,
		enabled = composited,
		order = 1,
		clear = false,
		closeables = painter,
		onFallbackDraw = {
			live.fallbackTick.value
			drawIntoCanvas { canvas ->
				paintPill(canvas.skiaCanvas, size.width, size.height, density, fontScale)
			}
		},
		onSkiaDraw = { canvas, width, height, density, fontScale ->
			paintPill(canvas, width, height, density, fontScale)
		},
	)
}

private class AtlasStatusPillPainter : AutoCloseable {
	private val bgPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private val shadowPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private val textPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private var shadowMask: MaskFilter? = null
	private var shadowSigma = -1f
	private var font: Font? = null
	private var fontSizePx = -1f
	private var baselineOffset = 0f
	private var lineHeightPx = 0f

	private var cachedLine: TextLine? = null
	private var cachedRawText: String? = null
	private var cachedMaxTextW = -1f
	private var cachedLineWidth = 0f

	fun draw(
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		text: String,
		warning: Boolean,
		colors: ToolColors,
	) {
		val bleedPx = 4f * density
		val padH = 8f * density
		val padV = 4f * density
		val cornerR = 6f * density
		val maxPillW = (width - bleedPx * 2f).coerceAtLeast(0f)
		val maxTextW = (maxPillW - padH * 2f).coerceAtLeast(0f)
		if (maxPillW <= 1f || maxTextW <= 1f) return

		val f = ensureFont(11f * density * fontScale)
		val line = ensureTextLine(f, text, maxTextW)
		val pillW = min(maxPillW, cachedLineWidth + padH * 2f)
		val pillH = ceil(lineHeightPx + padV * 2f).coerceAtMost((height - bleedPx * 2f).coerceAtLeast(0f))
		val left = bleedPx
		val top = height - bleedPx - pillH

		val targetSigma = 1.6f * density
		if (shadowMask == null || abs(targetSigma - shadowSigma) > 0.05f) {
			shadowMask?.close()
			shadowMask = MaskFilter.makeBlur(FilterBlurMode.NORMAL, targetSigma)
			shadowSigma = targetSigma
			shadowPaint.maskFilter = shadowMask
		}
		shadowPaint.color = (if (colors.isDark) colors.windowBackground.copy(alpha = 0.55f) else colors.textPrimary.copy(alpha = 0.14f)).toSkiaArgb()
		canvas.drawRRect(RRect.makeXYWH(left, top + 0.9f * density, pillW, pillH, cornerR), shadowPaint)

		val glassAlpha = if (colors.isDark) 0.78f else 0.86f
		bgPaint.color = colors.panelBackground.copy(alpha = glassAlpha).toSkiaArgb()
		canvas.drawRRect(RRect.makeXYWH(left, top, pillW, pillH, cornerR), bgPaint)

		textPaint.color = (if (warning) colors.warning else colors.textPrimary).toSkiaArgb()
		val baselineY = top + pillH * 0.5f + baselineOffset
		canvas.save()
		canvas.clipRect(org.jetbrains.skia.Rect.makeXYWH(left + padH, top, (pillW - padH * 2f).coerceAtLeast(0f), pillH))
		canvas.drawTextLine(line, left + padH, baselineY, textPaint)
		canvas.restore()
	}

	private fun ensureFont(sizePx: Float): Font {
		val existing = font
		if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val created = Font(LiveSkiaFonts.uiTypeface, sizePx).apply {
			edging = FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		lineHeightPx = (metrics.descent - metrics.ascent).coerceAtLeast(sizePx)
		font = created
		fontSizePx = sizePx
		cachedLine?.close()
		cachedLine = null
		cachedRawText = null
		return created
	}

	private fun ensureTextLine(f: Font, rawText: String, maxTextW: Float): TextLine {
		val existing = cachedLine
		if (existing != null && rawText == cachedRawText && abs(maxTextW - cachedMaxTextW) < 0.5f) {
			return existing
		}
		existing?.close()
		val full = TextLine.make(rawText, f)
		val chosen = if (full.width <= maxTextW + 0.5f || rawText.length <= 1) {
			full
		} else {
			full.close()
			ellipsize(f, rawText, maxTextW)
		}
		cachedLine = chosen
		cachedRawText = rawText
		cachedMaxTextW = maxTextW
		cachedLineWidth = chosen.width
		return chosen
	}

	private fun ellipsize(f: Font, rawText: String, maxTextW: Float): TextLine {
		var lo = 0
		var hi = rawText.length
		var best: TextLine? = null
		while (lo < hi) {
			val mid = (lo + hi + 1) ushr 1
			val candidate = TextLine.make(rawText.substring(0, mid) + "…", f)
			if (candidate.width <= maxTextW) {
				best?.close()
				best = candidate
				lo = mid
			} else {
				candidate.close()
				hi = mid - 1
			}
		}
		return best ?: TextLine.make("…", f)
	}

	override fun close() {
		cachedLine?.close()
		cachedLine = null
		shadowMask?.close()
		shadowMask = null
		font?.close()
		font = null
		bgPaint.close()
		shadowPaint.close()
		textPaint.close()
	}
}

internal fun atlasCursor(
	panning: Boolean,
	space: Boolean,
	moving: Boolean,
	boxing: Boolean,
	grip: Pair<BoundingHandle, Float>?,
	overTile: Boolean,
): java.awt.Cursor {
	fun cursor(type: Int) = java.awt.Cursor.getPredefinedCursor(type)
	return when {
		panning || moving -> cursor(java.awt.Cursor.MOVE_CURSOR)
		space -> cursor(java.awt.Cursor.HAND_CURSOR)
		boxing -> cursor(java.awt.Cursor.CROSSHAIR_CURSOR)
		grip != null -> CanvasCursors.transform(grip.first, grip.second)
		overTile -> cursor(java.awt.Cursor.HAND_CURSOR)
		else -> java.awt.Cursor.getDefaultCursor()
	}
}

internal fun statusText(
	snapshot: TextureSnapshot,
	tiles: List<WorkspaceAtlasTile>,
	draft: TileDragDraft?,
	scaling: DensityDrag?,
	turning: TurnDrag?,
	hovered: String?,
	page: Int,
	scale: Float,
	busy: Boolean = false,
	operationLabel: String? = null,
): Pair<String, Boolean> {
	if (busy) return (operationLabel?.takeIf { it.isNotBlank() } ?: tr("texture.atlas.arranging")) to false
	val zoom = "${Math.round(scale * 100f)}%"
	if (scaling != null) {
		val tile = tiles.firstOrNull { it.layerId == scaling.primary }
		val density = (tile?.density ?: 1f) * scaling.factor
		val perUnit = tile?.let { snapshot.texelsPerCanvasUnit(it) * scaling.factor }
		return tr("texture.atlas.scaling", multiplier(density), perUnit?.let(TextureDensity::format) ?: "-", scaling.layerIds.size) to scaling.collides
	}
	if (turning != null) return tr("texture.atlas.turning", "%.1f".format(turning.rotation)) to turning.collides
	if (draft != null && draft.targetPage != null) {
		return tr("texture.pageStrip.dropHint", draft.placements.size, draft.targetPage + 1) to false
	}
	val id = draft?.layerId ?: hovered
	val tile = id?.let { key -> tiles.firstOrNull { it.layerId == key } }
	if (id != null && tile != null) {
		val name = snapshot.layer(id)?.name ?: id
		val at = if (draft != null) "(${draft.x}, ${draft.y})" else "(${tile.x}, ${tile.y})"
		val countSuffix = if (draft != null && draft.placements.size > 1) " (+${draft.placements.size - 1})" else ""
		val info = tr("texture.atlas.tileInfo", name + countSuffix, tile.width, tile.height, at, TextureDensity.format(snapshot.texelsPerCanvasUnit(tile)))
		return (if (tile.rotation != 0f) info + "  ·  " + "%.1f°".format(tile.rotation) else info) to (draft?.collides == true)
	}
	val info = snapshot.atlas.pages[page]
	return (tr("texture.atlas.fit", "%.0f".format(snapshot.atlas.fit * 100f)) + "  ·  " +
		tr("texture.atlas.occupancy", snapshot.tiles(page).size, "%.0f".format(info.occupancy * 100f), info.width, info.height) +
		"  ·  " + zoom) to (snapshot.atlas.fit < 1f)
}
