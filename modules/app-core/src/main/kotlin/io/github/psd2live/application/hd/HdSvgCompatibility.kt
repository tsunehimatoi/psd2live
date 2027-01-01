/** Normalizes model-generated SVG elements, strips filters, and resolves duplicate IDs before rendering. */
package io.github.psd2live.application

import org.w3c.dom.Element

/** Normalize model output before Skia resolves paint servers or probes the background. */
object HdSvgCompatibility {
    private val url = Regex("""url\(\s*['"]?#([^)'"\s]+)['"]?\s*\)""", RegexOption.IGNORE_CASE)
    private val filterDeclaration = Regex("""(?i)(^|[;{])\s*filter\s*:[^;}]*""")
    private val gradient = setOf("linearGradient", "radialGradient")
    private val paint = gradient + "pattern"
    private val drawings = setOf("svg", "g", "symbol", "use", "path", "rect", "circle", "ellipse", "polygon", "polyline", "line")

    fun normalize(root: Element) {
        fun descendants(): List<Element> {
            val nodes = root.getElementsByTagName("*")
            return listOf(root) + (0 until nodes.length).map { nodes.item(it) as Element }
        }
        for (node in descendants()) {
            if (node.tagName == "filter" || node.tagName.startsWith("fe") && node.tagName.getOrNull(2)?.isUpperCase() == true) {
                node.parentNode?.removeChild(node)
                continue
            }
            node.removeAttribute("filter")
            if (node.hasAttribute("style"))
                node.setAttribute("style", filterDeclaration.replace(node.getAttribute("style"), "$1"))
            if (node.tagName == "style") node.textContent = filterDeclaration.replace(node.textContent, "$1")
        }
        val nodes = descendants()
        val ids = nodes.filter { it.getAttribute("id").isNotBlank() }.groupBy { it.getAttribute("id") }
        val duplicates = ids.filterValues { it.size > 1 }
        if (duplicates.isEmpty()) return
        // Resolve selectors against the original IDs in one pass. This also gives each
        // scoped fill its own declaration before the reference targets are renamed.
        val sheets = nodes.filter { it.tagName == "style" }
        val rules = sheets.flatMap { WorkspaceVectorDrawing.rules(it.textContent) }
        if (rules.isNotEmpty()) {
            for (node in nodes) WorkspaceVectorDrawing.inlineRulesForSplit(node, rules.filterNot { it.isRootVars })
            for (sheet in sheets) {
                val vars = WorkspaceVectorDrawing.rules(sheet.textContent).filter { it.isRootVars }.flatMap { it.declarations }
                if (vars.isEmpty()) sheet.parentNode.removeChild(sheet)
                else sheet.textContent = ":root{" + vars.joinToString(";") { (k,v) -> "$k:$v" } + "}"
            }
        }
        val occupied = ids.keys.toMutableSet()
        for ((id, matches) in duplicates) {
            var serial = 1
            for (node in matches.drop(1)) {
                var name: String
                do { name = "$id-hd-" + serial++ } while (!occupied.add(name))
                node.setAttribute("id", name)
            }
        }
        fun target(id: String, ref: Element, property: String): String {
            val matches = duplicates[id] ?: return id
            val types = when (property.lowercase()) {
                "fill", "stroke" -> paint
                "clip-path" -> setOf("clipPath")
                "mask" -> setOf("mask")
                "href", "xlink:href" -> if (ref.tagName in gradient) gradient else if (ref.tagName == "use") drawings else emptySet()
                else -> emptySet()
            }
            val eligible = matches.filter { types.isEmpty() || it.tagName in types }.ifEmpty { matches }
            // Definitions inside a local group take precedence there. Peers in one scope use the
            // first compatible target in document order, including forward references.
            var scope: Element? = ref
            while (scope != null) {
                val current = scope
                val local = eligible.firstOrNull { candidate ->
                    var owner = candidate.parentNode as? Element
                    if (owner?.tagName == "defs") owner = owner.parentNode as? Element
                    owner === current
                }
                if (local != null) return local.getAttribute("id")
                scope = scope.parentNode as? Element
            }
            return eligible.first().getAttribute("id")
        }
        fun urls(value: String, node: Element, key: String) = url.replace(value) {
            "url(#" + target(it.groupValues[1], node, key) + ")"
        }
        fun declarations(value: String, node: Element) = value.split(';').joinToString(";") { entry ->
            val key = entry.substringBefore(':').trim()
            if (':' in entry) entry.substringBefore(':') + ":" + urls(entry.substringAfter(':'), node, key) else entry
        }
        for (node in nodes) {
            for (k in 0 until node.attributes.length) {
                val attr = node.attributes.item(k)
                val value = attr.nodeValue
                attr.nodeValue = when {
                    attr.nodeName in setOf("href","xlink:href") && value.startsWith('#') -> "#" + target(value.drop(1), node, attr.nodeName)
                    attr.nodeName == "style" -> declarations(value, node)
                    else -> urls(value, node, attr.nodeName)
                }
            }
        }
    }
}
