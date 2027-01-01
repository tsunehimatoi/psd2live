/** Parses, normalizes, resolves styles/tokens, tapers paths, and renders canvas SVG vector drawings. */
package io.github.psd2live.application

import io.github.psd2live.core.import.LayerSizeBudget
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.project.DrawingKit
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.awt.geom.AffineTransform
import java.awt.geom.Arc2D
import java.awt.geom.FlatteningPathIterator
import java.awt.geom.Path2D
import java.awt.geom.PathIterator
import java.io.StringReader
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Vector drawings as the renderer reads them. A drawing is SVG whose view box is its place on the canvas, in canvas
 * units; style sheets and custom properties are resolved here before rasterization:
 *
 * - class, element, id and descendant/child rules from the [DrawingKit]'s styles and the drawing's own `<style>` elements
 *   are written into each element's `style`, in specificity order, the element's own style last;
 * - `var(--name)` anywhere in an attribute is the kit colour of that name, or a custom property from `:root`/`svg`;
 * - the kit's definitions join the drawing's `<defs>`, unless the drawing defines the same id;
 * - a path with `data-taper` becomes the filled outline of its stroke, the width along it scaled by the listed
 *   factors (evenly spaced from start to end), so lines can thin in and out as inked lines do;
 * - an `<ellipse>` (or `<circle>`) becomes the same shape as a `<path>`.
 */
object WorkspaceVectorDrawing {
    const val TAPER = "data-taper"
    const val MAX_LENGTH = 4 * 1024 * 1024
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val XLINK_NS = "http://www.w3.org/1999/xlink"
    private val TOKEN = Regex("""var\(\s*--([A-Za-z][A-Za-z0-9_-]*)\s*\)""")
    private val SIMPLE_SELECTOR = Regex("""^(\*|[A-Za-z][\w-]*)?(#[\w-]+)?((?:\.[\w-]+)*)$""")
    private val LENGTH_VALUE = Regex("""^\s*([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)\s*(px|pt|in|cm|mm)?\s*$""", RegexOption.IGNORE_CASE)
    private val BENIGN_DOCTYPE = Regex("""<!DOCTYPE\s+svg(?:\s+(?:PUBLIC|SYSTEM)\s+(?:"[^"]*"|'[^']*')(?:\s+(?:"[^"]*"|'[^']*'))?)?\s*>""", RegexOption.IGNORE_CASE)

    /** A normalised external SVG with its canvas view box and natural pixel dimensions. */
    data class PreparedSvg(
        val svg: String,
        val viewBox: LayerCanvasRect,
        val naturalWidth: Int,
        val naturalHeight: Int,
    )

    /** Removes a UTF-8 BOM and benign `<!DOCTYPE svg ...>` declarations without internal DTD subsets. */
    fun sanitizeXml(raw: String): String {
        val withoutBom = raw.removePrefix("\uFEFF")
        return BENIGN_DOCTYPE.replace(withoutBom, "")
    }

    /** Parses an SVG length into CSS/canvas pixels, ignoring percentage lengths. */
    fun parseLengthPx(raw: String?): Float? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = LENGTH_VALUE.matchEntire(text) ?: return null
        val number = match.groupValues[1].toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return null
        val unit = match.groupValues[2].lowercase()
        val factor = when (unit) {
            "", "px" -> 1f
            "pt" -> 96f / 72f
            "in" -> 96f
            "cm" -> 96f / 2.54f
            "mm" -> 96f / 25.4f
            else -> return null
        }
        return number * factor
    }

    /** Clamps [width] x [height] proportionally into `1..MAX_VECTOR_SIDE` and `<= LayerSizeBudget.MAX_PIXELS`. */
    fun clampRasterSize(width: Float, height: Float): Pair<Int, Int> {
        val w = width.coerceAtLeast(1f)
        val h = height.coerceAtLeast(1f)
        val maxSide = WorkspaceMaterialFiles.MAX_VECTOR_SIDE.toFloat()
        var scale = minOf(1f, maxSide / maxOf(w, h))
        val area = (w * scale).toDouble() * (h * scale).toDouble()
        if (area > LayerSizeBudget.MAX_PIXELS) {
            scale *= sqrt(LayerSizeBudget.MAX_PIXELS.toDouble() / area).toFloat()
        }
        return (w * scale).roundToInt().coerceIn(1, WorkspaceMaterialFiles.MAX_VECTOR_SIDE) to
            (h * scale).roundToInt().coerceIn(1, WorkspaceMaterialFiles.MAX_VECTOR_SIDE)
    }

    /**
     * Normalises an external SVG (e.g. from Unlimited-SVG, Illustrator, Inkscape or Figma):
     * strips BOM/benign DOCTYPE, normalises namespace prefixes, ensures a positive `viewBox`, removes fixed
     * root `width`/`height` so rendering scales cleanly to any resolution, and computes natural pixel size.
     */
    fun prepareExternal(svg: String, modelDrawing: Boolean = false): PreparedSvg {
        val document = parse(svg)
        normalizePrefixes(document)
        val root = document.documentElement
        if (modelDrawing) HdSvgCompatibility.normalize(root)
        normalizeStops(root)
        val explicitW = parseLengthPx(root.getAttribute("width"))
        val explicitH = parseLengthPx(root.getAttribute("height"))
        val existingBox = parseViewBox(root.getAttribute("viewBox"))
        val viewBox = existingBox ?: run {
            val w = explicitW ?: explicitH ?: 512f
            val h = explicitH ?: explicitW ?: 512f
            LayerCanvasRect(0f, 0f, w, h).also {
                root.setAttribute("viewBox", "${fmt(it.left)} ${fmt(it.top)} ${fmt(it.width)} ${fmt(it.height)}")
            }
        }
        val targetW = explicitW ?: explicitH?.let { it * (viewBox.width / viewBox.height) } ?: viewBox.width
        val targetH = explicitH ?: explicitW?.let { it * (viewBox.height / viewBox.width) } ?: viewBox.height
        val (naturalWidth, naturalHeight) = clampRasterSize(targetW, targetH)
        root.removeAttribute("width")
        root.removeAttribute("height")
        root.setAttribute("preserveAspectRatio", "none")
        if (!root.hasAttribute("xmlns")) root.setAttribute("xmlns", SVG_NS)
        if (!root.hasAttribute("xmlns:xlink") && hasXlinkAttributes(root)) root.setAttribute("xmlns:xlink", XLINK_NS)
        return PreparedSvg(write(document), viewBox, naturalWidth, naturalHeight)
    }

    private fun parseViewBox(raw: String): LayerCanvasRect? {
        val box = raw.trim()
        if (box.isEmpty()) return null
        val values = box.split(Regex("[\\s,]+")).map {
            it.toFloatOrNull() ?: throw IllegalArgumentException("viewBox takes four numbers: $box")
        }
        require(values.size == 4 && values.all(Float::isFinite) && values[2] > 0f && values[3] > 0f) {
            "viewBox takes left top width height, the size positive: $box"
        }
        return LayerCanvasRect(values[0], values[1], values[2], values[3])
    }

    /** The drawing's place on the canvas: its view box. */
    fun viewBox(svg: String): LayerCanvasRect {
        val root = parse(svg).documentElement
        return parseViewBox(root.getAttribute("viewBox"))
            ?: throw IllegalArgumentException("A drawing needs a viewBox: its place on the canvas in canvas units, \"left top width height\"")
    }

    /** [svg] made a canvas drawing: its view box stretched over whatever raster it renders to. */
    fun normalized(svg: String): String {
        viewBox(svg)
        val document = parse(svg)
        normalizePrefixes(document)
        val root = document.documentElement
        root.removeAttribute("width"); root.removeAttribute("height")
        root.setAttribute("preserveAspectRatio", "none")
        if (!root.hasAttribute("xmlns")) root.setAttribute("xmlns", SVG_NS)
        if (!root.hasAttribute("xmlns:xlink") && hasXlinkAttributes(root)) root.setAttribute("xmlns:xlink", XLINK_NS)
        return write(document)
    }

    private fun hasXlinkAttributes(root: Element): Boolean = (root.descendants() + root).any { el ->
        val attrs = el.attributes
        (0 until attrs.length).any { attrs.item(it).nodeName.startsWith("xlink:") }
    }

    private fun normalizePrefixes(document: Document) {
        fun visit(element: Element) {
            val tag = element.tagName
            val target = if (tag.contains(':') && tag.substringBefore(':') == "svg") {
                val replacement = document.createElement(tag.substringAfter(':'))
                val attrs = element.attributes
                for (i in 0 until attrs.length) {
                    val attr = attrs.item(i)
                    if (!attr.nodeName.startsWith("xmlns:svg")) {
                        replacement.setAttribute(attr.nodeName, attr.nodeValue)
                    }
                }
                while (element.hasChildNodes()) {
                    replacement.appendChild(element.firstChild)
                }
                element.parentNode.replaceChild(replacement, element)
                replacement
            } else {
                element
            }
            val children = target.childNodes
            val next = ArrayList<Element>(children.length)
            for (i in 0 until children.length) (children.item(i) as? Element)?.let(next::add)
            next.forEach(::visit)
        }
        visit(document.documentElement)
    }

    /**
     * [svg] with [edits] made: each names an element by `id` and sets attributes (a null value removes one); `text`
     * replaces the element's text, for a `<style>` sheet.
     */
    fun patch(svg: String, edits: List<Pair<String, Map<String, String?>>>): String {
        val document = parse(svg)
        val byId = (document.documentElement.descendants() + document.documentElement)
            .mapNotNull { element -> element.getAttribute("id").takeIf { it.isNotEmpty() }?.let { it to element } }.toMap()
        for ((id, attributes) in edits) {
            val element = byId[id] ?: throw IllegalArgumentException("No element with id $id in the drawing")
            for ((name, value) in attributes) when {
                name == "text" -> element.textContent = value.orEmpty()
                value == null -> element.removeAttribute(name)
                else -> {
                    require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_.:-]*")) && name != "id") { "Not an attribute to set: $name" }
                    element.setAttribute(name, value)
                }
            }
        }
        return write(document)
    }

    /** [svg] rendered over [width] x [height] pixels with [kit]. */
    fun render(svg: String, kit: DrawingKit?, width: Int, height: Int): LayerRaster =
        WorkspaceMaterialFiles.rasterize(resolve(svg, kit), width, height)

    /** [svg] with its rules, tokens, kit definitions and tapered strokes resolved, as the renderer reads it. */
    fun resolve(svg: String, kit: DrawingKit?): String {
        val document = parse(svg)
        normalizePrefixes(document)
        val root = document.documentElement
        val elements = root.descendants()
        val sheets = elements.filter { it.tagName == "style" }
        val sheetRules = rules(kit?.styles.orEmpty()) + sheets.flatMap { rules(it.textContent) }
        val rules = sheetRules.filter { !it.isRootVars }
        val localVars = LinkedHashMap<String, String>()
        sheetRules.filter { it.isRootVars }.forEach { rule ->
            rule.declarations.forEach { (k, v) -> if (k.startsWith("--")) localVars[k.removePrefix("--")] = v }
        }
        sheets.forEach { it.parentNode.removeChild(it) }
        kit?.defs?.takeIf { it.isNotBlank() }?.let { addDefinitions(document, it) }
        val all = root.descendants() + root
        if (rules.isNotEmpty()) for (element in all) inlineRules(element, rules)
        val unknown = LinkedHashSet<String>()
        for (element in all) {
            val attributes = element.attributes
            for (index in 0 until attributes.length) {
                val attribute = attributes.item(index)
                if (!attribute.nodeValue.contains("var(")) continue
                attribute.nodeValue = TOKEN.replace(attribute.nodeValue) { match ->
                    val key = match.groupValues[1]
                    kit?.colors?.get(key) ?: localVars[key] ?: match.value.also { unknown += key }
                }
            }
            if (element.tagName in setOf("use", "image", "linearGradient", "radialGradient", "pattern") &&
                element.hasAttribute("href") && !element.hasAttribute("xlink:href")
            ) {
                if (!root.hasAttribute("xmlns:xlink")) root.setAttribute("xmlns:xlink", XLINK_NS)
                element.setAttribute("xlink:href", element.getAttribute("href"))
            }
        }
        require(unknown.isEmpty()) { "Colours not in the drawing kit: ${unknown.joinToString { "--$it" }}; layout_set_drawing_kit adds them" }
        normalizeStops(root)
        for (element in all.filter { it.tagName == "ellipse" || it.tagName == "circle" }) ellipsePath(document, element)
        for (element in root.descendants().filter { it.tagName == "path" && it.hasAttribute(TAPER) }) taper(element)
        return write(document)
    }

    /** Normalises gradient stops without an offset: SVG defaults them to zero and clamps against preceding stops. */
    private fun normalizeStops(root: Element) {
        for (gradient in root.descendants().filter { it.tagName in setOf("linearGradient", "radialGradient") }) {
            var previous = 0.0
            for (i in 0 until gradient.childNodes.length) {
                val stop = gradient.childNodes.item(i) as? Element ?: continue
                if (stop.tagName != "stop") continue
                val raw = stop.getAttribute("offset").trim()
                val value = raw.removeSuffix("%").toDoubleOrNull()?.takeIf(Double::isFinite) ?: 0.0
                previous = (if (raw.endsWith('%')) value / 100 else value).coerceIn(previous, 1.0)
                stop.setAttribute("offset", previous.toString())
            }
        }
    }

    fun parse(svg: String): Document {
        val clean = sanitizeXml(svg)
        require(clean.length <= MAX_LENGTH) { "A drawing is at most ${MAX_LENGTH / 1024 / 1024} MB of SVG" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            isXIncludeAware = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }
        val document = try {
            factory.newDocumentBuilder().apply { setErrorHandler(null) }.parse(org.xml.sax.InputSource(StringReader(clean)))
        } catch (e: org.xml.sax.SAXException) {
            throw IllegalArgumentException("Not well-formed SVG: ${e.message}")
        }
        val rootTag = document.documentElement.tagName.substringAfter(':')
        require(rootTag == "svg") { "A drawing's root element is <svg>" }
        return document
    }

    fun write(document: Document): String = StringWriter().also { out ->
        TransformerFactory.newInstance().newTransformer().apply { setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes") }
            .transform(DOMSource(document), StreamResult(out))
    }.toString()

    fun Element.descendants(): List<Element> {
        val out = ArrayList<Element>()
        fun visit(node: org.w3c.dom.Node) {
            val children = node.childNodes
            for (index in 0 until children.length) (children.item(index) as? Element)?.let { out += it; visit(it) }
        }
        visit(this)
        return out
    }

    class SimpleSelector(val tag: String?, val id: String?, val classes: Set<String>) {
        val specificity = (if (id != null) 100 else 0) + classes.size * 10 + (if (tag != null) 1 else 0)
        fun matches(element: Element): Boolean = (tag == null || element.tagName == tag) &&
            (id == null || element.getAttribute("id") == id) &&
            (classes.isEmpty() || element.getAttribute("class").split(Regex("\\s+")).toSet().containsAll(classes))
    }

    data class SelectorPart(val simple: SimpleSelector, val directChild: Boolean)

    /** One rule of a style sheet: a compound or descendant/child selector of element, id and class parts. */
    class Rule(val chain: List<SelectorPart>, val declarations: List<Pair<String, String>>, val order: Int, val isRootVars: Boolean = false) {
        val specificity = chain.sumOf { it.simple.specificity }
        fun matches(element: Element): Boolean {
            if (chain.isEmpty()) return false
            if (!chain.last().simple.matches(element)) return false
            var current: org.w3c.dom.Node? = element
            for (i in chain.lastIndex - 1 downTo 0) {
                val mustBeDirect = chain[i + 1].directChild
                val target = chain[i].simple
                var ancestor = current?.parentNode
                if (mustBeDirect) {
                    if (ancestor !is Element || !target.matches(ancestor)) return false
                    current = ancestor
                } else {
                    while (ancestor is Element && !target.matches(ancestor)) ancestor = ancestor.parentNode
                    if (ancestor !is Element) return false
                    current = ancestor
                }
            }
            return true
        }
    }

    private fun parseSimpleSelector(raw: String): SimpleSelector {
        val parts = SIMPLE_SELECTOR.matchEntire(raw)
            ?: throw IllegalArgumentException("Style rules take element, #id and .class selectors: $raw")
        val tag = parts.groupValues[1].takeIf { it.isNotEmpty() && it != "*" }
        return SimpleSelector(
            tag,
            parts.groupValues[2].removePrefix("#").ifEmpty { null },
            parts.groupValues[3].split('.').filter { it.isNotEmpty() }.toSet(),
        )
    }

    fun rules(sheet: String): List<Rule> {
        val stripped = stripAtRules(sheet.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " "))
        val out = ArrayList<Rule>()
        val block = Regex("([^{}]+)\\{([^{}]*)\\}")
        var consumed = 0
        for (match in block.findAll(stripped)) {
            require(stripped.substring(consumed, match.range.first).isBlank()) {
                "Unsupported style sheet text: ${stripped.substring(consumed, match.range.first).trim().take(60)}"
            }
            consumed = match.range.last + 1
            val declarations = declarations(match.groupValues[2])
            for (selector in match.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                if (selector == ":root") {
                    out += Rule(emptyList(), declarations, out.size, isRootVars = true)
                    continue
                }
                val chain = parseSelectorChain(selector)
                val isRoot = chain.size == 1 && chain[0].simple.tag == "svg" && chain[0].simple.id == null && chain[0].simple.classes.isEmpty() &&
                    declarations.any { it.first.startsWith("--") }
                if (isRoot) {
                    out += Rule(emptyList(), declarations.filter { it.first.startsWith("--") }, out.size, isRootVars = true)
                }
                val normalDecls = declarations.filterNot { it.first.startsWith("--") }
                if (normalDecls.isNotEmpty()) out += Rule(chain, normalDecls, out.size)
            }
        }
        require(stripped.substring(consumed).isBlank()) {
            "Unsupported style sheet text: ${stripped.substring(consumed).trim().take(60)}"
        }
        return out
    }

    private fun parseSelectorChain(selector: String): List<SelectorPart> {
        val normalized = selector.replace(Regex("\\s*>\\s*"), " > ").trim()
        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val chain = ArrayList<SelectorPart>()
        var direct = false
        for (token in tokens) {
            if (token == ">") {
                require(chain.isNotEmpty() && !direct) { "Unsupported style sheet selector: $selector" }
                direct = true
            } else {
                chain += SelectorPart(parseSimpleSelector(token), direct)
                direct = false
            }
        }
        require(chain.isNotEmpty() && !direct) { "Unsupported style sheet selector: $selector" }
        return chain
    }

    /** Drops CSS `@charset`/`@import` statements and `@font-face`/`@keyframes`/`@media` blocks from external SVGs. */
    private fun stripAtRules(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '@') {
                var j = i + 1
                while (j < text.length && text[j] != '{' && text[j] != ';') j++
                if (j >= text.length) break
                if (text[j] == ';') {
                    i = j + 1
                    continue
                }
                var depth = 1
                j++
                while (j < text.length && depth > 0) {
                    when (text[j]) {
                        '{' -> depth++
                        '}' -> depth--
                    }
                    j++
                }
                i = j
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    fun declarations(text: String): List<Pair<String, String>> = text.split(';').mapNotNull { part ->
        val colon = part.indexOf(':')
        if (part.isBlank()) null else {
            require(colon > 0) { "A style declaration is name: value: ${part.trim()}" }
            part.substring(0, colon).trim().lowercase() to part.substring(colon + 1).trim()
        }
    }

    fun inlineRulesForSplit(element: Element, rules: List<Rule>) = inlineRules(element, rules)

    private fun inlineRules(element: Element, rules: List<Rule>) {
        val matched = rules.filter { it.matches(element) }.sortedWith(compareBy({ it.specificity }, { it.order }))
        if (matched.isEmpty()) return
        val style = LinkedHashMap<String, String>()
        matched.forEach { rule -> rule.declarations.forEach { (name, value) -> style.remove(name); style[name] = value } }
        declarations(element.getAttribute("style")).forEach { (name, value) -> style.remove(name); style[name] = value }
        element.setAttribute("style", style.entries.joinToString(";") { "${it.key}:${it.value}" })
    }

    private fun addDefinitions(document: Document, defs: String) {
        val kit = try {
            parse("<svg xmlns=\"$SVG_NS\" xmlns:xlink=\"http://www.w3.org/1999/xlink\">$defs</svg>")
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("The drawing kit's defs are not well-formed SVG: ${e.message}")
        }
        val root = document.documentElement
        val ids = root.descendants().mapNotNullTo(HashSet()) { element -> element.getAttribute("id").takeIf { it.isNotEmpty() } }
        val holder = document.createElement("defs")
        val children = kit.documentElement.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index) as? Element ?: continue
            if (child.getAttribute("id").let { it.isNotEmpty() && it in ids }) continue
            holder.appendChild(document.importNode(child, true))
        }
        if (holder.hasChildNodes()) root.insertBefore(holder, root.firstChild)
    }

    /** [element], an ellipse or circle, replaced by a path of two arcs with its other attributes. */
    private fun ellipsePath(document: Document, element: Element) {
        fun number(name: String) = element.getAttribute(name).removeSuffix("px").trim().toFloatOrNull()
        val cx = number("cx") ?: 0f; val cy = number("cy") ?: 0f
        val r = number("r")
        val rx = r ?: number("rx") ?: number("ry") ?: 0f
        val ry = r ?: number("ry") ?: rx
        val path = document.createElement("path")
        val attributes = element.attributes
        for (index in 0 until attributes.length) {
            val attribute = attributes.item(index)
            if (attribute.nodeName !in setOf("cx", "cy", "rx", "ry", "r")) path.setAttribute(attribute.nodeName, attribute.nodeValue)
        }
        if (rx > 0f && ry > 0f) path.setAttribute("d", "M${fmt(cx - rx)} ${fmt(cy)}A${fmt(rx)} ${fmt(ry)} 0 1 0 ${fmt(cx + rx)} ${fmt(cy)}" +
            "A${fmt(rx)} ${fmt(ry)} 0 1 0 ${fmt(cx - rx)} ${fmt(cy)}Z")
        while (element.hasChildNodes()) path.appendChild(element.firstChild)
        element.parentNode.replaceChild(path, element)
    }

    /** The value of presentation property [name] on [element] or the nearest ancestor setting it, style before attribute. */
    private fun property(element: Element, name: String): String? {
        var node: org.w3c.dom.Node? = element
        while (node is Element) {
            declarations(node.getAttribute("style")).lastOrNull { it.first == name }?.let { return it.second }
            node.getAttribute(name).takeIf { it.isNotEmpty() }?.let { return it }
            node = node.parentNode
        }
        return null
    }

    private fun taper(element: Element) {
        val profile = element.getAttribute(TAPER).split(Regex("[\\s,]+")).filter { it.isNotEmpty() }.map {
            it.toFloatOrNull()?.takeIf { value -> value.isFinite() && value in 0f..16f } ?: throw IllegalArgumentException("$TAPER takes width factors 0..16: ${element.getAttribute(TAPER)}")
        }
        require(profile.isNotEmpty()) { "$TAPER takes at least one width factor" }
        val paint = property(element, "stroke")?.takeIf { it != "none" } ?: throw IllegalArgumentException("A tapered path needs a stroke colour")
        val width = property(element, "stroke-width")?.removeSuffix("px")?.toFloatOrNull()?.takeIf { it > 0f && it.isFinite() } ?: 1f
        val outline = taperOutline(element.getAttribute("d"), width, profile.toFloatArray())
        val style = LinkedHashMap<String, String>()
        declarations(element.getAttribute("style")).forEach { (name, value) -> style[name] = value }
        val opacity = property(element, "stroke-opacity")
        listOf("stroke-width", "stroke-opacity", "stroke-linecap", "stroke-linejoin", "stroke-dasharray").forEach { style.remove(it); element.removeAttribute(it) }
        style["fill"] = paint; style["stroke"] = "none"; style["fill-rule"] = "nonzero"
        opacity?.let { style["fill-opacity"] = it } ?: style.remove("fill-opacity")
        element.removeAttribute("fill"); element.removeAttribute("stroke"); element.removeAttribute(TAPER)
        element.setAttribute("style", style.entries.joinToString(";") { "${it.key}:${it.value}" })
        element.setAttribute("d", outline)
    }

    /** The outline of a stroke along [d], [width] wide scaled by [profile] from start to end of each subpath. */
    fun taperOutline(d: String, width: Float, profile: FloatArray): String {
        val path = try {
            parseSvgPath(d)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Not SVG path data: ${d.take(60)}")
        }
        val out = StringBuilder()
        fun factor(t: Float): Float {
            if (profile.size == 1) return profile[0]
            val position = t.coerceIn(0f, 1f) * (profile.size - 1)
            val index = floor(position).toInt().coerceAtMost(profile.size - 2)
            val fraction = position - index
            return profile[index] + (profile[index + 1] - profile[index]) * fraction
        }
        fun emit(points: List<FloatArray>) {
            points.forEachIndexed { index, point -> out.append(if (index == 0) "M" else "L").append(fmt(point[0])).append(' ').append(fmt(point[1])) }
            out.append('Z')
        }
        for (contour in flattenContours(path)) {
            val length = contour.totalLength
            if (length <= 0f) continue
            val step = (width / 4f).coerceIn(0.05f, 1f).coerceAtLeast(length / 4000f)
            val count = ceil(length / step).toInt().coerceIn(2, 4000)
            val left = ArrayList<FloatArray>(count + 1)
            val right = ArrayList<FloatArray>(count + 1)
            for (index in 0..count) {
                val t = index.toFloat() / count
                val distance = (length * t).coerceIn(0f, length)
                val sample = contour.sampleAt(distance) ?: continue
                val nx = -sample.tangentY
                val ny = sample.tangentX
                val half = width * factor(t) / 2f
                left += floatArrayOf(sample.x + nx * half, sample.y + ny * half)
                right += floatArrayOf(sample.x - nx * half, sample.y - ny * half)
            }
            if (left.size < 2) continue
            if (contour.closed) {
                emit(left)
                emit(right.reversed())
            } else {
                emit(left + right.reversed())
            }
        }
        return out.toString()
    }

    private class PathSample(val x: Float, val y: Float, val tangentX: Float, val tangentY: Float)

    private class FlattenedContour(
        private val xs: FloatArray,
        private val ys: FloatArray,
        private val cumDist: FloatArray,
        val closed: Boolean,
    ) {
        val totalLength: Float get() = if (cumDist.isEmpty()) 0f else cumDist.last()

        fun sampleAt(distance: Float): PathSample? {
            if (xs.size < 2 || totalLength <= 0f) return null
            val target = distance.coerceIn(0f, totalLength)
            var lo = 0
            var hi = cumDist.lastIndex - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (cumDist[mid] <= target) lo = mid else hi = mid - 1
            }
            var seg = lo
            while (seg < cumDist.lastIndex && cumDist[seg + 1] - cumDist[seg] <= 1e-7f) seg++
            if (seg >= cumDist.lastIndex) {
                seg = cumDist.lastIndex - 1
                while (seg > 0 && cumDist[seg + 1] - cumDist[seg] <= 1e-7f) seg--
            }
            val segLen = cumDist[seg + 1] - cumDist[seg]
            if (segLen <= 1e-7f) return null
            val frac = ((target - cumDist[seg]) / segLen).coerceIn(0f, 1f)
            val dx = xs[seg + 1] - xs[seg]
            val dy = ys[seg + 1] - ys[seg]
            val norm = hypot(dx, dy).takeIf { it > 0f } ?: return null
            return PathSample(xs[seg] + dx * frac, ys[seg] + dy * frac, dx / norm, dy / norm)
        }
    }

    private fun flattenContours(path: Path2D.Float): List<FlattenedContour> {
        val contours = ArrayList<FlattenedContour>()
        val iter = FlatteningPathIterator(path.getPathIterator(null), 0.1)
        val coords = FloatArray(6)
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        fun finish(closed: Boolean) {
            if (xs.size >= 2) {
                val n = xs.size
                val cum = FloatArray(n)
                var acc = 0f
                for (i in 1 until n) {
                    acc += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
                    cum[i] = acc
                }
                contours += FlattenedContour(xs.toFloatArray(), ys.toFloatArray(), cum, closed)
            }
            xs.clear()
            ys.clear()
        }
        while (!iter.isDone) {
            when (iter.currentSegment(coords)) {
                PathIterator.SEG_MOVETO -> {
                    finish(closed = false)
                    xs += coords[0]
                    ys += coords[1]
                }
                PathIterator.SEG_LINETO -> {
                    xs += coords[0]
                    ys += coords[1]
                }
                PathIterator.SEG_CLOSE -> {
                    if (xs.isNotEmpty()) {
                        val sx = xs[0]
                        val sy = ys[0]
                        if (hypot(sx - xs.last(), sy - ys.last()) > 1e-5f) {
                            xs += sx
                            ys += sy
                        }
                    }
                    finish(closed = true)
                }
            }
            iter.next()
        }
        finish(closed = false)
        return contours
    }

    /** Parses an SVG path `d` string into a [Path2D.Float], supporting all standard SVG 1.1 commands. */
    private fun parseSvgPath(d: String): Path2D.Float {
        val path = Path2D.Float()
        var pos = 0
        val len = d.length
        fun skipSeparators() {
            while (pos < len && (d[pos].isWhitespace() || d[pos] == ',')) pos++
        }
        fun isCommand(ch: Char) = ch in "MmLlHhVvCcSsQqTtAaZz"
        fun nextFloat(): Float {
            skipSeparators()
            require(pos < len) { "Unexpected end of path" }
            val start = pos
            if (d[pos] == '+' || d[pos] == '-') pos++
            var sawDigit = false
            while (pos < len && d[pos] in '0'..'9') { sawDigit = true; pos++ }
            if (pos < len && d[pos] == '.') {
                pos++
                while (pos < len && d[pos] in '0'..'9') { sawDigit = true; pos++ }
            }
            require(sawDigit) { "Invalid number in path" }
            if (pos < len && (d[pos] == 'e' || d[pos] == 'E')) {
                val expPos = pos
                pos++
                if (pos < len && (d[pos] == '+' || d[pos] == '-')) pos++
                var expDigit = false
                while (pos < len && d[pos] in '0'..'9') { expDigit = true; pos++ }
                if (!expDigit) pos = expPos
            }
            return d.substring(start, pos).toFloatOrNull()?.takeIf(Float::isFinite)
                ?: throw IllegalArgumentException("Invalid number in path")
        }
        fun nextFlag(): Boolean {
            skipSeparators()
            require(pos < len && (d[pos] == '0' || d[pos] == '1')) { "Invalid arc flag in path" }
            return d[pos++] == '1'
        }
        fun hasMoreNumbers(): Boolean {
            skipSeparators()
            if (pos >= len) return false
            val ch = d[pos]
            return ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'
        }

        var cx = 0f
        var cy = 0f
        var sx = 0f
        var sy = 0f
        var prevCtrlX = 0f
        var prevCtrlY = 0f
        var prevCmd = '\u0000'
        var cmd = '\u0000'

        skipSeparators()
        if (pos >= len) return path
        require(isCommand(d[pos])) { "Path must start with a command" }

        while (true) {
            skipSeparators()
            if (pos >= len) break
            if (isCommand(d[pos])) {
                cmd = d[pos++]
            } else {
                require(cmd != '\u0000') { "Missing path command" }
            }
            val rel = cmd.isLowerCase()
            when (cmd) {
                'M', 'm' -> {
                    val nx = nextFloat() + if (rel && prevCmd != '\u0000') cx else 0f
                    val ny = nextFloat() + if (rel && prevCmd != '\u0000') cy else 0f
                    path.moveTo(nx, ny)
                    cx = nx; cy = ny; sx = nx; sy = ny
                    prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                    cmd = if (rel) 'l' else 'L'
                }
                'L', 'l' -> {
                    do {
                        val nx = nextFloat() + if (rel) cx else 0f
                        val ny = nextFloat() + if (rel) cy else 0f
                        path.lineTo(nx, ny)
                        cx = nx; cy = ny
                    } while (hasMoreNumbers())
                    prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                }
                'H', 'h' -> {
                    do {
                        val nx = nextFloat() + if (rel) cx else 0f
                        path.lineTo(nx, cy)
                        cx = nx
                    } while (hasMoreNumbers())
                    prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                }
                'V', 'v' -> {
                    do {
                        val ny = nextFloat() + if (rel) cy else 0f
                        path.lineTo(cx, ny)
                        cy = ny
                    } while (hasMoreNumbers())
                    prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                }
                'C', 'c' -> {
                    do {
                        val x1 = nextFloat() + if (rel) cx else 0f
                        val y1 = nextFloat() + if (rel) cy else 0f
                        val x2 = nextFloat() + if (rel) cx else 0f
                        val y2 = nextFloat() + if (rel) cy else 0f
                        val x = nextFloat() + if (rel) cx else 0f
                        val y = nextFloat() + if (rel) cy else 0f
                        path.curveTo(x1, y1, x2, y2, x, y)
                        prevCtrlX = x2; prevCtrlY = y2; cx = x; cy = y
                        prevCmd = cmd
                    } while (hasMoreNumbers())
                }
                'S', 's' -> {
                    do {
                        val x1 = if (prevCmd in "CcSs") 2f * cx - prevCtrlX else cx
                        val y1 = if (prevCmd in "CcSs") 2f * cy - prevCtrlY else cy
                        val x2 = nextFloat() + if (rel) cx else 0f
                        val y2 = nextFloat() + if (rel) cy else 0f
                        val x = nextFloat() + if (rel) cx else 0f
                        val y = nextFloat() + if (rel) cy else 0f
                        path.curveTo(x1, y1, x2, y2, x, y)
                        prevCtrlX = x2; prevCtrlY = y2; cx = x; cy = y
                        prevCmd = cmd
                    } while (hasMoreNumbers())
                }
                'Q', 'q' -> {
                    do {
                        val x1 = nextFloat() + if (rel) cx else 0f
                        val y1 = nextFloat() + if (rel) cy else 0f
                        val x = nextFloat() + if (rel) cx else 0f
                        val y = nextFloat() + if (rel) cy else 0f
                        path.quadTo(x1, y1, x, y)
                        prevCtrlX = x1; prevCtrlY = y1; cx = x; cy = y
                        prevCmd = cmd
                    } while (hasMoreNumbers())
                }
                'T', 't' -> {
                    do {
                        val x1 = if (prevCmd in "QqTt") 2f * cx - prevCtrlX else cx
                        val y1 = if (prevCmd in "QqTt") 2f * cy - prevCtrlY else cy
                        val x = nextFloat() + if (rel) cx else 0f
                        val y = nextFloat() + if (rel) cy else 0f
                        path.quadTo(x1, y1, x, y)
                        prevCtrlX = x1; prevCtrlY = y1; cx = x; cy = y
                        prevCmd = cmd
                    } while (hasMoreNumbers())
                }
                'A', 'a' -> {
                    do {
                        val rx = nextFloat()
                        val ry = nextFloat()
                        val angle = nextFloat()
                        val largeArc = nextFlag()
                        val sweep = nextFlag()
                        val x = nextFloat() + if (rel) cx else 0f
                        val y = nextFloat() + if (rel) cy else 0f
                        appendSvgArc(path, cx.toDouble(), cy.toDouble(), rx.toDouble(), ry.toDouble(),
                            angle.toDouble(), largeArc, sweep, x.toDouble(), y.toDouble())
                        cx = x; cy = y
                        prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                    } while (hasMoreNumbers())
                }
                'Z', 'z' -> {
                    path.closePath()
                    cx = sx; cy = sy
                    prevCtrlX = cx; prevCtrlY = cy; prevCmd = cmd
                }
            }
        }
        return path
    }

    /** Appends an SVG elliptical arc from ([x0], [y0]) to ([x], [y]) using W3C SVG 1.1 F.6.5/F.6.6. */
    private fun appendSvgArc(
        path: Path2D.Float,
        x0: Double,
        y0: Double,
        rxIn: Double,
        ryIn: Double,
        xAxisRotationDeg: Double,
        largeArc: Boolean,
        sweep: Boolean,
        x: Double,
        y: Double,
    ) {
        if (x0 == x && y0 == y) return
        var rx = abs(rxIn)
        var ry = abs(ryIn)
        if (rx == 0.0 || ry == 0.0) {
            path.lineTo(x.toFloat(), y.toFloat())
            return
        }
        val phi = Math.toRadians(xAxisRotationDeg)
        val cosPhi = cos(phi)
        val sinPhi = sin(phi)
        val dx2 = (x0 - x) / 2.0
        val dy2 = (y0 - y) / 2.0
        val x1p = cosPhi * dx2 + sinPhi * dy2
        val y1p = -sinPhi * dx2 + cosPhi * dy2
        val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1.0) {
            val s = sqrt(lambda)
            rx *= s
            ry *= s
        }
        val rxSq = rx * rx
        val rySq = ry * ry
        val x1pSq = x1p * x1p
        val y1pSq = y1p * y1p
        val num = (rxSq * rySq - rxSq * y1pSq - rySq * x1pSq).coerceAtLeast(0.0)
        val den = rxSq * y1pSq + rySq * x1pSq
        val factor = if (den == 0.0) 0.0 else sqrt(num / den) * if (largeArc == sweep) -1.0 else 1.0
        val cxp = factor * (rx * y1p) / ry
        val cyp = factor * -(ry * x1p) / rx
        val cx = cosPhi * cxp - sinPhi * cyp + (x0 + x) / 2.0
        val cy = sinPhi * cxp + cosPhi * cyp + (y0 + y) / 2.0

        fun vecAngle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val dot = ux * vx + uy * vy
            val mag = hypot(ux, uy) * hypot(vx, vy)
            val cosVal = (if (mag == 0.0) 1.0 else dot / mag).coerceIn(-1.0, 1.0)
            return if (ux * vy - uy * vx < 0.0) -acos(cosVal) else acos(cosVal)
        }
        val ux = (x1p - cxp) / rx
        val uy = (y1p - cyp) / ry
        val vx = (-x1p - cxp) / rx
        val vy = (-y1p - cyp) / ry
        val theta1 = vecAngle(1.0, 0.0, ux, uy)
        var dTheta = vecAngle(ux, uy, vx, vy)
        if (!sweep && dTheta > 0.0) dTheta -= 2.0 * PI
        if (sweep && dTheta < 0.0) dTheta += 2.0 * PI

        val arc = Arc2D.Double(
            cx - rx, cy - ry, 2.0 * rx, 2.0 * ry,
            -Math.toDegrees(theta1), -Math.toDegrees(dTheta), Arc2D.OPEN,
        )
        val shape = if (xAxisRotationDeg == 0.0) arc else AffineTransform.getRotateInstance(phi, cx, cy).createTransformedShape(arc)
        path.append(shape, true)
    }

    private fun fmt(value: Float): String {
        val rounded = (value * 1000f).roundToInt() / 1000.0
        return if (rounded == floor(rounded)) rounded.toLong().toString() else rounded.toString()
    }
}
