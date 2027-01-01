/**
 * Verifies part-role inference from layer names, spatial placement, user overrides,
 * tag resolution, brow-side inference, and scene-rebuild parity.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.SceneState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a layer is within its part ([PartRole]): read off its name, its place among its part's layers, and set by the user's tags. */
class PartRolesTest {
	@Test fun unnamedUnilateralBrowsUsePlacementAndBilateralArtworkStaysIntact() {
		val right = layer("right", SemanticTag.EYEBROW, Side.NONE, 5, 5, 20, 9)
		val left = layer("left", SemanticTag.EYEBROW, Side.NONE, 44, 5, 59, 9)
		val both = layer("both", SemanticTag.EYEBROW, Side.NONE, 5, 5, 59, 9)
		val inferred = CharacterAnalyzer.inferBrowSides(listOf(right, left, both), 32f)
		assertEquals(listOf(Side.RIGHT, Side.LEFT, Side.NONE), inferred.map { it.semantic.side })
		assertEquals(Side.NONE, CharacterAnalyzer.inferBrowSides(listOf(right), 32f, setOf("right")).single().semantic.side)
	}
	private fun layer(id: String, tag: SemanticTag, side: Side, x0: Int, y0: Int, x1: Int, y1: Int, grey: Int = 120,
	                  blend: LayerBlend = LayerBlend.Normal, name: String = id): ClassifiedLayer {
		val width = 64; val height = 64
		val rgba = ByteArray(width * height * 4)
		for (y in y0 until y1) for (x in x0 until x1) {
			val o = (y * width + x) * 4
			rgba[o] = grey.toByte(); rgba[o + 1] = grey.toByte(); rgba[o + 2] = grey.toByte(); rgba[o + 3] = -1
		}
		val source = WorkspaceSourceLayer(LayerId(id), name, "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, width, height), 1f,
			false, blend, ChannelMask.ALL, LayerRaster(width, height, rgba), null, null, false)
		val bounds = Bounds(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat())
		return ClassifiedLayer(source, LayerSemantic(tag, side, normalizedName = name, confidence = 1f), bounds, bounds.centerX, bounds.centerY,
			(x1 - x0) * (y1 - y0))
	}

	@Test fun namesAndFoldersNameTheRoleTheirPartCanHave() {
		assertEquals(PartRole.HIGHLIGHT, PartRoles.fromName("右目ハイライト", "", SemanticTag.IRIDES))
		assertEquals(PartRole.LOWER, PartRoles.fromName("下睫毛 左", "", SemanticTag.EYELASH))
		assertEquals(PartRole.SHADOW, PartRoles.fromName("眼影", "", SemanticTag.EYELASH))
		assertEquals(PartRole.BLUSH, PartRoles.fromName("腮红", "", SemanticTag.FACE_DETAIL))
		assertEquals(PartRole.SIDE, PartRoles.fromName("横髪R", "", SemanticTag.FRONT_HAIR))
		assertEquals(PartRole.HIGHLIGHT, PartRoles.fromName("layer 3", "head/eye/高光", SemanticTag.IRIDES), "a folder names its layers' role")
		assertNull(PartRoles.fromName("高光", "", SemanticTag.NOSE), "a nose has no highlight role")
	}

	@Test fun aLayersPlaceAmongItsPartNamesWhatItsNameDoesNot() {
		val iris = layer("iris", SemanticTag.IRIDES, Side.LEFT, 10, 10, 30, 34)
		val glint = layer("glint", SemanticTag.IRIDES, Side.LEFT, 14, 13, 19, 18, grey = 250)
		val pupil = layer("pupil", SemanticTag.IRIDES, Side.LEFT, 17, 19, 23, 25, grey = 10)
		val white = layer("white", SemanticTag.EYEWHITE, Side.LEFT, 6, 12, 34, 32)
		val lash = layer("lash", SemanticTag.EYELASH, Side.LEFT, 4, 8, 36, 14)
		val lower = layer("lower", SemanticTag.EYELASH, Side.LEFT, 10, 30, 30, 32)
		val lid = layer("lid", SemanticTag.EYELASH, Side.LEFT, 8, 4, 32, 6)
		val shade = layer("shade", SemanticTag.FACE_DETAIL, Side.NONE, 0, 40, 20, 50, blend = LayerBlend.Multiply)
		val roles = PartRoles.infer(listOf(iris, glint, pupil, white, lash, lower, lid, shade), emptyMap()).associate { it.source.id.raw to it.semantic.role }
		assertEquals(mapOf("iris" to null, "glint" to PartRole.HIGHLIGHT, "pupil" to PartRole.PUPIL, "white" to null, "lash" to null,
			"lower" to PartRole.LOWER, "lid" to PartRole.LID, "shade" to PartRole.SHADOW), roles)
	}

	@Test fun theUsersRoleWinsAndPlainKeepsTheGuessAway() {
		val iris = layer("iris", SemanticTag.IRIDES, Side.LEFT, 10, 10, 30, 34)
		val glint = layer("glint", SemanticTag.IRIDES, Side.LEFT, 14, 13, 19, 18, grey = 250, name = "高光")
		fun role(override: LayerClassificationOverride?) = PartRoles.infer(listOf(iris, glint), listOfNotNull(override?.let { "glint" to it }).toMap())
			.single { it.source.id.raw == "glint" }.semantic.role
		assertEquals(PartRole.HIGHLIGHT, role(null))
		assertNull(role(LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.LEFT, role = PartRole.PLAIN)))
		assertEquals(PartRole.PUPIL, role(LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.LEFT, role = PartRole.PUPIL)))
		assertNull(role(LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.LEFT, role = PartRole.SKIRT)), "a role the part cannot have")
	}

	@Test fun roleWordsAreTagsTheGeneratorsRead() {
		val resolution = LayerTags.resolve(setOf("eye", "iris", "left", "highlight", "外套"))
		assertEquals(Triple(SemanticTag.IRIDES, Side.LEFT, PartRole.HIGHLIGHT), Triple(resolution.tag, resolution.side, resolution.role))
		assertEquals(setOf("外套"), resolution.user)
		assertTrue("highlight" in LayerTags.of(SemanticTag.IRIDES, Side.LEFT, PartRole.HIGHLIGHT))
		assertEquals(LayerTags.of(SemanticTag.IRIDES, Side.LEFT), LayerTags.of(SemanticTag.IRIDES, Side.LEFT, PartRole.PLAIN))
		assertEquals(PartRole.PLAIN, LayerClassificationOverride.of(setOf("eye", "iris"), LayerVariant.NONE, cleared = true).role)
		assertNull(LayerClassificationOverride.of(setOf("eye", "iris"), LayerVariant.NONE).role)
		// An override without a role reads into revision identities as it did before roles.
		assertEquals("LayerClassificationOverride(type=PRESET, tag=FACE, side=NONE, parameter=, switchId=0)",
			LayerClassificationOverride(SemanticTag.FACE, Side.NONE).toString())
	}

	/** A rebuild from the scene reads the layers through its caches; it must see in the art what the import saw. */
	@Test fun aRebuildFromTheSceneInfersTheRolesAndSidesTheImportDid() {
		fun art(id: String, name: String, x0: Int, y0: Int, x1: Int, y1: Int) =
			layer(id, SemanticTag.UNKNOWN, Side.NONE, x0, y0, x1, y1, name = name).source
		val layers = listOf(art("light", "ハイライト_r", 14, 25, 17, 28), art("iris", "irides_r", 11, 24, 21, 34),
			art("white_r", "eyewhite_r", 8, 24, 24, 34), art("white_l", "eyewhite_l", 40, 24, 56, 34),
			art("tint_r", "eyelid tint", 9, 36, 23, 38), art("tint_l", "eyelid tint", 41, 36, 55, 38),
			art("brow_r", "eyebrow", 8, 16, 24, 19), art("brow_l", "eyebrow", 40, 16, 56, 19),
			art("blush", "blush", 10, 42, 54, 48), art("top", "topwear", 10, 56, 54, 64), art("face", "face", 4, 8, 60, 58))
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		fun rebuilt(overrides: Map<String, LayerClassificationOverride> = emptyMap(), layers: List<SourceLayer>): Map<String, LayerSemantic> {
			val source = WorkspaceSourceArt(64, 64, layers, emptyList())
			val config = PipelineConfig(layerOverrides = overrides)
			val analysis = pipeline.buildPreviewFromScene(AssetPool.Empty, SceneState(canvasWidth = 64, canvasHeight = 64),
				config = config, source = source).first.analysis
			return analysis.layers.associate { it.source.id.raw to it.semantic }.also {
				assertEquals(CharacterAnalyzer.analyze(source, config).layers.associate { layer -> layer.source.id.raw to layer.semantic }, it)
			}
		}
		val inferred = rebuilt(layers = layers)
		assertEquals(mapOf("light" to PartRole.HIGHLIGHT, "blush" to PartRole.BLUSH, "tint_r" to PartRole.EYE_DETAIL, "tint_l" to PartRole.EYE_DETAIL),
			inferred.mapNotNull { (id, semantic) -> semantic.role?.let { id to it } }.toMap())
		assertEquals(listOf(Side.RIGHT, Side.LEFT, Side.RIGHT, Side.LEFT),
			listOf("brow_r", "brow_l", "tint_r", "tint_l").map { inferred.getValue(it).side })

		// The same pipeline keeps its caches: what the user sets replaces the guess, and the guess comes back after it.
		val chosen = rebuilt(mapOf("light" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.RIGHT, role = PartRole.PLAIN),
			"brow_r" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.EYEBROW, Side.NONE)), layers)
		assertNull(chosen.getValue("light").role)
		assertEquals(Side.NONE, chosen.getValue("brow_r").side)
		assertEquals(inferred, rebuilt(layers = layers))
		val shaded = layers.map { if (it.id.raw != "top") it else object : SourceLayer by it { override val blend = LayerBlend.Multiply } }
		assertEquals(PartRole.SHADOW, rebuilt(layers = shaded).getValue("top").role)
	}

	@Test fun crossSideEyelashIsNotInferredAsOppositeEyesLid() {
		val rightWhite = layer("white-r", SemanticTag.EYEWHITE, Side.RIGHT, 8, 24, 18, 32)
		val rightLash = layer("lash-r", SemanticTag.EYELASH, Side.RIGHT, 6, 22, 20, 27)
		val strayUpperRight = layer("stray-lid", SemanticTag.EYELASH, Side.RIGHT, 46, 18, 54, 21)

		val inferred = PartRoles.infer(listOf(rightWhite, rightLash, strayUpperRight), emptyMap())
			.associate { it.source.id.raw to it.semantic.role }

		assertNull(inferred["stray-lid"])
	}
}
