package io.github.psd2live.ui.imgui.kit

import imgui.ImDrawList
import imgui.ImGui
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C
import org.lwjgl.opengl.GL12C
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.geom.Arc2D
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Every icon baked into [IconAtlas], drawn on the shared 18x18 unit grid matching `IconPen.kt`.
 */
enum class IconId {
	WARP_LATTICE,
	ROTATION_DEFORMER,
	DEFORM_PATH,
	MESH_PATCH,
	GLUE,
	SUBDIVIDE,
	FOLDER,
	DOCUMENT,
	PSD_FILE,
	CMO3_FILE,
	LAYERED_SHEETS,
	COPY_SHEETS,
	PASTE_BOARD,
	TRASH_CAN,
	UNDO,
	REDO,
	CHECK,
	CLOSE,
	CHEVRON_RIGHT,
	CHEVRON_DOWN,
	EYE,
	EYE_OFF,
	LOCK,
	UNLOCK,
	RESET,
	SEARCH,
	SETTINGS,
	LANGUAGE,
	SUN,
	MOON,
	EXPAND_ALL,
	COLLAPSE_ALL,
	ADD,
	MINIMIZE,
	MAXIMIZE,
	RESTORE,
	SIDEBAR_LEFT,
	SIDEBAR_RIGHT,
	SIDEBAR_BOTTOM,
	SIDEBAR_TOP,
}

/** Normalized UV rectangle inside [IconAtlas]. */
data class IconUv(
	val u0: Float,
	val v0: Float,
	val u1: Float,
	val v1: Float,
)

/** CPU-rasterized RGBA8 icon atlas ready for OpenGL upload or headless verification. */
class RasterizedIconAtlas(
	val iconSizePx: Int,
	val atlasWidthPx: Int,
	val atlasHeightPx: Int,
	val rgbaBytes: ByteArray,
	val uvs: Map<IconId, IconUv>,
)

/**
 * 18-grid vector icon atlas rasterized on CPU with **4x supersampling anti-aliasing (4x SSAA)**
 * into a single RGBA OpenGL texture. Drawing icons at runtime uses a single `ImDrawList.addImage`
 * call with theme tinting and zero per-frame path tessellation.
 */
class IconAtlas : AutoCloseable {

	var textureId: Int = 0
		private set
	var bakedIconSizePx: Int = 0
		private set
	var atlasWidthPx: Int = 0
		private set
	var atlasHeightPx: Int = 0
		private set
	private var uvs: Map<IconId, IconUv> = emptyMap()

	/** Ensures the GPU texture atlas is built for [metrics] (`14dp` logical icon size). */
	fun ensureBuilt(metrics: UiMetrics, iconDp: Float = RowGeometry.LEADING_ICON_DP): Boolean {
		val targetPx = metrics.pxAtLeast1(iconDp).coerceAtLeast(12)
		if (textureId != 0 && bakedIconSizePx == targetPx) return false
		val raster = rasterize(targetPx)
		uploadTexture(raster)
		return true
	}

	/** Draws [icon] into [drawList] at `[x, y, x + sizePx, y + sizePx]` with [tint]. */
	fun draw(
		drawList: ImDrawList,
		icon: IconId,
		x: Float,
		y: Float,
		sizePx: Float,
		tint: ImColor32,
	) {
		val tex = textureId
		val uv = uvs[icon] ?: return
		if (tex == 0) return
		drawList.addImage(tex.toLong(), x, y, x + sizePx, y + sizePx, uv.u0, uv.v0, uv.u1, uv.v1, tint.abgr)
	}

	/** Submits an ImGui `image` widget for [icon] at `sizePx x sizePx`. */
	fun imGuiImage(icon: IconId, sizePx: Float, tint: ImColor32) {
		val tex = textureId
		val uv = uvs[icon] ?: return
		if (tex == 0) return
		ImGui.imageWithBg(
			tex.toLong(),
			sizePx,
			sizePx,
			uv.u0,
			uv.v0,
			uv.u1,
			uv.v1,
			0f,
			0f,
			0f,
			0f,
			tint.rF,
			tint.gF,
			tint.bF,
			tint.aF,
		)
	}

	fun uvFor(icon: IconId): IconUv? = uvs[icon]

	private fun uploadTexture(raster: RasterizedIconAtlas) {
		close()
		val tex = GL11C.glGenTextures()
		val buf = BufferUtils.createByteBuffer(raster.rgbaBytes.size)
		buf.put(raster.rgbaBytes).flip()

		GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex)
		GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR)
		GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR)
		GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE)
		GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE)
		GL11C.glTexImage2D(
			GL11C.GL_TEXTURE_2D,
			0,
			GL11C.GL_RGBA8,
			raster.atlasWidthPx,
			raster.atlasHeightPx,
			0,
			GL11C.GL_RGBA,
			GL11C.GL_UNSIGNED_BYTE,
			buf,
		)
		GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0)

		textureId = tex
		bakedIconSizePx = raster.iconSizePx
		atlasWidthPx = raster.atlasWidthPx
		atlasHeightPx = raster.atlasHeightPx
		uvs = raster.uvs
	}

	override fun close() {
		if (textureId != 0) {
			GL11C.glDeleteTextures(textureId)
			textureId = 0
		}
		uvs = emptyMap()
	}

	companion object {
		private const val GRID = 18f
		private const val LINE_W = 1.4f
		private const val FINE_W = 1.0f
		private const val SSAA = 4
		private const val CELL_PAD = 1

		/**
		 * Rasterizes every [IconId] at [iconSizePx] using 4x supersampling anti-aliasing.
		 * Pure CPU operation (safe to invoke in headless unit tests).
		 */
		fun rasterize(iconSizePx: Int): RasterizedIconAtlas {
			val sz = iconSizePx.coerceAtLeast(8)
			val icons = IconId.entries
			val cols = ceil(sqrt(icons.size.toDouble())).toInt().coerceAtLeast(1)
			val rows = ceil(icons.size.toDouble() / cols).toInt().coerceAtLeast(1)
			val cellStride = sz + CELL_PAD * 2
			val atlasW = cols * cellStride
			val atlasH = rows * cellStride
			val rgba = ByteArray(atlasW * atlasH * 4)
			val uvMap = LinkedHashMap<IconId, IconUv>(icons.size)

			val ssSize = sz * SSAA
			val ssImage = BufferedImage(ssSize, ssSize, BufferedImage.TYPE_INT_ARGB)
			val ssPixels = IntArray(ssSize * ssSize)

			for ((idx, icon) in icons.withIndex()) {
				val col = idx % cols
				val row = idx / cols
				val cellX = col * cellStride + CELL_PAD
				val cellY = row * cellStride + CELL_PAD

				val g = ssImage.createGraphics()
				try {
					g.composite = AlphaComposite.Clear
					g.fillRect(0, 0, ssSize, ssSize)
					g.composite = AlphaComposite.SrcOver
					g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
					g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
					GridPen2D(g, ssSize.toFloat()).drawIcon(icon)
				} finally {
					g.dispose()
				}

				ssImage.getRGB(0, 0, ssSize, ssSize, ssPixels, 0, ssSize)
				downsample4x(ssPixels, ssSize, rgba, atlasW, cellX, cellY, sz)

				uvMap[icon] = IconUv(
					u0 = cellX.toFloat() / atlasW.toFloat(),
					v0 = cellY.toFloat() / atlasH.toFloat(),
					u1 = (cellX + sz).toFloat() / atlasW.toFloat(),
					v1 = (cellY + sz).toFloat() / atlasH.toFloat(),
				)
			}

			return RasterizedIconAtlas(sz, atlasW, atlasH, rgba, uvMap)
		}

		private fun downsample4x(
			src: IntArray,
			srcStride: Int,
			dstRgba: ByteArray,
			dstWidth: Int,
			dstX0: Int,
			dstY0: Int,
			dstSize: Int,
		) {
			for (dy in 0 until dstSize) {
				val sy0 = dy * SSAA
				for (dx in 0 until dstSize) {
					val sx0 = dx * SSAA
					var sumA = 0
					var sumPremulR = 0
					var sumPremulG = 0
					var sumPremulB = 0
					for (oy in 0 until SSAA) {
						val rowOffset = (sy0 + oy) * srcStride + sx0
						for (ox in 0 until SSAA) {
							val argb = src[rowOffset + ox]
							val a = (argb ushr 24) and 0xFF
							if (a > 0) {
								sumA += a
								sumPremulR += ((argb ushr 16) and 0xFF) * a
								sumPremulG += ((argb ushr 8) and 0xFF) * a
								sumPremulB += (argb and 0xFF) * a
							}
						}
					}
					val avgA = (sumA + 8) / 16
					val outIdx = ((dstY0 + dy) * dstWidth + (dstX0 + dx)) * 4
					if (avgA == 0 || sumA == 0) {
						dstRgba[outIdx] = 0
						dstRgba[outIdx + 1] = 0
						dstRgba[outIdx + 2] = 0
						dstRgba[outIdx + 3] = 0
					} else {
						val r = (sumPremulR / sumA).coerceIn(0, 255)
						val g = (sumPremulG / sumA).coerceIn(0, 255)
						val b = (sumPremulB / sumA).coerceIn(0, 255)
						dstRgba[outIdx] = r.toByte()
						dstRgba[outIdx + 1] = g.toByte()
						dstRgba[outIdx + 2] = b.toByte()
						dstRgba[outIdx + 3] = avgA.coerceIn(0, 255).toByte()
					}
				}
			}
		}
	}

	/** 18-unit grid Java2D pen reproducing `IconPen.kt` geometry and line weights in pure white/alpha. */
	private class GridPen2D(
		private val g: Graphics2D,
		private val boxPx: Float,
	) {
		private val s = boxPx / GRID
		private val white = Color(255, 255, 255, 255)
		private val soft = Color(255, 255, 255, 31) // ~12% alpha fill matching IconPen.soft

		private fun stroke(width: Float = LINE_W): BasicStroke =
			BasicStroke(maxOf(width * s, (width / LINE_W) * (boxPx / GRID)), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

		private fun alphaColor(alpha: Float): Color =
			Color(255, 255, 255, (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt())

		private fun path(block: Path2D.Float.() -> Unit): Path2D.Float = Path2D.Float().apply(block)
		private fun Path2D.Float.m(x: Float, y: Float) = moveTo((x * s).toDouble(), (y * s).toDouble())
		private fun Path2D.Float.l(x: Float, y: Float) = lineTo((x * s).toDouble(), (y * s).toDouble())
		private fun Path2D.Float.q(x1: Float, y1: Float, x: Float, y: Float) =
			quadTo((x1 * s).toDouble(), (y1 * s).toDouble(), (x * s).toDouble(), (y * s).toDouble())
		private fun Path2D.Float.c(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) =
			curveTo((x1 * s).toDouble(), (y1 * s).toDouble(), (x2 * s).toDouble(), (y2 * s).toDouble(), (x * s).toDouble(), (y * s).toDouble())
		private fun Path2D.Float.z() = closePath()

		private fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float = LINE_W, c: Color = white) {
			g.color = c
			g.stroke = stroke(width)
			g.draw(Line2D.Float(x1 * s, y1 * s, x2 * s, y2 * s))
		}

		private fun outline(shape: Shape, width: Float = LINE_W, c: Color = white) {
			g.color = c
			g.stroke = stroke(width)
			g.draw(shape)
		}

		private fun fill(shape: Shape, c: Color = white) {
			g.color = c
			g.fill(shape)
		}

		private fun shape(shape: Shape, width: Float = LINE_W, body: Color = soft, c: Color = white) {
			fill(shape, body)
			outline(shape, width, c)
		}

		private fun dot(x: Float, y: Float, r: Float, c: Color = white) {
			fill(Ellipse2D.Float((x - r) * s, (y - r) * s, r * 2f * s, r * 2f * s), c)
		}

		private fun ring(x: Float, y: Float, r: Float, width: Float = LINE_W, c: Color = white) {
			outline(Ellipse2D.Float((x - r) * s, (y - r) * s, r * 2f * s, r * 2f * s), width, c)
		}

		private fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float = 1f) =
			RoundRectangle2D.Float(x * s, y * s, w * s, h * s, r * 2f * s, r * 2f * s)

		private fun panel(x: Float, y: Float, w: Float, h: Float, r: Float = 1.2f, width: Float = LINE_W) {
			val rr = roundRect(x, y, w, h, r)
			fill(rr, soft)
			outline(rr, width, white)
		}

		private fun chevron(x: Float, y: Float, dx: Float, dy: Float, length: Float = 3f, width: Float = LINE_W) {
			val n = hypot(dx, dy).coerceAtLeast(1e-5f)
			val ux = dx / n
			val uy = dy / n
			val c = cos(0.7f)
			val sn = sin(0.7f)
			outline(path {
				m(x - length * (ux * c - uy * sn), y - length * (uy * c + ux * sn))
				l(x, y)
				l(x - length * (ux * c + uy * sn), y - length * (uy * c - ux * sn))
			}, width)
		}

		private fun arcArrow(cx: Float, cy: Float, r: Float, startDeg: Float, endDeg: Float, head: Float = 2.8f) {
			// Java2D Arc2D angles go counter-clockwise from +X, opposite to screen-Y-down clockwise degrees
			val extent = -(endDeg - startDeg)
			outline(Arc2D.Float((cx - r) * s, (cy - r) * s, 2f * r * s, 2f * r * s, -startDeg, extent, Arc2D.OPEN))
			val a = Math.toRadians(endDeg.toDouble())
			val sign = if (endDeg >= startDeg) 1f else -1f
			chevron(cx + r * cos(a).toFloat(), cy + r * sin(a).toFloat(), -sin(a).toFloat() * sign, cos(a).toFloat() * sign, head)
		}

		fun drawIcon(id: IconId) {
			when (id) {
				IconId.WARP_LATTICE -> {
					fun at(u: Float, v: Float): Pair<Float, Float> {
						val bulge = 0.16f
						val x = 9f + (u - 0.5f) * 12f * (1f + bulge * sin(PI.toFloat() * v))
						val y = 9f + (v - 0.5f) * 12f * (1f + bulge * sin(PI.toFloat() * u))
						return x to y
					}
					val steps = 12
					for (i in 0..3) {
						val t = i / 3f
						val w = if (i == 0 || i == 3) LINE_W else FINE_W
						listOf<(Float) -> Pair<Float, Float>>({ at(t, it) }, { at(it, t) }).forEach { curve ->
							outline(path {
								val (x0, y0) = curve(0f)
								m(x0, y0)
								for (k in 1..steps) {
									val (xk, yk) = curve(k / steps.toFloat())
									l(xk, yk)
								}
							}, w)
						}
					}
					listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f).forEach { (u, v) ->
						val (x, y) = at(u, v)
						dot(x, y, 1.7f)
					}
				}
				IconId.ROTATION_DEFORMER -> {
					val cx = 9f
					val cy = 12.4f
					arcArrow(cx, cy, 7f, -158f, -22f)
					line(cx, cy - 2.4f, cx, 2.6f)
					dot(cx, 2.6f, 1.4f)
					dot(cx, cy, 2.4f, soft)
					ring(cx, cy, 2.4f)
				}
				IconId.DEFORM_PATH -> {
					outline(path { m(3f, 14.6f); c(3f, 7f, 15f, 11f, 15f, 3.4f) })
					line(5.2f, 10.2f, 12.8f, 7.8f, FINE_W)
					ring(5.2f, 10.2f, 1.1f, FINE_W)
					ring(12.8f, 7.8f, 1.1f, FINE_W)
					dot(9f, 9f, 1.8f)
					fill(roundRect(1.6f, 13.2f, 2.8f, 2.8f, 0.5f))
					fill(roundRect(13.6f, 2f, 2.8f, 2.8f, 0.5f))
				}
				IconId.MESH_PATCH -> {
					val a = 2.8f to 14.6f
					val b = 7.6f to 3.2f
					val c = 15.2f to 5.4f
					val d = 12.6f to 15f
					fill(path { m(a.first, a.second); l(b.first, b.second); l(c.first, c.second); l(d.first, d.second); z() }, soft)
					listOf(a to b, b to c, c to d, d to a, b to d).forEach { (p, q) ->
						line(p.first, p.second, q.first, q.second, if (p == b && q == d) FINE_W else LINE_W)
					}
					listOf(a, b, c, d).forEach { (x, y) -> dot(x, y, 1.9f) }
				}
				IconId.GLUE -> {
					val a = Ellipse2D.Float((6.4f - 4.8f) * s, (9f - 4.8f) * s, 9.6f * s, 9.6f * s)
					val b = Ellipse2D.Float((11.6f - 4.8f) * s, (9f - 4.8f) * s, 9.6f * s, 9.6f * s)
					val inter = Area(a).apply { intersect(Area(b)) }
					fill(inter)
					outline(a)
					outline(b)
				}
				IconId.SUBDIVIDE -> {
					outline(path { m(9f, 2.6f); l(16f, 15.2f); l(2f, 15.2f); z() })
					outline(path { m(5.5f, 8.9f); l(12.5f, 8.9f); l(9f, 15.2f); z() }, FINE_W)
					dot(5.5f, 8.9f, 1.5f)
					dot(12.5f, 8.9f, 1.5f)
					dot(9f, 15.2f, 1.5f)
				}
				IconId.FOLDER -> {
					shape(path {
						m(2.4f, 5f); q(2.4f, 3.6f, 3.8f, 3.6f); l(6.6f, 3.6f); l(8.2f, 5.4f)
						l(14.2f, 5.4f); q(15.6f, 5.4f, 15.6f, 6.8f); l(15.6f, 13.2f)
						q(15.6f, 14.6f, 14.2f, 14.6f); l(3.8f, 14.6f); q(2.4f, 14.6f, 2.4f, 13.2f); z()
					})
					line(2.4f, 7.6f, 15.6f, 7.6f, FINE_W)
				}
				IconId.DOCUMENT -> {
					shape(path { m(4f, 2.4f); l(10.6f, 2.4f); l(14.2f, 6f); l(14.2f, 15.6f); l(4f, 15.6f); z() })
					outline(path { m(10.6f, 2.4f); l(10.6f, 6f); l(14.2f, 6f) }, FINE_W)
					line(6.6f, 9.4f, 11.6f, 9.4f, FINE_W)
					line(6.6f, 12.4f, 10.2f, 12.4f, FINE_W)
				}
				IconId.PSD_FILE -> {
					shape(path {
						m(4.0f, 2.2f); l(11.8f, 2.2f); l(15.6f, 6.0f); l(15.6f, 14.2f)
						q(15.6f, 15.8f, 14.0f, 15.8f); l(4.0f, 15.8f); q(2.4f, 15.8f, 2.4f, 14.2f)
						l(2.4f, 3.8f); q(2.4f, 2.2f, 4.0f, 2.2f); z()
					})
					outline(path { m(11.8f, 2.2f); l(11.8f, 6.0f); l(15.6f, 6.0f) }, FINE_W)
					line(5.2f, 6.8f, 5.2f, 13.0f, LINE_W)
					outline(path { m(5.2f, 6.8f); l(7.2f, 6.8f); q(9.0f, 6.8f, 9.0f, 8.4f); q(9.0f, 10.0f, 7.2f, 10.0f); l(5.2f, 10.0f) }, LINE_W)
					outline(path { m(13.0f, 8.9f); c(12.6f, 8.1f, 10.5f, 8.1f, 10.5f, 9.3f); c(10.5f, 10.4f, 13.1f, 10.5f, 13.1f, 11.7f); c(13.1f, 13.0f, 10.7f, 13.0f, 10.3f, 12.1f) }, FINE_W)
				}
				IconId.CMO3_FILE -> {
					shape(path {
						m(2.2f, 5.2f); q(2.2f, 4.1f, 3.3f, 3.7f); l(9.8f, 1.8f); l(14.2f, 1.8f)
						q(15.8f, 1.8f, 15.8f, 3.4f); l(15.8f, 7.1f); l(12.4f, 9.0f); l(15.8f, 10.9f)
						l(15.8f, 14.6f); q(15.8f, 16.2f, 14.2f, 16.2f); l(9.8f, 16.2f); l(3.3f, 14.3f)
						q(2.2f, 13.9f, 2.2f, 12.8f); z()
					})
					fill(path { m(5.8f, 7.3f); l(11.0f, 5.0f); l(11.0f, 7.5f); l(5.8f, 9.8f); z() }, alphaColor(0.85f))
					fill(path { m(6.4f, 10.8f); l(11.0f, 9.2f); l(11.0f, 12.8f); z() }, alphaColor(0.85f))
				}
				IconId.LAYERED_SHEETS -> {
					shape(path { m(9.0f, 2.6f); l(15.6f, 6.2f); l(9.0f, 9.8f); l(2.4f, 6.2f); z() })
					outline(path { m(2.4f, 9.4f); l(9.0f, 13.0f); l(15.6f, 9.4f) })
					outline(path { m(2.4f, 12.4f); l(9.0f, 16.0f); l(15.6f, 12.4f) }, FINE_W)
				}
				IconId.COPY_SHEETS -> {
					val front = roundRect(2.4f, 6.2f, 9.4f, 9.4f, 1.6f)
					val back = roundRect(6.2f, 2.4f, 9.4f, 9.4f, 1.6f)
					val oldClip = g.clip
					g.clip(Area(RoundRectangle2D.Float(0f, 0f, boxPx, boxPx, 0f, 0f)).apply { subtract(Area(front)) })
					outline(back)
					g.clip = oldClip
					panel(2.4f, 6.2f, 9.4f, 9.4f, 1.6f)
				}
				IconId.PASTE_BOARD -> {
					shape(roundRect(3.4f, 3.6f, 11.2f, 12.2f, 1.6f))
					fill(roundRect(6.4f, 2.2f, 5.2f, 2.8f, 1f))
					line(6.4f, 9.2f, 11.6f, 9.2f, FINE_W)
					line(6.4f, 12.2f, 10.2f, 12.2f, FINE_W)
				}
				IconId.TRASH_CAN -> {
					outline(path { m(6.8f, 4.4f); l(6.8f, 3.4f); q(6.8f, 2.4f, 7.8f, 2.4f); l(10.2f, 2.4f); q(11.2f, 2.4f, 11.2f, 3.4f); l(11.2f, 4.4f) }, FINE_W)
					shape(path { m(4.4f, 5f); l(5.2f, 14.6f); q(5.3f, 15.6f, 6.3f, 15.6f); l(11.7f, 15.6f); q(12.7f, 15.6f, 12.8f, 14.6f); l(13.6f, 5f) })
					line(3f, 4.8f, 15f, 4.8f)
					line(7.6f, 7.8f, 7.8f, 12.8f, FINE_W)
					line(10.4f, 7.8f, 10.2f, 12.8f, FINE_W)
				}
				IconId.UNDO -> {
					outline(path { m(3.6f, 6.6f); l(10.6f, 6.6f); c(15.7f, 6.6f, 15.7f, 14.2f, 10.6f, 14.2f); l(6.6f, 14.2f) })
					chevron(3.6f, 6.6f, -1f, 0f, 3.2f)
				}
				IconId.REDO -> {
					outline(path { m(14.4f, 6.6f); l(7.4f, 6.6f); c(2.3f, 6.6f, 2.3f, 14.2f, 7.4f, 14.2f); l(11.4f, 14.2f) })
					chevron(14.4f, 6.6f, 1f, 0f, 3.2f)
				}
				IconId.CHECK -> outline(path { m(3.2f, 9.6f); l(7.2f, 13.6f); l(14.8f, 4.8f) }, 1.8f)
				IconId.CLOSE -> {
					line(3.8f, 3.8f, 14.2f, 14.2f, LINE_W)
					line(14.2f, 3.8f, 3.8f, 14.2f, LINE_W)
				}
				IconId.CHEVRON_RIGHT -> chevron(11.5f, 9f, 1f, 0f, 4.2f)
				IconId.CHEVRON_DOWN -> chevron(9f, 11.5f, 0f, 1f, 4.2f)
				IconId.EYE -> {
					shape(path { m(2f, 9f); q(9f, 3f, 16f, 9f); q(9f, 15f, 2f, 9f); z() })
					dot(9f, 9f, 2.3f)
				}
				IconId.EYE_OFF -> {
					outline(path { m(2f, 9f); q(9f, 3f, 16f, 9f); q(9f, 15f, 2f, 9f); z() }, FINE_W)
					line(3.2f, 14.8f, 14.8f, 3.2f, LINE_W)
				}
				IconId.LOCK -> {
					panel(4.2f, 8.2f, 9.6f, 7.2f, 1.4f)
					outline(path { m(6.2f, 8.2f); l(6.2f, 5.6f); c(6.2f, 2.6f, 11.8f, 2.6f, 11.8f, 5.6f); l(11.8f, 8.2f) })
					dot(9f, 11.8f, 1.2f)
				}
				IconId.UNLOCK -> {
					panel(4.2f, 8.2f, 9.6f, 7.2f, 1.4f)
					outline(path { m(6.2f, 8.2f); l(6.2f, 5.2f); c(6.2f, 2.4f, 11.6f, 2.4f, 11.8f, 4.8f) })
					dot(9f, 11.8f, 1.2f)
				}
				IconId.RESET -> arcArrow(9f, 9f, 5.8f, -135f, 155f, 2.8f)
				IconId.SEARCH -> {
					ring(7.8f, 7.8f, 4.8f)
					line(11.4f, 11.4f, 15.2f, 15.2f, 1.6f)
				}
				IconId.SETTINGS -> {
					ring(9f, 9f, 2.6f)
					ring(9f, 9f, 5.2f, FINE_W)
					for (i in 0 until 8) {
						val a = i * PI / 4.0
						line(9f + cos(a).toFloat() * 5.6f, 9f + sin(a).toFloat() * 5.6f, 9f + cos(a).toFloat() * 7.2f, 9f + sin(a).toFloat() * 7.2f, LINE_W)
					}
				}
				IconId.LANGUAGE -> {
					ring(9f, 9f, 6.4f)
					outline(Ellipse2D.Float(5.8f * s, 2.6f * s, 6.4f * s, 12.8f * s), FINE_W)
					line(2.8f, 9f, 15.2f, 9f, FINE_W)
					line(3.8f, 5.8f, 14.2f, 5.8f, FINE_W)
					line(3.8f, 12.2f, 14.2f, 12.2f, FINE_W)
				}
				IconId.SUN -> {
					dot(9f, 9f, 3.8f, alphaColor(0.75f))
					ring(9f, 9f, 3.8f)
					for (i in 0 until 8) {
						val a = i * PI / 4.0
						line(9f + cos(a).toFloat() * 6.2f, 9f + sin(a).toFloat() * 6.2f, 9f + cos(a).toFloat() * 8.2f, 9f + sin(a).toFloat() * 8.2f)
					}
				}
				IconId.MOON -> {
					val moon = Area(Ellipse2D.Float((8.3f - 6.6f) * s, (9f - 6.6f) * s, 13.2f * s, 13.2f * s))
					val cut = Area(Ellipse2D.Float((11.1f - 5.8f) * s, (7.8f - 5.8f) * s, 11.6f * s, 11.6f * s))
					moon.subtract(cut)
					shape(moon, LINE_W, alphaColor(0.75f))
				}
				IconId.EXPAND_ALL -> {
					chevron(9f, 6.5f, 0f, 1f, 4f)
					chevron(9f, 12.5f, 0f, 1f, 4f)
				}
				IconId.COLLAPSE_ALL -> {
					chevron(9f, 11.5f, 0f, -1f, 4f)
					chevron(9f, 5.5f, 0f, -1f, 4f)
				}
				IconId.ADD -> {
					line(9f, 3.5f, 9f, 14.5f, 1.6f)
					line(3.5f, 9f, 14.5f, 9f, 1.6f)
				}
				IconId.MINIMIZE -> line(3.6f, 9f, 14.4f, 9f, 1.5f)
				IconId.MAXIMIZE -> outline(roundRect(3.4f, 3.4f, 11.2f, 11.2f, 1.2f), 1.4f)
				IconId.RESTORE -> {
					outline(roundRect(5.8f, 2.8f, 9.2f, 9.2f, 1.0f), FINE_W)
					panel(2.8f, 5.8f, 9.2f, 9.2f, 1.0f, 1.4f)
				}
				IconId.SIDEBAR_LEFT -> sidebarGlyph(SidebarGlyphSide.LEFT)
				IconId.SIDEBAR_RIGHT -> sidebarGlyph(SidebarGlyphSide.RIGHT)
				IconId.SIDEBAR_BOTTOM -> sidebarGlyph(SidebarGlyphSide.BOTTOM)
				IconId.SIDEBAR_TOP -> sidebarGlyph(SidebarGlyphSide.TOP)
			}
		}

		private enum class SidebarGlyphSide { LEFT, RIGHT, TOP, BOTTOM }

		private fun sidebarGlyph(side: SidebarGlyphSide) {
			val frame = roundRect(1.6f, 1.6f, 14.8f, 14.8f, 2.0f)
			val oldClip = g.clip
			g.clip(frame)
			val band = 5.2f
			val bar = when (side) {
				SidebarGlyphSide.LEFT -> roundRect(1.6f, 1.6f, band, 14.8f, 0f)
				SidebarGlyphSide.RIGHT -> roundRect(16.4f - band, 1.6f, band, 14.8f, 0f)
				SidebarGlyphSide.TOP -> roundRect(1.6f, 1.6f, 14.8f, band, 0f)
				SidebarGlyphSide.BOTTOM -> roundRect(1.6f, 16.4f - band, 14.8f, band, 0f)
			}
			fill(bar, alphaColor(0.75f))
			g.clip = oldClip
			outline(frame)
		}
	}
}
