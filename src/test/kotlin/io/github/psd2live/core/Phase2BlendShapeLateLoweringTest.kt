package io.github.psd2live.core

import io.github.psd2live.algorithm.worker.AlgorithmResultValidation
import io.github.psd2live.algorithms.binding.BrowBlinkAlgorithm
import io.github.psd2live.algorithms.binding.BrowLidAlgorithm
import io.github.psd2live.algorithms.binding.BrowShapeAlgorithm
import io.github.psd2live.algorithms.binding.EyeAftershockAlgorithm
import io.github.psd2live.algorithms.binding.EyeEmotionAlgorithm
import io.github.psd2live.algorithms.binding.EyeGazeLidAlgorithm
import io.github.psd2live.algorithms.binding.EyeHighlightAlgorithm
import io.github.psd2live.algorithms.binding.EyeHighlightInput
import io.github.psd2live.algorithms.binding.EyeSmileAlgorithm
import io.github.psd2live.algorithms.binding.EyeWideAlgorithm
import io.github.psd2live.algorithms.binding.MouthCheekLidAlgorithm
import io.github.psd2live.application.WorkspaceInitialPreset
import io.github.psd2live.application.WorkspacePresetInitialization
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ModifierUpstreamCapability
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierPipeline
import io.github.psd2live.core.modifier.RigModifierSource
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigOrdinaryMaterials
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.rawConfig
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.Moc3Target
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Phase2BlendShapeLateLoweringTest {

	@Test
	fun ordinaryParameterBlendShapesStayAdditiveInP2lrtAndLowerCleanlyAtCubismCompile() {
		val baseDoc = Characters.figure(physics = false).copy(
			rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()),
		)
		val (_, preview) = WorkspacePresetInitialization.prepare(
			baseDoc,
			WorkspaceRasterWork.Direct,
			WorkspaceInitialPreset(clothing = false, motionBasic = false, motionSkeleton = false),
		)

		val targetDrawable = preview.rig.puppet.drawables.first { (it.mesh?.positions?.size ?: 0) >= 6 }
		val vertCount = targetDrawable.mesh!!.positions.size
		val deltaValues = FloatArray(vertCount) { idx -> if (idx % 2 == 0) 6.5f else -4.25f }
		val additiveTrack = BlendShapeBinding<MeshForm>(
			parameterId = ParameterId("ParamAngleX"),
			keys = floatArrayOf(-30f, 0f, 30f),
			neutralIndex = 1,
			forms = listOf(
				MeshForm(
					positionDeltas = FloatArray(vertCount) { idx -> -deltaValues[idx] },
					drawOrder = targetDrawable.drawOrder,
					opacity = targetDrawable.opacity,
					multiplyColor = targetDrawable.multiplyColor,
					screenColor = targetDrawable.screenColor,
				),
				null,
				MeshForm(
					positionDeltas = deltaValues,
					drawOrder = targetDrawable.drawOrder,
					opacity = targetDrawable.opacity,
					multiplyColor = targetDrawable.multiplyColor,
					screenColor = targetDrawable.screenColor,
				),
			),
		)
		val editedPuppet = preview.rig.puppet.copy(
			drawables = preview.rig.puppet.drawables.map { d ->
				if (d.id == targetDrawable.id) d.copy(blendShapes = d.blendShapes + additiveTrack) else d
			},
		)
		val baseOutput = preview.rig.modifierOutput!!
		val editedIr = RigIrMapper.toIr(
			editedPuppet,
			physics = baseOutput.physics,
			clips = baseOutput.clips,
			parameterRoles = baseOutput.parameterRoles,
		).copy(restPose = baseOutput.restPose, authoring = baseOutput.authoring)
		val editedPreview = preview.copy(
			rig = preview.rig.copy(puppet = editedPuppet, modifierOutput = editedIr),
		)

		// 1. Native runtime compilation (`simulations = true` / .p2lrt) preserves pure additive BlendBinding on ordinary ParamAngleX
		val p2lrtIr = RigIrCompiler.compile(editedPreview, simulations = true)
		val p2lrtAngleX = p2lrtIr.parameters.single { it.id == "ParamAngleX" }
		assertFalse(p2lrtAngleX.blend, "ParamAngleX must remain an ordinary parameter in native RigIR")
		val p2lrtMesh = p2lrtIr.meshes.single { it.id == targetDrawable.id.raw }
		assertTrue(
			p2lrtMesh.shapes.any { it.parameter == "ParamAngleX" },
			"Native p2lrt compilation must keep pure additive BlendBinding on ordinary parameter",
		)

		// 2. Cubism compilation (`simulations = false` / .moc3 / .cmo3) lowers ordinary BlendBindings at compile boundary
		val cubismIr = RigIrCompiler.compile(editedPreview, simulations = false)
		AlgorithmResultValidation.validate(cubismIr)
		assertTrue(
			cubismIr.meshes.none { m -> m.shapes.any { it.parameter == "ParamAngleX" } },
			"Cubism compile boundary must lower ordinary-parameter BlendBindings out of Mesh.shapes",
		)
		val moc3Bundle = Moc3Target.bundle(cubismIr, ExportOptions("late-lowering-test"))
		assertTrue(
			moc3Bundle.report.notices.none { notice ->
				notice is ExportNotice.UnsupportedChange &&
					notice.reason is ExportNoticeReason.BlendShapeOnNormalParameter
			},
			"Cubism Moc3Target export must emit zero BlendShapeOnNormalParameter drop notices: ${moc3Bundle.report.notices}",
		)

		// 3. World-space deformation evaluation agrees between pure additive p2lrtIr and lowered cubismIr
		val pose = mapOf("ParamAngleX" to 24f)
		val nativeWorld = assertNotNull(IrDeformationEvaluator.evaluate(p2lrtIr, pose).worldPositions[targetDrawable.id.raw])
		val loweredWorld = assertNotNull(IrDeformationEvaluator.evaluate(cubismIr, pose).worldPositions[targetDrawable.id.raw])
		assertEquals(nativeWorld.size, loweredWorld.size)
		for (i in nativeWorld.indices) {
			assertTrue(
				abs(nativeWorld[i] - loweredWorld[i]) < 0.75f,
				"Vertex coord $i diverged between pure additive IR (${nativeWorld[i]}) and late-lowered Cubism IR (${loweredWorld[i]})",
			)
		}
	}

	@Test
	fun coupledLidAndFaceBindingsComposeInArbitraryOrderWithoutCarrierBlacklists() {
		val eyed = Characters.eyed()
		val browed = Characters.browed()
		val mouthed = Characters.mouthed()
		val extraLayers = browed.source.layers.filter { it.id.raw.startsWith("brow_") } +
			mouthed.source.layers.filter { it.id.raw == "mouth" }
		val extraOverrides = browed.layerOverrides.filterKeys { it.startsWith("brow_") } +
			mouthed.layerOverrides.filterKeys { it == "mouth" }
		val document = eyed.copy(
			source = WorkspaceSourceArt(eyed.source.widthPx, eyed.source.heightPx, eyed.source.layers + extraLayers, eyed.source.groups),
			layerOverrides = eyed.layerOverrides + extraOverrides,
		)
		val config = RigModifierPipeline.ordinaryConfig(document.rawConfig())
		val analysis = CharacterAnalyzer.analyze(document.source, config)
		val atlas = AtlasLayout.pack(analysis.layers, config)
		val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
		val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
		val baseIr = RigIrMapper.toIr(ordinary.puppet)

		val baseStack = RigModifierStack()
			.add("rig.scaffold", 2, targets, id = "structure")
			.add("eye/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "eye_base")
			.add("brow/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "brow_base")
			.add("face/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "face_base")
			.add("body/legacy", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "body_base")
			.add("mouth/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth_base")

		fun addCoupled(stack: RigModifierStack, type: String, id: String): RigModifierStack {
			val spec = RigLegacyBindings.spec(type)
			val baseId = when (spec.module?.base) {
				"face/fitted", "face/legacy" -> "face_base"
				"eye/fitted", "eye/legacy" -> "eye_base"
				"brow/fitted", "brow/legacy" -> "brow_base"
				"mouth/fitted", "mouth/legacy" -> "mouth_base"
				else -> null
			}
			val cfg = buildJsonObject {
				put("scaffold", "structure")
				if (baseId != null) put("base", baseId)
				if (spec.related.isNotEmpty()) {
					putJsonObject("dependencies") {
						for (rel in spec.related) {
							val relId = when {
								rel.startsWith("face") -> "face_base"
								rel.startsWith("eye") -> "eye_base"
								rel.startsWith("brow") -> "brow_base"
								rel.startsWith("mouth") -> "mouth_base"
								else -> "structure"
							}
							put(rel, relId)
						}
					}
				}
			}
			return stack.add(type, spec.version, targets, cfg, id = id)
		}

		// Order A: depth-turn -> eye.gaze-lid -> mouth.cheek-lid -> brow.lid-coupling -> eye.aftershock
		val orderA = listOf(
			"face.depth-turn" to "depth",
			EyeGazeLidAlgorithm.TYPE to "gaze",
			MouthCheekLidAlgorithm.TYPE to "cheek_lid",
			BrowLidAlgorithm.TYPE to "brow_lid",
			EyeAftershockAlgorithm.TYPE to "aftershock",
		).fold(baseStack) { st, (type, id) -> addCoupled(st, type, id) }

		// Order B (reversed coupled lid/brow/mouth/gaze order that previously hit unsupported & coupled blacklists):
		// brow.lid-coupling -> mouth.cheek-lid -> eye.aftershock -> eye.gaze-lid
		val orderB = listOf(
			BrowLidAlgorithm.TYPE to "brow_lid",
			MouthCheekLidAlgorithm.TYPE to "cheek_lid",
			EyeAftershockAlgorithm.TYPE to "aftershock",
			EyeGazeLidAlgorithm.TYPE to "gaze",
		).fold(baseStack) { st, (type, id) -> addCoupled(st, type, id) }

		for ((label, stack) in listOf("OrderA" to orderA, "OrderB" to orderB)) {
			val source = RigModifierSource(
				analysis = analysis,
				atlas = atlas,
				config = config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
				layersByMesh = ordinary.layerIdByDrawableId,
				materialBase = ordinary.puppet,
			)
			val evaluated = RigModifierAlgorithms.evaluator(source, stack).evaluate(baseIr, stack, isolateFailures = true)
			for (entry in evaluated.entries) {
				assertEquals(
					ModifierStatus.ACTIVE,
					entry.status,
					"$label stage ${entry.instance.type} (${entry.instance.id}) failed: ${entry.error}\n${entry.errorDetails}",
				)
			}
			val lowered = CubismBlendShapes.lawfulIr(evaluated.rig)
			AlgorithmResultValidation.validate(lowered)
		}
	}

	@Test
	fun denseEyeHighlightDefersCarrierCreationToStackEndCubismLowering() {
		val geometry = MeshGeometry(
			positions = Floats.values(10f, 10f, 20f, 10f, 15f, 20f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		// 7 x 7 x 7 = 343 cells (> MESH_CELLS = 256), which previously crashed EyeHighlightAlgorithm with:
		// "Eye highlight v2 cannot create a lowered head-turn carrier"
		val keys7 = Floats.wrap(FloatArray(7) { it / 6f })
		val cells343 = buildList(343) {
			for (a in 0 until 7) for (b in 0 until 7) for (c in 0 until 7) {
				add(KeyCell(Ints.values(a, b, c), MeshOffsets(Floats.values(a * 0.1f, b * 0.1f, c * 0.1f, 0f, 0f, 0f))))
			}
		}
		val headAxes = listOf(
			KeyAxis("ParamAngleX", Floats.values(-30f, 0f, 30f)),
			KeyAxis("ParamAngleY", Floats.values(-30f, 0f, 30f)),
		)
		val headCells = buildList(9) {
			for (ix in 0..2) for (iy in 0..2) {
				add(KeyCell(Ints.values(ix, iy), io.github.psd2live.format.model.Pivot(0f, 0f, 0f, 1f)))
			}
		}
		val headDeformer = io.github.psd2live.format.model.Deformer.Rotation(
			id = "HeadRot",
			name = "Head Rotation",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(headAxes, headCells),
		)
		val highlightMesh = Mesh(
			id = "hi_l",
			name = "Left Highlight",
			parent = "HeadRot",
			geometry = geometry,
			offsets = KeyGrid(
				axes = listOf(
					KeyAxis("ParamEyeLOpen", keys7),
					KeyAxis("ParamCustomA", keys7),
					KeyAxis("ParamCustomB", keys7),
				),
				cells = cells343,
			),
		)
		val inputIr = RigIR(
			canvas = Canvas(500f, 500f),
			parameters = listOf(
				Parameter("ParamEyeLOpen", "Eye L Open", 0f, 1f, 1f),
				Parameter("ParamCustomA", "Custom A", 0f, 1f, 0f),
				Parameter("ParamCustomB", "Custom B", 0f, 1f, 0f),
				Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f),
				Parameter("ParamAngleY", "Angle Y", -30f, 30f, 0f),
			),
			deformers = listOf(headDeformer),
			meshes = listOf(highlightMesh),
		)
		val targets = listOf(ModifierTarget("mesh", "hi_l"))
		val context = EyeHighlightInput.encode(
			mapOf(
				"hi_l" to EyeHighlightInput(
					opening = "ParamEyeLOpen",
					crease = 0.25f,
					irisWidth = 40f,
					width = 500f,
					height = 500f,
					parent = "HeadRot",
					opacity = 1f,
					automaticOpacity = true,
				),
			),
		).withUpstream(
			listOf(
				ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
				ModifierUpstreamCapability("eye/fitted", "eye/fitted", 2, targets, "eye_base"),
				ModifierUpstreamCapability("face/legacy", "face/fitted", 1, targets, "face_base"),
			),
		)
		val instance = RigModifierInstance(
			id = "hi_mod",
			type = EyeHighlightAlgorithm.TYPE,
			version = EyeHighlightAlgorithm.VERSION,
			targets = targets,
			config = buildJsonObject {
				put("scaffold", "structure")
				put("base", "eye_base")
				putJsonObject("dependencies") { put("face/legacy", "face_base") }
			},
		)

		val midStackIr = EyeHighlightAlgorithm()
			.changes(ModifierEvaluationInput(inputIr, context), instance) {}
			.apply(inputIr)
		val midMesh = midStackIr.meshes.single()
		assertEquals(
			setOf("ParamAngleX", "ParamAngleY"),
			midMesh.shapes.map { it.parameter }.toSet(),
			"Dense highlight mesh must retain pure additive head-turn shapes mid-stack instead of failing",
		)
		assertEquals(listOf("HeadRot"), midStackIr.deformers.map { it.id }, "Mid-stack evaluation must not inject loweredCarrier Warps")

		// Stack-end Cubism lowering creates the carrier Warp cleanly and preserves world-space deformation
		val loweredIr = CubismBlendShapes.lawfulIr(midStackIr)
		AlgorithmResultValidation.validate(loweredIr)
		assertTrue(loweredIr.deformers.size > 1, "Stack-end CubismBlendShapes.lawfulIr must create the head-turn carrier Warp")
		assertTrue(loweredIr.meshes.single().shapes.isEmpty(), "Lowered Cubism mesh must have zero remaining ordinary shapes")

		val pose = mapOf("ParamAngleX" to 25f, "ParamAngleY" to -15f, "ParamEyeLOpen" to 1f)
		val nativePos = assertNotNull(IrDeformationEvaluator.evaluate(midStackIr, pose).worldPositions["hi_l"])
		val loweredPos = assertNotNull(IrDeformationEvaluator.evaluate(loweredIr, pose).worldPositions["hi_l"])
		for (i in nativePos.indices) {
			assertTrue(
				abs(nativePos[i] - loweredPos[i]) < 0.25f,
				"Coord $i mismatch: native=${nativePos[i]}, lowered=${loweredPos[i]}",
			)
		}
	}

	@Test
	fun reorderedEyeSmileEmotionWideAndCoupledLidBrowComposeWithNativeAndCubismParity() {
		val eyed = Characters.eyed()
		val browed = Characters.browed()
		val mouthed = Characters.mouthed()
		val extraLayers = browed.source.layers.filter { it.id.raw.startsWith("brow_") } +
			mouthed.source.layers.filter { it.id.raw == "mouth" }
		val extraOverrides = browed.layerOverrides.filterKeys { it.startsWith("brow_") } +
			mouthed.layerOverrides.filterKeys { it == "mouth" }
		val document = eyed.copy(
			source = WorkspaceSourceArt(eyed.source.widthPx, eyed.source.heightPx, eyed.source.layers + extraLayers, eyed.source.groups),
			layerOverrides = eyed.layerOverrides + extraOverrides,
		)
		val config = RigModifierPipeline.ordinaryConfig(document.rawConfig())
		val analysis = CharacterAnalyzer.analyze(document.source, config)
		val atlas = AtlasLayout.pack(analysis.layers, config)
		val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
		val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
		val baseIr = RigIrMapper.toIr(ordinary.puppet)

		val baseStack = RigModifierStack()
			.add("rig.scaffold", 2, targets, id = "structure")
			.add("eye/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "eye_base")
			.add("brow/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "brow_base")
			.add("face/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "face_base")
			.add("body/legacy", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "body_base")
			.add("mouth/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth_base")

		fun addAddon(stack: RigModifierStack, type: String, id: String): RigModifierStack {
			val spec = RigLegacyBindings.spec(type)
			val baseId = when (spec.module?.base) {
				"face/fitted", "face/legacy" -> "face_base"
				"eye/fitted", "eye/legacy" -> "eye_base"
				"brow/fitted", "brow/legacy" -> "brow_base"
				"mouth/fitted", "mouth/legacy" -> "mouth_base"
				else -> null
			}
			val cfg = buildJsonObject {
				put("scaffold", "structure")
				if (baseId != null) put("base", baseId)
				if (spec.related.isNotEmpty()) {
					putJsonObject("dependencies") {
						for (rel in spec.related) {
							val relId = when {
								rel.startsWith("face") -> "face_base"
								rel.startsWith("eye") -> "eye_base"
								rel.startsWith("brow") -> "brow_base"
								rel.startsWith("mouth") -> "mouth_base"
								else -> "structure"
							}
							put(rel, relId)
						}
					}
				}
			}
			return stack.add(type, spec.version, targets, cfg, id = id)
		}

		// Inverted order: coupled lid/brow/gaze/cheek bindings precede eye.emotion, eye.smile, and eye.wide!
		val reordered = listOf(
			BrowShapeAlgorithm.TYPE to "brow_shape",
			BrowLidAlgorithm.TYPE to "brow_lid",
			MouthCheekLidAlgorithm.TYPE to "cheek_lid",
			EyeGazeLidAlgorithm.TYPE to "gaze_lid",
			BrowBlinkAlgorithm.TYPE to "brow_blink",
			EyeEmotionAlgorithm.TYPE to "eye_emotion",
			EyeSmileAlgorithm.TYPE to "eye_smile",
			EyeWideAlgorithm.TYPE to "eye_wide",
			EyeAftershockAlgorithm.TYPE to "eye_aftershock",
		).fold(baseStack) { st, (type, id) -> addAddon(st, type, id) }

		val source = RigModifierSource(
			analysis = analysis,
			atlas = atlas,
			config = config.copy(rigEdits = RigEditOverlay(modifierStack = reordered.toJson())),
			layersByMesh = ordinary.layerIdByDrawableId,
			materialBase = ordinary.puppet,
		)
		val evaluated = RigModifierAlgorithms.evaluator(source, reordered).evaluate(baseIr, reordered, isolateFailures = true)
		for (entry in evaluated.entries) {
			assertEquals(
				ModifierStatus.ACTIVE,
				entry.status,
				"Reordered stage ${entry.instance.type} (${entry.instance.id}) failed: ${entry.error}\n${entry.errorDetails}",
			)
		}

		// 1. Mid-stack native IR keeps deferred coupled shapes additive on lid meshes (no mid-stack carrier warps)
		val midIr = evaluated.rig
		val lidMesh = midIr.meshes.first { m ->
			m.shapes.any { it.parameter == "ParamBrowLY" || it.parameter == "ParamBrowRY" }
		}
		val lidShapeParams = lidMesh.shapes.map { it.parameter }.toSet()
		assertTrue(
			"ParamMouthForm" in lidShapeParams && "ParamEyeBallX" in lidShapeParams &&
				("ParamEyeLForm" in lidShapeParams || "ParamEyeRForm" in lidShapeParams),
			"Reordered lid mesh must retain deferred additive coupled & emotion shapes mid-stack: $lidShapeParams",
		)
		assertTrue(
			midIr.deformers.none { it.id.contains("brow_lid") || it.id.contains("cheek_lid") || it.id.contains("gaze_lid") },
			"Deferred coupled bindings must not inject mid-stack carrier warps: ${midIr.deformers.map { it.id }}",
		)

		// 2. Stack-end Cubism lowering validates cleanly and exports with zero BlendShapeOnNormalParameter notices
		val cubismIr = CubismBlendShapes.lawfulIr(midIr)
		AlgorithmResultValidation.validate(cubismIr)
		val moc3Bundle = Moc3Target.bundle(cubismIr, ExportOptions("reordered-late-lowering"))
		assertTrue(
			moc3Bundle.report.notices.none { notice ->
				notice is ExportNotice.UnsupportedChange &&
					notice.reason is ExportNoticeReason.BlendShapeOnNormalParameter
			},
			"Cubism export must emit zero BlendShapeOnNormalParameter drop notices: ${moc3Bundle.report.notices}",
		)

		// 3. World-space deformation parity between pure additive native IR and lowered Cubism IR under combined pose
		val combinedPose = mapOf(
			"ParamEyeLOpen" to 1.4f,
			"ParamEyeROpen" to 1.4f,
			"ParamEyeLSmile" to 0.7f,
			"ParamEyeLForm" to 0.6f,
			"ParamEyeBallX" to 0.8f,
			"ParamEyeBallY" to -0.5f,
			"ParamBrowLY" to 0.75f,
			"ParamMouthForm" to 0.85f,
		)
		val nativeWorld = assertNotNull(IrDeformationEvaluator.evaluate(midIr, combinedPose).worldPositions[lidMesh.id])
		val loweredWorld = assertNotNull(IrDeformationEvaluator.evaluate(cubismIr, combinedPose).worldPositions[lidMesh.id])
		assertEquals(nativeWorld.size, loweredWorld.size)
		for (i in nativeWorld.indices) {
			assertTrue(
				abs(nativeWorld[i] - loweredWorld[i]) < 1.25f,
				"Lid coord $i diverged between native additive IR (${nativeWorld[i]}) and lowered Cubism IR (${loweredWorld[i]})",
			)
		}
	}

	@Test
	fun faceDepthTurnAndMouthModulesDeferMidStackLoweringWithP2lrtAndCubismParity() {
		val mouthed = Characters.mouthed()
		val config = RigModifierPipeline.ordinaryConfig(mouthed.rawConfig())
		val analysis = CharacterAnalyzer.analyze(mouthed.source, config)
		val atlas = AtlasLayout.pack(analysis.layers, config)
		val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
		val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
		val baseIr = RigIrMapper.toIr(ordinary.puppet)

		val stack = RigModifierStack()
			.add("rig.scaffold", 2, targets, id = "structure")
			.add("face/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "face_base")
			.add("body/legacy", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "body_base")
			.add("mouth/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth_base")
			.add("mouth.outline", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth_outline")
			.add("mouth.capture", 2, targets, buildJsonObject { put("scaffold", "structure"); put("base", "mouth_base") }, id = "mouth_capture")
			.add("mouth.interior-depth", 2, targets, buildJsonObject {
				put("scaffold", "structure")
				put("base", "mouth_base")
				putJsonObject("dependencies") { put("face/legacy", "face_base") }
			}, id = "mouth_depth")

		val source = RigModifierSource(
			analysis = analysis,
			atlas = atlas,
			config = config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
			layersByMesh = ordinary.layerIdByDrawableId,
			materialBase = ordinary.puppet,
		)
		val evaluated = RigModifierAlgorithms.evaluator(source, stack).evaluate(baseIr, stack, isolateFailures = true)
		for (entry in evaluated.entries) {
			assertEquals(
				ModifierStatus.ACTIVE,
				entry.status,
				"Stage ${entry.instance.type} (${entry.instance.id}) failed: ${entry.error}\n${entry.errorDetails}",
			)
		}

		// Mid-stack IR retains native additive head/mouth shapes with zero mid-stack carrier warps
		val midIr = evaluated.rig
		assertTrue(
			midIr.deformers.none { it.id.contains("mouth_capture") || it.id.contains("mouth_depth") || it.id.contains("face_base") },
			"Deferred face/mouth bindings must not inject mid-stack carrier warps: ${midIr.deformers.map { it.id }}",
		)
		val cubismIr = CubismBlendShapes.lawfulIr(midIr)
		AlgorithmResultValidation.validate(cubismIr)
		val moc3Bundle = Moc3Target.bundle(cubismIr, ExportOptions("p1-mouth-face-late-lowering"))
		assertTrue(
			moc3Bundle.report.notices.none { notice ->
				notice is ExportNotice.UnsupportedChange &&
					notice.reason is ExportNoticeReason.BlendShapeOnNormalParameter
			},
			"Cubism export must emit zero BlendShapeOnNormalParameter notices: ${moc3Bundle.report.notices}",
		)

		val pose = mapOf(
			"ParamAngleX" to 22f,
			"ParamAngleY" to -12f,
			"ParamMouthOpenY" to 0.7f,
			"ParamMouthForm" to 0.5f,
			"ParamMouthPressLipOpen" to 0.8f,
		)
		val nativeEval = IrDeformationEvaluator.evaluate(midIr, pose)
		val cubismEval = IrDeformationEvaluator.evaluate(cubismIr, pose)
		for (mesh in midIr.meshes) {
			if (mesh.geometry == null) continue
			val nativePos = assertNotNull(nativeEval.worldPositions[mesh.id])
			val loweredPos = assertNotNull(cubismEval.worldPositions[mesh.id])
			assertEquals(nativePos.size, loweredPos.size)
			for (i in nativePos.indices) {
				assertTrue(
					abs(nativePos[i] - loweredPos[i]) < 1.25f,
					"Mesh ${mesh.id} coord $i diverged between native p2lrt (${nativePos[i]}) and lowered Cubism (${loweredPos[i]})",
				)
			}
			assertEquals(
				nativeEval.opacity.getValue(mesh.id),
				cubismEval.opacity.getValue(mesh.id),
				0.02f,
				"Opacity diverged for ${mesh.id}",
			)
		}
	}
}
