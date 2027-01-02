/** Verifies what the layer and context renders draw for the source layers of a project made from artwork. */
package io.github.psd2live.application

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRenderedView
import io.github.psd2live.project.WorkspaceViewBackground
import io.github.psd2live.project.WorkspaceViewOutputSpec
import io.github.psd2live.scenario.Studio
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SourceLayerRenderTest {
	@TempDir lateinit var temp: Path

	@Test
	fun aLayerRenderDrawsTheLayerAlone() = opened { views ->
		views.renderLayer("Body", WorkspaceViewBackground.TRANSPARENT, output).let { body ->
			assertEquals(listOf(8f, 8f, 40f, 40f), body.rect)
			body.shows(RED, 12f, 20f)
			body.shows(GREEN, 36f, 20f)
		}
		views.renderLayer("Dense", WorkspaceViewBackground.TRANSPARENT, output).let { dense ->
			assertEquals(listOf(40f, 40f, 56f, 56f), dense.rect)
			dense.shows(BLUE, 44f, 48f)
			dense.shows(YELLOW, 52f, 48f)
		}
		views.renderLayer("Hidden", WorkspaceViewBackground.TRANSPARENT, output).shows(MAGENTA, 50f, 16f)
	}

	@Test
	fun aContextRenderTintsTheLayerAmongTheVisibleOnes() = opened { views ->
		views.renderContext("Dense", 0.2f, 1f, WorkspaceViewBackground.TRANSPARENT, output).let { view ->
			view.shows(listOf(0, 125, 255, 255), 42f, 42f, "the focused layer")
			view.shows(listOf(107, 232, 148, 255), 54f, 54f, "its far corner")
			view.shows(CLEAR, 60f, 60f, "beyond it")
			view.shows(RED, 12f, 20f, "another layer")
			view.shows(CLEAR, 50f, 16f, "a hidden layer")
		}
		// The art of the layer is eight by eight in the middle of it, and the frame is twice that.
		assertEquals(listOf(8f, 42f, 24f, 58f), views.renderContext("Loose", 0.5f, 1f, WorkspaceViewBackground.TRANSPARENT, output).rect)
	}

	@Test
	fun anUnknownLayerIsRefused() = opened { views ->
		for (render in listOf<suspend () -> WorkspaceRenderedView>(
			{ views.renderLayer("Nobody", WorkspaceViewBackground.TRANSPARENT, output) },
			{ views.renderContext("Nobody", 0.5f, 1f, WorkspaceViewBackground.TRANSPARENT, output) },
		)) assertEquals("Layer not found: Nobody", assertFailsWith<IllegalArgumentException> { render() }.message)
	}

	private val output = WorkspaceViewOutputSpec(targetLongEdge = 640)
	private val WorkspaceRenderedView.rect get() = listOf(canvasRect.left, canvasRect.top, canvasRect.right, canvasRect.bottom)

	private fun WorkspaceRenderedView.shows(expected: List<Int>, x: Float, y: Float, message: String = "") {
		val image = PngCodec.read(png)
		val column = ((x - rect[0]) / (rect[2] - rect[0]) * image.width).toInt(); val row = ((y - rect[1]) / (rect[3] - rect[1]) * image.height).toInt()
		val actual = List(4) { image.rgba[(row * image.width + column) * 4 + it].toInt() and 0xFF }
		val same = if (expected[3] == 0) actual[3] == 0 else expected.indices.all { abs(expected[it] - actual[it]) <= 24 }
		assertTrue(same, "$message: expected $expected at $x, $y, found $actual")
	}

	private fun opened(check: suspend (WorkspaceRenderSession) -> Unit) = Studio(temp, emptySet()).use { studio ->
		val layers = listOf(
			layer("Body", 0, LayerBounds(8, 8, 32, 32)) { x, _ -> if (x < 16) RED else GREEN },
			layer("Dense", 1, LayerBounds(40, 40, 16, 16), density = 2) { x, _ -> if (x < 16) BLUE else YELLOW },
			layer("Hidden", 2, LayerBounds(42, 8, 16, 16), visible = false) { _, _ -> MAGENTA },
			layer("Loose", 3, LayerBounds(8, 44, 20, 12)) { x, y -> if (x in 4 until 12 && y in 2 until 10) RED else CLEAR },
		)
		studio.open(WorkspaceDocument(
			source = WorkspaceSourceArt(64, 64, layers, emptyList()),
			layerVisibility = emptyMap(),
			layerOverrides = layers.associate { it.id.raw to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.OBJECTS, side = Side.NONE) },
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false)),
		))
		runBlocking { check(WorkspaceRenderSession(studio.runtime.read(), { it })) }
	}

	private fun layer(id: String, order: Int, bounds: LayerBounds, density: Int = 1, visible: Boolean = true, color: (Int, Int) -> List<Int>): WorkspaceSourceLayer {
		val width = bounds.width * density
		val rgba = ByteArray(width * bounds.height * density * 4) { color(it / 4 % width, it / 4 / width)[it % 4].toByte() }
		return WorkspaceSourceLayer(id = LayerId(id), name = id, groupPath = "", kind = SourceLayerKind.Raster, visible = visible, order = order, bounds = bounds,
			opacity = 1f, clipped = false, blend = LayerBlend.Normal, channelMask = ChannelMask.ALL, raster = LayerRaster(width, bounds.height * density, rgba),
			sourceAssetId = null, sourceSpatialReferenceId = null, derived = false)
	}

	private companion object {
		val RED = listOf(255, 0, 0, 255)
		val GREEN = listOf(0, 255, 0, 255)
		val MAGENTA = listOf(255, 0, 255, 255)
		val BLUE = listOf(0, 0, 255, 255)
		val YELLOW = listOf(255, 255, 0, 255)
		val CLEAR = listOf(0, 0, 0, 0)
	}
}
