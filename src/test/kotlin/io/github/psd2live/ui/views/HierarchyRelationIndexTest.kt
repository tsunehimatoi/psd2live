/** Verifies hierarchy relation indexing for masks, glues, depth splits, slices, influences, and bones. */
package io.github.psd2live.ui.views

import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.SurfaceSlice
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
	fun indexesSurfaceSlicesAndDeformInfluencesWithSyncHighlights() {
		val inflA = DeformInfluence(
			source = InfluenceSource.Bone(BoneId("bone_arm")),
			weights = floatArrayOf(1f, 0.5f, 0f),
			blendMode = InfluenceBlendMode.SKIN_DQS,
			id = "infl_a",
			groupId = "sync_arm",
		)
		val inflB = DeformInfluence(
			source = InfluenceSource.Bone(BoneId("bone_arm")),
			weights = floatArrayOf(0.8f, 0.2f, 0f),
			blendMode = InfluenceBlendMode.SKIN_DQS,
			id = "infl_b",
			groupId = "sync_arm",
		)
		val drawables = listOf(
			mesh("armUpper", "Arm Upper").copy(influences = listOf(inflA)),
			mesh("sleeve", "Sleeve").copy(influences = listOf(inflB)),
		)
		val slices = listOf(
			SurfaceSlice(
				id = DrawableId("sleeve_front"),
				name = "Sleeve Front",
				meshId = DrawableId("sleeve"),
				indices = intArrayOf(0, 1, 2),
				drawOrder = 600f,
			),
		)

		val index = HierarchyRelationIndex.build(drawables, emptyList(), emptyList(), surfaceSlices = slices)
		assertTrue(index.hasAnyRelations)
		assertEquals(1, index.surfaceSlicesOf("sleeve").size)
		assertEquals("sleeve_front", index.surfaceSlicesOf("sleeve").single().sliceId)
		assertEquals(1, index.influencesOf("armUpper").size)
		assertEquals(2, index.influencesOf("armUpper").single().weightedVertices)

		val sleeveFocus = index.highlightsFor(setOf("sleeve"))
		assertEquals(setOf("sleeve_front"), sleeveFocus.depthPeers)
		assertEquals(setOf("armUpper"), sleeveFocus.gluePeers)

		val sliceFocus = index.highlightsFor(setOf("sleeve_front"))
		assertEquals(setOf("sleeve"), sliceFocus.depthPeers)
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

	@Test
	fun indexesAndFlattensRootNestedAndDeformerAttachedNativeBones() {
		val bones = listOf(
			Bone(id = BoneId("b_root"), name = "Root Bone", parent = null),
			Bone(id = BoneId("b_child"), name = "Child Bone", parent = "b_root"),
			Bone(id = BoneId("b_grandchild"), name = "Grandchild Bone", parent = "b_child"),
			Bone(id = BoneId("b_def"), name = "Deformer Bone", parent = "def_mid"),
			Bone(id = BoneId("b_def_child"), name = "Deformer Child Bone", parent = "b_def"),
		)
		val byParent = indexBoneChildrenByParent(bones, knownDeformerIds = setOf("def_mid", "def_tail"))
		assertEquals(listOf("b_root"), byParent[null]?.map { it.id.raw })
		assertEquals(listOf("b_def"), byParent["def_mid"]?.map { it.id.raw })
		assertEquals(listOf("b_child"), byParent["b_root"]?.map { it.id.raw })

		val rootTree = flattenBoneSubtree(byParent[null].orEmpty(), byParent, emptyMap(), baseDepth = 0)
		assertEquals(
			listOf(
				HierarchyBoneRowSummary("b_root", 0, true),
				HierarchyBoneRowSummary("b_child", 1, true),
				HierarchyBoneRowSummary("b_grandchild", 2, false),
			),
			rootTree,
		)

		val collapsedRoot = flattenBoneSubtree(byParent[null].orEmpty(), byParent, mapOf("b_child" to false), baseDepth = 0)
		assertEquals(
			listOf(
				HierarchyBoneRowSummary("b_root", 0, true),
				HierarchyBoneRowSummary("b_child", 1, true),
			),
			collapsedRoot,
		)

		val defTree = flattenBoneSubtree(byParent["def_mid"].orEmpty(), byParent, emptyMap(), baseDepth = 1)
		assertEquals(
			listOf(
				HierarchyBoneRowSummary("b_def", 1, true),
				HierarchyBoneRowSummary("b_def_child", 2, false),
			),
			defTree,
		)
	}
}
