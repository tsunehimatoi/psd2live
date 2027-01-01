/**
 * Integration tests for legacy texture-upscale schema omission, complex external
 * SVG scaling, and composite SVG splitting with defs and kit tokens.
 */
package io.github.psd2live.application

import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WorkspaceVectorSplitAndImportTest {

    @Test
    fun legacyTextureUpscaleIgnoredOnDecodeAndOmittedOnEncode() {
        val base = PipelineConfig(atlasSize = 2048)
        val encoded = WorkspaceSettingsCodec.encode(base)
        assertFalse("textureUpscale" in encoded, "encode should no longer emit textureUpscale")

        val legacyJson = buildJsonObject {
            encoded.forEach { (k, v) -> put(k, v) }
            putJsonObject("textureUpscale") {
                put("scale", 2)
                put("noiseLevel", 1)
                put("tileSize", 256)
                put("neuralAlpha", true)
            }
        }
        val decoded = WorkspaceSettingsCodec.decode(legacyJson)
        assertEquals(2048, decoded.atlasSize)

        val nullLegacyJson = buildJsonObject {
            put("atlasSize", 4096)
            put("textureUpscale", JsonNull)
        }
        assertEquals(4096, WorkspaceSettingsCodec.decode(nullLegacyJson).atlasSize)
    }

    @Test
    fun externalComplexSvgScalesCleanlyToHighResolution() {
        val rawSvg = "\uFEFF" + """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
            <svg:svg xmlns:svg="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"
                     width="40" height="20" viewBox="0 0 40 20">
              <svg:defs>
                <svg:linearGradient id="gradBase" x1="0%" y1="0%" x2="100%" y2="0%">
                  <svg:stop offset="0%" stop-color="#224488"/>
                  <svg:stop offset="100%" stop-color="#44ccff"/>
                </svg:linearGradient>
                <svg:linearGradient id="gradLink" href="#gradBase"/>
              </svg:defs>
              <svg:style>
                :root { --accent: #ff3366; }
                #grp .fill0 { fill: var(--accent); }
              </svg:style>
              <svg:g id="grp">
                <svg:rect class="fill0" x="2" y="2" width="14" height="16"/>
                <svg:circle cx="30" cy="10" r="8" fill="url(#gradLink)"/>
              </svg:g>
            </svg:svg>
        """.trimIndent()

        val prepared = WorkspaceVectorDrawing.prepareExternal(rawSvg)
        assertEquals(40, prepared.naturalWidth)
        assertEquals(20, prepared.naturalHeight)

        // Render at 4x (160x80). If root width/height were not stripped, Skia would clip to 40x20 top-left.
        val raster = WorkspaceVectorDrawing.render(prepared.svg, kit = null, width = 160, height = 80)
        assertEquals(160, raster.width)
        assertEquals(80, raster.height)

        // Check bottom-right quadrant (circle centered at (30, 10) -> (120, 40), radius 32 -> covers x=120, y=55)
        val alphaTopLeft = raster.rgba[(40 * raster.width + 36) * 4 + 3].toInt() and 255
        val alphaBottomRight = raster.rgba[(55 * raster.width + 125) * 4 + 3].toInt() and 255
        assertTrue(alphaTopLeft > 200, "Top-left rect should be opaque after 4x render, got alpha=$alphaTopLeft")
        assertTrue(alphaBottomRight > 200, "Bottom-right circle should be opaque after 4x render, got alpha=$alphaBottomRight")
    }

    @Test
    fun splitCompositeSvgPreservesCanvasAlignmentDefsAndKitTokens() {
        val compositeSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
              <defs>
                <linearGradient id="g_hair" x1="0" y1="0" x2="1" y2="1">
                  <stop offset="0%" stop-color="#3355aa"/>
                  <stop offset="100%" stop-color="#6699ff"/>
                </linearGradient>
                <linearGradient id="g_eye" x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stop-color="#112233"/>
                  <stop offset="100%" stop-color="#88aacc"/>
                </linearGradient>
              </defs>
              <style>
                .skin { fill: var(--kitColor); }
              </style>
              <g id="root_wrap" transform="translate(5, 5)">
                <g id="back_hair">
                  <rect x="5" y="5" width="40" height="40" fill="url(#g_hair)"/>
                </g>
                <g id="face">
                  <rect class="skin" x="20" y="20" width="40" height="40"/>
                </g>
                <g id="eye_l">
                  <circle cx="75" cy="75" r="10" fill="url(#g_eye)"/>
                </g>
              </g>
            </svg>
        """.trimIndent()

        val inspected = WorkspaceVectorSplit.inspectParts(compositeSvg)
        assertEquals(listOf("back_hair", "face", "eye_l"), inspected.map { it.name })

        val kit = DrawingKit(colors = mapOf("kitColor" to "#ffddcc"))
        val basePlacement = LayerCanvasRect(10f, 20f, 100f, 100f)
        val parts = WorkspaceVectorSplit.split(
            svg = compositeSvg,
            kit = kit,
            mode = "groups",
            density = 4f,
            basePlacement = basePlacement,
        )
        assertEquals(3, parts.size)

        val hair = parts[0]
        val face = parts[1]
        val eye = parts[2]

        assertEquals("back_hair", hair.name)
        assertTrue(hair.svg.contains("g_hair"), "Hair part should retain used gradient g_hair")
        assertFalse(hair.svg.contains("g_eye"), "Hair part should prune unused gradient g_eye")

        assertEquals("face", face.name)
        assertTrue(face.svg.contains("var(--kitColor)"), "Face part should keep DrawingKit var(--kitColor) token")
        assertFalse(face.svg.contains("g_hair"), "Face part should prune unused gradients")

        assertEquals("eye_l", eye.name)
        assertTrue(eye.svg.contains("g_eye"), "Eye part should retain used gradient g_eye")
        assertFalse(eye.svg.contains("g_hair"), "Eye part should prune unused gradient g_hair")

        // Verify tight viewBox + 4x density scaling + exact canvas placement alignment
        // Note: eye circle at cx=75, cy=75, r=10 inside translate(5,5) -> canvas SVG coords [70..90, 70..90]
        assertTrue(eye.viewBox.width in 19f..23f, "Eye tight viewBox width should be ~20, got ${eye.viewBox.width}")
        assertTrue(abs(eye.raster.width - (eye.viewBox.width * 4f).toInt()) <= 2,
            "Eye raster width ${eye.raster.width} should match 4x viewBox width ${eye.viewBox.width * 4f}")
        val eyePlace = assertNotNull(eye.placement)
        assertTrue(abs(eyePlace.left - (basePlacement.left + eye.viewBox.left)) < 0.01f)
        assertTrue(abs(eyePlace.top - (basePlacement.top + eye.viewBox.top)) < 0.01f)

        // Verify explicit parts + keepRemainder = true
        val explicit = WorkspaceVectorSplit.split(
            svg = compositeSvg,
            kit = kit,
            requestedParts = listOf(
                WorkspaceVectorSplit.PartSpec(name = "hair_only", elements = listOf("#back_hair"), tags = setOf("hair", "back")),
            ),
            keepRemainder = true,
            density = 2f,
            basePlacement = basePlacement,
        )
        assertEquals(2, explicit.size)
        assertEquals("hair_only", explicit[0].name)
        assertEquals(setOf("hair", "back"), explicit[0].tags)
        assertEquals("remainder", explicit[1].name)
        assertTrue(explicit[1].svg.contains("var(--kitColor)") && explicit[1].svg.contains("g_eye"))
        assertFalse(explicit[1].svg.contains("g_hair"))
    }
}
