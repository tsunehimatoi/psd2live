/**
 * Verifies fitted mouth source topology invariance, upgrades, input encoding, and large-canvas export outlines.
 */
package io.github.psd2live.core

import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.application.buildSourceExport
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*
import kotlin.test.*

class MouthSourceTopologyTest {
    @Test fun smallMouthKeepsItsMeshWhenBlankCanvasIsAdded() {
        val document = Characters.mouthed()
        fun sourceMesh(canvas: Int): MeshData {
            val art = io.github.psd2live.document.WorkspaceSourceArt(canvas, canvas, document.source.layers, document.source.groups)
            val config = document.rawConfig().copy(meshUnits = MeshUnits.DOCUMENT, mouthOutlineEnabled = false)
            val analysis = CharacterAnalyzer.analyze(art, config)
            val cache = PreviewMeshCache()
            val context = RigBuilder.rigContext(analysis, config, cache)
            val mouth = analysis.layers.single { it.semantic.tag == SemanticTag.MOUTH }
            return RigBuilder.fittedMouthSourceMesh(mouth, context, config, AtlasEngine.packClassifiedLayers(analysis.layers, config.atlas.config), cache)
        }
        val compact = sourceMesh(420)
        val large = sourceMesh(2048)
        assertEquals(compact.mesh.positions.size, large.mesh.positions.size,
            "Adding empty canvas must not remove local mouth detail")
        assertContentEquals(compact.mesh.indices, large.mesh.indices)
    }

    @Test fun fittedSourceUpgradesOrdinaryTopologyAndPreservesAuthoredVertices() {
        val document = Characters.mouthed()
        val config = RigModifierPipeline.ordinaryConfig(document.rawConfig())
        val analysis = CharacterAnalyzer.analyze(document.source, config)
        val atlas = AtlasEngine.packClassifiedLayers(analysis.layers, config.atlas.config)
        val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
        val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
        val expanded = RigModifierStack().add("rig.scaffold", 2, targets, id = "structure")
            .add("mouth/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth")
        val folded = expanded.copy(instances = RigPartFolding.foldAll(expanded.instances, freshInstanceIds = setOf("mouth")))
        fun source(stack: RigModifierStack) = RigModifierSource(analysis, atlas,
            config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())), ordinary.layerIdByDrawableId, materialBase = ordinary.puppet)
        val source = source(expanded)
        val scaffold = expanded.instances.first()
        val input = ScaffoldAlgorithm().evaluate(RigIrMapper.toIr(ordinary.puppet), scaffold, source.scaffoldContext(scaffold)) {}
        val upstream = listOf(ModifierUpstreamCapability("rig.scaffold", scaffold.type, scaffold.version, targets, scaffold.id,
            scaffold.config, outputAliases = scaffold.outputAliases))
        val base = expanded.instances.last()
        val part = folded.instances.last()
        val context = source.mouthFittedContext(base).withUpstream(upstream)
        val historical = source.mouthFittedContext(base.copy(plugin = requireNotNull(base.plugin).copy(version = "1.0.66", digest = "0".repeat(64))))
        assertFalse(MouthFittedSourceAlgorithm.COARSE_CONTEXT in historical.values)
        assertFalse(ModifierParameterI18n.CONTEXT_KEY in historical.values)
        val v1068Pin = ModifierPluginReference("builtin.6d6f7574682f666974746564.v1", "1.0.68", "a".repeat(64))
        val released = base.copy(plugin = v1068Pin)
        val releasedContext = source.mouthFittedContext(released).withUpstream(upstream)
        assertEquals(context, releasedContext)
        val partContext = source(folded).mouthPartContext(part).withUpstream(upstream)
        val mouthLayer = analysis.layers.first { it.semantic.tag == SemanticTag.MOUTH }.source.id.raw
        val mouthId = ordinary.layerIdByDrawableId.entries.first { it.value == mouthLayer }.key
        val mesh = input.meshes.single { it.id == mouthId }
        val geometry = requireNotNull(mesh.geometry)
        val editedGeometry = geometry.copy(positions = Floats.wrap(geometry.positions.shared().copyOf().apply { this[0] += .01f }))
        val edited = input.copy(meshes = input.meshes.map { if (it.id == mouthId) it.copy(geometry = editedGeometry, opacity = .6f) else it })
        fun geometryCase(next: MeshGeometry) = input.copy(meshes = input.meshes.map { if (it.id == mouthId) it.copy(geometry = next) else it })
        val changedUv = geometryCase(geometry.copy(uvs = Floats.wrap(geometry.uvs.shared().copyOf().apply { this[0] += .01f })))
        val changedIndices = geometryCase(geometry.copy(indices = Ints.wrap(geometry.indices.shared().copyOf().apply {
            val first = this[0]; this[0] = this[1]; this[1] = first
        })))
        val micro = geometryCase(geometry.copy(positions = Floats.wrap(geometry.positions.shared().copyOf().apply { this[0] += .000001f })))
        val withBody = context.withUpstream(upstream + ModifierUpstreamCapability("body/legacy", "body/legacy", 1, targets, "body",
            buildJsonObject { put("scaffold", "structure") }))
        val microResult = MouthFittedSourceAlgorithm().changes(micro, base, withBody) {}.apply(micro)
        assertEquals(micro.meshes.single { it.id == mouthId }.geometry, microResult.meshes.single { it.id == mouthId }.geometry,
            "A body provider cannot turn a sub-millipixel authored edit into a presumed rounding error")
        val count = geometry.positions.size / 2
        val emptyFloats = Floats.wrap(floatArrayOf())
        val emptyInts = Ints.wrap(intArrayOf())
        val zeros = Floats.wrap(FloatArray(count))
        val simulation = SimulationIR("mouth-sim", 60f, 1, 0f, 0f, 0f, 0f, 0f,
            listOf(SimTarget(mouthId, count)), SimParticles(Floats.wrap(FloatArray(count) { 1f }), zeros, zeros, zeros, zeros,
                zeros, zeros, List(count) { "" }, Ints.wrap(IntArray(count) { -1 })),
            SimStretch(emptyInts, emptyInts, emptyFloats, emptyFloats, emptyFloats),
            SimTriangles(emptyInts, emptyInts, emptyInts, emptyFloats), SimBends(emptyInts, emptyInts, emptyFloats),
            SimWelds(emptyInts, emptyInts, emptyFloats, emptyFloats, emptyFloats), SimLongRange(emptyInts, emptyInts, emptyFloats),
            emptyList(), emptyList(), emptyList())
        val references = listOf(
            input.copy(glues = listOf(Glue("mouth-glue", mouthId, input.meshes.first { it.id != mouthId }.id, listOf(GluePair(0, 0, .5f, .5f))))),
            input.copy(authoring = input.authoring.copy(paths = listOf(DeformPath("mouth-path", mouthId,
                listOf(PathPoint(geometry.indices[0], geometry.indices[1], geometry.indices[2], 1f, 0f, 0f),
                    PathPoint(geometry.indices[0], geometry.indices[1], geometry.indices[2], 0f, 1f, 0f)), 1f, 1f, false, 2)))),
            input.copy(authoring = input.authoring.copy(vertexGroups = listOf(VertexGroup("mouth-pin", mouthId, "pin", zeros)))),
            input.copy(advanced = input.advanced.copy(colliders = listOf(ColliderIR("mouth-collider", false, mesh = mouthId, radiusA = 1f)))),
            input.copy(advanced = input.advanced.copy(simulations = listOf(simulation))),
        )
        for (candidate in listOf(input, edited, changedUv, changedIndices) + references) {
            val expected = MouthFittedSourceAlgorithm().changes(candidate, base, context) {}.apply(candidate)
            val actual = MouthPartAlgorithm().changes(candidate, part, partContext) {}.apply(candidate)
            assertEquals(expected, actual)
            assertEquals(expected, MouthFittedSourceAlgorithm().changes(candidate, released, releasedContext) {}.apply(candidate))
            val result = actual.meshes.single { it.id == mouthId }
            if (candidate === input) assertNotEquals(geometry.positions.size, result.geometry!!.positions.size,
                "Untouched ordinary topology must migrate to the fitted source topology")
            else {
                assertEquals(candidate.meshes.single { it.id == mouthId }.geometry, result.geometry)
                assertEquals(candidate.meshes.single { it.id == mouthId }.opacity, result.opacity)
            }
            assertEquals(candidate.glues, actual.glues)
            assertEquals(candidate.authoring, actual.authoring)
            assertEquals(candidate.advanced, actual.advanced)
        }
        // Existing authored order is never silently repaired or folded across a frame writer.
        val interleaved = expanded.add("body/legacy", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "body")
            .add("mouth.vowel", 1, targets, buildJsonObject { put("scaffold", "structure"); put("base", "mouth") }, id = "vowel")
        val saved = interleaved.toJson()
        assertTrue(RigPartFolding.foldMouth(interleaved.instances, interleaved.instances.mapTo(hashSetOf()) { it.id }).isEmpty())
        val evaluator = RigModifierAlgorithms.evaluator(source(interleaved), interleaved)
        val cache = RigModifierEvaluationCache()
        val material = RigIrMapper.toIr(ordinary.puppet)
        evaluator.evaluate(material, interleaved.copy(instances = interleaved.instances.dropLast(1)), cache)
        val result = evaluator.evaluate(material, interleaved, cache)
        assertEquals(evaluator.evaluate(material, interleaved).rig, result.rig)
        assertTrue(result.rig.parameters.any { it.id == "ParamA" })
        assertEquals(saved, interleaved.toJson())
    }

    @Test fun mouthFittedInputsAcceptsEverySemanticTagAndPartRole() {
        val frame = io.github.psd2live.algorithms.binding.Bounds(0f, 0f, 10f, 10f)
        val layers = buildMap {
            SemanticTag.entries.forEachIndexed { index, tag ->
                put("tag-$index", MouthFittedInputs.Layer(
                    tag.name, null, io.github.psd2live.algorithms.binding.Side.NONE.name, null, frame, frame, 5f, 5f,
                    opaque = true, clipped = false, preset = true,
                ))
            }
            PartRole.entries.forEachIndexed { index, role ->
                put("role-$index", MouthFittedInputs.Layer(
                    SemanticTag.UNKNOWN.name, role.name, io.github.psd2live.algorithms.binding.Side.NONE.name, null, frame, frame, 5f, 5f,
                    opaque = true, clipped = false, preset = true,
                ))
            }
        }
        val inputs = MouthFittedInputs(
            source = null,
            chin = 0.6f,
            variant = null,
            closedMouth = false,
            separateInside = false,
            teethFade = 20f,
            layers = layers,
            maskSources = emptyList(),
        )
        assertEquals(inputs, MouthFittedInputs.decode(inputs.encode()))
    }

    @Test fun largeCanvasExportWithDetailRolesKeepsFittedMouthAndOutlineRibbons() {
        fun detailLayer(name: String, order: Int, left: Int, top: Int, width: Int, height: Int): WorkspaceSourceLayer {
            val rgba = ByteArray(width * height * 4) { index -> if (index % 4 == 3) -1 else 80 }
            return WorkspaceSourceLayer(
                LayerId(name), name, "", SourceLayerKind.Raster, true, order,
                LayerBounds(left, top, width, height), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                LayerRaster(width, height, rgba), null, null, false,
            )
        }
        val document = Characters.mouthed()
        val extra = listOf(
            detailLayer("后置头饰", 19, 190, 10, 20, 20),
            detailLayer("眼角红晕", 20, 214, 58, 16, 10),
            detailLayer("眉前阴影", 21, 214, 48, 16, 8),
        )
        val art = WorkspaceSourceArt(2048, 2048, document.source.layers + extra, document.source.groups)
        val config = document.rawConfig().copy(
            atlasSize = 256,
            meshSpacing = 32,
            meshUnits = MeshUnits.DOCUMENT,
            mouthOutlineEnabled = true,
            generatePhysics = false,
            exportMoc3 = false,
        )
        val preview = PSD2LivePipeline().buildSourceExport(art, config)
        val roles = preview.analysis.layers.mapNotNull { it.semantic.role }.toSet()
        assertTrue(PartRole.REAR_HEADWEAR in roles, "Expected REAR_HEADWEAR in $roles")
        assertTrue(PartRole.EYE_DETAIL in roles, "Expected EYE_DETAIL in $roles")
        assertTrue(PartRole.BROW_DETAIL in roles, "Expected BROW_DETAIL in $roles")

        val parameterIds = preview.rig.puppet.parameters.map { it.id.raw }.toSet()
        assertTrue("ParamMouthOpenY" in parameterIds, "Missing ParamMouthOpenY in $parameterIds")
        assertTrue("ParamMouthForm" in parameterIds, "Missing ParamMouthForm in $parameterIds")
        val drawableIds = preview.rig.puppet.drawables.map { it.id.raw }
        assertTrue(drawableIds.any { it.endsWith("_lip_0") }, "Missing _lip_0 in $drawableIds")
        assertTrue(drawableIds.any { it.endsWith("_lip_1") }, "Missing _lip_1 in $drawableIds")

        val evaluated = PSD2LivePipeline().buildPreview(art, preview.config)
        val evaluations = requireNotNull(evaluated.modifierEvaluation).entries
        assertTrue(evaluations.none { it.status == ModifierStatus.FAILED },
            "Unexpected modifier failures: ${evaluations.filter { it.status == ModifierStatus.FAILED }}")
        assertEquals(ModifierStatus.ACTIVE, evaluations.single { it.instance.type == "mouth/fitted" }.status)
        assertEquals(ModifierStatus.ACTIVE, evaluations.single { it.instance.type == "mouth.outline" }.status)
    }
}
