/**
 * Verifies smart-tiered enhance planning, shared-material deduplication, vector
 * and reference handling, 16 MP clamping, overrides, and atomic commit planning.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.atlas.WorkspaceImageFit
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.document.art.LayerRaster
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnhancePlannerTest {
    private fun solidRaster(w: Int, h: Int): LayerRaster {
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            val o = i * 4
            rgba[o] = 100
            rgba[o + 1] = 150.toByte()
            rgba[o + 2] = 200.toByte()
            rgba[o + 3] = 255.toByte()
        }
        return LayerRaster(w, h, rgba)
    }

    @Test
    fun smartTieredAssignsExpectedScalesAndSkipsLarge() {
        val candidates = listOf(
            EnhanceCandidate(itemKey = "eye_hi", layerIds = listOf("eye_hi"), displayName = "Eye Highlight", width = 120, height = 80),
            EnhanceCandidate(itemKey = "edge_255", layerIds = listOf("edge_255"), displayName = "Small Edge", width = 255, height = 100),
            EnhanceCandidate(itemKey = "face", layerIds = listOf("face"), displayName = "Face", width = 256, height = 256),
            EnhanceCandidate(itemKey = "hair", layerIds = listOf("hair"), displayName = "Hair", width = 1024, height = 900),
            EnhanceCandidate(itemKey = "body_xl", layerIds = listOf("body_xl"), displayName = "Body XL", width = 1025, height = 800),
        )
        val plan = EnhancePlanner.plan(candidates, EnhanceRuleConfig(preset = EnhanceRulePreset.SMART_TIERED))

        val byKey = plan.items.associateBy { it.itemKey }
        assertEquals(4, byKey.getValue("eye_hi").effectiveScale)
        assertEquals(480, byKey.getValue("eye_hi").targetWidth)
        assertEquals(320, byKey.getValue("eye_hi").targetHeight)

        assertEquals(4, byKey.getValue("edge_255").effectiveScale)
        assertEquals(2, byKey.getValue("face").effectiveScale)
        assertEquals(512, byKey.getValue("face").targetWidth)

        assertEquals(2, byKey.getValue("hair").effectiveScale)
        assertEquals(2048, byKey.getValue("hair").targetWidth)

        assertEquals(EnhancePlanAction.SKIP_LARGE, byKey.getValue("body_xl").action)
        assertFalse(byKey.getValue("body_xl").enabled)
        assertEquals(4, plan.actionableItems.size)
    }

    @Test
    fun smartTieredAllowsLargeImage1xMode() {
        val candidates = listOf(
            EnhanceCandidate(itemKey = "big", layerIds = listOf("big"), displayName = "Big", width = 1600, height = 1200),
        )
        val plan = EnhancePlanner.plan(
            candidates,
            EnhanceRuleConfig(preset = EnhanceRulePreset.SMART_TIERED, largeImageAction = LargeImageAction.ENHANCE_1X),
        )
        val item = plan.items.single()
        assertEquals(EnhancePlanAction.PROCESS, item.action)
        assertEquals(1, item.effectiveScale)
        assertEquals(1600, item.targetWidth)
    }

    @Test
    fun deduplicatesSharedMaterialReferences() {
        val candidates = listOf(
            EnhanceCandidate(itemKey = "mat_gem", materialId = "mat_gem", layerIds = listOf("layer_l"), displayName = "Gem", width = 128, height = 128),
            EnhanceCandidate(itemKey = "mat_gem", materialId = "mat_gem", layerIds = listOf("layer_r"), displayName = "Gem", width = 128, height = 128),
            EnhanceCandidate(itemKey = "layer_solo", materialId = null, layerIds = listOf("layer_solo"), displayName = "Solo", width = 300, height = 300),
        )
        val plan = EnhancePlanner.plan(candidates)
        assertEquals(3, plan.totalInputCount)
        assertEquals(1, plan.dedupedCount)
        assertEquals(2, plan.items.size)

        val gem = plan.items.first { it.itemKey == "mat_gem" }
        assertEquals(listOf("layer_l", "layer_r"), gem.layerIds)
        assertTrue(EnhancePlanFlag.SHARED_MATERIAL_DEDUPED in gem.flags)
    }

    @Test
    fun handlesVectorsAndReferenceLayers() {
        val candidates = listOf(
            EnhanceCandidate(itemKey = "svg_eye", materialId = "svg_eye", layerIds = listOf("l1"), displayName = "Vector Eye", width = 200, height = 200, isVector = true),
            EnhanceCandidate(itemKey = "ref_sketch", layerIds = listOf("ref1"), displayName = "Sketch", width = 500, height = 500, isReference = true),
        )
        val defaultPlan = EnhancePlanner.plan(candidates)
        assertEquals(EnhancePlanAction.SKIP_VECTOR, defaultPlan.items[0].action)
        assertEquals(EnhancePlanAction.SKIP_REFERENCE, defaultPlan.items[1].action)
        assertEquals(0, defaultPlan.actionableItems.size)

        val rerasterPlan = EnhancePlanner.plan(
            candidates,
            EnhanceRuleConfig(rerasterVectors = true, includeReferenceLayers = true),
        )
        assertEquals(EnhancePlanAction.VECTOR_RERASTER, rerasterPlan.items[0].action)
        assertEquals(800, rerasterPlan.items[0].targetWidth)
        assertEquals(EnhancePlanAction.PROCESS, rerasterPlan.items[1].action)
        assertEquals(1, rerasterPlan.vectorRerasterItems.size)
        assertEquals(1, rerasterPlan.actionableItems.size)
    }

    @Test
    fun clampsOutputToSixteenMegapixels() {
        val candidates = listOf(
            // 1500x1500 @ 4x = 36 MP (>16 MP) -> downgrades to 2x (3000x3000 = 9 MP <= 16 MP)
            EnhanceCandidate(itemKey = "downgrade", layerIds = listOf("downgrade"), displayName = "Downgrade", width = 1500, height = 1500),
            // 4000x4000 @ 2x = 64 MP; even 1x = 16 MP exactly -> downgrades to 1x (4000x4000 = 16,000,000 <= 16,777,216)
            EnhanceCandidate(itemKey = "at_limit", layerIds = listOf("at_limit"), displayName = "At Limit", width = 4000, height = 4000),
            // 5000x4000 = 20 MP already > 16 MP -> proportionally clamped below 16,777,216
            EnhanceCandidate(itemKey = "oversize", layerIds = listOf("oversize"), displayName = "Oversize", width = 5000, height = 4000),
        )
        val plan = EnhancePlanner.plan(candidates, EnhanceRuleConfig(preset = EnhanceRulePreset.UNIFORM_4X))
        val byKey = plan.items.associateBy { it.itemKey }

        val dg = byKey.getValue("downgrade")
        assertEquals(2, dg.effectiveScale)
        assertEquals(3000, dg.targetWidth)
        assertTrue(EnhancePlanFlag.CLAMPED_TO_16MP in dg.flags)
        assertTrue(EnhancePlanFlag.DOWNGRADED_SCALE in dg.flags)
        assertTrue(dg.outputPixels <= AssetBridgeConstants.MAX_OUTPUT_PIXELS)

        val lim = byKey.getValue("at_limit")
        assertEquals(1, lim.effectiveScale)
        assertTrue(lim.outputPixels <= AssetBridgeConstants.MAX_OUTPUT_PIXELS)
        assertTrue(EnhancePlanFlag.CLAMPED_TO_16MP in lim.flags)

        val over = byKey.getValue("oversize")
        assertTrue(over.outputPixels <= AssetBridgeConstants.MAX_OUTPUT_PIXELS)
        assertTrue(EnhancePlanFlag.CLAMPED_TO_16MP in over.flags)
        assertTrue(EnhancePlanFlag.CLAMPED_TO_MAX_INPUT_SIDE in over.flags)
    }

    @Test
    fun supportsCustomRulesTagOverridesAndItemOverrides() {
        val candidates = listOf(
            EnhanceCandidate(itemKey = "eye_l", layerIds = listOf("eye_l"), displayName = "Eye L", width = 400, height = 400, tags = setOf("irides", "eye")),
            EnhanceCandidate(itemKey = "shirt", layerIds = listOf("shirt"), displayName = "Shirt", width = 400, height = 400, tags = setOf("body")),
            EnhanceCandidate(itemKey = "skip_me", layerIds = listOf("skip_me"), displayName = "Skip Me", width = 100, height = 100),
        )
        val config = EnhanceRuleConfig(
            preset = EnhanceRulePreset.CUSTOM_RULES,
            customThresholds = listOf(CustomRuleThreshold(maxLongEdge = 512, scale = 2)),
            tagScaleOverrides = mapOf("eye" to 4),
            itemScaleOverrides = mapOf("skip_me" to 0),
        )
        val plan = EnhancePlanner.plan(candidates, config) { it.itemKey == "eye_l" }
        val byKey = plan.items.associateBy { it.itemKey }

        assertEquals(4, byKey.getValue("eye_l").effectiveScale)
        assertTrue(EnhancePlanFlag.CACHE_HIT in byKey.getValue("eye_l").flags)
        assertEquals(2, byKey.getValue("shirt").effectiveScale)
        assertEquals(EnhancePlanAction.SKIP_DISABLED, byKey.getValue("skip_me").action)
    }

    @Test
    fun committerBuildsAtomicReplaceImageAndAtlasPack() {
        val raster = solidRaster(16, 16)
        val items = listOf(
            EnhanceCommitItem(
                itemKey = "mat_1",
                materialId = "mat_1",
                layerIds = listOf("layer_a", "layer_b"),
                raster = raster,
                fit = WorkspaceImageFit.STRETCH,
                rebuildMesh = false,
            ),
        )
        val edits = AssetBridgeCommitter.buildTextureEdits(items, autoPackAtlas = true, packByMesh = true)
        assertEquals(3, edits.size)
        assertTrue(edits[0] is WorkspaceTextureEdit.ReplaceImage)
        assertTrue(edits[1] is WorkspaceTextureEdit.ReplaceImage)
        assertTrue(edits[2] is WorkspaceTextureEdit.Pack)

        val plan = AssetBridgeCommitter.buildPlan(items, autoPackAtlas = true, preferMaterialReplace = true)
        assertEquals(2, plan.documentOperations.size)
        assertEquals("material_replace_image", plan.documentOperations[0].operation)
        assertEquals("atlas_pack", plan.documentOperations[1].operation)

        assertFailsWith<IllegalArgumentException> {
            AssetBridgeCommitter.buildTextureEdits(
                listOf(EnhanceCommitItem("huge", layerIds = listOf("x"), raster = LayerRaster(5000, 4000, ByteArray(1)))),
            )
        }
    }
}
