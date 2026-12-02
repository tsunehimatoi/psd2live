package io.github.psd2live.application

import java.awt.image.DataBufferInt
import io.github.psd2live.project.LayerCanvasRect
import org.umamo.format.art.LayerRaster
import org.w3c.dom.Element
import java.util.Arrays
import java.awt.Rectangle

import java.awt.image.BufferedImage
import kotlin.math.*

internal fun LayerRaster.channel(pixel: Int, channel: Int): Int = rgba[4 * pixel + channel].toInt() and 255

/** Source pixels, model coordinates and project canvas units are three independent coordinate systems. */
internal data class HdLayerFrame(val source: LayerRaster, val tight: Rectangle, val margin: Int,
                                 val rw: Int, val rh: Int, val px: Int, val py: Int, val matte: Int,
                                 val contrastMatte: Int) {
    val cw = tight.width + margin * 2
    val ch = tight.height + margin * 2
    val vx = (px + margin * rw.toDouble() / cw) * .5
    val vy = (py + margin * rh.toDouble() / ch) * .5
    val vw = tight.width * rw.toDouble() / cw * .5
    val vh = tight.height * rh.toDouble() / ch * .5

    fun upload(rgb: Int): ByteArray {
        val window = IntArray(cw * ch) { rgb }
        for (y in 0 until tight.height) for (x in 0 until tight.width) {
            val pixel = (tight.y + y) * source.width + tight.x + x
            val alpha = source.channel(pixel, 3)
            fun composite(channel: Int, shift: Int): Int {
                val matteValue = rgb ushr shift and 255
                return (source.channel(pixel, channel) * alpha + matteValue * (255 - alpha) + 127) / 255
            }
            window[(margin + y) * cw + margin + x] = (composite(0, 16) shl 16) or (composite(1, 8) shl 8) or composite(2, 0)
        }
        val resized = HdBicubic.resize(window, cw, ch, rw, rh)
        val square = BufferedImage(SIDE, SIDE, BufferedImage.TYPE_INT_RGB)
        val pixels = (square.raster.dataBuffer as DataBufferInt).data
        Arrays.fill(pixels, rgb)
        for (y in 0 until rh) resized.copyInto(pixels, (py + y) * SIDE + px, y * rw, (y + 1) * rw)
        return png(square)
    }

    data class Aligned(val svg: String, val ambiguousIds: Set<String>) {
        fun compare(source: LayerRaster, native: LayerRaster, high: LayerRaster, matte: Int): HdCraftGate.Comparison {
            val pixels = HdCraftGate.compareVectorUpscale(source, native, high, matte)
            // A diagnostic render of one binding cannot certify a model SVG with ambiguous paint references.
            return if (ambiguousIds.isEmpty()) pixels else pixels.copy(reasons = pixels.reasons + "ambiguous_svg_id")
        }
    }

    /** Use the full original placement, including any transparent inset already present in the raster. */
    fun align(raw: String, rgb: Int, place: LayerCanvasRect, checkpoint: () -> Unit = {}): Aligned {
        val normalized = WorkspaceVectorDrawing.prepareExternal(raw)
        require(normalized.viewBox == LayerCanvasRect(0f, 0f, 1024f, 1024f)) { "Unexpected model viewBox" }
        val document = WorkspaceVectorDrawing.parse(normalized.svg)
        val root = document.documentElement
        requireLocalDrawing(root)
        val ambiguous = disambiguatePaintIds(root)
        stripBackground(root, rgb, checkpoint)
        val unitX = place.width.toDouble() / source.width
        val unitY = place.height.toDouble() / source.height
        val sx = tight.width * unitX / vw
        val sy = tight.height * unitY / vh
        val tx = place.left + tight.x * unitX - vx * sx
        val ty = place.top + tight.y * unitY - vy * sy
        val group = document.createElement("g")
        group.setAttribute("transform", "matrix(" + listOf(sx, 0, 0, sy, tx, ty).joinToString(" ") + ")")
        children(root).filter { it.tagName !in definitions }.forEach(group::appendChild)
        root.appendChild(group)
        root.setAttribute("viewBox", listOf(place.left, place.top, place.width, place.height).joinToString(" "))
        return Aligned(WorkspaceVectorDrawing.write(document), ambiguous)
    }

    companion object {
        const val SIDE = 2048
        const val WHITE = 0xffffff
        private val palette = intArrayOf(0x162036, 0x177d74, 0x9e4184)
        private val definitions = setOf("defs", "style", "title", "desc", "metadata", "symbol", "linearGradient", "radialGradient", "clipPath", "mask", "pattern", "filter")
        private fun children(node: Element) = (0 until node.childNodes.length).mapNotNull { node.childNodes.item(it) as? Element }
        fun frame(source: LayerRaster): HdLayerFrame? {
            val w = source.width
            val h = source.height
            var left = w
            var right = -1
            var top = h
            var bottom = -1
            var count = 0
            var bright = 0
            val distances = DoubleArray(palette.size)
            val ring = (-4..4).flatMap { dy -> (-4..4).filter { dx -> dx * dx + dy * dy <= 16 }.map { it to dy } }
            for (y in 0 until h) for (x in 0 until w) {
                val p = y * w + x
                if (source.channel(p, 3) == 0) continue
                left = min(left, x)
                right = max(right, x)
                top = min(top, y)
                bottom = max(bottom, y)
                if (ring.none { (dx, dy) -> x + dx !in 0 until w || y + dy !in 0 until h ||
                        source.channel(p + dx + dy * w, 3) == 0 }) continue
                val r = source.channel(p, 0)
                val g = source.channel(p, 1)
                val b = source.channel(p, 2)
                count++
                if (minOf(r, g, b) >= 205 || (255 - r) * (255 - r) + (255 - g) * (255 - g) + (255 - b) * (255 - b) < 2500) bright++
                for ((i, color) in palette.withIndex()) {
                    val dr = r - (color shr 16)
                    val dg = g - (color shr 8 and 255)
                    val db = b - (color and 255)
                    distances[i] += sqrt((dr * dr + dg * dg + db * db).toDouble())
                }
            }
            if (right < left) return null
            val tight = Rectangle(left, top, right - left + 1, bottom - top + 1)
            val m = max(4, ceil(max(tight.width, tight.height) * .08).toInt())
            val cw = tight.width + 2 * m
            val ch = tight.height + 2 * m
            // The capture script and Pillow use round-to-even, including an odd amount of padding.
            val scale = SIDE.toDouble() / max(cw, ch)
            val rw = round(cw * scale).toInt().coerceAtLeast(1)
            val rh = round(ch * scale).toInt().coerceAtLeast(1)
            val contrast = palette[distances.indices.maxBy { distances[it] }]
            return HdLayerFrame(source, tight, m, rw, rh, round((SIDE - rw) * .5).toInt(), round((SIDE - rh) * .5).toInt(),
                if (bright >= .02 * count) contrast else WHITE, contrast)
        }

        /** The stored generated material is a standalone drawing, also when exported to another SVG reader. */
        private fun requireLocalDrawing(root: Element) {
            val all = root.getElementsByTagName("*")
            for (i in - 1 until all.length) {
                val node = if (i < 0) root else all.item(i) as Element
                require(node.tagName in definitions || node.tagName in setOf("svg", "g", "path", "rect", "circle",
                    "ellipse", "line", "polyline", "polygon", "use", "stop")) { "Unsupported model drawing element" }
                for (k in node.attributes.length - 1 downTo 0) {
                    val attr = node.attributes.item(k)
                    if (attr.nodeName.startsWith("on", ignoreCase = true)) node.removeAttribute(attr.nodeName)
                    if (attr.nodeName in setOf("href", "xlink:href"))
                        require(attr.nodeValue.startsWith("#")) { "Expected a local model reference" }
                    if (!attr.nodeName.startsWith("xmlns")) requireLocalPaint(attr.nodeValue)
                }
                if (node.tagName == "style") requireLocalPaint(node.textContent)
            }
        }

        private val paintUrl = Regex("""url\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
        private fun requireLocalPaint(value: String) {
            require(!value.contains("@import", ignoreCase = true) && paintUrl.findAll(value).all {
                it.groupValues[1].trim().trim('"', '\'').startsWith("#")
            }) { "Expected local SVG paint" }
        }

        /** Some captures reuse a gradient ID as the name of a later group. Skia binds the last
         * occurrence and paints its users black. Keep the first SVG ID target and name the later group uniquely. */
        private fun disambiguatePaintIds(root: Element): Set<String> {
            val elements = root.getElementsByTagName("*")
            val ids = (0 until elements.length).map { elements.item(it) as Element }
                .filter { it.hasAttribute("id") }.groupBy { it.getAttribute("id") }
            val taken = ids.keys.toMutableSet()
            val ambiguous = ids.filterValues { it.size > 1 }
            for ((id, matches) in ambiguous) {
                require(matches.first().tagName in setOf("linearGradient", "radialGradient") &&
                    matches.drop(1).all { it.tagName == "g" }) { "Ambiguous model SVG identifier" }
                for (group in matches.drop(1)) {
                    var n = 1
                    while (!taken.add(id + "-group-" + n)) n++
                    group.setAttribute("id", id + "-group-" + n)
                }
            }
            return ambiguous.keys
        }

        private fun leaves(root: Element): List<Element> = buildList {
            fun visit(node: Element) {
                when (node.tagName) {
                    in definitions -> Unit
                    "g", "svg" -> children(node).forEach(::visit)
                    else -> add(node)
                }
            }
            children(root).forEach(::visit)
        }

        /** Test one geometric object at a time, in painter order, with its ancestors, paint servers and styles intact. */
        private fun stripBackground(root: Element, rgb: Int, checkpoint: () -> Unit) {
            val original = leaves(root)
            for (leaf in original) {
                checkpoint()
                val probe = root.cloneNode(true) as Element
                val candidates = leaves(probe)
                // Previously accepted prefix elements have already been removed from root.
                candidates.drop(1).forEach { it.parentNode.removeChild(it) }
                val doc = WorkspaceVectorDrawing.parse("<svg/>")
                doc.replaceChild(doc.importNode(probe, true), doc.documentElement)
                val pixels = WorkspaceVectorDrawing.render(WorkspaceVectorDrawing.write(doc), null, SIDE, SIDE)
                var alpha = 0L
                var visible = 0
                var similar = 0
                for (p in 0 until SIDE * SIDE) {
                    val a = pixels.channel(p, 3)
                    alpha += a
                    if (a == 0) continue
                    visible++
                    val error = maxOf(abs(pixels.channel(p, 0) - (rgb shr 16)), abs(pixels.channel(p, 1) - (rgb shr 8 and 255)),
                        abs(pixels.channel(p, 2) - (rgb and 255)))
                    if (error <= 34) similar++
                }
                if (alpha < .97 * 255 * SIDE * SIDE || similar < .95 * visible) break
                leaf.parentNode.removeChild(leaf)
            }
        }
    }
}
