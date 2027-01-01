/**
 * Verifies balanced multi-column distribution for categorized menus and semantic tags,
 * including layout and pointer selection in `CategorizedMenuGrid`.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.localizedName
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.views.semanticTagMenuColumns
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CategorizedMenuTest {
	@Test fun semanticTagColumnsContainEveryTagOnceInBalancedColumns() {
		val columns = semanticTagMenuColumns()
		assertEquals(4, columns.size)
		val flattened = columns.flatMap { col -> col.groups.flatMap { it.items } }
		assertEquals(SemanticTag.entries.size, flattened.size)
		assertEquals(SemanticTag.entries.toSet(), flattened.toSet())
		for (col in columns) {
			val count = col.groups.sumOf { it.items.size }
			assertTrue(count in 4..12, "Expected balanced column size, got $count")
		}
	}

	@Test fun autoMenuColumnsScaleAndPreserveOrder() {
		assertEquals(1, autoMenuColumnCount(10))
		assertEquals(2, autoMenuColumnCount(11))
		assertEquals(2, autoMenuColumnCount(20))
		assertEquals(3, autoMenuColumnCount(21))
		assertEquals(3, autoMenuColumnCount(36))
		assertEquals(4, autoMenuColumnCount(37))

		for (n in listOf(0, 1, 10, 11, 19, 31, 50)) {
			val input = (1..n).toList()
			val cols = distributeMenuColumns(input)
			val flattened = cols.flatMap { c -> c.groups.flatMap { it.items } }
			assertEquals(input, flattened)
			if (n > 0) {
				val counts = cols.map { c -> c.groups.sumOf { it.items.size } }
				assertTrue(counts.max() - counts.min() <= 1, "Unbalanced columns for $n: $counts")
			}
		}
	}

	@OptIn(ExperimentalComposeUiApi::class)
	@Test fun categorizedGridRendersMultiColumnRectangleAndSelectsItems() = onEdt {
		var chosen by mutableStateOf(SemanticTag.UNKNOWN)
		val scene = ImageComposeScene(width = 800, height = 500, density = Density(1f)) {
			CompactToolTheme {
				Box(Modifier.padding(8.dp)) {
					CategorizedMenuGrid(
						columns = semanticTagMenuColumns(),
						isSelected = { it == chosen },
						label = { it.localizedName() },
						onSelect = { chosen = it },
						columnWidth = 136.dp,
					)
				}
			}
		}
		try {
			Snapshot.sendApplyNotifications()
			scene.render(0L).close()

			fun findTextBounds(text: String): Rect? {
				fun walk(node: SemanticsNode): SemanticsNode? =
					if (node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }) node
					else node.children.firstNotNullOfOrNull(::walk)
				return scene.semanticsOwners.firstNotNullOfOrNull { walk(it.rootSemanticsNode) }?.boundsInRoot
			}

			val frontHair = assertNotNull(findTextBounds(SemanticTag.FRONT_HAIR.localizedName()))
			val eyebrow = assertNotNull(findTextBounds(SemanticTag.EYEBROW.localizedName()))
			val mouth = assertNotNull(findTextBounds(SemanticTag.MOUTH.localizedName()))
			val neck = assertNotNull(findTextBounds(SemanticTag.NECK.localizedName()))

			// All 4 category columns sit side-by-side horizontally instead of a single tall vertical list.
			assertTrue(eyebrow.left > frontHair.right, "Eyes column should sit right of Head & Hair")
			assertTrue(mouth.left > eyebrow.right, "Mouth column should sit right of Eyes")
			assertTrue(neck.left > mouth.right, "Body column should sit right of Mouth")
			assertTrue(neck.bottom < 360f, "Multi-column menu should remain compact vertically: ${neck.bottom}")

			val target = assertNotNull(findTextBounds(SemanticTag.IRIDES.localizedName())).center
			scene.sendPointerEvent(PointerEventType.Move, target)
			scene.sendPointerEvent(PointerEventType.Press, target, button = PointerButton.Primary)
			scene.sendPointerEvent(PointerEventType.Release, target, button = PointerButton.Primary)
			Snapshot.sendApplyNotifications()
			scene.render(16_000_000L).close()
			assertEquals(SemanticTag.IRIDES, chosen)
		} finally {
			scene.close()
		}
	}
}
