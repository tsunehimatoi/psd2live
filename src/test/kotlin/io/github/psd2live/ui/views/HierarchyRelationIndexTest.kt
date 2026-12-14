package io.github.psd2live.ui.views

import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HierarchyRelationIndexTest {
	private fun mesh(
		id: String,
		name: String = id,
		parent: String? = null,
		masks: List<String> = emptyList(),
		invert: Boolean = false,
	) = Drawable(
		id = DrawableId(id),
		name = name,
		parentDeformerId = parent?.let(::DeformerId),
		blendMode = BlendMode.Normal,
		maskedBy = masks.map(::DrawableId),
		mesh = null,
		geometryGrid = null,
		invertMask = invert,
	)

	@Test
	fun indexesMasksInvertedMasksDepthSplitsAndStandaloneGlues() {
		val drawables = listOf(
			mesh("eyeWhite", "Eye White"),
			mesh("pupil", "Pupil", masks = listOf("eyeWhite")),
			mesh("highlight", "Highlight", masks = listOf("eyeWhite", "missing_id")),
			mesh("bang", "Bang", masks = listOf("eyeWhite"), invert = true),
			mesh("sleeveBack", "Sleeve Back"),
			mesh("sleeveFront", "Sleeve Front"),
			mesh("arm", "Arm"),
		)
		val glues = listOf(
			Glue(DrawableId("sleeveBack"), DrawableId("sleeveFront"), listOf(GluePair(0, 0, 0f, 1f)), id = "GlueDepth_1"),
			Glue(DrawableId("sleeveBack"), DrawableId("arm"), listOf(GluePair(1, 2, 0.5f, 0.5f)), id = "Glue_Arm"),
		)
		val depthPairs = listOf(DepthSplitPair("sleeveBack", "sleeveFront", "GlueDepth_1"))

		val index = HierarchyRelationIndex.build(drawables, glues, depthPairs)

		assertEquals(listOf("eyeWhite"), index.maskBindingOf("pupil")?.maskIds)
		assertFalse(index.maskBindingOf("pupil")!!.invert)
		assertEquals(listOf("eyeWhite"), index.maskBindingOf("highlight")?.maskIds)
		assertTrue(index.maskBindingOf("bang")!!.invert)
		assertEquals(listOf("pupil", "highlight", "bang"), index.maskedMembersOf("eyeWhite").map { it.drawableId })

		// Depth-split weld glue is classified as depth split, not duplicated as a standalone Glue
		assertEquals(1, index.depthSplits.size)
		assertEquals("sleeveFront", index.depthSplitOf("sleeveBack")?.otherOf("sleeveBack"))
		assertEquals(1, index.standaloneGlues.size)
		assertEquals("Glue_Arm", index.standaloneGlues.single().glueId)
		assertEquals(listOf("Glue_Arm"), index.gluesOf("arm").map { it.glueId })
		assertTrue(index.gluesOf("sleeveFront").isEmpty())
	}

	@Test
	fun detectsDirectAndIndirectMaskCycles() {
		val drawables = listOf(
			mesh("a"),
			mesh("b", masks = listOf("a")),
			mesh("c", masks = listOf("b")),
			mesh("d"),
		)
		val index = HierarchyRelationIndex.build(drawables, emptyList(), emptyList())

		assertTrue(index.wouldCreateMaskCycle("a", "a"))
		assertTrue(index.wouldCreateMaskCycle("a", "b"))
		assertTrue(index.wouldCreateMaskCycle("a", "c"))
		assertFalse(index.wouldCreateMaskCycle("d", "c"))
		assertFalse(index.wouldCreateMaskCycle("c", "a"))
	}

	@Test
	fun computesBidirectionalHighlights() {
		val drawables = listOf(
			mesh("face"),
			mesh("blush", masks = listOf("face")),
			mesh("hairShadow", masks = listOf("face"), invert = true),
			mesh("neck"),
			mesh("sleeveBack"),
			mesh("sleeveFront"),
		)
		val glues = listOf(Glue(DrawableId("face"), DrawableId("neck"), listOf(GluePair(0, 0, 0.5f, 0.5f)), id = "g1"))
		val depthPairs = listOf(DepthSplitPair("sleeveBack", "sleeveFront", null))
		val index = HierarchyRelationIndex.build(drawables, glues, depthPairs)

		val faceFocus = index.highlightsFor(setOf("face"))
		assertEquals(setOf("blush"), faceFocus.maskedTargets)
		assertEquals(setOf("hairShadow"), faceFocus.invertedMaskedTargets)
		assertEquals(setOf("neck"), faceFocus.gluePeers)

		val shadowFocus = index.highlightsFor(setOf("hairShadow"))
		assertEquals(setOf("face"), shadowFocus.invertedMaskSources)

		val depthFocus = index.highlightsFor(setOf("sleeveBack"))
		assertEquals(setOf("sleeveFront"), depthFocus.depthPeers)
	}

	@Test
	fun clustersRelatedSiblingsWhilePreservingAllItems() {
		val drawables = listOf(
			mesh("eyeWhite"),
			mesh("unrelated1"),
			mesh("sleeveBack"),
			mesh("pupil", masks = listOf("eyeWhite")),
			mesh("unrelated2"),
			mesh("sleeveFront"),
			mesh("arm"),
		)
		val glues = listOf(Glue(DrawableId("unrelated1"), DrawableId("arm"), listOf(GluePair(0, 0, 0.5f, 0.5f)), id = "g1"))
		val depthPairs = listOf(DepthSplitPair("sleeveBack", "sleeveFront", null))
		val index = HierarchyRelationIndex.build(drawables, glues, depthPairs)

		val clustered = clusterRelatedSiblings(drawables, index).map { it.id.raw }
		assertEquals(drawables.size, clustered.size)
		assertEquals(drawables.map { it.id.raw }.toSet(), clustered.toSet())

		// Pupil sits immediately next to eyeWhite
		assertEquals(clustered.indexOf("eyeWhite") + 1, clustered.indexOf("pupil"))
		// SleeveFront sits immediately next to sleeveBack
		assertEquals(clustered.indexOf("sleeveBack") + 1, clustered.indexOf("sleeveFront"))
		// Arm is pulled next to its glue peer unrelated1
		assertEquals(clustered.indexOf("unrelated1") + 1, clustered.indexOf("arm"))
	}

	@Test
	fun filtersSystemSeeThroughWindowsAndCopiesFromMaskTopology() {
		val drawables = listOf(
			mesh("eyewhite-l", "eyewhite-l"),
			mesh("irides-l", "irides-l", masks = listOf("eyewhite-l")),
			mesh("hair", "front hair-t", masks = listOf("eyewhite-l"), invert = true),
			mesh("hair_st", io.github.psd2live.i18n.tr("model.drawable.seeThrough", "front hair-t"), masks = listOf("eyewhite-l"), invert = false),
		)
		val index = HierarchyRelationIndex.build(drawables, emptyList(), emptyList())

		assertTrue(index.isSeeThroughCopy("hair_st"))
		assertTrue(index.isSeeThroughOriginal("hair"))
		assertNull(index.maskBindingOf("hair"))
		assertNull(index.maskBindingOf("hair_st"))
		// Eye white only counts the genuine user mask member (irides-l), not the see-through plumbing
		assertEquals(listOf("irides-l"), index.maskedMembersOf("eyewhite-l").map { it.drawableId })
	}
}
