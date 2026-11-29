package io.github.psd2live.ui.views

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

class HierarchyRowBoundsTest {
	@Test
	fun collapsedRowsDoNotCaptureRootDropsOrMaskVisibleAnchors() {
		var childAttached = true
		val child = ItemLayoutInfo("old", "old", "old", "Old child", false, "warp", 40f, 60f,
			isAttached = { childAttached })
		val anchor = ItemLayoutInfo("anchor", "anchor", "anchor", "Anchor", false, "warp", 40f, 60f)
		val root = ItemLayoutInfo("ROOT", "ROOT", "ROOT", "Root", true, null, 0f, 20f)

		assertSame(child, listOf(root, child).hierarchyRowAt(51f))
		childAttached = false
		assertNull(listOf(root, child).hierarchyRowAt(51f))
		assertSame(anchor, listOf(root, child, anchor).hierarchyRowAt(51f))
		assertNull(listOf(root, child, anchor).hierarchyRowAt(60f))
		assertNull(listOf(root, child, anchor).hierarchyRowAt(12f))
		assertSame(root, listOf(root, child, anchor).hierarchyRowAt(12f, includeRoot = true))
	}
}
