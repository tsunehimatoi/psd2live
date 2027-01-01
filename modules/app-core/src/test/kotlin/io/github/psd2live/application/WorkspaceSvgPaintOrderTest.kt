/**
 * Integration tests for SVG paint-order prefix rendering and explicit named-group
 * splitting semantics.
 */
package io.github.psd2live.application

import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceSvgPaintOrderTest {
    @Test fun nestedPrefixKeepsSharedOpacityGradientsAndForwardReferences() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 12 8">
            <defs><linearGradient id="ink"><stop stop-color="#2680dd"/><stop offset="1" stop-color="#bb8811"/></linearGradient></defs>
            <g opacity=".7"><use href="#shape" x="4"/><rect x="4" width="4" height="6" fill="red"/></g>
            <g id="shape"><rect width="4" height="6" fill="url(#ink)"/></g></svg>"""
        val preview = WorkspaceSvgPaintOrder(svg, null)
        assertEquals(3, preview.count)
        fun ordinary(value: String) = WorkspaceVectorDrawing.render(value, null, 48, 32).rgba
        assertContentEquals(ByteArray(48*32*4), preview.render(0,48,32).rgba)
        val first = svg.replace("""<rect x="4" width="4" height="6" fill="red"/>""", "")
            .replace("""<g id="shape">""", """<defs><g id="shape">""").replace("</g></svg>", "</g></defs></svg>")
        assertTrue(ordinary(first).any { it != 0.toByte() })
        assertContentEquals(ordinary(first), preview.render(1,48,32).rgba)
        val second = svg.replace("""<g id="shape">""", """<defs><g id="shape">""").replace("</g></svg>", "</g></defs></svg>")
        assertContentEquals(ordinary(second), preview.render(2,48,32).rgba)
        assertContentEquals(ordinary(svg), preview.render(3,48,32).rgba)
        assertFailsWith<IllegalArgumentException> { preview.render(4,48,32) }
    }

    @Test fun onlyExplicitGroupsCanBeSelectedAndSelectionsKeepPaintOrder() {
        val svg = """<svg viewBox="0 0 16 16"><defs><path id="line" d="M0 0h2v2z"/></defs>
            <g><path id="stroke" d="M0 0h5v5z"/><g id="base"><rect width="8" height="8"/></g>
            <g><title>Ink</title><rect x="3" y="3" width="3" height="3" fill="red"/></g>
            <g><rect x="13" width="1" height="1"/></g></g></svg>"""
        val groups=WorkspaceVectorSplit.namedGroups(svg)
        assertEquals(listOf("base","Ink"), groups.map { it.name })
        val chosen=groups.map { WorkspaceVectorSplit.PartSpec(name=it.name, elements=listOf("@${it.index}")) }
        val parts=WorkspaceVectorSplit.split(svg,null,requestedParts=chosen,cropToBounds=false)
        assertEquals(listOf("base","Ink"), parts.map { it.name })
        val ungrouped = """<svg viewBox="0 0 3 3"><path id="x" d="M0 0h2v2z"/><rect width="1" height="1"/></svg>"""
        assertTrue(WorkspaceVectorSplit.namedGroups(ungrouped).isEmpty())
        for (mode in listOf("groups","elements")) assertFailsWith<IllegalArgumentException> {
            WorkspaceVectorSplit.split(ungrouped, null, mode = mode)
        }

    }
}
