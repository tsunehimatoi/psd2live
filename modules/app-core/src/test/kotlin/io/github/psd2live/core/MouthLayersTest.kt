/**
 * Verifies layered mouth rigging, lip/teeth/tongue movement, contour fitting, and outline ownership rules.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.fit.FittedMouth
import io.github.psd2live.core.fit.MouthFit
import io.github.psd2live.core.fit.MouthFitting
import io.github.psd2live.core.fit.MouthOptions
import io.github.psd2live.algorithms.binding.MouthRig
import io.github.psd2live.algorithms.binding.MouthRig.Follow
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.core.import.Cmo3ModelImport

/** A mouth drawn in layers: each layer follows the lips its own way, and the names that say which layer is which. */
class MouthLayersTest {
	@org.junit.jupiter.api.io.TempDir lateinit var temp: java.nio.file.Path
	/** A drawn open mouth a unit wide on the canvas's level, opening 0.4 at its middle as an oval, its lip lines 0.02 thick. */
	private fun rig(inside: Float = 0.5f): MouthRig {
		val n = MouthFit.SAMPLES
		val upper = List(n) { k -> val u = MouthFit.u(k); -0.15f * 2f * sqrt(u * (1f - u)) }
		val lower = List(n) { k -> val u = MouthFit.u(k); 0.25f * 2f * sqrt(u * (1f - u)) }
		return MouthRig(MouthFit(0f, 0f, 1f, 0f, 1f, upper, lower), MouthOptions(inside = inside), lineWidth = 0.02f)
	}

	private val shut get() = rig().pose(0f, 0f)

	@Test fun theDrawnPoseLeavesEveryLayerWhereItIs() {
		val rig = rig()
		val drawn = rig.pose(0f, 1f)
		for (follow in Follow.entries) for ((u, v) in listOf(0.5f to -0.17f, 0.3f to 0.05f, 0.5f to 0.27f, 0.5f to -0.4f, -0.1f to 0f)) {
			val (du, dv) = rig.moveAs(follow, u, v, drawn)
			assertTrue(abs(du) < 1e-4f && abs(dv) < 1e-4f, "$follow moves ($u, $v) by ($du, $dv) at the drawing")
		}
	}

	@Test fun shutTheTwoLipLinesMeetInOneAndKeepTheirThickness() {
		val rig = rig()
		// The upper line's band just inside the upper edge, the lower line's just inside the lower edge.
		fun at(follow: Follow, v: Float) = v + rig.moveAs(follow, 0.5f, v, shut).second
		val upperTop = at(Follow.UPPER_LINE, -0.15f); val upperBottom = at(Follow.UPPER_LINE, -0.13f)
		val lowerTop = at(Follow.LOWER_LINE, 0.23f); val lowerBottom = at(Follow.LOWER_LINE, 0.25f)
		assertEquals(0.02f, upperBottom - upperTop, 1e-4f, "the upper line keeps its thickness")
		assertEquals(0.02f, lowerBottom - lowerTop, 1e-4f, "the lower line keeps its thickness")
		assertTrue(abs((upperTop + upperBottom) - (lowerTop + lowerBottom)) / 2f < 0.02f,
			"the lines meet: upper $upperTop..$upperBottom, lower $lowerTop..$lowerBottom")
	}

	@Test fun atRestTheLinesLieWhereTheyMeetSoTheHeadTurnsThemAsOne() {
		val rig = rig()
		// The bottom of the upper line and the top of the lower one, drawn apart, rest together.
		val upper = rig.atRest(floatArrayOf(0.5f, -0.13f), Follow.UPPER_LINE)
		val lower = rig.atRest(floatArrayOf(0.5f, 0.23f), Follow.LOWER_LINE)
		assertEquals(0.5f, upper[0], 1e-4f)
		// Met, the upper line's bottom lies a line's width below the lower line's top.
		assertEquals(0.02f, upper[1] - lower[1], 0.01f, "rest lines: upper ends ${upper[1]}, lower starts ${lower[1]}")
	}

	@Test fun teethMoveWholeAndStayPutWhileTheLipsPartOffThem() {
		val rig = rig()
		// A smile curves the lips; the teeth move whole, every column alike, at their drawn width.
		val smile = rig.pose(1f, 0.5f)
		val moves = listOf(0.2f, 0.5f, 0.8f).flatMap { u -> listOf(-0.14f, -0.06f).map { v -> rig.moveAs(Follow.UPPER_TEETH, u, v, smile) } }
		assertTrue(moves.maxOf { it.second } - moves.minOf { it.second } < 1e-5f, "the upper teeth bend or squash in a smile: $moves")
		assertTrue(moves.all { abs(it.first) < 1e-5f }, "the teeth keep their drawn width: $moves")
		// Over the first half of the opening the teeth stay where they sit shut; the opening uncovers them.
		for (open in listOf(0.05f, 0.25f, 0.45f)) assertEquals(rig.moveAs(Follow.UPPER_TEETH, 0.5f, -0.1f, shut).second,
			rig.moveAs(Follow.UPPER_TEETH, 0.5f, -0.1f, rig.pose(0f, open)).second, 1e-4f, "the upper teeth move at $open")
		// Never lower under the upper lip than drawn: no gap above the teeth.
		for (pose in listOf(shut, rig.pose(1f, 0.5f), rig.pose(1f, 0.25f), rig.pose(0f, 0.3f), rig.pose(-1f, 1f)))
			assertTrue(rig.moveAs(Follow.UPPER_TEETH, 0.5f, -0.1f, pose).second <= rig.edges(pose, 0.5f).first - MouthFit.sample(rig.fit.upper, 0.5f) + 1e-5f,
				"a gap opens above the teeth in $pose")
		val lowerLip = rig.moveAs(Follow.LOWER_LINE, 0.5f, 0.24f, shut).second
		val lowerTeeth = rig.moveAs(Follow.LOWER_TEETH, 0.5f, 0.2f, shut).second
		assertTrue(lowerTeeth < 0f && abs(lowerTeeth) < abs(lowerLip), "the lower teeth rise less than the lower lip, which covers them: $lowerTeeth against $lowerLip")
		// A pout keeps the teeth's width: the opening narrows over them instead.
		val pout = rig.pose(-1f, 1f)
		val left = rig.moveAs(Follow.UPPER_TEETH, 0.2f, -0.1f, pout).first; val right = rig.moveAs(Follow.UPPER_TEETH, 0.8f, -0.1f, pout).first
		assertEquals(left, right, 1e-5f, "a pout squeezes the teeth: $left against $right")
		// Rigs that widen the teeth in a smile do it evenly.
		val wide = MouthRig(rig.fit, MouthOptions(teethWiden = 0.2f), lineWidth = 0.02f)
		val l = wide.moveAs(Follow.UPPER_TEETH, 0.2f, -0.1f, wide.pose(1f, 1f)).first; val r = wide.moveAs(Follow.UPPER_TEETH, 0.8f, -0.1f, wide.pose(1f, 1f)).first
		assertTrue(l < 0f && abs(l + r) < 1e-5f, "a widening smile spreads the teeth evenly: $l, $r")
	}

	@Test fun aSmileShowsTheUpperTeethAtMostDownToTheMiddleOfItsOpening() {
		val rig = rig()
		// A row reaching 0.25 below the drawn upper edge at the middle, more than half of most smiles' opening.
		val depth = 0.25f
		for (open in listOf(0.1f, 0.3f, 0.5f, 0.8f)) {
			val smile = rig.pose(1f, open)
			val (top, bottom) = rig.edges(smile, 0.5f)
			val teethBottom = MouthFit.sample(rig.fit.upper, 0.5f) + depth + rig.teeth(0.5f, smile, upper = true, depth = depth).second
			assertTrue(teethBottom <= top + 0.5f * (bottom - top) + 1e-4f, "at $open the teeth reach $teethBottom in an opening $top..$bottom")
		}
		// The drawn pose keeps its teeth.
		assertEquals(0f, rig.teeth(0.5f, rig.pose(0f, 1f), upper = true, depth = depth).second, 1e-5f)
	}

	@Test fun theOpeningsEdgeStaysUnderItsLineInEveryPose() {
		val rig = rig()
		for (pose in listOf(shut, rig.pose(1f, 0.5f), rig.pose(-1f, 1f), rig.pose(0f, 0.25f), rig.pose(1f, 1f)))
			for (u in listOf(0.05f, 0.15f, 0.3f, 0.5f, 0.7f, 0.85f, 0.95f)) {
				// Half a line inside each drawn edge: the line's middle, where the opening's edge is drawn.
				val top = MouthFit.sample(rig.fit.upper, u) + 0.01f; val bottom = MouthFit.sample(rig.fit.lower, u) - 0.01f
				for ((v, line) in listOf(top to Follow.UPPER_LINE, bottom to Follow.LOWER_LINE)) {
					val opening = rig.moveAs(Follow.OPENING, u, v, pose); val lip = rig.moveAs(line, u, v, pose)
					assertTrue(abs(opening.first - lip.first) < 0.004f && abs(opening.second - lip.second) < 0.004f,
						"at $u in $pose the opening's edge moves $opening, its line $lip")
				}
			}
	}

	@Test fun theLinesEndsAtACornerMoveTogetherInARoundMouth() {
		val rig = rig()
		// A point where the two ends overlap, just inside a corner: both lines carry it to the same place.
		val round = rig.pose(-1f, 1f)
		val upper = rig.moveAs(Follow.UPPER_LINE, 0.01f, -0.005f, round); val lower = rig.moveAs(Follow.LOWER_LINE, 0.01f, -0.005f, round)
		assertTrue(abs(upper.first - lower.first) < 0.004f && abs(upper.second - lower.second) < 0.004f, "the ends part: $upper against $lower")
	}

	@Test fun linesDrawnAsOneAtTheCornersStayOneShut() {
		val rig = rig()
		val upper = rig.moveAs(Follow.UPPER_LINE, 0f, 0f, shut); val lower = rig.moveAs(Follow.LOWER_LINE, 0f, 0f, shut)
		assertEquals(upper.second, lower.second, 1e-5f, "the corner's one stroke parts into two")
	}

	@Test fun aLipsSkinMarginRidesLessTheFurtherOutItLies() {
		val rig = rig()
		val near = rig.moveAs(Follow.LOWER_LIP, 0.5f, 0.27f, shut).second
		val far = rig.moveAs(Follow.LOWER_LIP, 0.5f, 0.8f, shut).second
		assertTrue(near < 0f && far < 0f && abs(far) < abs(near) * 0.5f, "the margin rides $far, the lip $near")
	}

	@Test fun theInsideKeepsItsShareOfTheOpeningBehindTheLips() {
		val tight = rig(inside = 0f).moveAs(Follow.INSIDE, 0.5f, 0.2f, shut).second
		val half = rig(inside = 0.5f).moveAs(Follow.INSIDE, 0.5f, 0.2f, shut).second
		val kept = rig(inside = 1f).moveAs(Follow.INSIDE, 0.5f, 0.2f, shut).second
		assertEquals(tight * 0.5f, half, 1e-5f)
		assertEquals(0f, kept, 1e-5f)
		// By a corner, where the lips are thin, it closes whole.
		val corner = rig(inside = 1f).moveAs(Follow.INSIDE, 0f, 0.01f, shut).second
		assertEquals(rig(inside = 0f).moveAs(Follow.INSIDE, 0f, 0.01f, shut).second, corner, 1e-5f)
	}

	@Test fun aMouthReachingPastItsDrawingOpensOnIntoAShout() {
		val shout = MouthRig(rig().fit, MouthOptions(reach = 1.6f))
		assertEquals(1.6f, shout.openKeys.last())
		val drawn = shout.edges(shout.pose(0f, 1f), 0.5f); val wide = shout.edges(shout.pose(0f, 1.6f), 0.5f)
		assertTrue(wide.first < drawn.first && wide.second - drawn.second > drawn.first - wide.first,
			"past the drawing the lower lip drops further than the upper one rises: $drawn to $wide")
		assertEquals(MouthRig.OPEN_KEYS.toList(), rig().openKeys.toList(), "without reach the keys stay")
	}

	@Test fun lipLayersAreNamedApartFromTheMouthTheyBelongTo() {
		for ((name, role) in listOf("上唇" to PartRole.UPPER_LIP, "下唇" to PartRole.LOWER_LIP, "上唇线" to PartRole.UPPER_LINE, "下唇線" to PartRole.LOWER_LINE,
			"upper lip" to PartRole.UPPER_LIP, "lower lip line" to PartRole.LOWER_LINE, "윗입술" to PartRole.UPPER_LIP)) {
			assertEquals(SemanticTag.MOUTH, LayerClassifier.classify(name).tag, name)
			assertEquals(role, PartRoles.fromName(name, "", SemanticTag.MOUTH), name)
		}
		assertEquals(null, PartRoles.fromName("口腔", "", SemanticTag.MOUTH))
	}

	private fun drawn(id: String, x0: Int, y0: Int, x1: Int, y1: Int, role: PartRole? = null, clipped: Boolean = false): ClassifiedLayer {
		val width = 64; val height = 64
		val rgba = ByteArray(width * height * 4)
		for (y in y0 until y1) for (x in x0 until x1) { val o = (y * width + x) * 4; rgba[o] = 90; rgba[o + 3] = -1 }
		val source = WorkspaceSourceLayer(LayerId(id), id, "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, width, height), 1f,
			clipped, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(width, height, rgba), null, null, false)
		val bounds = Bounds(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat())
		return ClassifiedLayer(source, LayerSemantic(SemanticTag.MOUTH, normalizedName = id, confidence = 1f, role = role), bounds,
			bounds.centerX, bounds.centerY, (x1 - x0) * (y1 - y0))
	}

	@Test fun closedOverlayLinesUseTheOpenCavityWithoutLosingLayeredRoles() {
		val opening = drawn("interior", 10, 20, 54, 40)
		val upper = drawn("upper", 10, 29, 54, 31, PartRole.UPPER_LINE)
		val lower = drawn("lower", 10, 29, 54, 31, PartRole.LOWER_LINE)
		val layers = listOf(opening, upper, lower)
		val result = MouthFitting.fit(layers, 1f to 0f) { x, y -> x to y }
		val fit = assertNotNull(result.fit, result.reason)
		val frame = assertNotNull(fit.layered)
		assertTrue(!frame.hasLines, "Coincident overlay strokes cannot define the open aperture")
		val mid = frame.upperLocal65.size / 4
		assertTrue(frame.lowerLocal65[mid * 2 + 1] - frame.upperLocal65[mid * 2 + 1] > .2f)
		assertEquals(layers.toSet(), result.layers.toSet())
		val rig = MouthRig(fit, MouthOptions())
		val mouth = FittedMouth(result, rig, layers = layers)
		assertEquals(Follow.UPPER_LINE, mouth.follow(upper))
		assertEquals(Follow.LOWER_LINE, mouth.follow(lower))
		val open = rig.edges(rig.pose(0f, 1f), .5f)
		val closed = rig.edges(rig.pose(0f, 0f), .5f)
		assertTrue(open.second - open.first > .2f)
		assertTrue(closed.second - closed.first < (open.second - open.first) * .25f)
	}

	@Test fun aClosedCavityIsStillReportedAsClosed() {
		val layers = listOf(drawn("interior", 10, 29, 54, 31),
			drawn("upper", 10, 29, 54, 31, PartRole.UPPER_LINE),
			drawn("lower", 10, 29, 54, 31, PartRole.LOWER_LINE))
		val result = MouthFitting.fit(layers, 1f to 0f) { x, y -> x to y }
		assertEquals(null, result.fit)
		assertEquals("the mouth is drawn closed", result.reason)
	}

	@Test fun aThinResolvedCavityDoesNotNeedAStandardOpeningRatio() {
		val layer = drawn("interior", 10, 28, 54, 32)
		for (scale in listOf(.5f, 1f, 3f)) {
			val fit = assertNotNull(MouthFitting.fit(listOf(layer), 1f to 0f) { x, y -> x * scale to y * scale }.fit)
			assertTrue(fit.opening < .12f)
			val rig = MouthRig(fit, MouthOptions())
			val closed = rig.edges(rig.pose(0f, 0f), .5f)
			val opened = rig.edges(rig.pose(0f, 1f), .5f)
			assertTrue(opened.second - opened.first > closed.second - closed.first)
			assertTrue(listOf(closed.first, closed.second, opened.first, opened.second).all(Float::isFinite))
		}
	}

	@Test fun aBaseClippedOntoTheOpeningIsNotItsShapeAndHardlyMoves() {
		val opening = drawn("opening", 10, 20, 54, 40)
		val upper = drawn("upper line", 10, 19, 54, 21, PartRole.UPPER_LINE); val lower = drawn("lower line", 10, 39, 54, 41, PartRole.LOWER_LINE)
		// Drawn larger than any opening, clipped onto it: the largest mouth layer, but not the mouth's shape.
		val base = drawn("base", 2, 8, 62, 60, clipped = true)
		val layers = listOf(opening, upper, lower, base)
		val result = MouthFitting.fit(layers, 1f to 0f) { x, y -> x to y }
		val fit = assertNotNull(result.fit, result.reason)
		assertTrue(abs(fit.width - 44f) < 3f, "the opening's width is read, not the base's: ${fit.width}")
		val mouth = FittedMouth(result, MouthRig(fit, MouthOptions()), layers = layers)
		assertEquals(Follow.DEEP, mouth.follow(base))
		assertEquals(Follow.OPENING, mouth.follow(opening))
	}

	@org.junit.jupiter.api.Tag("integration")
	@Test fun layeredTongueGetsATransparentUnclippedCompanionAndKeepsItsMask() {
		val layers = listOf(
			(drawn("upper", 10, 19, 54, 21).source as WorkspaceSourceLayer).copy(name = "上唇线", order = 0),
			(drawn("lower", 10, 39, 54, 41).source as WorkspaceSourceLayer).copy(name = "下唇线", order = 1),
			(drawn("tongue", 18, 31, 46, 47).source as WorkspaceSourceLayer).copy(name = "舌", order = 2),
			(drawn("teeth", 14, 20, 50, 25).source as WorkspaceSourceLayer).copy(name = "上牙", order = 3),
			(drawn("opening", 10, 20, 54, 40).source as WorkspaceSourceLayer).copy(name = "口腔", order = 4, opacity = 0f),
		)
		val source = io.github.psd2live.document.WorkspaceSourceArt(64, 64, layers, emptyList())
		val preview = PSD2LivePipeline().buildPreview(source, PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false))
		val rig = preview.rig
		val tongueId = rig.layerIdByDrawableId.entries.single { it.value == "tongue" && !it.key.endsWith("_Out") }.key
		val companionId = "${tongueId}_Out"
		assertTrue(rig.puppet.drawables.any { it.id.raw == companionId })
		val companion = rig.puppet.drawables.single { it.id.raw == companionId }
		val tongue = rig.puppet.drawables.single { it.id.raw == tongueId }
		assertEquals(0f, companion.opacity)
		assertTrue(companion.maskedBy.isEmpty())
		assertTrue(tongue.maskedBy.isNotEmpty())
		val binding = companion.blendShapes.single { it.parameterId == ParameterId(MouthRig.TONGUE_OUT) }
		assertTrue(binding.forms.filterNotNull().all { it.opacity > 0f })
		assertTrue(tongue.channelGrids.gridsByChannel[io.github.psd2live.rig.model.FormChannel.OPACITY]?.axes?.none { it.parameterId == StandardParameters.MOUTH_OPEN } != false)
		val rebuilt = PSD2LivePipeline().buildPreview(source, preview.config)
		assertEquals(rig.puppet.drawables.map { it.id }, rebuilt.rig.puppet.drawables.map { it.id })
		val files = linkedMapOf<String, ByteArray>()
		io.github.psd2live.format.compile.Compiler.export(io.github.psd2live.targets.cubism.Cmo3Target(),
			RigIrCompiler.compile(preview, tileArt = true), io.github.psd2live.format.compile.ExportOptions("mouth")) { path, bytes -> files[path] = bytes }
		val imported = Cmo3ModelImport.prepareLazyScene(files.getValue("mouth.cmo3"), config = preview.config)
		val (readbackPreview, _) = PSD2LivePipeline().buildPreviewFromScene(
			imported.assets, imported.scene, imported.atlas, imported.config.rigEdits, imported.config, source = imported.source,
		)
		val readback = readbackPreview.rig.puppet.drawables.single { it.id.raw == companionId }
		assertTrue(readback.maskedBy.isEmpty())
		assertEquals(0f, readback.opacity)
		val document = io.github.psd2live.project.WorkspaceDocument(source, emptyMap(), emptyMap(), emptyMap(), RigEditOverlay(),
			settings = io.github.psd2live.document.settings.WorkspaceSettingsCodec.encode(preview.config))
		io.github.psd2live.scenario.Studio.run(temp, checks = emptySet()) {
			open(document)
			val savedDrawables = now.model.rig.puppet.drawables.map { it.id.raw }
			reopen()
			assertEquals(savedDrawables, now.model.rig.puppet.drawables.map { it.id.raw })
			assertTrue(companionId in savedDrawables)
		}
	}

	@Test fun layeredTonguePluginEmitsAWorkingCompanion() = kotlinx.coroutines.runBlocking {
		val layers = listOf(
			(drawn("upper", 10, 29, 54, 31).source as WorkspaceSourceLayer).copy(name = "上嘴线", order = 0),
			(drawn("lower", 10, 29, 54, 31).source as WorkspaceSourceLayer).copy(name = "下嘴线", order = 1),
			(drawn("tongue", 18, 31, 46, 47).source as WorkspaceSourceLayer).copy(name = "舌", order = 2),
			(drawn("opening", 10, 20, 54, 40).source as WorkspaceSourceLayer).copy(name = "interior", groupPath = "嘴", order = 3),
		)
		val rearTongue = layers.single { it.id.raw == "tongue" }.copy(
			id = LayerId("tongue-rear"), order = 3)
		val source = io.github.psd2live.document.WorkspaceSourceArt(64, 64,
			layers.map { if (it.id.raw == "opening") it.copy(order = 4) else it } + rearTongue, emptyList())
		val document = io.github.psd2live.project.WorkspaceDocument(source, emptyMap(), emptyMap(), emptyMap(),
			RigEditOverlay(modifierStack = io.github.psd2live.core.modifier.RigModifierStack().toJson()),
			settings = io.github.psd2live.document.settings.WorkspaceSettingsCodec.encode(PipelineConfig(
				atlasSize = 256, generatePhysics = false, exportMoc3 = false,
				recipe = io.github.psd2live.document.settings.RigRecipe.Modern)))
		val (_, preview) = io.github.psd2live.application.WorkspacePresetInitialization.prepare(
			document,
			io.github.psd2live.application.WorkspaceRasterWork.Direct,
			io.github.psd2live.application.WorkspaceInitialPreset(
				clothing = false, motionBasic = false, motionSkeleton = false,
				frontHair = io.github.psd2live.application.WorkspaceInitialHair.OFF,
				backHair = io.github.psd2live.application.WorkspaceInitialHair.OFF,
			),
		)
		val entry = assertNotNull(preview.modifierEvaluation?.entries?.singleOrNull { it.instance.type in setOf("mouth.tongue", "mouth") })
		assertEquals(io.github.psd2live.core.modifier.ModifierStatus.ACTIVE, entry.status, "error=${entry.error}")
		val companion = preview.rig.puppet.drawables.single { it.textureSourceId != null && preview.rig.layerIdByDrawableId[it.id.raw] == "tongue" }
		assertTrue(companion.maskedBy.isEmpty())
		assertNotNull(companion.textureSourceId)
		assertEquals(1, preview.rig.puppet.drawables.count { it.textureSourceId != null })
		val interiorTongue = preview.rig.puppet.drawables.single { it.textureSourceId == null && preview.rig.layerIdByDrawableId[it.id.raw] == "tongue" }
		val opening = preview.rig.puppet.drawables.single { preview.rig.layerIdByDrawableId[it.id.raw] == "opening" }
		assertEquals(listOf(opening.id), interiorTongue.maskedBy, "The fitted plugin must retain the interior aperture")

		assertTrue(preview.rig.puppet.drawables.any { it.id == companion.id })
		val evaluator = io.github.psd2live.rig.model.RigDeformationEvaluator()
		val rest = evaluator.evaluate(preview.rig.puppet, emptyMap())
		val extended = evaluator.evaluate(preview.rig.puppet, mapOf(ParameterId(MouthRig.TONGUE_OUT) to 1f))
		assertEquals(0f, rest.opacity.getValue(companion.id))
		assertTrue(extended.opacity.getValue(companion.id) > 0f)
		assertTrue(!rest.worldPositions.getValue(companion.id).contentEquals(extended.worldPositions.getValue(companion.id)))
	}

	@Test fun zeroOpacitySwapMouthDoesNotOverrideVisibleMouthOrResurrectAtOpen() {
		val visibleBase = (drawn("mouth", 14, 24, 50, 38).source as WorkspaceSourceLayer).copy(name = "嘴", order = 0, opacity = 1f)
		val swapOpen = (drawn("swap-open", 10, 16, 54, 48).source as WorkspaceSourceLayer).copy(name = "张嘴", order = 1, opacity = 0f)
		val swapTeeth = (drawn("swap-teeth", 16, 20, 48, 30).source as WorkspaceSourceLayer).copy(name = "上牙", order = 2, opacity = 0f)
		val source = io.github.psd2live.document.WorkspaceSourceArt(64, 64, listOf(visibleBase, swapOpen, swapTeeth), emptyList())
		val preview = PSD2LivePipeline().buildPreview(source, PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false))
		val evaluator = io.github.psd2live.rig.model.RigDeformationEvaluator()
		val open = evaluator.evaluate(preview.rig.puppet, mapOf(StandardParameters.MOUTH_OPEN to 1f))
		for (id in listOf("swap-open", "swap-teeth")) {
			val drawable = preview.rig.puppet.drawables.single { preview.rig.layerIdByDrawableId[it.id.raw] == id }
			assertEquals(0f, open.opacity.getValue(drawable.id), "$id must stay transparent at Open=1")
		}
	}

	@Test fun deepUShapedLowerLineWithSubtleShadingTracesContinuouslyLeftToRight() {
		val w = 80; val h = 60
		fun rasterLayer(id: String, role: PartRole, paint: (Int, Int) -> Triple<Int, Int, Int>?): ClassifiedLayer {
			val rgba = ByteArray(w * h * 4)
			var minX = w; var minY = h; var maxX = -1; var maxY = -1; var count = 0
			for (y in 0 until h) for (x in 0 until w) {
				val rgb = paint(x, y) ?: continue
				val o = (y * w + x) * 4
				rgba[o] = rgb.first.toByte(); rgba[o + 1] = rgb.second.toByte(); rgba[o + 2] = rgb.third.toByte(); rgba[o + 3] = -1
				if (x < minX) minX = x; if (x > maxX) maxX = x
				if (y < minY) minY = y; if (y > maxY) maxY = y
				count++
			}
			val src = WorkspaceSourceLayer(LayerId(id), id, "", SourceLayerKind.Raster, true, 0,
				LayerBounds(0, 0, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(w, h, rgba), null, null, false)
			val bounds = Bounds(minX.toFloat(), minY.toFloat(), (maxX + 1).toFloat(), (maxY + 1).toFloat())
			return ClassifiedLayer(src, LayerSemantic(SemanticTag.MOUTH, normalizedName = id, confidence = 1f, role = role),
				bounds, bounds.centerX, bounds.centerY, count)
		}
		val opening = drawn("opening", 16, 14, 64, 50)
		val upper = rasterLayer("upper", PartRole.UPPER_LINE) { x, y ->
			if (x in 16..64 && y in 13..16) Triple(20, 20, 20) else null
		}
		val lower = rasterLayer("lower", PartRole.LOWER_LINE) { x, y ->
			val dx = (x - 40f) / 24f
			if (abs(dx) > 1f) null else {
				val curveY = 14.5f + 34f * (1f - dx * dx)
				if (abs(y - curveY) <= 1.8f) {
					val shade = if (x % 2 == 0) 20 else 44
					Triple(shade, shade, shade)
				} else null
			}
		}
		val fit = assertNotNull(MouthFitting.fit(listOf(opening, upper, lower), 1f to 0f) { x, y -> x to y }.fit)
		val frame = assertNotNull(fit.layered)
		val leftDist = kotlin.math.hypot(frame.upperLocal65[0] - frame.lowerLocal65[0], frame.upperLocal65[1] - frame.lowerLocal65[1])
		val last = frame.lowerLocal65.size - 2
		val rightDist = kotlin.math.hypot(frame.upperLocal65[last] - frame.lowerLocal65[last], frame.upperLocal65[last + 1] - frame.lowerLocal65[last + 1])
		assertTrue(leftDist < 0.12f, "Left corner of U-stroke must meet upper line, got $leftDist")
		assertTrue(rightDist < 0.12f, "Right corner of U-stroke must meet upper line, got $rightDist")
		// Midpoint of lower curve sits well below the endpoints.
		val mid = frame.lowerLocal65.size / 4
		assertTrue(frame.lowerLocal65[mid * 2 + 1] > frame.lowerLocal65[1] + 0.3f)
	}

	@Test fun thinCurvedClosedSmileStrokeIsReportedAsClosed() {
		val w = 140; val h = 40
		val rgba = ByteArray(w * h * 4)
		var count = 0
		for (x in 10 until 130) {
			val t = (x - 70f) / 60f
			val cy = 22f - 10f * t * t
			for (y in 0 until h) {
				if (abs(y - cy) <= 1.5f) {
					val o = (y * w + x) * 4
					rgba[o] = 40; rgba[o + 3] = -1; count++
				}
			}
		}
		val src = WorkspaceSourceLayer(LayerId("smile"), "smile", "", SourceLayerKind.Raster, true, 0,
			LayerBounds(0, 0, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(w, h, rgba), null, null, false)
		val layer = ClassifiedLayer(src, LayerSemantic(SemanticTag.MOUTH, normalizedName = "smile", confidence = 1f),
			Bounds(10f, 10f, 130f, 24f), 70f, 18f, count)
		val result = MouthFitting.fit(listOf(layer), 1f to 0f) { x, y -> x to y }
		assertEquals(null, result.fit)
		assertEquals("the mouth is drawn closed", result.reason)
	}

	@Test fun closedLineSwapsOutWhenAnOpenMouthIsFitted() {
		val cavity = (drawn("cavity", 12, 18, 52, 42).source as WorkspaceSourceLayer).copy(name = "口腔", order = 0)
		val seam = (drawn("seam", 14, 29, 50, 31).source as WorkspaceSourceLayer).copy(name = "嘴唇中线", order = 1)
		val source = io.github.psd2live.document.WorkspaceSourceArt(64, 64, listOf(cavity, seam), emptyList())
		val preview = PSD2LivePipeline().buildPreview(source, PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false))
		val seamDrawable = preview.rig.puppet.drawables.single { preview.rig.layerIdByDrawableId[it.id.raw] == "seam" }
		val evaluator = io.github.psd2live.rig.model.RigDeformationEvaluator()
		assertEquals(1f, evaluator.evaluate(preview.rig.puppet, emptyMap()).opacity.getValue(seamDrawable.id))
		assertEquals(0f, evaluator.evaluate(preview.rig.puppet, mapOf(StandardParameters.MOUTH_OPEN to 0.5f)).opacity.getValue(seamDrawable.id))
	}

	@Test fun outlineOnlyAppliesToSingleLayerCavityMouthsWithoutLipsOrSwaps() {
		val singleCavity = drawn("cavity", 12, 18, 52, 42)
		assertTrue(MouthLipLayers.needsOutline(listOf(singleCavity)))

		val withClosed = singleCavity.copy(semantic = singleCavity.semantic.copy(tag = SemanticTag.MOUTH_CLOSE))
		assertTrue(!MouthLipLayers.needsOutline(listOf(singleCavity, withClosed)))

		val withClosedRole = drawn("seam", 12, 29, 52, 31, role = PartRole.CLOSED_LINE)
		assertTrue(!MouthLipLayers.needsOutline(listOf(singleCavity, withClosedRole)))

		val secondSwap = drawn("swap", 14, 20, 50, 40)
		assertTrue(!MouthLipLayers.needsOutline(listOf(singleCavity, secondSwap)))
	}

	@Test fun aTongueWithAClosedPosePrefixDoesNotSuppressTheCavityOutline() {
		val cavity = drawn("cavity", 12, 18, 52, 42)
		val tongue = LayerClassifier.classify(drawn("mouth closed tongue", 18, 31, 46, 40).source, 1)
		assertEquals(listOf(cavity), MouthLipLayers.outlineOwners(listOf(cavity, tongue)))
	}

	@Test fun authoredLipMaterialsPreventOutlinesEvenWithoutAnIndependentLine() {
		val cavity = drawn("cavity", 12, 18, 52, 42)
		for (role in FittedMouth.LIPS + PartRole.CLOSED_LINE) {
			val lip = drawn("lip", 10, 16, 54, 45, role = role)
			assertTrue(MouthLipLayers.outlineOwners(listOf(cavity, lip)).isEmpty(), role.name)
			val hidden = lip.copy(source = (lip.source as WorkspaceSourceLayer).copy(visible = false))
			assertTrue(MouthLipLayers.outlineOwners(listOf(cavity, hidden)).isEmpty(), "hidden $role")
		}
	}

	@Test fun clippedInteriorsAndMouthAccentsNeverBecomeOutlineOwners() {
		val cavity = drawn("cavity", 12, 18, 52, 42)
		val base = drawn("base", 6, 10, 58, 50, clipped = true)
		val highlight = drawn("highlight", 20, 37, 44, 39, role = PartRole.HIGHLIGHT)
		val shadow = drawn("shadow", 20, 42, 44, 44, role = PartRole.SHADOW)
		assertEquals(listOf(cavity), MouthLipLayers.outlineOwners(listOf(cavity, base, highlight, shadow)))
	}

}
