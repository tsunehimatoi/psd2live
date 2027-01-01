/**
 * Verifies straight-alpha hygiene, alpha bleeding, split RGB/alpha upscaling,
 * chroma-key despill, alignment drift correction, LRU disk caching, and secret redaction.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.document.art.LayerRaster
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlphaSafePipelineTest {
    private fun makeRaster(w: Int, h: Int, pixelFn: (x: Int, y: Int) -> IntArray): LayerRaster {
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = pixelFn(x, y)
                val o = (y * w + x) * 4
                rgba[o] = px[0].toByte()
                rgba[o + 1] = px[1].toByte()
                rgba[o + 2] = px[2].toByte()
                rgba[o + 3] = px[3].toByte()
            }
        }
        return LayerRaster(w, h, rgba)
    }

    private fun px(raster: LayerRaster, x: Int, y: Int): IntArray {
        val o = (y * raster.width + x) * 4
        return intArrayOf(
            raster.rgba[o].toInt() and 0xFF,
            raster.rgba[o + 1].toInt() and 0xFF,
            raster.rgba[o + 2].toInt() and 0xFF,
            raster.rgba[o + 3].toInt() and 0xFF,
        )
    }

    @Test
    fun zeroTransparentRgbCleansDirtyTransparentPixels() {
        val dirty = makeRaster(4, 4) { x, y ->
            if (x == 1 && y == 1) intArrayOf(200, 100, 50, 255)
            else intArrayOf(255, 255, 255, 0)
        }
        assertTrue(AlphaSafePipeline.validateStraightRgba(dirty).isNotEmpty())
        val clean = AlphaSafePipeline.zeroTransparentRgb(dirty)
        assertTrue(AlphaSafePipeline.validateStraightRgba(clean).isEmpty())
        assertEquals(listOf(200, 100, 50, 255), px(clean, 1, 1).toList())
        assertEquals(listOf(0, 0, 0, 0), px(clean, 0, 0).toList())
    }

    @Test
    fun bleedAlphaPropagatesColorOutwardWithoutChangingAlpha() {
        val src = makeRaster(16, 16) { x, y ->
            if (x in 6..9 && y in 6..9) intArrayOf(220, 40, 80, 255)
            else intArrayOf(0, 0, 0, 0)
        }
        val bled = AlphaSafePipeline.bleedAlpha(src, radius = 4)

        // Original opaque pixel untouched
        assertEquals(listOf(220, 40, 80, 255), px(bled, 7, 7).toList())
        // 3 pixels away from foreground box: RGB filled with foreground color, alpha remains 0
        val near = px(bled, 3, 7)
        assertEquals(220, near[0])
        assertEquals(40, near[1])
        assertEquals(80, near[2])
        assertEquals(0, near[3])
        // Far outside radius=4: remains untouched (0,0,0,0)
        assertEquals(listOf(0, 0, 0, 0), px(bled, 0, 0).toList())
    }

    @Test
    fun splitRgbAlphaBleedPreservesCleanStraightAlphaAfterUpscale() {
        val src = makeRaster(32, 32) { x, y ->
            if (x in 8..23 && y in 8..23) intArrayOf(180, 90, 240, 255)
            else if (x in 7..24 && y in 7..24) intArrayOf(180, 90, 240, 128)
            else intArrayOf(0, 0, 0, 0)
        }
        val prepared = AlphaSafePipeline.prepareInput(src, AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED, bleedRadius = 8)
        // Provider receives opaque RGB
        assertEquals(255, px(prepared.providerRaster, 0, 0)[3])

        // Simulate an RGB-only 2x upscaler returning solid color everywhere with alpha=255
        val mockUpscaledRgb = makeRaster(64, 64) { _, _ -> intArrayOf(182, 92, 242, 255) }
        val finalized = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = src,
            rawOutput = mockUpscaledRgb,
            targetWidth = 64,
            targetHeight = 64,
            autoCorrectSmallDrift = false,
        )
        assertEquals(64, finalized.raster.width)
        assertEquals(64, finalized.raster.height)
        assertTrue(AlphaSafePipeline.validateStraightRgba(finalized.raster).isEmpty())
        // Corner is transparent with RGB strictly zeroed
        assertEquals(listOf(0, 0, 0, 0), px(finalized.raster, 0, 0).toList())
        // Center is opaque with upscaled RGB
        assertEquals(listOf(182, 92, 242, 255), px(finalized.raster, 32, 32).toList())
    }

    @Test
    fun chromaKeyDespillRecoversForegroundAndRemovesBackground() {
        val src = makeRaster(32, 32) { x, y ->
            if (x in 8..23 && y in 8..23) intArrayOf(30, 160, 60, 255) // Green foreground -> should not pick green key
            else intArrayOf(0, 0, 0, 0)
        }
        val key = AlphaSafePipeline.pickOptimalChromaKey(src)
        assertFalse(key == Triple(0, 255, 0), "Key color should avoid foreground green")

        val prepared = AlphaSafePipeline.prepareInput(src, AlphaHandlingMode.CHROMA_KEY_DESPILL)
        val finalized = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = src,
            rawOutput = prepared.providerRaster,
            targetWidth = 32,
            targetHeight = 32,
            autoCorrectSmallDrift = false,
        )
        assertEquals(listOf(0, 0, 0, 0), px(finalized.raster, 1, 1).toList())
        assertEquals(255, px(finalized.raster, 16, 16)[3])
        assertEquals(30, px(finalized.raster, 16, 16)[0])
        assertEquals(160, px(finalized.raster, 16, 16)[1])
    }

    @Test
    fun alignmentDriftDetectionFindsKnownShiftAndAutoCorrectsSmallDrift() {
        val src = makeRaster(64, 64) { x, y ->
            val dx = x - 32
            val dy = y - 32
            if (dx * dx + dy * dy <= 14 * 14) {
                intArrayOf((100 + x * 2).coerceAtMost(255), (80 + y * 2).coerceAtMost(255), 180, 255)
            } else {
                intArrayOf(0, 0, 0, 0)
            }
        }
        // Small drift: +4px X, -3px Y
        val smallShifted = AlphaSafePipeline.shiftRaster(src, shiftX = 4, shiftY = -3)
        val smallCheck = AlphaSafePipeline.detectAlignmentDrift(src, smallShifted)
        assertTrue(abs(smallCheck.dxPx - 4f) <= 1.2f, "Expected dx ~ 4.0, got ${smallCheck.dxPx}")
        assertTrue(abs(smallCheck.dyPx - (-3f)) <= 1.2f, "Expected dy ~ -3.0, got ${smallCheck.dyPx}")

        // Finalize with autoCorrectSmallDrift=true fixes the shift cleanly
        val prepared = AlphaSafePipeline.prepareInput(src, AlphaHandlingMode.NATIVE_RGBA)
        val corrected = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = src,
            rawOutput = smallShifted,
            targetWidth = 64,
            targetHeight = 64,
            autoCorrectSmallDrift = true,
            maxAutoCorrectPx = 6f,
        )
        assertTrue(corrected.alignment.maxDriftPx <= 1.2f, "Expected corrected drift <= 1.2px, got ${corrected.alignment.maxDriftPx}")
        assertTrue(corrected.autoCorrectedShiftX != 0 || corrected.autoCorrectedShiftY != 0)

        // Large drift: +14px X -> flags ALIGNMENT_DRIFT warning
        val largeShifted = AlphaSafePipeline.shiftRaster(src, shiftX = 14, shiftY = 0)
        val largeCheck = AlphaSafePipeline.detectAlignmentDrift(src, largeShifted)
        assertTrue(largeCheck.driftWarning, "Expected driftWarning for 14px shift, got $largeCheck")
    }

    @Test
    fun diskCacheRoundTripsAndEnforcesLruQuota() {
        val tmpDir = Files.createTempDirectory("p2l-cache-test-")
        try {
            val cache = AssetBridgeCache(cacheDir = tmpDir, maxBytes = 10_000L)
            val rasterA = makeRaster(16, 16) { x, y -> intArrayOf(x * 10, y * 10, 120, 255) }
            val rasterB = makeRaster(16, 16) { x, y -> intArrayOf(255 - x * 10, y * 5, 60, 255) }

            val keyA = cache.computeKey(rasterA.rgba, "builtin_ncnn", "anime", "{}", AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED, 2)
            val keyB = cache.computeKey(rasterB.rgba, "builtin_ncnn", "anime", "{}", AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED, 2)

            assertNull(cache.get(keyA))
            cache.put(keyA, BridgeItemOutput(rasterA, warnings = listOf("ok")))
            assertTrue(cache.contains(keyA))
            val hit = cache.get(keyA)
            assertNotNull(hit)
            assertTrue(hit.cacheHit)
            assertEquals(16, hit.raster.width)
            assertTrue(hit.raster.rgba.contentEquals(rasterA.rgba))

            // Tight quota cache triggers LRU eviction
            val tinyCache = AssetBridgeCache(cacheDir = tmpDir, maxBytes = 100L)
            tinyCache.put(keyB, BridgeItemOutput(rasterB))
            assertTrue(tinyCache.sizeBytes() <= 100L)
            cache.clear()
            assertEquals(0, cache.entryCount())
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun configStoreIsolatesProfilesAndRedactsSecrets() {
        val tmpDir = Files.createTempDirectory("p2l-config-test-")
        try {
            val storePath = tmpDir.resolve("asset-bridge-profiles.json")
            val store = AssetBridgeConfigStore(storePath)
            val initial = store.load()
            assertEquals("builtin_ncnn", initial.profiles.first().providerId)

            val custom = AssetBridgeProfile(
                id = "gemini-personal",
                name = "Gemini Personal",
                providerId = "gemini_nano_banana",
                config = buildJsonObject {
                    put("apiKey", "sk-super-secret-value-12345")
                    put("baseUrl", "https://generativelanguage.googleapis.com")
                },
            )
            store.upsertProfile(custom)
            assertTrue(storePath.exists())
            assertEquals("sk-super-secret-value-12345", store.getProfile("gemini-personal")?.config?.get("apiKey")?.toString()?.trim('"'))

            val redacted = AssetBridgeConfigStore.redactConfig(custom.config)
            assertEquals("\"<redacted>\"", redacted["apiKey"].toString())
            assertFalse("sk-super-secret" in AssetBridgeSecrets.redact("Authorization: Bearer sk-super-secret-value-12345"))
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
