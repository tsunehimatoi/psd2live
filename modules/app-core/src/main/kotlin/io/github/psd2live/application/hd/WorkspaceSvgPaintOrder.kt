/** Renders read-only painter's-order prefixes of an SVG drawing in full-drawing coordinates. */
package io.github.psd2live.application

import io.github.psd2live.application.WorkspaceVectorDrawing.descendants
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.document.art.LayerRaster
import org.w3c.dom.Element

/** A read-only prefix of the painter's order, in the full drawing's coordinate system. */
class WorkspaceSvgPaintOrder(svg: String, kit: DrawingKit?) {
    private val resolved = WorkspaceVectorDrawing.resolve(WorkspaceVectorDrawing.prepareExternal(svg).svg, kit)
    val count = WorkspaceVectorSplit.collectLeaves(WorkspaceVectorDrawing.parse(resolved).documentElement).size

    fun render(through: Int, width: Int, height: Int): LayerRaster {
        require(through in 0..count)
        if (through == count) return WorkspaceMaterialFiles.rasterize(resolved, width, height)
        val doc = WorkspaceVectorDrawing.parse(resolved)
        val root = doc.documentElement
        // Keep a definition copy of the complete original tree. An earlier <use> may reference
        // a group or shape that is only painted directly later in the file.
        val definitions = doc.createElement("defs")
        val drawing = doc.createElement("g")
        val original = (0 until root.childNodes.length).mapNotNull { root.childNodes.item(it) as? Element }
        for (element in original) {
            val copy = element.cloneNode(true) as Element
            for (el in copy.descendants() + copy) el.removeAttribute("id")
            drawing.appendChild(copy)
            definitions.appendChild(element)
        }
        root.appendChild(definitions)
        root.appendChild(drawing)
        for (leaf in WorkspaceVectorSplit.collectLeaves(drawing).drop(through)) leaf.parentNode.removeChild(leaf)
        return WorkspaceMaterialFiles.rasterize(WorkspaceVectorDrawing.write(doc), width, height)
    }
}
