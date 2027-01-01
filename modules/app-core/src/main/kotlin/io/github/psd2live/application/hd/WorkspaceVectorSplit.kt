/** Inspects and splits composite SVG drawings into independent sub-SVGs with shared canvas coordinates. */
package io.github.psd2live.application

import io.github.psd2live.application.WorkspaceVectorDrawing.descendants
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import org.w3c.dom.Document
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Inspects and splits a composite vector SVG drawing into independent sub-SVGs that share exact canvas coordinates
 * and keep `DrawingKit` token bindings.
 */
object WorkspaceVectorSplit {
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val XLINK_NS = "http://www.w3.org/1999/xlink"

    private val NON_DRAWABLE_TAGS = setOf(
        "defs", "style", "metadata", "title", "desc",
        "clipPath", "mask", "pattern", "linearGradient", "radialGradient",
        "filter", "symbol", "marker", "script", "animate", "animateTransform", "set",
    )
    private val CONTAINER_TAGS = setOf("g", "a", "switch")
    private val LEAF_DRAWABLE_TAGS = setOf(
        "path", "rect", "circle", "ellipse", "line", "polyline", "polygon", "use", "text", "image",
    )
    private val INHERITABLE_GROUP_ATTRS = listOf(
        "transform", "opacity", "clip-path", "mask", "filter",
        "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-opacity",
        "stroke-linecap", "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "stroke-miterlimit",
        "color", "font-family", "font-size", "font-weight", "font-style", "text-anchor",
        "style",
    )
    private val URL_REF = Regex("""url\(\s*#([A-Za-z_][\w.:-]*)\s*\)""")

    data class SvgPartSummary(
        val index: Int,
        val id: String?,
        val tag: String,
        val name: String,
        val childCount: Int,
    )

    data class PartSpec(
        val id: String? = null,
        val name: String? = null,
        val elements: List<String>,
        val tags: Set<String> = emptySet(),
    )

    data class SplitPart(
        val id: String?,
        val name: String,
        val tags: Set<String>,
        val svg: String,
        val viewBox: LayerCanvasRect,
        val placement: LayerCanvasRect?,
        val raster: LayerRaster,
    )

    /** Lists candidate top-level drawable groups/elements of [svg], unwrapping single-child `<g>` wrappers. */
    fun inspectParts(svg: String): List<SvgPartSummary> = inspectParts(svg, namedGroupsOnly = false)

    /** Explicitly labelled drawable groups available to the artist in the split dialog. */
    fun namedGroups(svg: String): List<SvgPartSummary> = inspectParts(svg, namedGroupsOnly = true)

    private fun inspectParts(svg: String, namedGroupsOnly: Boolean): List<SvgPartSummary> {
        val prepared = WorkspaceVectorDrawing.prepareExternal(svg)
        val document = WorkspaceVectorDrawing.parse(prepared.svg)
        val unwrapped = unwrapSingleGroup(document.documentElement)
        val children = visibleDrawableChildren(unwrapped)
        return children.mapIndexedNotNull { index, element ->
            val name = explicitName(element)
            if (namedGroupsOnly && (element.tagName != "g" || name == null)) return@mapIndexedNotNull null
            SvgPartSummary(
                index = index,
                id = element.getAttribute("id").takeIf { it.isNotBlank() },
                tag = element.tagName,
                name = name ?: fallbackName(element, index),
                childCount = visibleDrawableChildren(element).size,
            )
        }
    }

    /**
     * Splits [svg] into independent vector parts rendered at [density] texture pixels per canvas unit.
     *
     * Without [requestedParts], only a drawing composed entirely of named top-level groups can be split.
     * When [requestedParts] is provided, extracts each requested element set in document order and optionally keeps
     * uncovered drawable elements in a `"remainder"` part.
     */
    fun split(
        svg: String,
        kit: DrawingKit?,
        mode: String = "groups",
        requestedParts: List<PartSpec>? = null,
        keepRemainder: Boolean = false,
        cropToBounds: Boolean = true,
        density: Float = 1f,
        basePlacement: LayerCanvasRect? = null,
        checkCancelled: () -> Unit = {},
    ): List<SplitPart> {
        require(mode in setOf("groups", "elements")) { "SVG split mode must be groups or elements" }
        require(density.isFinite() && density in WorkspaceDrawingEdits.MIN_DENSITY..WorkspaceDrawingEdits.MAX_DENSITY) {
            "density must lie in ${WorkspaceDrawingEdits.MIN_DENSITY}..${WorkspaceDrawingEdits.MAX_DENSITY}"
        }
        val prepared = WorkspaceVectorDrawing.prepareExternal(svg)
        val rootBox = prepared.viewBox
        val document = WorkspaceVectorDrawing.parse(prepared.svg)
        val root = document.documentElement

        // Inline CSS rules from the SVG's own <style> blocks into element style attributes so split parts stay self-contained
        // while still keeping var(--name) tokens unresolved for DrawingKit.
        val styleSheets = root.descendants().filter { it.tagName == "style" }
        val sheetRules = styleSheets.flatMap { WorkspaceVectorDrawing.rules(it.textContent) }
        val normalRules = sheetRules.filter { !it.isRootVars }
        val rootVarCss = sheetRules.filter { it.isRootVars }.flatMap { it.declarations }
            .joinToString(";") { "${it.first}:${it.second}" }
        styleSheets.forEach { it.parentNode?.removeChild(it) }
        if (normalRules.isNotEmpty()) {
            for (el in root.descendants() + root) {
                WorkspaceVectorDrawing.inlineRulesForSplit(el, normalRules)
            }
        }

        // Index all definitions with id across the document for transitive <defs> pruning.
        val defsById = LinkedHashMap<String, Element>()
        for (el in root.descendants()) {
            val id = el.getAttribute("id")
            if (id.isNotBlank() && isDefinitionOrInsideDefs(el)) {
                defsById.putIfAbsent(id, el)
            }
        }
        val allById = root.descendants()
            .mapNotNull { el -> el.getAttribute("id").takeIf { it.isNotBlank() }?.let { it to el } }
            .toMap()

        val unwrapped = unwrapSingleGroup(root)
        val topCandidates = visibleDrawableChildren(unwrapped)

        val candidates: List<CandidateGroup> = if (!requestedParts.isNullOrEmpty()) {
            buildExplicitCandidates(root, topCandidates, allById, requestedParts, keepRemainder)
        } else {
            require(mode == "groups" && topCandidates.all { it.tagName == "g" && explicitName(it) != null }) {
                "Select explicit authored parts. Ungrouped drawing elements are available in the paint order preview."
            }
            topCandidates.mapIndexed { index, el ->
                CandidateGroup(null, elementName(el, index), emptySet(), listOf(el), skipEmpty = true)
            }
        }

        require(candidates.isNotEmpty()) { "SVG contains no drawable parts to split" }
        if (requestedParts.isNullOrEmpty()) {
            require(candidates.size >= 2) { "SVG has only one drawable part; nothing to split in $mode mode" }
        }

        val out = ArrayList<SplitPart>(candidates.size)
        for (candidate in candidates) {
            checkCancelled()
            val rawPartSvg = buildSubSvg(root, rootBox, candidate.elements, defsById, rootVarCss)
            val subViewBox = if (!cropToBounds) rootBox else {
                tightViewBox(rawPartSvg, rootBox, kit, checkCancelled) ?: run {
                    if (candidate.skipEmpty) continue
                    throw IllegalArgumentException("Part \"${candidate.name}\" has no visible pixels")
                }
            }
            val croppedSvg = if (subViewBox == rootBox) rawPartSvg else replaceViewBox(rawPartSvg, subViewBox)
            val placement = basePlacement?.let { base ->
                LayerCanvasRect(
                    base.left + (subViewBox.left - rootBox.left) / rootBox.width * base.width,
                    base.top + (subViewBox.top - rootBox.top) / rootBox.height * base.height,
                    subViewBox.width / rootBox.width * base.width,
                    subViewBox.height / rootBox.height * base.height,
                )
            }
            val targetSpanW = placement?.width ?: subViewBox.width
            val targetSpanH = placement?.height ?: subViewBox.height
            val (renderW, renderH) = WorkspaceVectorDrawing.clampRasterSize(targetSpanW * density, targetSpanH * density)
            val raster = WorkspaceVectorDrawing.render(croppedSvg, kit, renderW, renderH)
            out += SplitPart(candidate.id, candidate.name, candidate.tags, croppedSvg, subViewBox, placement, raster)
        }
        require(out.isNotEmpty()) { "All candidate SVG parts were empty" }
        if (requestedParts.isNullOrEmpty()) {
            require(out.size >= 2) { "SVG has only one visible part; nothing to split in $mode mode" }
        }
        return out
    }

    private class CandidateGroup(
        val id: String?,
        val name: String,
        val tags: Set<String>,
        val elements: List<Element>,
        val skipEmpty: Boolean,
    )

    private fun buildExplicitCandidates(
        root: Element,
        topCandidates: List<Element>,
        allById: Map<String, Element>,
        requested: List<PartSpec>,
        keepRemainder: Boolean,
    ): List<CandidateGroup> {
        val allLeaves = collectLeaves(root)
        val leafOrder = allLeaves.withIndex().associate { (i, el) -> el to i }
        val coveredLeaves = LinkedHashSet<Element>()
        val result = ArrayList<CandidateGroup>(requested.size + 1)

        requested.forEachIndexed { idx, spec ->
            require(spec.elements.isNotEmpty()) { "parts[$idx] must name at least one element" }
            val matched = LinkedHashSet<Element>()
            for (selector in spec.elements) {
                val resolved = if (selector.startsWith("@")) {
                    val pos = selector.removePrefix("@").toIntOrNull()
                        ?: throw IllegalArgumentException("parts[$idx]: invalid index selector $selector")
                    topCandidates.getOrNull(pos)
                        ?: throw IllegalArgumentException("parts[$idx]: index $selector is out of range (0..${topCandidates.lastIndex})")
                } else {
                    val targetId = selector.removePrefix("#")
                    allById[targetId]
                        ?: throw IllegalArgumentException("parts[$idx]: element not found: $selector")
                }
                require(!isDefinitionOrInsideDefs(resolved)) { "parts[$idx]: $selector is inside <defs>, not a drawable element" }
                matched += resolved
            }
            // Drop elements already covered by an ancestor in the same part; order by document order.
            val topMatched = matched.filter { el ->
                var p = el.parentNode
                var hasSelectedAncestor = false
                while (p is Element && p !== root) {
                    if (p in matched) {
                        hasSelectedAncestor = true
                        break
                    }
                    p = p.parentNode
                }
                !hasSelectedAncestor
            }.sortedBy { firstLeafOrder(it, leafOrder) }

            topMatched.forEach { el -> coveredLeaves += collectLeaves(el) }
            val fallbackName = spec.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: topMatched.firstOrNull()?.let { elementName(it, idx) }
                ?: "part ${idx + 1}"
            result += CandidateGroup(spec.id, fallbackName, spec.tags, topMatched, skipEmpty = false)
        }

        if (keepRemainder) {
            val remaining = allLeaves.filter { it !in coveredLeaves }
            if (remaining.isNotEmpty()) {
                result += CandidateGroup(null, "remainder", emptySet(), remaining, skipEmpty = true)
            }
        }
        return result
    }

    private fun firstLeafOrder(element: Element, leafOrder: Map<Element, Int>): Int {
        leafOrder[element]?.let { return it }
        val leaves = collectLeaves(element)
        return leaves.minOfOrNull { leafOrder[it] ?: Int.MAX_VALUE } ?: Int.MAX_VALUE
    }

    private fun unwrapSingleGroup(root: Element): Element {
        var current = root
        while (true) {
            val children = visibleDrawableChildren(current)
            if (children.size == 1 && children[0].tagName == "g") {
                current = children[0]
            } else {
                return current
            }
        }
    }

    private fun visibleDrawableChildren(parent: Element): List<Element> {
        val out = ArrayList<Element>()
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (el.tagName !in NON_DRAWABLE_TAGS && isVisible(el)) out += el
        }
        return out
    }

    fun collectLeaves(node: Element): List<Element> {
        val out = ArrayList<Element>()
        fun visit(el: Element) {
            if (el.tagName in NON_DRAWABLE_TAGS || !isVisible(el)) return
            if (el.tagName in LEAF_DRAWABLE_TAGS) {
                out += el
                return
            }
            val children = el.childNodes
            for (i in 0 until children.length) {
                (children.item(i) as? Element)?.let(::visit)
            }
        }
        if (node.tagName in LEAF_DRAWABLE_TAGS) {
            if (isVisible(node)) out += node
        } else {
            val children = node.childNodes
            for (i in 0 until children.length) {
                (children.item(i) as? Element)?.let(::visit)
            }
        }
        return out
    }

    private fun isVisible(el: Element): Boolean {
        if (el.getAttribute("display").equals("none", ignoreCase = true)) return false
        if (el.getAttribute("visibility").equals("hidden", ignoreCase = true)) return false
        val style = el.getAttribute("style")
        if (style.isNotBlank()) {
            val decls = WorkspaceVectorDrawing.declarations(style)
            if (decls.any { it.first == "display" && it.second.equals("none", ignoreCase = true) }) return false
            if (decls.any { it.first == "visibility" && it.second.equals("hidden", ignoreCase = true) }) return false
        }
        return true
    }

    private fun isDefinitionOrInsideDefs(el: Element): Boolean {
        var node: org.w3c.dom.Node? = el
        while (node is Element) {
            if (node.tagName in setOf("defs", "clipPath", "mask", "pattern", "linearGradient", "radialGradient", "filter", "symbol", "marker")) {
                return true
            }
            node = node.parentNode
        }
        return false
    }

    private fun fallbackName(el: Element, index: Int) = "${el.tagName} ${index + 1}"

    private fun elementName(el: Element, index: Int) = explicitName(el) ?: fallbackName(el, index)

    private fun explicitName(el: Element): String? {
        for (attr in listOf("inkscape:label", "serif:id", "data-name")) {
            el.getAttribute(attr).trim().takeIf { it.isNotEmpty() }?.let { return it }
        }
        val children = el.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.tagName == "title") {
                child.textContent.trim().takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        el.getAttribute("id").trim().takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }

    private fun buildSubSvg(
        sourceRoot: Element,
        viewBox: LayerCanvasRect,
        elements: List<Element>,
        defsById: Map<String, Element>,
        rootVarCss: String,
    ): String {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        val doc: Document = factory.newDocumentBuilder().newDocument()
        val svgRoot = doc.createElement("svg")
        svgRoot.setAttribute("xmlns", SVG_NS)
        svgRoot.setAttribute("viewBox", "${fmt(viewBox.left)} ${fmt(viewBox.top)} ${fmt(viewBox.width)} ${fmt(viewBox.height)}")
        svgRoot.setAttribute("preserveAspectRatio", "none")
        doc.appendChild(svgRoot)

        // Copy root inheritable presentation attributes if present.
        for (attr in INHERITABLE_GROUP_ATTRS) {
            if (attr == "transform") continue
            sourceRoot.getAttribute(attr).takeIf { it.isNotEmpty() }?.let { svgRoot.setAttribute(attr, it) }
        }

        if (rootVarCss.isNotBlank()) {
            val styleEl = doc.createElement("style")
            styleEl.textContent = ":root{$rootVarCss}"
            svgRoot.appendChild(styleEl)
        }

        val bodyNodes = ArrayList<Element>(elements.size)
        for (el in elements) {
            val wrapped = wrapWithAncestors(doc, sourceRoot, el)
            bodyNodes += wrapped
        }

        // Compute transitive closure of #id references used by bodyNodes.
        val neededIds = LinkedHashSet<String>()
        val queue = ArrayDeque<Element>()
        bodyNodes.forEach { queue.addLast(it) }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (refId in referencedIds(node)) {
                if (neededIds.add(refId)) {
                    defsById[refId]?.let { queue.addLast(it) }
                }
            }
            val children = node.childNodes
            for (i in 0 until children.length) {
                (children.item(i) as? Element)?.let { queue.addLast(it) }
            }
        }

        if (neededIds.isNotEmpty()) {
            val defs = doc.createElement("defs")
            for (id in neededIds) {
                val defEl = defsById[id] ?: continue
                defs.appendChild(doc.importNode(defEl, true))
            }
            if (defs.hasChildNodes()) svgRoot.appendChild(defs)
        }

        bodyNodes.forEach { svgRoot.appendChild(it) }
        if (hasXlinkAttributes(svgRoot)) svgRoot.setAttribute("xmlns:xlink", XLINK_NS)
        return WorkspaceVectorDrawing.write(doc)
    }

    private fun wrapWithAncestors(doc: Document, root: Element, element: Element): Element {
        val ancestors = ArrayList<Element>()
        var curr = element.parentNode
        while (curr is Element && curr !== root) {
            if (curr.tagName in CONTAINER_TAGS) ancestors += curr
            curr = curr.parentNode
        }
        var node = doc.importNode(element, true) as Element
        for (ancestor in ancestors) {
            val wrapperAttrs = INHERITABLE_GROUP_ATTRS.mapNotNull { attr ->
                ancestor.getAttribute(attr).takeIf { it.isNotEmpty() }?.let { attr to it }
            }
            if (wrapperAttrs.isEmpty()) continue
            val g = doc.createElement("g")
            wrapperAttrs.forEach { (k, v) -> g.setAttribute(k, v) }
            g.appendChild(node)
            node = g
        }
        return node
    }

    private fun referencedIds(element: Element): Set<String> {
        val out = LinkedHashSet<String>()
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val item = attrs.item(i)
            val name = item.nodeName
            val value = item.nodeValue
            URL_REF.findAll(value).forEach { out += it.groupValues[1] }
            if ((name == "href" || name == "xlink:href") && value.startsWith("#") && value.length > 1) {
                out += value.removePrefix("#")
            }
        }
        return out
    }

    private fun hasXlinkAttributes(root: Element): Boolean = (root.descendants() + root).any { el ->
        val attrs = el.attributes
        (0 until attrs.length).any { attrs.item(it).nodeName.startsWith("xlink:") }
    }

    private fun tightViewBox(
        svg: String,
        rootBox: LayerCanvasRect,
        kit: DrawingKit?,
        checkCancelled: () -> Unit,
    ): LayerCanvasRect? {
        val longest = max(rootBox.width, rootBox.height).coerceIn(512f, 2048f)
        val scale = longest / max(rootBox.width, rootBox.height)
        val probeW = (rootBox.width * scale).roundToInt().coerceIn(64, 2048)
        val probeH = (rootBox.height * scale).roundToInt().coerceIn(64, 2048)
        val raster = WorkspaceVectorDrawing.render(svg, kit, probeW, probeH)
        var minX = probeW
        var minY = probeH
        var maxX = -1
        var maxY = -1
        val rgba = raster.rgba
        for (y in 0 until probeH) {
            checkCancelled()
            val row = y * probeW
            for (x in 0 until probeW) {
                if ((rgba[(row + x) * 4 + 3].toInt() and 0xFF) == 0) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < minX || maxY < minY) return null
        val marginPx = 1.5f
        val left = (rootBox.left + ((minX - marginPx) / probeW) * rootBox.width).coerceIn(rootBox.left, rootBox.right)
        val top = (rootBox.top + ((minY - marginPx) / probeH) * rootBox.height).coerceIn(rootBox.top, rootBox.bottom)
        val right = (rootBox.left + ((maxX + 1f + marginPx) / probeW) * rootBox.width).coerceIn(left, rootBox.right)
        val bottom = (rootBox.top + ((maxY + 1f + marginPx) / probeH) * rootBox.height).coerceIn(top, rootBox.bottom)
        val w = (right - left).coerceAtLeast(0.01f)
        val h = (bottom - top).coerceAtLeast(0.01f)
        return LayerCanvasRect(round3(left), round3(top), round3(w), round3(h))
    }

    private fun replaceViewBox(svg: String, box: LayerCanvasRect): String {
        val doc = WorkspaceVectorDrawing.parse(svg)
        doc.documentElement.setAttribute("viewBox", "${fmt(box.left)} ${fmt(box.top)} ${fmt(box.width)} ${fmt(box.height)}")
        doc.documentElement.setAttribute("preserveAspectRatio", "none")
        return WorkspaceVectorDrawing.write(doc)
    }

    private fun round3(v: Float): Float = (v * 1000f).roundToInt() / 1000f

    private fun fmt(value: Float): String {
        val rounded = (value * 1000f).roundToInt() / 1000.0
        return if (rounded == floor(rounded)) rounded.toLong().toString() else rounded.toString()
    }
}
