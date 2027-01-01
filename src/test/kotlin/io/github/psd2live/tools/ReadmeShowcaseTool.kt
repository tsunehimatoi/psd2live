/**
 * Generates synthetic mesh stress plates, parameter grids, wrap comparisons, rig head/face/body poses,
 * knee-bend close-ups, body-orbit frames, and animated cloth/hair simulation showcase strips under build/tools/readme-plates/.
 */
package io.github.psd2live.tools
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.RigIrMapper

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.core.CanvasDensity
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MeshTrace
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.test.Test

/**
 * Test plates for the project page, in one visual style: synthetic stress shapes meshed under several settings,
 * with the figures (vertices, triangles, outline loops, time) printed on each panel. Writes build/tools/readme-plates/.
 *
 * PSD2LIVE_TOOLS=1 ./gradlew test --tests '*ReadmeShowcaseTool'
 */
class ReadmeShowcaseTool {
	private companion object { const val TIP_X = 349.0; const val TIP_Y = 349.0 }
	private object Look {
		val page = Color(0x14, 0x16, 0x1b)
		val panel = Color(0x1c, 0x1f, 0x25)
		val border = Color(0x2b, 0x2f, 0x37)
		val title = Color(0xe6, 0xeb, 0xf2)
		val meta = Color(0x8b, 0x93, 0xa1)
		val accent = Color(0x6c, 0x9e, 0xff)
		val art = Color(0xc6, 0xcc, 0xd8)
		val wire = Color(0x4f, 0x8b, 0xff, 230)
		val halo = Color(10, 12, 16, 120)
		val vertex = Color(0x9c, 0xc0, 0xff)
		val miss = Color(0xff, 0x5a, 0x4e)
		val row2 = Color(0x3d, 0xd6, 0x8c)
		val row3 = Color(0xf5, 0xb8, 0x41)
		fun font(size: Float, bold: Boolean = false) = Font("Segoe UI", if (bold) Font.BOLD else Font.PLAIN, 1).deriveFont(size)
		fun mono(size: Float) = Font("Consolas", Font.PLAIN, 1).deriveFont(size)
	}

	/** A layer [units] canvas units square drawn from a [texture]-pixel raster where [inside] is true. */
	private class Shape(val name: String, val units: Int, val texture: Int, inside: (Double, Double) -> Boolean) {
		val alpha = BooleanArray(texture * texture)
		init { for (y in 0 until texture) for (x in 0 until texture) alpha[y * texture + x] = inside((x + 0.5) / texture, (y + 0.5) / texture) }
		val raster = LayerRaster(texture, texture, ByteArray(texture * texture * 4).also { rgba ->
			for (i in alpha.indices) if (alpha[i]) { rgba[i * 4] = -56; rgba[i * 4 + 1] = -52; rgba[i * 4 + 2] = -40; rgba[i * 4 + 3] = -1 }
		})
		val layer = WorkspaceSourceLayer(LayerId(name), name, "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, units, units), 1f, false,
			LayerBlend.Normal, ChannelMask.ALL, raster, null, null, false)
	}

	private class Meshed(val mesh: AdaptiveMeshGenerator.Result, val millis: Double)

	private fun mesh(shape: Shape, settings: MeshSettings): Meshed {
		val input = MeshResolution.input(CanvasDensity.canvasLayer(shape.layer), MeshTrace.TEXTURE, 1f)
		MeshResolution.mesh(input, 8, settings, null)
		val start = System.nanoTime()
		val mesh = requireNotNull(MeshResolution.mesh(input, 8, settings, null)) { "no mesh for ${shape.name}" }
		return Meshed(mesh, (System.nanoTime() - start) / 1e6)
	}

	private fun segment(u: Double, v: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
		val sx = bx - ax; val sy = by - ay
		val t = (((u - ax) * sx + (v - ay) * sy) / (sx * sx + sy * sy)).coerceIn(0.0, 1.0)
		return hypot(u - ax - sx * t, v - ay - sy * t)
	}

	/**
	 * A filigree medallion: a pierced outer ring, slotted middle ring, perforated hub, hairline spokes, and four
	 * tapering tendrils curling out to the corners - many holes, thin bridges and long tips in one layer.
	 */
	private fun medallion(u: Double, v: Double): Boolean {
		val dx = u - 0.5; val dy = v - 0.5
		val r = hypot(dx, dy); val a = atan2(dy, dx)
		// Outer ring with 20 round piercings.
		if (r in 0.36..0.44) {
			val k = Math.round((a + PI) / (2 * PI) * 20)
			val ha = k * 2 * PI / 20 - PI
			return hypot(u - (0.5 + 0.40 * cos(ha)), v - (0.5 + 0.40 * sin(ha))) > 0.022
		}
		// Middle ring cut by 28 radial slots.
		if (r in 0.22..0.27) return abs(((a + PI) / (2 * PI) * 28) % 1.0 - 0.5) > 0.16
		// Hub with seven holes.
		if (r < 0.11) {
			if (r < 0.025) return false
			return (0 until 6).none { k -> hypot(u - (0.5 + 0.068 * cos(k * PI / 3)), v - (0.5 + 0.068 * sin(k * PI / 3))) < 0.022 }
		}
		// Twelve hairline spokes, alternating straight and curved.
		for (k in 0 until 12) {
			val base = k * 2 * PI / 12
			val bend = if (k % 2 == 0) 0.0 else 0.9 * (r - 0.11)
			val da = ((a - base - bend + 3 * PI) % (2 * PI)) - PI
			if (r in 0.11..0.36 && abs(da) * r < 0.0045) return true
		}
		// Four tendrils curling from the ring towards the corners, tapering to hairline tips.
		for (q in 0 until 4) {
			val dir = PI / 4 + q * PI / 2
			fun at(t: Double): Pair<Double, Double> {
				val rr = 0.43 + t * 0.19; val ang = dir + 0.35 * sin(t * PI)
				return (0.5 + rr * cos(ang)) to (0.5 + rr * sin(ang))
			}
			if (abs(u - 0.5) < 0.2 && abs(v - 0.5) < 0.2) break
			for (s in 0 until 48) {
				val t0 = s / 48.0; val t1 = (s + 1) / 48.0
				val (ax, ay) = at(t0); val (bx, by) = at(t1)
				if (abs(u - ax) > 0.03 || abs(v - ay) > 0.03) continue
				if (segment(u, v, ax, ay, bx, by) < 0.011 * (1 - t0) + 0.0012) return true
			}
		}
		return false
	}

	/** Thick bands with round holes: room for two and three outline rings everywhere. */
	private fun ornament(u: Double, v: Double): Boolean {
		val dx = u - 0.5; val dy = v - 0.5; val r = hypot(dx, dy)
		if (r in 0.27..0.46) return (0 until 7).none { k -> val a = k * 2 * PI / 7; hypot(u - 0.5 - 0.365 * cos(a), v - 0.5 - 0.365 * sin(a)) < 0.045 }
		if (r < 0.15) return r > 0.05
		// A crescent bridging hub and ring.
		return hypot(u - 0.5, v - 0.30) < 0.10 && hypot(u - 0.5, v - 0.25) > 0.085 && v > 0.28
	}

	// ---- drawing ----

	private fun canvas(width: Int, height: Int): Pair<BufferedImage, Graphics2D> {
		val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
		val g = image.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
		g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
		g.color = Look.page; g.fillRect(0, 0, width, height)
		return image to g
	}

	private fun header(g: Graphics2D, x: Int, y: Int, title: String, subtitle: String) {
		g.color = Look.accent; g.fillRect(x, y + 4, 4, 30)
		g.font = Look.font(22f, bold = true); g.color = Look.title; g.drawString(title, x + 16, y + 24)
		g.font = Look.font(14f); g.color = Look.meta; g.drawString(subtitle, x + 16, y + 44)
	}

	/** One panel: the art of [shape] over window [wx, wy, span] with [mesh] on top, and its label lines. */
	private fun panel(g: Graphics2D, x: Int, y: Int, size: Int, shape: Shape, meshed: Meshed?, wx: Double, wy: Double, span: Double,
		label: String, meta: String, line: Float = 1f, dot: Double = 0.0, rows: Boolean = false) {
		g.color = Look.panel; g.fill(RoundRectangle2D.Double(x.toDouble(), y.toDouble(), size.toDouble(), size + 54.0, 10.0, 10.0))
		g.color = Look.border; g.draw(RoundRectangle2D.Double(x + 0.5, y + 0.5, size - 1.0, size + 53.0, 10.0, 10.0))
		val inner = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
		val scale = size / span
		val perUnit = shape.texture.toDouble() / shape.units
		val art = Look.art.rgb
		for (py in 0 until size) for (px in 0 until size) {
			val tx = ((wx + (px + 0.5) / scale) * perUnit).toInt(); val ty = ((wy + (py + 0.5) / scale) * perUnit).toInt()
			if (tx in 0 until shape.texture && ty in 0 until shape.texture && shape.alpha[ty * shape.texture + tx]) inner.setRGB(px, py, (art and 0xffffff) or (0x55 shl 24))
		}
		val ig = inner.createGraphics()
		ig.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		ig.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
		meshed?.mesh?.let { mesh ->
			val p = mesh.positions
			fun sx(i: Int) = (p[i * 2] - wx) * scale
			fun sy(i: Int) = (p[i * 2 + 1] - wy) * scale
			val edges = HashSet<Long>()
			for (t in mesh.indices.indices step 3) for (k in 0..2) {
				val a = mesh.indices[t + k]; val b = mesh.indices[t + (k + 1) % 3]
				edges += min(a, b).toLong() shl 32 or max(a, b).toLong()
			}
			for ((stroke, color) in listOf(line + 1.4f to Look.halo, line to Look.wire)) {
				ig.stroke = BasicStroke(stroke); ig.color = color
				for (e in edges) { val a = (e shr 32).toInt(); val b = (e and 0xffffffff).toInt(); ig.draw(Line2D.Double(sx(a), sy(a), sx(b), sy(b))) }
			}
			if (rows) for ((loops, color) in listOf(mesh.middleLoops to Look.row2, mesh.innerLoops to Look.row3)) {
				ig.stroke = BasicStroke(line + 0.4f); ig.color = color
				for (loop in loops) for (i in loop.indices) { val a = loop[i]; val b = loop[(i + 1) % loop.size]; ig.draw(Line2D.Double(sx(a), sy(a), sx(b), sy(b))) }
			}
			if (dot > 0) for (i in 0 until p.size / 2) {
				ig.color = Look.halo; ig.fill(Ellipse2D.Double(sx(i) - dot - 1, sy(i) - dot - 1, dot * 2 + 2, dot * 2 + 2))
				ig.color = Look.vertex; ig.fill(Ellipse2D.Double(sx(i) - dot, sy(i) - dot, dot * 2, dot * 2))
			}
		}
		ig.dispose()
		g.drawImage(inner, x, y, null)
		g.font = Look.font(15f, bold = true); g.color = Look.title; g.drawString(label, x + 12, y + size + 22)
		g.font = Look.mono(12.5f); g.color = Look.meta; g.drawString(meta, x + 12, y + size + 42)
	}

	private fun stats(m: Meshed) = "V ${m.mesh.positions.size / 2}  T ${m.mesh.indices.size / 3}  loops ${m.mesh.boundaryLoops.size}  ${"%.0f".format(m.millis)} ms"

	private fun write(image: BufferedImage, name: String) {
		val out = output("readme-plates")
		ImageIO.write(image, "png", File(out, "$name.png"))
		println("wrote $name ${image.width}x${image.height}")
	}

	// ---- plates ----

	private val medallion by lazy { Shape("medallion", 400, 2000, ::medallion) }
	private val ornament by lazy { Shape("ornament", 300, 1200, ::ornament) }
	private val baseSettings = MeshSettings(maxEdgeDistance = 6f, interiorDensity = 18f)

	@Test fun meshStress() {
		requireTools()
		val shape = medallion
		val meshed = mesh(shape, baseSettings)
		val (image, g) = canvas(1600, 1000)
		header(g, 40, 30, "Topology stress test (StreamlineMesher)", "One synthetic layer: 20 piercings, 28 slots, 6-hole hub, 12 hairline spokes, 4 tapering tendrils  ·  EDT + homotopic skeleton")
		panel(g, 40, 110, 820, shape, meshed, 0.0, 0.0, 400.0, "Full layer", stats(meshed), line = 0.9f)
		// Close-ups: the pierced ring with its bridges, the hub, and a tendril tip.
		panel(g, 900, 110, 300, shape, meshed, 248.0, 52.0, 70.0, "Ring piercings", "20 round holes, r 8.8", line = 1.3f, dot = 2.2)
		panel(g, 1240, 110, 300, shape, meshed, 170.0, 170.0, 60.0, "Hub & spokes", "spokes 3.6 units wide", line = 1.3f, dot = 2.2)
		panel(g, 900, 494, 300, shape, meshed, 150.0, 244.0, 64.0, "Curved spokes", "hairline bridges between rings", line = 1.3f, dot = 2.2)
		panel(g, 1240, 494, 300, shape, meshed, 188.0, 60.0, 64.0, "Slot ring", "28 radial slots", line = 1.3f, dot = 2.2)
		g.font = Look.mono(13f); g.color = Look.meta
		g.drawString("layer 400 × 400 units  ·  raster 2000 × 2000 px  ·  backbone 6  ·  fill 18", 900, 900)
		g.drawString("each piercing, slot and gap is traced as its own outline loop (${meshed.mesh.boundaryLoops.size} loops)", 900, 924)
		g.dispose()
		write(image, "mesh-stress")
	}

	@Test fun meshParams() {
		requireTools()
		val shape = ornament
		data class Preset(val name: String, val edgeSpacing: Float, val interiorSpacing: Float)
		val presets = listOf(
			Preset("Coarse", 11f, 52f),
			Preset("Balanced", 7f, 32f),
			Preset("Dense", 4.5f, 20f),
			Preset("Fine", 3.2f, 13f),
		)
		val edges = listOf(MeshEdgeMode.SINGLE, MeshEdgeMode.DOUBLE, MeshEdgeMode.TRIPLE)
		val cell = 330; val gap = 18; val left = 140; val top = 140
		val (image, g) = canvas(left + presets.size * (cell + gap) + 22, top + edges.size * (cell + 54 + gap) + 20)
		header(g, 40, 30, "StreamlineMesher: edge bands × density budget", "Rows: contour edge bands (1 / 2 / 3 rings); columns: backbone & interior density  ·  amber = innermost ring, green = middle ring")
		g.font = Look.font(15f, bold = true); g.color = Look.title
		presets.indices.forEach { c -> g.drawString(presets[c].name, left + c * (cell + gap) + 12, top - 14) }
		val edgeNames = listOf("1 ring", "2 rings", "3 rings")
		for ((r, edge) in edges.withIndex()) {
			g.font = Look.font(15f, bold = true); g.color = Look.title
			g.drawString(edgeNames[r], 40, top + r * (cell + 54 + gap) + cell / 2)
			for ((c, preset) in presets.withIndex()) {
				val meshed = mesh(shape, MeshSettings(maxEdgeDistance = preset.edgeSpacing, interiorDensity = preset.interiorSpacing, edgeMode = edge, edgeWidth = 9f))
				panel(g, left + c * (cell + gap), top + r * (cell + 54 + gap), cell, shape, meshed, 0.0, 0.0, 300.0,
					"${edgeNames[r]} · ${preset.name}", stats(meshed), line = 1.0f, rows = true)
			}
		}
		g.dispose()
		write(image, "mesh-params")
	}

	/** Strands and lashes a few texture pixels apart: the wrap folds gaps narrower than it into one envelope. */
	private val strands by lazy { Shape("strands", 240, 1440) { u, v ->
		(0 until 26).any { k ->
			val x0 = 0.08 + 0.84 * k / 25.0
			val t = (v - 0.08) / (0.55 + 0.3 * ((k * 7) % 5) / 4.0)
			t in 0.0..1.0 && abs(u - x0 - 0.10 * (k / 25.0 - 0.5) * t * t - 0.02 * sin(t * 6 + k)) < 0.0035 + 0.007 * (1 - t)
		} || (v in 0.04..0.09 && u in 0.07..0.93)
	} }

	@Test fun meshWrap() {
		requireTools()
		val wraps = listOf(0f, 3f, 8f, 20f)
		val cell = 360; val gap = 18
		val (image, g) = canvas(40 + wraps.size * (cell + gap) + 22, 140 + cell + 54 + 30)
		header(g, 40, 30, "Wrap: envelope across narrow gaps", "26 strands 2–10 px apart; wrap folds gaps narrower than its width into one outline, trading fidelity for vertex count")
		for ((i, wrap) in wraps.withIndex()) {
			val meshed = mesh(strands, MeshSettings(maxEdgeDistance = 8f, interiorDensity = 20f, wrap = wrap))
			panel(g, 40 + i * (cell + gap), 110, cell, strands, meshed, 0.0, 0.0, 240.0, "wrap ${"%.0f".format(wrap)}", stats(meshed), line = 0.9f)
		}
		g.dispose()
		write(image, "mesh-wrap")
	}

	// ---- generated rig ----

	/** [model] posed at [values] over canvas [rect], as an image [size] pixels on its longer side, transparent. */
	private fun pose(model: io.github.psd2live.core.RigPreviewModel, values: Map<String, Float>, rect: io.github.psd2live.document.Bounds, size: Int): BufferedImage {
		val layers = model.rig.layerIdByDrawableId.values.toSet()
		val view = io.github.psd2live.application.WorkspaceViewRenderer.modelComposite(model, "r", values, layers, emptySet(),
			io.github.psd2live.project.WorkspaceViewFrame.CanvasRect(rect), io.github.psd2live.project.WorkspaceViewBackground.TRANSPARENT,
			io.github.psd2live.project.WorkspaceViewOutputSpec(size))
		return ImageIO.read(view.png.inputStream())
	}

	/** A plain panel with [image] centred in it and two label lines. */
	private fun picture(g: Graphics2D, x: Int, y: Int, w: Int, h: Int, image: BufferedImage, label: String, meta: String) {
		g.color = Look.panel; g.fill(RoundRectangle2D.Double(x.toDouble(), y.toDouble(), w.toDouble(), h + 54.0, 10.0, 10.0))
		g.color = Look.border; g.draw(RoundRectangle2D.Double(x + 0.5, y + 0.5, w - 1.0, h + 53.0, 10.0, 10.0))
		val k = min(w.toDouble() / image.width, h.toDouble() / image.height)
		val iw = (image.width * k).toInt(); val ih = (image.height * k).toInt()
		g.drawImage(image, x + (w - iw) / 2, y + (h - ih) / 2, iw, ih, null)
		g.font = Look.font(15f, bold = true); g.color = Look.title; g.drawString(label, x + 12, y + h + 22)
		g.font = Look.mono(12.5f); g.color = Look.meta; g.drawString(meta, x + 12, y + h + 42)
	}

	private fun headRect(model: io.github.psd2live.core.RigPreviewModel): io.github.psd2live.document.Bounds {
		val face = model.analysis.layers.first { it.source.name == "face" }.source.bounds
		val cx = face.left + face.width / 2f; val cy = face.top + face.height * 0.42f
		val half = face.width * 1.25f
		return io.github.psd2live.document.Bounds(cx - half, cy - half, cx + half, cy + half)
	}

	private fun bodyRect(model: io.github.psd2live.core.RigPreviewModel, margin: Float = 0.04f): io.github.psd2live.document.Bounds {
		val boxes = model.analysis.layers.filter { it.opaquePixels > 0 }.map { it.source.bounds }
		val l = boxes.minOf { it.left }.toFloat(); val t = boxes.minOf { it.top }.toFloat()
		val r = boxes.maxOf { it.left + it.width }.toFloat(); val b = boxes.maxOf { it.top + it.height }.toFloat()
		val m = (b - t) * margin
		return io.github.psd2live.document.Bounds(l - m * 3, t - m, r + m * 3, b + m)
	}

	private fun samples() = listOf("tml", "ds").map { Sample(it, java.nio.file.Path.of("examples/$it/psd-input/$it.psd")) }

	@Test fun rigHead() {
		requireTools()
		val models = samples().map { io.github.psd2live.core.PSD2LivePipeline().buildPreview(it.path) }
		val cell = 230; val gap = 14; val block = 3 * cell + 2 * gap
		val (image, g) = canvas(40 + 2 * block + 60 + 40, 120 + 3 * (cell + 54 + gap) + 20)
		header(g, 40, 30, "Generated head rig: AngleX × AngleY", "Straight from import, no hand edits  ·  face warp, feature planes and hair follow from one generated deformer chain")
		for ((m, model) in models.withIndex()) {
			val rect = headRect(model)
			for ((r, y) in listOf(20f, 0f, -20f).withIndex()) for ((c, x) in listOf(-30f, 0f, 30f).withIndex()) {
				val shot = pose(model, mapOf("ParamAngleX" to x, "ParamAngleY" to y), rect, 460)
				picture(g, 40 + m * (block + 60) + c * (cell + gap), 110 + r * (cell + 54 + gap), cell, cell, shot,
					"", "X ${"%+.0f".format(x)}  Y ${"%+.0f".format(y)}")
			}
		}
		g.dispose()
		write(image, "rig-head")
	}

	@Test fun rigFace() {
		requireTools()
		val models = samples().map { io.github.psd2live.core.PSD2LivePipeline().buildPreview(it.path) }
		val poses = listOf(
			"Neutral" to emptyMap(),
			"Blink" to mapOf("ParamEyeLOpen" to 0f, "ParamEyeROpen" to 0f),
			"Smile" to mapOf("ParamMouthForm" to 1f, "ParamMouthOpenY" to 0.45f, "ParamEyeLOpen" to 0.15f, "ParamEyeROpen" to 0.15f,
				"ParamEyeLSmile" to 1f, "ParamEyeRSmile" to 1f, "ParamCheek" to 0.6f),
			"Surprised" to mapOf("ParamEyeLOpen" to 1.6f, "ParamEyeROpen" to 1.6f, "ParamBrowLY" to 1f, "ParamBrowRY" to 1f, "ParamO" to 1f),
			"Angry" to mapOf("ParamEyeLForm" to 0.7f, "ParamEyeRForm" to 0.7f, "ParamBrowLAngle" to -1f, "ParamBrowRAngle" to -1f,
				"ParamBrowLY" to -0.5f, "ParamBrowRY" to -0.5f, "ParamMouthForm" to -0.6f),
			"Sad" to mapOf("ParamEyeLForm" to -1f, "ParamEyeRForm" to -1f, "ParamBrowLAngle" to 1f, "ParamBrowRAngle" to 1f,
				"ParamMouthForm" to -0.8f, "ParamEyeBallY" to -0.5f),
		)
		val cell = 230; val gap = 14
		val (image, g) = canvas(40 + poses.size * (cell + gap) + 26, 120 + 2 * (cell + 54 + gap) + 20)
		header(g, 40, 30, "Generated facial parameters", "Fitted lids, brows and mouth as generated: the lids close along the head's own level, brows move the lids, the mouth opens in stages")
		for ((m, model) in models.withIndex()) {
			val head = headRect(model)
			val rect = io.github.psd2live.document.Bounds(head.left + head.width * 0.18f, head.top + head.height * 0.22f, head.right - head.width * 0.18f, head.bottom - head.height * 0.14f)
			for ((c, pose) in poses.withIndex()) {
				val shot = pose(model, pose.second, rect, 460)
				picture(g, 40 + c * (cell + gap), 110 + m * (cell + 54 + gap), cell, cell, shot, pose.first,
					pose.second.size.let { if (it == 0) "all defaults" else "$it parameters" })
			}
		}
		g.dispose()
		write(image, "rig-face")
	}

	@Test fun rigBody() {
		requireTools()
		val builds = samples().map { build(it) }
		val names = listOf("Wave", "Cheer", "Crouch", "WeightShift", "Shy", "HeadTilt")
		val w = 220; val h = 360; val gap = 14
		val (image, g) = canvas(40 + (names.size + 1) * (w + gap) + 26, 120 + 2 * (h + 54 + gap) + 20)
		header(g, 40, 30, "Automatic skeleton: preset poses", "Bones inferred from layer tags, baked into native deformers and keyforms  ·  each preset at its widest pose; same presets, two different bodies")
		for ((m, built) in builds.withIndex()) {
			val model = built.skeletal
			val params = model.rig.puppet.parameters.associateBy { it.id.raw }
			val rect = bodyRect(model)
			picture(g, 40, 110 + m * (h + 54 + gap), w, h, pose(model, emptyMap(), rect, 720), "Rest", "${built.spec.bones.size} bones")
			for ((c, name) in names.withIndex()) {
				val preset = io.github.psd2live.core.SkeletonMotions.presets.first { it.name == name }
				val tracks = preset.tracks(built.spec)
				val duration = tracks.maxOfOrNull { it.keys.last().time } ?: 0f
				fun spread(t: Float) = tracks.sumOf { tr -> val p = params[tr.parameterId]; val v = io.github.psd2live.core.MotionCurveMath.value(tr, t)
					if (p == null || p.max <= p.min) 0.0 else abs(v - p.default).toDouble() / (p.max - p.min) }
				val t = (0..40).map { duration * it / 40f }.maxByOrNull(::spread) ?: 0f
				val values = tracks.associate { it.parameterId to io.github.psd2live.core.MotionCurveMath.value(it, t) }
				picture(g, 40 + (c + 1) * (w + gap), 110 + m * (h + 54 + gap), w, h, pose(model, values, rect, 720), name,
					"t ${"%.2f".format(t)} s · ${tracks.size} tracks")
			}
		}
		g.dispose()
		write(image, "rig-body")
	}

	/**
	 * Knee bend on a long-legged figure (PSD2LIVE_KNEE_SAMPLE, a PSD): each shin swept through its range, with the
	 * knee close-ups at 0, 30, 60, 90 and 120 degrees as the joint skinning research checked them.
	 */
	@Test fun rigKnee() {
		requireTools()
		val path = java.nio.file.Path.of(setting("PSD2LIVE_KNEE_SAMPLE", "out/star_lan/star_lan.psd2live"))
		val (model, skeleton) = if (path.toString().endsWith(".psd2live", ignoreCase = true)) kotlinx.coroutines.runBlocking {
			// A saved project: its own skeleton and edits, or an automatic skeleton on its artwork when it has none.
			io.github.psd2live.project.ProjectRepository().open(path).use { opened ->
				val document = opened.history.head().snapshot
				val builder = io.github.psd2live.application.WorkspacePreviewBuilder()
				val saved = builder.build(document)
				val enabled = saved.config.rigEdits.skeleton?.takeIf { it.enabled }
				if (enabled != null) saved to enabled else {
					val spec = io.github.psd2live.core.SkeletonAutoBuilder.build(saved.analysis, saved.rig).copy(enabled = true)
					builder.build(builder.normalizeMeshEdits(document.copy(rigEdits = document.rigEdits.copy(skeleton = spec)), saved)) to spec
				}
			}
		} else kotlinx.coroutines.runBlocking {
			// Legs and boots drawn on one layer each are split per side first, as the start screen does.
			val builder = io.github.psd2live.application.WorkspacePreviewBuilder()
			val runtime = io.github.psd2live.application.WorkspaceRuntime<io.github.psd2live.core.RigPreviewModel>({ builder.build(it) })
			io.github.psd2live.application.WorkspaceSourceImporter(runtime).importPsd(path.toAbsolutePath(), null, runtime.state.value.state)
			var captured = runtime.capture()
			var document = captured.document; var current = captured.model
			for (tag in listOf(io.github.psd2live.document.SemanticTag.LEGWEAR, io.github.psd2live.document.SemanticTag.FOOTWEAR)) {
				val layer = current.analysis.layers.firstOrNull { it.semantic.tag == tag && it.semantic.side == io.github.psd2live.document.Side.NONE } ?: continue
				val plan = io.github.psd2live.application.WorkspacePartitionEdits.componentPlan(current, layer.source.id.raw) ?: continue
				val mid = plan.components.let { c -> (c.minOf { it.centerX } + c.maxOf { it.centerX }) / 2f }
				println("${layer.source.name} islands: ${plan.components.map { it.centerX }}")
				// Cubism convention: the character's left faces the viewer's right.
				val sides = plan.components.map { if (it.centerX >= mid) "left" else "right" }
				val names = plan.components.mapIndexed { i, _ -> "${layer.source.name}-${sides[i].first()}$i" }
				val op = io.github.psd2live.application.WorkspaceDocumentOperation("source_split_components", kotlinx.serialization.json.buildJsonObject {
					put("layer_id", kotlinx.serialization.json.JsonPrimitive(layer.source.id.raw))
					put("names", kotlinx.serialization.json.JsonArray(names.map { kotlinx.serialization.json.JsonPrimitive(it) }))
					put("sides", kotlinx.serialization.json.JsonArray(sides.map { kotlinx.serialization.json.JsonPrimitive(it) }))
				})
				document = io.github.psd2live.application.WorkspacePartitionEdits.apply(op, document, current)
				current = builder.build(document)
			}
			val spec = io.github.psd2live.core.SkeletonAutoBuilder.build(current.analysis, current.rig).copy(enabled = true)
			val skeletal = builder.build(document.copy(rigEdits = document.rigEdits.copy(skeleton = spec)))
			skeletal to spec
		}
		println("leg params: ${model.rig.puppet.parameters.map { it.id.raw }.filter { it.startsWith("ParamLeg") }}")
		val shins = skeleton.bones.filter { it.role == io.github.psd2live.document.BoneRole.SHIN }
		require(shins.isNotEmpty()) { "no shin bones: ${skeleton.bones.map { it.id }}" }
		println("shins: ${shins.map { "${it.id} ${it.parameterId} ${it.minAngle}..${it.maxAngle}" }}")
		val thighs = skeleton.bones.filter { it.role == io.github.psd2live.document.BoneRole.THIGH }
		val character = model.analysis.anchors.character
		val legs = io.github.psd2live.document.Bounds(character.left, thighs.minOf { it.headY } - character.height * 0.02f, character.right, character.bottom + character.height * 0.01f)
		val shin = shins.first()
		val thigh = skeleton.bones.single { it.id == shin.parentId }
		val w = 220; val h = 330; val gap = 14
		val radius = minOf(thigh.length, shin.length) * 0.42f
		val kh = radius * 1.25f; val kw = kh * w / h
		val knee = io.github.psd2live.document.Bounds(shin.headX - kw, shin.headY - kh, shin.headX + kw, shin.headY + kh)
		val shinAngles = listOf(0f, 60f, 120f).map { it.coerceIn(shin.minAngle, shin.maxAngle) }
		val kneeAngles = listOf(0f, 30f, 120f).map { it.coerceIn(shin.minAngle, shin.maxAngle) }
		val (image, g) = canvas(40 + 6 * (w + gap) + 26, 120 + h + 54 + 40)
		header(g, 40, 30, "Knee joint: bend", "Skeleton on a long-legged figure  ·  left: one shin bent, the other at rest; right: knee close-ups, outer cap and inner fold from the joint template")
		for ((c, angle) in shinAngles.withIndex()) picture(g, 40 + c * (w + gap), 110, w, h, pose(model, mapOf(shin.parameterId to angle), legs, 720),
			"Shin ${"%.0f".format(angle)}°", shin.parameterId)
		for ((c, angle) in kneeAngles.withIndex()) picture(g, 40 + (c + 3) * (w + gap), 110, w, h, pose(model, mapOf(shin.parameterId to angle), knee, 600),
			"Knee ${"%.0f".format(angle)}°", "close-up")
		g.dispose()
		write(image, "rig-knee")
	}

	/**
	 * Body orbit: ParamBodyAngleX / Y driven up and down, left and right, then round an ellipse (PSD2LIVE_ORBIT =
	 * "x,y" amplitudes, default 8,10; PSD2LIVE_ORBIT_PERIOD seconds a round), exported as PNG frames with physics on and off for each project in
	 * PSD2LIVE_ORBIT_PROJECTS (comma separated .psd2live paths): build/tools/readme-orbit/<name>-{on,off}/, with the
	 * simulations' pin weight maps in <name>-pins/.
	 */
	@Test fun bodyOrbit() = kotlinx.coroutines.runBlocking {
		requireTools()
		val (ax, ay) = setting("PSD2LIVE_ORBIT", "8,10").split(',').map { it.trim().toFloat() }
		// Three rounds from rest: up and down, left and right, then an ellipse that swells and settles; a short rest after.
		val period = setting("PSD2LIVE_ORBIT_PERIOD", "1.2").toFloat()
		val lead = 0.3f; val ellipse = period * 2f; val tail = 0.6f
		val duration = lead + period * 2 + ellipse + tail
		fun body(t: Float): Pair<Double, Double> {
			var u = t - lead
			if (u < 0) return 0.0 to 0.0
			if (u < period) return 0.0 to -ay * sin(2 * PI * u / period)
			u -= period
			if (u < period) return ax * sin(2 * PI * u / period) to 0.0
			u -= period
			if (u < ellipse) {
				val envelope = sin(PI * u / ellipse)
				val w = 2 * PI * u / period
				return envelope * ax * sin(w) to -envelope * ay * cos(w)
			}
			return 0.0 to 0.0
		}
		val steps = (duration * 40).toInt()
		val times = (0..steps).map { it * duration / steps }
		val clip = io.github.psd2live.algorithms.motion.MotionClip("ReadmeOrbit", "ReadmeOrbit", duration = duration, fadeIn = 0f, fadeOut = 0f, curves = listOf(
			io.github.psd2live.algorithms.motion.MotionCurve("ParamBodyAngleX", times.map { io.github.psd2live.algorithms.motion.MotionKey(it, body(it).first.toFloat(), io.github.psd2live.algorithms.motion.MotionInterpolation.LINEAR) }),
			io.github.psd2live.algorithms.motion.MotionCurve("ParamBodyAngleY", times.map { io.github.psd2live.algorithms.motion.MotionKey(it, body(it).second.toFloat(), io.github.psd2live.algorithms.motion.MotionInterpolation.LINEAR) })))
		for (raw in setting("PSD2LIVE_ORBIT_PROJECTS", "").split(',').filter { it.isNotBlank() }) {
			val path = java.nio.file.Path.of(raw.trim())
			val name = path.fileName.toString().substringBefore('.')
			val preview = io.github.psd2live.project.ProjectRepository().open(path).use { opened ->
				val document = opened.history.head().snapshot
				io.github.psd2live.application.WorkspacePreviewBuilder().build(document.copy(rigEdits = document.rigEdits.copy(
					motionClips = document.rigEdits.motionClips.filter { it.id != clip.id } + clip)))
			}
			for ((label, physics) in listOf("on" to "true", "off" to "false")) {
				val target = io.github.psd2live.core.ExportService.registry(preview.config)["png-sequence"]
				val options = io.github.psd2live.core.ExportService.options(target, name, preview.config,
					mapOf("clip" to clip.id, "size" to setting("PSD2LIVE_ORBIT_SIZE", "900"), "physics" to physics, "fps" to "30"))
				val dir = output("readme-orbit/$name-$label").toPath()
				dir.toFile().listFiles()?.forEach { it.delete() }
				val report = io.github.psd2live.core.ExportService.export(preview, target, options, dir)
				println("$name $label: ${report.files.size} files")
			}
			pinMap(preview.rig.puppet, preview.config.rigEdits.simEdits, output("readme-orbit/$name-on"), output("readme-orbit/$name-pins"))
		}
	}

	/**
	 * Each simulation's meshes at rest, washed in their pin weight (Blender's ramp, as the editor shows it) at twice the
	 * exported frames' pixels: build/tools/readme-orbit/<name>-pins/pins-<i>.png, the simulations listed in pins.txt.
	 */
	private fun pinMap(puppet: io.github.psd2live.rig.model.PuppetModel, sims: List<io.github.psd2live.algorithms.simulation.RigSimEdit>, frames: File, dir: File) {
		val first = ImageIO.read(frames.listFiles { f -> f.extension == "png" }!!.minBy { it.name })
		val zoom = 2
		val scale = zoom * first.width / puppet.canvasWidth
		val world = io.github.psd2live.rig.model.RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions
		val ramp = listOf(0x2A48E0, 0x22B8D8, 0x3CC84A, 0xE8D030, 0xE83A2A).map { floatArrayOf((it shr 16 and 255).toFloat(), (it shr 8 and 255).toFloat(), (it and 255).toFloat()) }
		fun heat(w: Float): Int {
			val x = w.coerceIn(0f, 1f) * (ramp.size - 1); val i = x.toInt().coerceAtMost(ramp.size - 2); val t = x - i
			val c = FloatArray(3) { ramp[i][it] + (ramp[i + 1][it] - ramp[i][it]) * t }
			return (255 shl 24) or (c[0].toInt() shl 16) or (c[1].toInt() shl 8) or c[2].toInt()
		}
		dir.listFiles()?.forEach { it.delete() }
		val notes = StringBuilder()
		for ((index, sim) in sims.withIndex()) {
			val scene = io.github.psd2live.core.sim.SimScene.build(RigIrMapper.toIr(puppet), sim)
			notes.append("$index\t${sim.kind}\t${sim.name}\t${scene.offsets.keys.joinToString(", ") { id -> val rigId = DrawableId(id); puppet.drawables.first { it.id == rigId }.name }}\n")
			val image = BufferedImage(first.width * zoom, first.height * zoom, BufferedImage.TYPE_INT_ARGB)
			val wires = ArrayList<FloatArray>()
			for ((id, offset) in scene.offsets) {
				val rigId = DrawableId(id)
				val mesh = puppet.drawables.first { it.id == rigId }.mesh ?: continue
				val p = world[rigId] ?: continue
				val px = FloatArray(p.size) { if (it % 2 == 0) p[it] * scale else -p[it] * scale } // world y is negated canvas y
				val w = FloatArray(mesh.vertexCount) { scene.solver.pinWeight[offset + it] }
				for (t in 0 until mesh.triangleCount) {
					val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
					val ax = px[a * 2]; val ay = px[a * 2 + 1]; val bx = px[b * 2]; val by = px[b * 2 + 1]; val cx = px[c * 2]; val cy = px[c * 2 + 1]
					val d = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
					if (abs(d) < 1e-6f) continue
					for (y in max(0, min(ay, min(by, cy)).toInt())..min(image.height - 1, max(ay, max(by, cy)).toInt() + 1))
						for (x in max(0, min(ax, min(bx, cx)).toInt())..min(image.width - 1, max(ax, max(bx, cx)).toInt() + 1)) {
							val fx = x + 0.5f; val fy = y + 0.5f
							val l1 = ((by - cy) * (fx - cx) + (cx - bx) * (fy - cy)) / d
							val l2 = ((cy - ay) * (fx - cx) + (ax - cx) * (fy - cy)) / d
							val l3 = 1 - l1 - l2
							if (l1 < -1e-4f || l2 < -1e-4f || l3 < -1e-4f) continue
							image.setRGB(x, y, heat(l1 * w[a] + l2 * w[b] + l3 * w[c]))
						}
					wires += floatArrayOf(ax, ay, bx, by, cx, cy)
				}
			}
			val g = image.createGraphics()
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
			g.color = Color(255, 255, 255, 60); g.stroke = BasicStroke(0.8f)
			for (t in wires) {
				g.draw(Line2D.Float(t[0], t[1], t[2], t[3])); g.draw(Line2D.Float(t[2], t[3], t[4], t[5])); g.draw(Line2D.Float(t[4], t[5], t[0], t[1]))
			}
			g.dispose()
			ImageIO.write(image, "png", File(dir, "pins-$index.png"))
		}
		File(dir, "pins.txt").writeText(notes.toString())
		println(notes)
	}

	/**
	 * Unified 2-row x 4-column animated simulation showcase strip (tml, ds x Off, Baked, Extended p2lrt,
	 * Pin Weights), driven by an identical looping body orbit (Body X / Y / Z). Writes
	 * build/tools/readme-plates/sim-strip.webp (and a preview still sim-strip-still.png).
	 *
	 * Override sample PSDs via PSD2LIVE_SIM_SAMPLES="tml=...,ds=...".
	 */
	@Test fun simStrip() {
		requireTools()
		val runtime = requireNotNull(io.github.psd2live.format.eval.P2lRuntime.load()) { "p2l_runtime native library is required" }
		val spec = setting("PSD2LIVE_SIM_SAMPLES",
			"tml=examples/tml/psd-input/tml.psd,ds=examples/ds/psd-input/ds.psd")
		val entries = spec.split(',').mapNotNull { token ->
			val t = token.trim()
			if (t.isEmpty()) null else t.substringBefore('=').trim() to java.nio.file.Path.of(t.substringAfter('=').trim())
		}
		require(entries.isNotEmpty()) { "No samples configured in PSD2LIVE_SIM_SAMPLES" }

		val fps = setting("PSD2LIVE_SIM_FPS", "20").toInt()
		val totalFrames = fps * 4 // 4.0 s seamless loop
		val dt = 1f / fps
		val subSteps = 2
		val subDt = dt / subSteps

		fun orbit(t: Float): Triple<Float, Float, Float> {
			return when {
				t < 1.10f -> {
					val u = t / 1.10f
					Triple(0f, (-10.0 * sin(2 * PI * u)).toFloat(), 0f)
				}
				t < 2.20f -> {
					val u = (t - 1.10f) / 1.10f
					Triple((9.5 * sin(2 * PI * u)).toFloat(), 0f, (4.5 * sin(2 * PI * u)).toFloat())
				}
				t < 3.60f -> {
					val u = t - 2.20f
					val env = sin(PI * u / 1.40)
					val w = 2 * PI * u / 0.70
					Triple((9.5 * env * sin(w)).toFloat(), (-10.0 * env * cos(w)).toFloat(), (4.0 * env * sin(w)).toFloat())
				}
				else -> Triple(0f, 0f, 0f)
			}
		}

		fun phaseLabel(t: Float): String = when {
			t < 1.10f -> "Up / Down"
			t < 2.20f -> "Left / Right"
			t < 3.60f -> "Ellipse"
			else -> "Settle"
		}

		// Canvas layout: 880 x 1034 (matches GitHub README column width cleanly)
		val pageW = 880
		val padX = 20
		val cardW = pageW - padX * 2 // 840
		val cellW = 198
		val cellH = 264
		val cellGap = 8
		val innerPadX = 12 // 12 + 4*198 + 3*8 + 12 = 840
		val innerPadTop = 10
		val footerH = 26
		val rowH = innerPadTop + cellH + footerH // 300
		val rowGap = 10
		val headerTop = 16
		val colHeaderY = 82
		val rowsTop = 100
		val pageH = rowsTop + entries.size * rowH + (entries.size - 1) * rowGap + 18

		val ss = 2
		val ssW = cellW * ss
		val ssH = cellH * ss

		data class PreparedRow(
			val name: String,
			val summary: String,
			val offFrames: List<BufferedImage>,
			val bakedFrames: List<BufferedImage>,
			val extFrames: List<BufferedImage>,
			val weightImage: BufferedImage,
		)

		val ramp = listOf(0x2A48E0, 0x22B8D8, 0x3CC84A, 0xE8D030, 0xE83A2A).map {
			floatArrayOf((it shr 16 and 255).toFloat(), (it shr 8 and 255).toFloat(), (it and 255).toFloat())
		}
		fun heatRgb(w: Float): IntArray {
			val x = w.coerceIn(0f, 1f) * (ramp.size - 1)
			val i = x.toInt().coerceAtMost(ramp.size - 2)
			val t = x - i
			return intArrayOf(
				(ramp[i][0] + (ramp[i + 1][0] - ramp[i][0]) * t).toInt(),
				(ramp[i][1] + (ramp[i + 1][1] - ramp[i][1]) * t).toInt(),
				(ramp[i][2] + (ramp[i + 1][2] - ramp[i][2]) * t).toInt(),
			)
		}

		fun rgbaToImage(rgba: ByteArray, w: Int, h: Int): BufferedImage {
			val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
			val argb = IntArray(w * h)
			for (i in argb.indices) {
				val r = rgba[i * 4].toInt() and 0xff
				val g = rgba[i * 4 + 1].toInt() and 0xff
				val b = rgba[i * 4 + 2].toInt() and 0xff
				val a = rgba[i * 4 + 3].toInt() and 0xff
				argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
			}
			img.setRGB(0, 0, w, h, argb, 0, w)
			return img
		}

		fun downscaleCell(src: BufferedImage): BufferedImage {
			val out = BufferedImage(cellW, cellH, BufferedImage.TYPE_INT_ARGB)
			val g = out.createGraphics()
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
			g.color = Color(0xf2, 0xf4, 0xf8)
			g.fillRect(0, 0, cellW, cellH)
			g.drawImage(src, 0, 0, cellW, cellH, null)
			g.dispose()
			return out
		}

		val preparedRows = entries.map { (name, psdPath) ->
			println("simStrip: preparing $name from $psdPath")
			val initial = io.github.psd2live.core.PSD2LivePipeline().buildPreview(
				psdPath,
				io.github.psd2live.document.PipelineConfig(hairSimulationFront = true, hairSimulationBack = true),
			)
			val base = initial.baseRig
			var overlay = initial.config.rigEdits
			for (preset in listOf(
				io.github.psd2live.core.sim.ModelPresets.Preset.BACK_HAIR,
				io.github.psd2live.core.sim.ModelPresets.Preset.FRONT_HAIR,
				io.github.psd2live.core.sim.ModelPresets.Preset.CLOTHING,
			)) {
				val applied = runCatching {
					io.github.psd2live.core.sim.ModelPresets.apply(
						overlay,
						io.github.psd2live.core.DocumentGenerators.generate(base.puppet, overlay),
						initial.analysis,
						initial.rig.layerIdByDrawableId,
						preset,
					)
				}.getOrElse {
					println("simStrip: $name preset ${preset.jsonName} skipped: ${it.message}")
					null
				} ?: continue
				overlay = applied.overlay
			}
			require(overlay.simEdits.isNotEmpty()) { "$name produced no simulations" }
			for (sim in overlay.simEdits.toList()) {
				val unbaked = io.github.psd2live.core.sim.SimAuthoring.unbakedModel(overlay, base.puppet, sim.id, base.primitiveSkins)
				val bake = io.github.psd2live.core.sim.SimBaker.bake(
					RigIrMapper.toIr(unbaked),
					sim,
					io.github.psd2live.core.sim.SimBaker.Options(physicsFps = overlay.physicsFps),
				)
				println("simStrip: $name baked ${sim.id} (${sim.kind}, ${sim.targets.size} meshes): ${bake.modes.size} modes, fit=${"%.3f".format(bake.fit)}")
				overlay = io.github.psd2live.core.sim.SimAuthoring.withBake(overlay, sim.id, bake)
			}
			val finalPuppet = io.github.psd2live.core.DocumentGenerators.generate(base.puppet, overlay)
			val finalConfig = initial.config.copy(rigEdits = overlay, generatePhysics = true)
			val finalPreview = initial.copy(rig = initial.rig.copy(puppet = finalPuppet), config = finalConfig)

			// Compute clean full-figure framing with generous horizontal sway margin and no ankle clipping.
			val body = bodyRect(finalPreview, margin = 0.02f)
			val restWorld = io.github.psd2live.rig.model.RigDeformationEvaluator().evaluate(finalPuppet, emptyMap()).worldPositions
			val simDrawableIds = overlay.simEdits.flatMapTo(HashSet()) { it.targets }
			var simMinX = Float.POSITIVE_INFINITY; var simMaxX = Float.NEGATIVE_INFINITY
			var simMinY = Float.POSITIVE_INFINITY; var simMaxY = Float.NEGATIVE_INFINITY
			for (id in simDrawableIds) {
				val pts = restWorld[DrawableId(id)] ?: continue
				for (i in 0 until pts.size step 2) {
					val x = pts[i]; val y = -pts[i + 1] // canvas y down
					if (x < simMinX) simMinX = x; if (x > simMaxX) simMaxX = x
					if (y < simMinY) simMinY = y; if (y > simMaxY) simMaxY = y
				}
			}
			val topY = min(body.top, simMinY) - body.height * 0.03f
			val bottomY = max(body.bottom, simMaxY) + body.height * 0.03f
			val spanH = bottomY - topY
			val minW = max(body.width, (simMaxX - simMinX) * 1.18f) * 1.08f
			val cx = (body.left + body.right) * 0.5f
			val scale = min(ssW / minW, ssH / spanH)
			val tx = ssW * 0.5f - cx * scale
			val ty = ssH * 0.5f - (topY + bottomY) * 0.5f * scale
			val transform = floatArrayOf(scale, 0f, 0f, scale, tx, ty)

			val ir = io.github.psd2live.core.RigIrCompiler.compile(finalPreview, tileArt = false, simulations = true)
			val rgba = ByteArray(ssW * ssH * 4)

			val offFrames = ArrayList<BufferedImage>(totalFrames)
			val bakedFrames = ArrayList<BufferedImage>(totalFrames)
			val extFrames = ArrayList<BufferedImage>(totalFrames)
			lateinit var restShot: BufferedImage

			runtime.load(ir).use { rig ->
				rig.behaviors(0)
				val avail = rig.advancedAvailable
				println("simStrip: $name p2lrt advancedAvailable=$avail (${overlay.simEdits.size} sims)")
				val defaults = rig.defaults
				val pIdx = rig.parameterIds.withIndex().associate { it.value to it.index }
				fun setOrbit(bx: Float, by: Float, bz: Float) {
					val v = defaults.copyOf()
					pIdx["ParamBodyAngleX"]?.let { v[it] = bx }
					pIdx["ParamBodyAngleY"]?.let { v[it] = by }
					pIdx["ParamBodyAngleZ"]?.let { v[it] = bz }
					rig.values = v
				}

				// Rest pose for weight backdrop.
				rig.setAdvanced(0)
				rig.values = defaults.copyOf()
				rig.evaluate()
				check(rig.render(rgba, ssW, ssH, transform, straight = true, keep = false))
				restShot = rgbaToImage(rgba, ssW, ssH)

				// Pass 1: Off (rigid follow, no physics, no simulation)
				rig.setAdvanced(0)
				for (f in 0 until totalFrames) {
					val (bx, by, bz) = orbit(f * dt)
					setOrbit(bx, by, bz)
					rig.evaluate()
					check(rig.render(rgba, ssW, ssH, transform, straight = true, keep = false))
					offFrames += downscaleCell(rgbaToImage(rgba, ssW, ssH))
				}

				// Pass 2: Baked (Cubism-equivalent baked simulation keyforms + pendulums)
				rig.setAdvanced(0)
				rig.resetPhysics()
				rig.values = defaults.copyOf()
				rig.stabilizePhysics()
				for (f in 0 until totalFrames) {
					for (s in 0 until subSteps) {
						val (bx, by, bz) = orbit(f * dt + s * subDt)
						setOrbit(bx, by, bz)
						rig.updateStages(subDt, io.github.psd2live.format.eval.P2lRuntime.STAGE_PHYSICS)
					}
					check(rig.render(rgba, ssW, ssH, transform, straight = true, keep = false))
					bakedFrames += downscaleCell(rgbaToImage(rgba, ssW, ssH))
				}

				// Pass 3: Extended (p2lrt live XPBD cloth & hair simulation + collisions)
				rig.setAdvanced(avail)
				rig.resetPhysics()
				rig.resetSimulation()
				rig.values = defaults.copyOf()
				rig.stabilizePhysics()
				// Warm-up at rest so gravity settles cloth & hair smoothly before frame 0.
				repeat(36) {
					rig.values = defaults.copyOf()
					rig.updateStages(1f / 60f, io.github.psd2live.format.eval.P2lRuntime.STAGE_PHYSICS or io.github.psd2live.format.eval.P2lRuntime.STAGE_SIM)
				}
				for (f in 0 until totalFrames) {
					for (s in 0 until subSteps) {
						val (bx, by, bz) = orbit(f * dt + s * subDt)
						setOrbit(bx, by, bz)
						rig.updateStages(subDt, io.github.psd2live.format.eval.P2lRuntime.STAGE_PHYSICS or io.github.psd2live.format.eval.P2lRuntime.STAGE_SIM)
					}
					check(rig.render(rgba, ssW, ssH, transform, straight = true, keep = false))
					extFrames += downscaleCell(rgbaToImage(rgba, ssW, ssH))
				}
			}

			// Column 4: Combined Pin Weights overlay (all simulated hair + cloth meshes in draw order on faded rest silhouette).
			val weightCanvas = BufferedImage(ssW, ssH, BufferedImage.TYPE_INT_ARGB)
			run {
				val wg = weightCanvas.createGraphics()
				wg.color = Color(0xf2, 0xf4, 0xf8)
				wg.fillRect(0, 0, ssW, ssH)
				wg.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.28f)
				wg.drawImage(restShot, 0, 0, null)
				wg.dispose()

				// Collect pin weights per drawable from each simulation scene.
				val pinByDrawable = LinkedHashMap<String, FloatArray>()
				val irModel = RigIrMapper.toIr(finalPuppet)
				for (sim in overlay.simEdits) {
					val scene = io.github.psd2live.core.sim.SimScene.build(irModel, sim)
					for ((id, offset) in scene.offsets) {
						val mesh = finalPuppet.drawables.firstOrNull { it.id.raw == id }?.mesh ?: continue
						pinByDrawable[id] = FloatArray(mesh.vertexCount) { scene.solver.pinWeight[offset + it] }
					}
				}
				val ordered = finalPuppet.drawables.filter { it.id.raw in pinByDrawable }.sortedBy { it.drawOrder }
				val wires = ArrayList<FloatArray>()
				val heatAlpha = 0.88f
				for (drawable in ordered) {
					val mesh = drawable.mesh ?: continue
					val p = restWorld[drawable.id] ?: continue
					val w = pinByDrawable.getValue(drawable.id.raw)
					val px = FloatArray(p.size) { if (it % 2 == 0) p[it] * scale + tx else -p[it] * scale + ty }
					for (t in 0 until mesh.triangleCount) {
						val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
						val ax = px[a * 2]; val ay = px[a * 2 + 1]
						val bx = px[b * 2]; val by = px[b * 2 + 1]
						val cx2 = px[c * 2]; val cy2 = px[c * 2 + 1]
						val denom = (by - cy2) * (ax - cx2) + (cx2 - bx) * (ay - cy2)
						if (abs(denom) < 1e-6f) continue
						val y0 = max(0, min(ay, min(by, cy2)).toInt())
						val y1 = min(ssH - 1, max(ay, max(by, cy2)).toInt() + 1)
						val x0 = max(0, min(ax, min(bx, cx2)).toInt())
						val x1 = min(ssW - 1, max(ax, max(bx, cx2)).toInt() + 1)
						for (py in y0..y1) for (pxi in x0..x1) {
							val fx = pxi + 0.5f; val fy = py + 0.5f
							val l1 = ((by - cy2) * (fx - cx2) + (cx2 - bx) * (fy - cy2)) / denom
							val l2 = ((cy2 - ay) * (fx - cx2) + (ax - cx2) * (fy - cy2)) / denom
							val l3 = 1f - l1 - l2
							if (l1 < -1e-4f || l2 < -1e-4f || l3 < -1e-4f) continue
							val rgb = heatRgb(l1 * w[a] + l2 * w[b] + l3 * w[c])
							val bg = weightCanvas.getRGB(pxi, py)
							val br = (bg shr 16) and 0xff; val bgc = (bg shr 8) and 0xff; val bb = bg and 0xff
							val nr = (rgb[0] * heatAlpha + br * (1f - heatAlpha)).toInt().coerceIn(0, 255)
							val ng = (rgb[1] * heatAlpha + bgc * (1f - heatAlpha)).toInt().coerceIn(0, 255)
							val nb = (rgb[2] * heatAlpha + bb * (1f - heatAlpha)).toInt().coerceIn(0, 255)
							weightCanvas.setRGB(pxi, py, (255 shl 24) or (nr shl 16) or (ng shl 8) or nb)
						}
						wires += floatArrayOf(ax, ay, bx, by, cx2, cy2)
					}
				}
				val lg = weightCanvas.createGraphics()
				lg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
				lg.color = Color(255, 255, 255, 72)
				lg.stroke = BasicStroke(0.9f)
				for (t in wires) {
					lg.draw(Line2D.Float(t[0], t[1], t[2], t[3]))
					lg.draw(Line2D.Float(t[2], t[3], t[4], t[5]))
					lg.draw(Line2D.Float(t[4], t[5], t[0], t[1]))
				}
				lg.dispose()
			}
			val weightCell = downscaleCell(weightCanvas)
			val partLabels = overlay.simEdits.map { it.id.removePrefix("preset_").replace('_', ' ') }.joinToString(" · ")
			PreparedRow(name, "$partLabels  (${overlay.simEdits.size} sims)", offFrames, bakedFrames, extFrames, weightCell)
		}

		// Render static plate background (header, legend, column headers, row frames, and static Col 4 Pin Weights).
		val (basePlate, bg) = canvas(pageW, pageH)
		bg.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
		bg.color = Look.accent; bg.fillRect(padX, headerTop + 4, 4, 32)
		bg.font = Look.font(18f, bold = true); bg.color = Look.title
		bg.drawString("2D Cloth & Hair Simulation — Off · Baked · Extended (p2lrt) · Pin Weights", padX + 14, headerTop + 21)
		bg.font = Look.font(12f); bg.color = Look.meta
		bg.drawString("Same body orbit (Body X / Y / Z) across ${entries.size} models  ·  Cubism baked keyforms vs. live p2lrt XPBD", padX + 14, headerTop + 40)

		// Pin weight colorbar legend on top right.
		val barW = 92; val barH = 10
		val barX = pageW - padX - barW - 42
		val barY = headerTop + 14
		for (i in 0 until barW) {
			val c = heatRgb(i.toFloat() / (barW - 1))
			bg.color = Color(c[0], c[1], c[2])
			bg.fillRect(barX + i, barY, 1, barH)
		}
		bg.color = Look.border; bg.drawRect(barX, barY, barW, barH)
		bg.font = Look.mono(10.5f); bg.color = Look.meta
		bg.drawString("0 Free", barX - 42, barY + 9)
		bg.drawString("1 Pin", barX + barW + 6, barY + 9)

		// Column titles aligned above the 4 viewports.
		val colHeaders = listOf(
			Triple("Off", "rigid follow", Look.meta),
			Triple("Baked", "Cubism keyforms", Look.accent),
			Triple("Extended (p2lrt)", "live XPBD", Look.row2),
			Triple("Pin Weights", "hair + cloth", Look.row3),
		)
		for ((c, ch) in colHeaders.withIndex()) {
			val cx = padX + innerPadX + c * (cellW + cellGap)
			bg.font = Look.font(13f, bold = true); bg.color = ch.third
			bg.drawString(ch.first, cx + 2, colHeaderY + 8)
			val wTitle = bg.fontMetrics.stringWidth(ch.first)
			bg.font = Look.font(11f); bg.color = Look.meta
			bg.drawString(" · ${ch.second}", cx + 2 + wTitle, colHeaderY + 8)
		}

		for ((r, row) in preparedRows.withIndex()) {
			val ry = rowsTop + r * (rowH + rowGap)
			bg.color = Look.panel
			bg.fill(RoundRectangle2D.Double(padX.toDouble(), ry.toDouble(), cardW.toDouble(), rowH.toDouble(), 10.0, 10.0))
			bg.color = Look.border
			bg.draw(RoundRectangle2D.Double(padX + 0.5, ry + 0.5, cardW - 1.0, rowH - 1.0, 10.0, 10.0))

			// Draw static Col 4 Pin Weights with rounded clip.
			val wx = padX + innerPadX + 3 * (cellW + cellGap)
			val wy = ry + innerPadTop
			val oldClip = bg.clip
			bg.clip = RoundRectangle2D.Double(wx.toDouble(), wy.toDouble(), cellW.toDouble(), cellH.toDouble(), 6.0, 6.0)
			bg.drawImage(row.weightImage, wx, wy, null)
			bg.clip = oldClip

			// Row footer label.
			bg.font = Look.font(13f, bold = true); bg.color = Look.title
			bg.drawString(row.name, padX + innerPadX + 2, ry + innerPadTop + cellH + 18)
			val nw = bg.fontMetrics.stringWidth(row.name)
			bg.font = Look.mono(11.5f); bg.color = Look.meta
			bg.drawString("  ·  ${row.summary}", padX + innerPadX + 2 + nw, ry + innerPadTop + cellH + 18)
		}
		bg.dispose()

		// Stream all frames directly to ffmpeg -> animated WebP.
		val outDir = output("readme-plates")
		val outWebp = File(outDir, "sim-strip.webp")
		val ffmpeg = setting("PSD2LIVE_FFMPEG", "ffmpeg")
		val command = listOf(
			ffmpeg, "-hide_banner", "-loglevel", "error", "-y",
			"-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "${pageW}x$pageH", "-r", fps.toString(), "-i", "-",
			"-c:v", "libwebp_anim", "-lossless", "0", "-quality", setting("PSD2LIVE_SIM_QUALITY", "74"),
			"-method", "4", "-loop", "0", outWebp.absolutePath,
		)
		val process = ProcessBuilder(command).redirectErrorStream(true).start()
		val log = StringBuilder()
		val reader = Thread { process.inputStream.bufferedReader().forEachLine { log.appendLine(it) } }.apply { isDaemon = true; start() }
		val frameImg = BufferedImage(pageW, pageH, BufferedImage.TYPE_INT_RGB)
		val rgbRow = ByteArray(pageW * pageH * 3)
		val intBuf = IntArray(pageW * pageH)
		val stillFrame = (fps * 1.45f).toInt().coerceIn(0, totalFrames - 1) // mid left-right sway peak

		process.outputStream.buffered().use { stdin ->
			for (f in 0 until totalFrames) {
				val fg = frameImg.createGraphics()
				fg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
				fg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
				fg.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
				fg.drawImage(basePlate, 0, 0, null)

				val t = f * dt
				val phase = phaseLabel(t)
				for ((r, row) in preparedRows.withIndex()) {
					val ry = rowsTop + r * (rowH + rowGap)
					val cy = ry + innerPadTop
					val cols = listOf(row.offFrames[f], row.bakedFrames[f], row.extFrames[f])
					for ((c, img) in cols.withIndex()) {
						val cx = padX + innerPadX + c * (cellW + cellGap)
						val prevClip = fg.clip
						fg.clip = RoundRectangle2D.Double(cx.toDouble(), cy.toDouble(), cellW.toDouble(), cellH.toDouble(), 6.0, 6.0)
						fg.drawImage(img, cx, cy, null)
						fg.clip = prevClip
					}
				}
				// Phase indicator on top-right below colorbar.
				fg.font = Look.mono(11f); fg.color = Look.meta
				val phaseText = "motion: $phase"
				val pw = fg.fontMetrics.stringWidth(phaseText)
				fg.drawString(phaseText, pageW - padX - pw, headerTop + 40)
				fg.dispose()

				if (f == stillFrame) ImageIO.write(frameImg, "png", File(outDir, "sim-strip-still.png"))

				frameImg.getRGB(0, 0, pageW, pageH, intBuf, 0, pageW)
				var j = 0
				for (rgb in intBuf) {
					rgbRow[j++] = (rgb shr 16).toByte()
					rgbRow[j++] = (rgb shr 8).toByte()
					rgbRow[j++] = rgb.toByte()
				}
				stdin.write(rgbRow)
			}
		}
		val exit = process.waitFor(); reader.join()
		check(exit == 0) { "ffmpeg failed ($exit): $log" }
		println("wrote ${outWebp.absolutePath} (${outWebp.length() / 1024} KB, ${pageW}x$pageH, $totalFrames frames @ $fps fps)")
	}
}
