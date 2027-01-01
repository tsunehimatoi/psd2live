/** Shared Skia vector icon, guide line, thumbnail fitting, and paragraph shaping primitives for hierarchy rows. */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.theme.ToolColors
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin as SkiaPaintStrokeJoin
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.paragraph.FontCollection
import org.jetbrains.skia.paragraph.Paragraph
import org.jetbrains.skia.paragraph.ParagraphBuilder
import org.jetbrains.skia.paragraph.ParagraphStyle
import org.jetbrains.skia.paragraph.TextStyle
import kotlin.math.min

/** Owns reusable Skia paints and font collection for drawing hierarchy tree row icons, guides, and labels. */
internal class HierarchySkiaPrimitives : AutoCloseable {
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
		strokeCap = SkiaPaintStrokeCap.ROUND
		strokeJoin = SkiaPaintStrokeJoin.ROUND
	}
	private val imagePaint = SkiaPaint().apply { isAntiAlias = true }
	private val fontCollection: FontCollection = FontCollection().apply {
		setDefaultFontManager(FontMgr.default)
	}

	fun paintGuideLines(
		canvas: SkiaCanvas,
		height: Float,
		density: Float,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
		isOnSelectedPath: Boolean,
		isSelected: Boolean,
		isExpandedWithChildren: Boolean,
		isAncestorOfSelected: Boolean,
		colors: ToolColors,
	) {
		val midY = height * 0.5f
		val baseStroke = 1f * density
		val activeStroke = 2f * density
		val guideArgb = colors.textPrimary.copy(alpha = 0.42f).toSkiaArgb()
		val activeGuideArgb = if (isSelected) colors.selectionText.copy(alpha = 0.9f).toSkiaArgb() else guideArgb
		val pathArgb = colors.accent.toSkiaArgb()
		val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP) * density

		for (a in 0 until depth - 1) {
			if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
				val ancX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
				val active = ancestorPathActive.getOrElse(a) { false }
				strokePaint.color = if (active) pathArgb else guideArgb
				strokePaint.strokeWidth = if (active) activeStroke else baseStroke
				canvas.drawLine(ancX, 0f, ancX, height, strokePaint)
			}
		}
		if (depth > 0) {
			val parentX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
			val upperActive = isOnSelectedPath || hasSelectedSiblingBelow
			val lowerActive = !isLastChild && hasSelectedSiblingBelow
			strokePaint.color = if (upperActive) pathArgb else guideArgb
			strokePaint.strokeWidth = if (upperActive) activeStroke else baseStroke
			canvas.drawLine(parentX, 0f, parentX, midY, strokePaint)
			if (!isLastChild) {
				strokePaint.color = if (lowerActive) pathArgb else guideArgb
				strokePaint.strokeWidth = if (lowerActive) activeStroke else baseStroke
				canvas.drawLine(parentX, midY, parentX, height, strokePaint)
			}
			val branchEndX = startX + 1f * density
			strokePaint.color = if (isOnSelectedPath) pathArgb else activeGuideArgb
			strokePaint.strokeWidth = if (isOnSelectedPath) activeStroke else baseStroke
			canvas.drawLine(parentX, midY, branchEndX, midY, strokePaint)
		}
		if (isExpandedWithChildren) {
			val myX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
			strokePaint.color = if (isAncestorOfSelected) pathArgb else guideArgb
			strokePaint.strokeWidth = if (isAncestorOfSelected) activeStroke else baseStroke
			canvas.drawLine(myX, midY + (TREE_ICON_SIZE_DP * 0.5f) * density, myX, height, strokePaint)
		}
	}

	fun drawFittedThumbnail(
		canvas: SkiaCanvas,
		image: SkiaImage,
		srcLeft: Float,
		srcTop: Float,
		srcWidth: Float,
		srcHeight: Float,
		inner: SkiaRect,
		alpha: Float,
	) {
		val aspect = (srcWidth / srcHeight.coerceAtLeast(1e-4f)).coerceAtLeast(1e-4f)
		val dstW: Float
		val dstH: Float
		if (aspect >= 1f) {
			dstW = inner.width
			dstH = inner.width / aspect
		} else {
			dstH = inner.height
			dstW = inner.height * aspect
		}
		val dst = SkiaRect.makeXYWH(
			inner.left + (inner.width - dstW) * 0.5f,
			inner.top + (inner.height - dstH) * 0.5f,
			dstW,
			dstH,
		)
		val src = SkiaRect.makeXYWH(srcLeft, srcTop, srcWidth, srcHeight)
		imagePaint.alpha = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
		canvas.drawImageRect(image, src, dst, SamplingMode.LINEAR, imagePaint, true)
	}

	fun drawTrianglePlaceholder(
		canvas: SkiaCanvas,
		left: Float,
		top: Float,
		sizePx: Float,
		density: Float,
		fallbackArgb: Int,
		alpha: Float,
	) {
		val a = (((fallbackArgb ushr 24) and 0xFF) * alpha + 0.5f).toInt().coerceIn(0, 255)
		val tinted = (a shl 24) or (fallbackArgb and 0x00FFFFFF)
		val cx = left + sizePx * 0.5f
		val cy = top + sizePx * 0.5f
		val rad = sizePx * 0.30f
		val pb = SkiaPathBuilder()
		pb.moveTo(cx, cy - rad)
		pb.lineTo(cx + rad, cy + rad * 0.75f)
		pb.lineTo(cx - rad, cy + rad * 0.75f)
		pb.closePath()
		val p = pb.detach()
		try {
			strokePaint.color = tinted
			strokePaint.strokeWidth = 1.1f * density
			canvas.drawPath(p, strokePaint)
		} finally {
			p.close()
			pb.close()
		}
	}

	fun drawTypeIcon(
		canvas: SkiaCanvas,
		cx: Float,
		cy: Float,
		sizePx: Float,
		kind: HierarchyIconKind,
		argb: Int,
		density: Float,
	) {
		val r = sizePx * 0.38f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.15f * density
		when (kind) {
			HierarchyIconKind.WARP -> {
				val rect = SkiaRect.makeXYWH(cx - r, cy - r, r * 2f, r * 2f)
				canvas.drawRect(rect, strokePaint)
				strokePaint.strokeWidth = 0.85f * density
				canvas.drawLine(cx, cy - r, cx, cy + r, strokePaint)
				canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
			}
			HierarchyIconKind.ROTATION -> {
				canvas.drawCircle(cx, cy, r * 0.92f, strokePaint)
				fillPaint.color = argb
				canvas.drawCircle(cx, cy, r * 0.28f, fillPaint)
			}
			HierarchyIconKind.BONE -> {
				canvas.drawLine(cx - r * 0.75f, cy + r * 0.75f, cx + r * 0.75f, cy - r * 0.75f, strokePaint)
				fillPaint.color = argb
				canvas.drawCircle(cx - r * 0.75f, cy + r * 0.75f, r * 0.30f, fillPaint)
				canvas.drawCircle(cx + r * 0.75f, cy - r * 0.75f, r * 0.30f, fillPaint)
			}
			HierarchyIconKind.SURFACE_SLICE -> {
				canvas.drawLine(cx - r, cy - r * 0.45f, cx + r, cy - r * 0.45f, strokePaint)
				canvas.drawLine(cx - r, cy + r * 0.45f, cx + r, cy + r * 0.45f, strokePaint)
			}
		}
	}

	fun drawChevronIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, expanded: Boolean, argb: Int, density: Float) {
		val r = sizePx * 0.38f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.25f * density
		val pb = SkiaPathBuilder()
		if (expanded) {
			pb.moveTo(cx - r, cy - r * 0.45f)
			pb.lineTo(cx, cy + r * 0.55f)
			pb.lineTo(cx + r, cy - r * 0.45f)
		} else {
			pb.moveTo(cx - r * 0.45f, cy - r)
			pb.lineTo(cx + r * 0.55f, cy)
			pb.lineTo(cx - r * 0.45f, cy + r)
		}
		val p = pb.detach()
		try {
			canvas.drawPath(p, strokePaint)
		} finally {
			p.close()
			pb.close()
		}
	}

	fun drawEyeIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, visible: Boolean, argb: Int, density: Float) {
		val rx = sizePx * 0.40f
		val ry = sizePx * 0.26f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		val pb = SkiaPathBuilder()
		pb.moveTo(cx - rx, cy)
		pb.quadTo(cx, cy - ry * 1.6f, cx + rx, cy)
		pb.quadTo(cx, cy + ry * 1.6f, cx - rx, cy)
		pb.closePath()
		val p = pb.detach()
		try {
			canvas.drawPath(p, strokePaint)
		} finally {
			p.close()
			pb.close()
		}
		if (visible) {
			fillPaint.color = argb
			canvas.drawCircle(cx, cy, ry * 0.62f, fillPaint)
		} else {
			canvas.drawLine(cx - rx * 0.85f, cy + ry * 1.15f, cx + rx * 0.85f, cy - ry * 1.15f, strokePaint)
		}
	}

	fun drawReferenceIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.40f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		canvas.drawRRect(SkiaRRect.makeXYWH(cx - r, cy - r * 0.8f, r * 2f, r * 1.6f, 1.2f * density), strokePaint)
		canvas.drawLine(cx - r * 0.65f, cy + r * 0.55f, cx - r * 0.1f, cy - r * 0.05f, strokePaint)
		canvas.drawLine(cx - r * 0.1f, cy - r * 0.05f, cx + r * 0.65f, cy + r * 0.55f, strokePaint)
	}

	fun drawPinIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.36f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.15f * density
		canvas.drawCircle(cx + r * 0.25f, cy - r * 0.25f, r * 0.45f, strokePaint)
		canvas.drawLine(cx - r * 0.1f, cy + r * 0.1f, cx - r * 0.75f, cy + r * 0.75f, strokePaint)
	}

	fun drawLockIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.36f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		canvas.drawRect(SkiaRect.makeXYWH(cx - r * 0.8f, cy - r * 0.1f, r * 1.6f, r * 1.1f), strokePaint)
		canvas.drawArc(cx - r * 0.5f, cy - r * 1.0f, cx + r * 0.5f, cy, 180f, 180f, false, strokePaint)
	}

	/** Measures the intrinsic width of a single-line paragraph with guaranteed resource cleanup. */
	fun measureTextWidth(
		text: String,
		query: String = "",
		fontSizePx: Float,
		bold: Boolean = false,
		maxWidth: Float,
	): Float {
		val para = buildParagraph(text, query, 0, 0, fontSizePx, bold, maxWidth)
		return try {
			para.maxIntrinsicWidth
		} finally {
			para.close()
		}
	}

	/** Paints single-line text left-aligned at [x], vertically centered at [midY], returning drawn width. */
	fun paintText(
		canvas: SkiaCanvas,
		text: String,
		x: Float,
		midY: Float,
		fontSizePx: Float,
		baseArgb: Int,
		maxWidth: Float,
		query: String = "",
		highlightArgb: Int = baseArgb,
		bold: Boolean = false,
	): Float {
		val para = buildParagraph(text, query, baseArgb, highlightArgb, fontSizePx, bold, maxWidth)
		return try {
			para.paint(canvas, x, midY - para.height * 0.5f)
			min(maxWidth.coerceAtLeast(1f), para.maxIntrinsicWidth)
		} finally {
			para.close()
		}
	}

	/** Paints single-line text right-aligned ending at [rightEdge], returning its intrinsic width. */
	fun paintRightAlignedText(
		canvas: SkiaCanvas,
		text: String,
		rightEdge: Float,
		midY: Float,
		fontSizePx: Float,
		baseArgb: Int,
		maxWidth: Float,
		bold: Boolean = false,
		clampToMaxWidth: Boolean = false,
	): Float {
		val para = buildParagraph(text, "", baseArgb, baseArgb, fontSizePx, bold, maxWidth)
		return try {
			val w = if (clampToMaxWidth) min(maxWidth, para.maxIntrinsicWidth) else para.maxIntrinsicWidth
			para.paint(canvas, rightEdge - w, midY - para.height * 0.5f)
			w
		} finally {
			para.close()
		}
	}

	fun buildParagraph(
		text: String,
		query: String,
		baseArgb: Int,
		highlightArgb: Int,
		fontSizePx: Float,
		bold: Boolean,
		maxWidth: Float,
	): Paragraph {
		val pStyle = ParagraphStyle().apply {
			maxLinesCount = 1
			ellipsis = "…"
		}
		val baseStyle = TextStyle().apply {
			color = baseArgb
			fontSize = fontSizePx
			fontStyle = if (bold) FontStyle.BOLD else FontStyle.NORMAL
		}
		val builder = ParagraphBuilder(pStyle, fontCollection)
		try {
			if (query.isEmpty()) {
				builder.pushStyle(baseStyle)
				builder.addText(text)
				builder.popStyle()
			} else {
				val lowerText = text.lowercase()
				val lowerQuery = query.lowercase()
				val hiStyle = TextStyle().apply {
					color = highlightArgb
					fontSize = fontSizePx
					fontStyle = FontStyle.BOLD
				}
				try {
					var cursor = 0
					while (cursor < text.length) {
						val hit = lowerText.indexOf(lowerQuery, cursor)
						if (hit < 0) {
							builder.pushStyle(baseStyle)
							builder.addText(text.substring(cursor))
							builder.popStyle()
							break
						}
						if (hit > cursor) {
							builder.pushStyle(baseStyle)
							builder.addText(text.substring(cursor, hit))
							builder.popStyle()
						}
						builder.pushStyle(hiStyle)
						builder.addText(text.substring(hit, hit + query.length))
						builder.popStyle()
						cursor = hit + query.length
					}
				} finally {
					hiStyle.close()
				}
			}
			return builder.build().apply { layout(maxWidth.coerceAtLeast(1f)) }
		} finally {
			builder.close()
			baseStyle.close()
			pStyle.close()
		}
	}

	override fun close() {
		fillPaint.close()
		strokePaint.close()
		imagePaint.close()
		fontCollection.close()
	}
}
