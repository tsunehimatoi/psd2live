/**
 * Regression tests for modifier landmark caching, mouth alpha-coverage cache
 * invalidation, mesh cache LRU prefetch, seed validation, and BindingMerge.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BindingComparison
import io.github.psd2live.algorithms.binding.BindingMerge
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class PerfReviewFixesRegressionTest {
    @TempDir lateinit var temp: Path

    @Test fun rigModifierPipelineLandmarkCacheHitMatchesAssembleAndDoesNotPinBaseConfig() {
        val source = SyntheticProject(temp, 1, 12, 1).tree.head().snapshot.source
        val pipeline = PSD2LivePipeline()
        val stackJson = RigModifierStack().toJson()
        val landmarksA = MetaRigLandmarks(faceCenterX = 10f, faceCenterY = 20f)
        val landmarksB = MetaRigLandmarks(faceCenterX = 30f, faceCenterY = 40f)
        val puppetLandmarks = MetaRigLandmarks(faceCenterX = 99f, faceCenterY = 88f)

        val configA = PipelineConfig(
            atlasSize = 64,
            meshSpacing = 8,
            rigEdits = RigEditOverlay(modifierStack = stackJson, landmarks = landmarksA),
        )
        val previewA = pipeline.buildPreview(source, configA)
        val snapA = requireNotNull(pipeline.modifierBase)
        assertNull(snapA.model.config.rigEdits.landmarks, "cached base.config must not pin stale rigEdits.landmarks")
        assertEquals(landmarksA, snapA.input.authoring.landmarks)
        assertEquals(landmarksA, RigIrCompiler.compile(previewA).authoring.landmarks)

        // Second build with changed landmarks hits modifierBase cache and updates landmarks.
        val configB = configA.copy(rigEdits = configA.rigEdits.copy(landmarks = landmarksB))
        val previewB = pipeline.buildPreview(source, configB)
        val snapB = requireNotNull(pipeline.modifierBase)
        assertSame(snapA.model, snapB.model, "changing landmarks alone must hit modifierBase cache")
        assertEquals(landmarksB, snapB.input.authoring.landmarks)
        assertEquals(landmarksB, RigIrCompiler.compile(previewB).authoring.landmarks)

        // When base.rig.puppet.landmarks is present, cache hit must prioritize it over config.rigEdits.landmarks,
        // matching RigIrCompiler.assemble (`base.authoring.landmarks ?: config.rigEdits.landmarks`).
        val puppetWithLandmarks = snapB.model.rig.puppet.copy(landmarks = puppetLandmarks)
        val baseWithPuppetLandmarks = snapB.model.copy(rig = snapB.model.rig.copy(puppet = puppetWithLandmarks))
        pipeline.modifierBase = snapB.copy(model = baseWithPuppetLandmarks)
        val previewC = pipeline.buildPreview(source, configB)
        val snapC = requireNotNull(pipeline.modifierBase)
        assertEquals(puppetLandmarks, snapC.input.authoring.landmarks)
        assertEquals(puppetLandmarks, RigIrCompiler.compile(previewC).authoring.landmarks)
    }

    @Test fun fittedMouthSourceCachesInvalidateOnAlphaCoverage() {
        val document = Characters.mouthed()
        val baseConfig = RigModifierPipeline.ordinaryConfig(document.rawConfig())
        val analysis = CharacterAnalyzer.analyze(document.source, baseConfig)
        val atlas = AtlasEngine.packClassifiedLayers(analysis.layers, baseConfig.atlas.config)
        val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, baseConfig), analysis)
        val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
        val stack = RigModifierStack()
            .add("rig.scaffold", 2, targets, id = "structure")
            .add("mouth/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "mouth")
        val scaffold = stack.instances.first()
        val mouthLayer = analysis.layers.first { it.semantic.tag == SemanticTag.MOUTH }
        val cache = PreviewMeshCache()

        fun measureCount(block: () -> Unit): Long {
            val op = RigBuildProfile.Operation("test", "r0", "c0", "mouth-cache", 1, 1)
            val prev = RigBuildProfile.recording
            RigBuildProfile.recording = true
            return try {
                RigBuildProfile.measure(op) { block() }.stages["source fitting: mouth mesh"]?.second ?: 0L
            } finally {
                RigBuildProfile.recording = prev
            }
        }

        // 1. RigBuilder.fittedMouthSourceMesh cache key must include alphaCoverageFor(layerId).
        val cfgNoCover = baseConfig.copy(mouthOutlineEnabled = false, meshAlphaCoverage = false)
        val cfgCover = baseConfig.copy(mouthOutlineEnabled = false, meshAlphaCoverage = true)
        val ctx = RigBuilder.rigContext(analysis, cfgNoCover, cache)

        assertEquals(1L, measureCount { RigBuilder.fittedMouthSourceMesh(mouthLayer, ctx, cfgNoCover, atlas, cache) })
        assertEquals(0L, measureCount { RigBuilder.fittedMouthSourceMesh(mouthLayer, ctx, cfgNoCover, atlas, cache) })
        assertEquals(
            1L,
            measureCount { RigBuilder.fittedMouthSourceMesh(mouthLayer, ctx, cfgCover, atlas, cache) },
            "fittedMouthSourceMesh stage cache must miss when alphaCoverage changes",
        )
        assertEquals(0L, measureCount { RigBuilder.fittedMouthSourceMesh(mouthLayer, ctx, cfgCover, atlas, cache) })

        // 2. RigFittedMouthModuleSource.measure cache key must invalidate when alphaCoverage changes.
        val cache2 = PreviewMeshCache()
        val sourceNoCover = RigModifierSource(
            analysis, atlas,
            cfgNoCover.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
            ordinary.layerIdByDrawableId, materialBase = ordinary.puppet, meshCache = cache2,
        )
        val sourceCover = RigModifierSource(
            analysis, atlas,
            cfgCover.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
            ordinary.layerIdByDrawableId, materialBase = ordinary.puppet, meshCache = cache2,
        )
        val (nativeNoCover, ctxNoCover) = RigFittedMouthModuleSource.context(sourceNoCover, scaffold, listOf(scaffold), null)
        val (nativeCover, ctxCover) = RigFittedMouthModuleSource.context(sourceCover, scaffold, listOf(scaffold), null)
        val mouthLayers = mapOf(mouthLayer.source.id.raw to mouthLayer)

        assertEquals(1L, measureCount { RigFittedMouthModuleSource.measure(sourceNoCover, nativeNoCover, ctxNoCover, listOf(scaffold), mouthLayers) })
        assertEquals(0L, measureCount { RigFittedMouthModuleSource.measure(sourceNoCover, nativeNoCover, ctxNoCover, listOf(scaffold), mouthLayers) })
        assertEquals(
            1L,
            measureCount { RigFittedMouthModuleSource.measure(sourceCover, nativeCover, ctxCover, listOf(scaffold), mouthLayers) },
            "fitted mouth source meshes stage cache must miss when alphaCoverage changes",
        )
        assertEquals(0L, measureCount { RigFittedMouthModuleSource.measure(sourceCover, nativeCover, ctxCover, listOf(scaffold), mouthLayers) })
    }

    @Test fun previewMeshCachePrefetchDispatchesColdDigestsAndPromotesLruForCachedNulls() {
        val settings = MeshSettings()

        fun countMisses(block: () -> Unit): Long {
            val op = RigBuildProfile.Operation("test", "r0", "c0", "mesh-cache", 1, 1)
            val prev = RigBuildProfile.recording
            RigBuildProfile.recording = true
            return try {
                RigBuildProfile.measure(op) { block() }.stages["mesh cache: adaptive mesh (miss)"]?.second ?: 0L
            } finally {
                RigBuildProfile.recording = prev
            }
        }

        // Cold rasters start unhashed in RasterDigest.peek and get hashed + cached by prefetch.
        val coldCache = PreviewMeshCache(capacity = 300)
        val coldA = ByteArray(16) { if (it % 4 == 3) 0 else 1 }
        val coldB = ByteArray(16) { if (it % 4 == 3) 0 else 2 }
        assertNull(RasterDigest.peek(coldA))
        assertNull(RasterDigest.peek(coldB))
        coldCache.prefetch(
            listOf(
                MeshResolution.Input(2, 2, coldA, 1f, 1f, coverAllAlpha = false) to settings,
                MeshResolution.Input(2, 2, coldB, 1f, 1f, coverAllAlpha = false) to settings,
            ),
            alphaThreshold = 16,
        )
        assertNotNull(RasterDigest.peek(coldA))
        assertNotNull(RasterDigest.peek(coldB))
        assertEquals(0L, countMisses {
            assertNull(coldCache.generate(2, 2, coldA, 16, settings))
            assertNull(coldCache.generate(2, 2, coldB, 16, settings))
        })

        // LRU promotion for cached null results: capacity 260 > neededCapacity (2 + 256 = 258).
        val lruCache = PreviewMeshCache(capacity = 260)
        val rasters = List(262) { i ->
            ByteArray(4) { b -> if (b == 3) 0 else ((i shr (b * 4)) and 0xFF).toByte() }
        }
        // Distinct 1x1 transparent rasters all produce null results and fill the cache to capacity (260).
        for (i in 0 until 260) {
            assertNull(lruCache.generate(1, 1, rasters[i], 16, settings))
        }
        // Prefetching [rasters[0], rasters[1]] must recognize cached nulls (0 misses) AND promote them in LRU order.
        val prefetchMisses = countMisses {
            lruCache.prefetch(
                listOf(
                    MeshResolution.Input(1, 1, rasters[0], 1f, 1f, coverAllAlpha = false) to settings,
                    MeshResolution.Input(1, 1, rasters[1], 1f, 1f, coverAllAlpha = false) to settings,
                ),
                alphaThreshold = 16,
            )
        }
        assertEquals(0L, prefetchMisses, "prefetch must treat cached null results as hits")

        // Insert 2 new entries to trigger 2 LRU evictions; rasters[2] and rasters[3] should be evicted, NOT 0 and 1.
        assertNull(lruCache.generate(1, 1, rasters[260], 16, settings))
        assertNull(lruCache.generate(1, 1, rasters[261], 16, settings))

        assertEquals(
            0L,
            countMisses {
                assertNull(lruCache.generate(1, 1, rasters[0], 16, settings))
                assertNull(lruCache.generate(1, 1, rasters[1], 16, settings))
            },
            "prefetch must promote cached entries (including null results) in LRU order",
        )
        assertEquals(
            2L,
            countMisses {
                assertNull(lruCache.generate(1, 1, rasters[2], 16, settings))
                assertNull(lruCache.generate(1, 1, rasters[3], 16, settings))
            },
            "unpromoted oldest entries should have been evicted",
        )
    }

    @Test fun modifierBuildCacheOwnerMeshCacheOrNullAndRigMeshSeedValidation() {
        val owner = ModifierBuildCacheOwner()
        val first = owner.meshCacheOrNull()
        assertNotNull(first)
        assertSame(first, owner.meshCacheOrNull())
        owner.close()
        assertNull(owner.meshCacheOrNull(), "closed owner must return null without throwing")

        val validPos = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f)
        val validUvs = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f)
        val validTris = intArrayOf(0, 1, 2)
        SceneMutations.validateMesh(io.github.psd2live.rig.model.DrawableMesh(validPos, validUvs, validTris))
        // Non-finite position must be rejected.
        assertFailsWith<IllegalArgumentException> {
            SceneMutations.validateMesh(
                io.github.psd2live.rig.model.DrawableMesh(
                    floatArrayOf(Float.NaN, 0f, 10f, 0f, 0f, 10f), validUvs, validTris,
                ),
            )
        }
        // Out-of-range triangle index must be rejected.
        assertFailsWith<IllegalArgumentException> {
            SceneMutations.validateMesh(
                io.github.psd2live.rig.model.DrawableMesh(validPos, validUvs, intArrayOf(0, 1, 5)),
            )
        }
        // Fewer than 3 vertices must be rejected.
        assertFailsWith<IllegalArgumentException> {
            SceneMutations.validateMesh(
                io.github.psd2live.rig.model.DrawableMesh(floatArrayOf(0f, 0f, 1f, 0f), floatArrayOf(0f, 0f, 1f, 0f), validTris),
            )
        }
    }

    @Test fun bindingMergeMaterializesEmptyParameterTreeRejectsDuplicatesAndUpdatesDeformerCache() {
        val geom = MeshGeometry(
            Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
            Floats.wrap(FloatArray(6)),
            Ints.values(0, 1, 2),
        )
        val meshA = Mesh("meshA", "MeshA", null, ColorBlend.NORMAL, AlphaBlend.OVER, emptyList(), false, geom, null)
        val meshB = Mesh("meshB", "MeshB", null, ColorBlend.NORMAL, AlphaBlend.OVER, emptyList(), false, geom, null)
        val existingParam = Parameter("ParamExisting", "Existing", -1f, 0f, 1f)

        fun sourceFor(
            transitions: Map<String, Pair<RigIR, RigIR>>,
            deformerIdsMap: Map<String, Map<String, String>> = emptyMap(),
        ) = object : BindingMerge.Source {
            override fun provider(instance: RigModifierInstance) = instance.copy(type = "rig.scaffold")
            override fun transition(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) =
                transitions.getValue(target.id)
            override fun resolveParameter(instance: RigModifierInstance, before: Parameter, declared: Parameter): Parameter? = null
            override fun static(model: RigIR) = model
            override fun onlyMasksChange(before: RigIR, after: RigIR, target: ModifierTarget, branch: Set<String>) =
                BindingComparison().onlyMasksChange(before, after, target.id, branch)
            override fun deformerIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) =
                deformerIdsMap[target.id].orEmpty()
            override fun partIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) = emptyMap<String, String>()
            override fun requiredParts(model: RigIR, target: ModifierTarget) = emptySet<String>()
            override fun partId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean): String = error("unused")
            override fun vertexSources(from: RigIR, original: Mesh, to: RigIR, target: Mesh, checkpoint: () -> Unit): List<VertexSource> =
                error("unused")
        }

        // 1. Empty parameterTree with non-empty parameters and no additions / empty desired.parameterTree
        // must still materialize ParameterNode.Param entries.
        val beforeEmptyTree = RigIR(
            Canvas(0f, 0f),
            parameters = listOf(existingParam),
            parameterTree = emptyList(),
            meshes = listOf(meshA),
            rootChildren = listOf(ChildRef.MeshRef(meshA.id)),
        )
        val desiredSame = beforeEmptyTree.copy(
            meshes = listOf(meshA.copy(channels = mapOf(Channel.OPACITY to KeyGrid.single(ChannelValue.Scalar(0.5f))))),
        )
        val inst1 = RigModifierInstance("m1", "example", 1, listOf(ModifierTarget("mesh", "meshA")))
        val mergedTree = BindingMerge.apply(beforeEmptyTree, inst1, sourceFor(mapOf("meshA" to (beforeEmptyTree to desiredSame)))) {}
        assertEquals(
            listOf(ParameterNode.Param("ParamExisting")),
            mergedTree.parameterTree,
            "empty parameterTree must still materialize existing parameters",
        )

        // 2. Duplicate mesh IDs must be rejected.
        val dupMeshes = beforeEmptyTree.copy(meshes = listOf(meshA, meshA))
        assertFailsWith<IllegalArgumentException> {
            BindingMerge.apply(dupMeshes, inst1, sourceFor(mapOf("meshA" to (beforeEmptyTree to desiredSame)))) {}
        }

        // 3. Duplicate deformer IDs must be rejected.
        val pivot0 = KeyGrid.single(Pivot(0f, 0f, 0f, 1f))
        val def1 = Deformer.Rotation("def1", "Def1", null, null, 0f, pivot0)
        val dupDefs = beforeEmptyTree.copy(
            deformers = listOf(def1, def1),
            meshes = listOf(meshA.copy(parent = "def1")),
        )
        val desiredDef = beforeEmptyTree.copy(
            deformers = listOf(def1.copy(pivot = KeyGrid.single(Pivot(1f, 2f, 0f, 1f)))),
            meshes = listOf(meshA.copy(parent = "def1")),
        )
        assertFailsWith<IllegalArgumentException> {
            BindingMerge.apply(
                dupDefs,
                inst1,
                sourceFor(
                    mapOf("meshA" to (beforeEmptyTree.copy(deformers = listOf(def1), meshes = listOf(meshA.copy(parent = "def1"))) to desiredDef)),
                    mapOf("meshA" to mapOf("def1" to "def1")),
                ),
            ) {}
        }

        // 4. Incremental deformer cache updates across adding carriers and replacing existing deformers on multiple targets.
        val defA = Deformer.Rotation("defA", "DefA", null, null, 0f, pivot0)
        val defAUpdated = defA.copy(pivot = KeyGrid.single(Pivot(5f, 6f, 0f, 1f)))
        val defAdded = Deformer.Rotation("defAdded", "DefAdded", "defA", null, 0f, KeyGrid.single(Pivot(2f, 3f, 0f, 1f)))
        val prevMulti = RigIR(
            Canvas(0f, 0f),
            parameters = listOf(existingParam),
            parameterTree = listOf(ParameterNode.Param("ParamExisting")),
            deformers = listOf(defA),
            meshes = listOf(meshA.copy(parent = "defA"), meshB.copy(parent = "defA")),
            rootChildren = listOf(ChildRef.MeshRef(meshA.id), ChildRef.MeshRef(meshB.id)),
        )
        val desiredMulti = prevMulti.copy(
            deformers = listOf(defAUpdated, defAdded),
            meshes = listOf(meshA.copy(parent = "defAdded"), meshB.copy(parent = "defAdded")),
        )
        val instMulti = RigModifierInstance(
            "m2", "example", 1,
            listOf(ModifierTarget("mesh", "meshA"), ModifierTarget("mesh", "meshB")),
        )
        val mergedMulti = BindingMerge.apply(
            prevMulti,
            instMulti,
            sourceFor(
                mapOf(
                    "meshA" to (prevMulti to desiredMulti),
                    "meshB" to (prevMulti to desiredMulti),
                ),
                mapOf(
                    "meshA" to mapOf("defA" to "defA", "defAdded" to "defAdded"),
                    "meshB" to mapOf("defA" to "defA", "defAdded" to "defAdded"),
                ),
            ),
        ) {}
        val resultDefA = mergedMulti.deformers.single { it.id == "defA" } as Deformer.Rotation
        val resultDefAdded = mergedMulti.deformers.single { it.id == "defAdded" } as Deformer.Rotation
        assertEquals(defAUpdated.pivot, resultDefA.pivot)
        assertEquals(defAdded.pivot, resultDefAdded.pivot)
        assertEquals("defAdded", mergedMulti.meshes.single { it.id == "meshA" }.parent)
        assertEquals("defAdded", mergedMulti.meshes.single { it.id == "meshB" }.parent)
    }
}
