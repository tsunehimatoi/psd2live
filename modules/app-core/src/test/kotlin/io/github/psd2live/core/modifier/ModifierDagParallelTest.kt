/**
 * Verifies DAG wave scheduling, parallel evaluation parity with serial execution,
 * conservative serialization, and failure isolation in [RigModifierEvaluator].
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ModifierDagParallelTest {
    private val baseRig = RigIR(
        canvas = Canvas(512f, 512f),
        parameters = listOf(
            Parameter("p_base", "Base", -1f, 1f, 0f),
        ),
        meshes = listOf(
            Mesh("mesh_a", "Mesh A", null, geometry = null, offsets = null, opacity = 1f),
            Mesh("mesh_b", "Mesh B", null, geometry = null, offsets = null, opacity = 1f),
            Mesh("mesh_c", "Mesh C", null, geometry = null, offsets = null, opacity = 1f),
        ),
    )

    private fun meshOpacityReadingPlugin(targetOpacity: Float, onStart: () -> Unit = {}): ReadingModifierAlgorithmPlugin =
        object : ReadingModifierAlgorithmPlugin {
            override fun changes(
                input: ModifierEvaluationInput,
                instance: RigModifierInstance,
                checkpoint: () -> Unit,
            ): ModifierModelChanges {
                checkpoint()
                onStart()
                val targetId = instance.targets.single().id
                val before = requireNotNull(input.mesh(targetId)) { "Missing mesh $targetId" }
                val after = before.copy(opacity = targetOpacity, name = "${before.name}:${instance.id}")
                return ModifierModelChanges(
                    meshes = ModifierObjectChanges(updated = listOf(ModifierObjectUpdate(before, after))),
                )
            }
        }

    private fun meshOpacityFullPlugin(targetOpacity: Float, onStart: () -> Unit = {}): ModifierAlgorithmPlugin =
        ModifierAlgorithmPlugin { rig, instance, checkpoint ->
            checkpoint()
            onStart()
            val targetId = instance.targets.single().id
            rig.copy(
                meshes = rig.meshes.map { mesh ->
                    if (mesh.id == targetId) mesh.copy(opacity = targetOpacity, name = "${mesh.name}:${instance.id}") else mesh
                },
            )
        }

    @Test
    fun bitIdenticalOutputToSerialEvaluation() {
        val registry = RigModifierRegistry(
            listOf(
                RigModifierDefinition(
                    type = "branch.a",
                    version = 1,
                    provides = setOf("cap.a"),
                    composableKinds = setOf("mesh"),
                    plugin = meshOpacityReadingPlugin(0.8f),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "branch.b",
                    version = 1,
                    provides = setOf("cap.b"),
                    composableKinds = setOf("mesh"),
                    plugin = meshOpacityFullPlugin(0.6f),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "branch.c",
                    version = 1,
                    composableKinds = setOf("mesh"),
                    plugin = meshOpacityReadingPlugin(0.4f),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "post.a",
                    version = 1,
                    requires = setOf("cap.a"),
                    composableKinds = setOf("mesh"),
                    plugin = meshOpacityReadingPlugin(0.5f),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "post.b",
                    version = 1,
                    requires = setOf("cap.b"),
                    composableKinds = setOf("mesh"),
                    plugin = meshOpacityFullPlugin(0.3f),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
            ),
        )

        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("m_a", "branch.a", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("m_b", "branch.b", 1, listOf(ModifierTarget("mesh", "mesh_b"))),
                RigModifierInstance("m_c", "branch.c", 1, listOf(ModifierTarget("mesh", "mesh_c"))),
                RigModifierInstance("m_post_a", "post.a", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("m_post_b", "post.b", 1, listOf(ModifierTarget("mesh", "mesh_b"))),
            ),
        )

        val parallelEvaluator = RigModifierEvaluator(registry, parallelExecution = true)
        val serialEvaluator = RigModifierEvaluator(registry, parallelExecution = false)

        val plan = parallelEvaluator.planWaves(stack)
        assertEquals(2, plan.waves.size, "Expected 2 DAG waves (3 roots in wave 0, 2 dependents in wave 1)")
        assertEquals(listOf(0, 1, 2), plan.waves[0].indices)
        assertEquals(listOf(3, 4), plan.waves[1].indices)

        val parallelResult = parallelEvaluator.evaluate(baseRig, stack)
        val serialResult = serialEvaluator.evaluate(baseRig, stack)

        assertEquals(serialResult.rig, parallelResult.rig, "Parallel DAG evaluation must be bit-identical to serial")
        assertEquals(serialResult.entries, parallelResult.entries, "Parallel DAG entries must match serial in stack order")
        assertEquals(0.5f, parallelResult.rig.meshes.single { it.id == "mesh_a" }.opacity)
        assertEquals(0.3f, parallelResult.rig.meshes.single { it.id == "mesh_b" }.opacity)
        assertEquals(0.4f, parallelResult.rig.meshes.single { it.id == "mesh_c" }.opacity)
    }

    @Test
    fun disjointBranchesExecuteConcurrentlyWithLatchAndPropagateProfile() {
        val arrived = CountDownLatch(2)
        val release = CountDownLatch(1)

        fun barrierHook() {
            arrived.countDown()
            assertTrue(
                arrived.await(5, TimeUnit.SECONDS),
                "Both disjoint modifiers must run concurrently in the same DAG wave",
            )
            release.countDown()
        }

        val registry = RigModifierRegistry(
            listOf(
                RigModifierDefinition(
                    type = "left.op",
                    version = 1,
                    plugin = meshOpacityReadingPlugin(0.75f, ::barrierHook),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "right.op",
                    version = 1,
                    plugin = meshOpacityReadingPlugin(0.25f, ::barrierHook),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
            ),
        )

        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("left", "left.op", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("right", "right.op", 1, listOf(ModifierTarget("mesh", "mesh_b"))),
            ),
        )

        val evaluator = RigModifierEvaluator(registry, parallelExecution = true)
        val wasRecording = RigBuildProfile.recording
        RigBuildProfile.recording = true
        try {
            val measurement = RigBuildProfile.measure(
                RigBuildProfile.Operation("dag-test", "0", "1", "parallel", 3, 0),
            ) {
                evaluator.evaluate(baseRig, stack)
            }
            assertEquals(0L, arrived.count)
            assertEquals(0L, release.count)
            val result = measurement.value
            assertEquals(0.75f, result.rig.meshes.single { it.id == "mesh_a" }.opacity)
            assertEquals(0.25f, result.rig.meshes.single { it.id == "mesh_b" }.opacity)
            val parallelCount = measurement.stages["modifier dag parallel evaluations"]?.second
            assertNotNull(parallelCount, "RigBuildProfile should record parallel DAG evaluations")
            assertEquals(2L, parallelCount)
        } finally {
            RigBuildProfile.recording = wasRecording
        }
    }

    @Test
    fun overlappingTargetsSharedParametersAndMissingMetadataSerializeConservatively() {
        val sharedParam = Parameter("p_shared", "Shared", -1f, 1f, 0f)
        val registry = RigModifierRegistry(
            listOf(
                RigModifierDefinition(
                    type = "explicit.mesh",
                    version = 1,
                    plugin = meshOpacityFullPlugin(0.5f),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "shared.param",
                    version = 1,
                    parameters = { listOf(sharedParam) },
                    plugin = meshOpacityFullPlugin(0.5f),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "opaque.untyped",
                    version = 1,
                    plugin = meshOpacityFullPlugin(0.5f),
                    // No dagWrites or changeWrites -> must serialize conservatively.
                ),
            ),
        )
        val evaluator = RigModifierEvaluator(registry, parallelExecution = true)

        // 1. Overlapping target mesh_a -> 2 waves.
        val overlapTargets = RigModifierStack(
            listOf(
                RigModifierInstance("t1", "explicit.mesh", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("t2", "explicit.mesh", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
            ),
        )
        val overlapPlan = evaluator.planWaves(overlapTargets)
        assertEquals(listOf(listOf(0), listOf(1)), overlapPlan.waves.map { it.indices })

        // 2. Shared declared parameter even on disjoint targets -> 2 waves.
        val sharedParamStack = RigModifierStack(
            listOf(
                RigModifierInstance("p1", "shared.param", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("p2", "shared.param", 1, listOf(ModifierTarget("mesh", "mesh_b"))),
            ),
        )
        val paramPlan = evaluator.planWaves(sharedParamStack)
        assertEquals(listOf(listOf(0), listOf(1)), paramPlan.waves.map { it.indices })

        // 3. Missing explicit disjoint metadata -> 2 waves.
        val opaqueStack = RigModifierStack(
            listOf(
                RigModifierInstance("o1", "opaque.untyped", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("o2", "opaque.untyped", 1, listOf(ModifierTarget("mesh", "mesh_b"))),
            ),
        )
        val opaquePlan = evaluator.planWaves(opaqueStack)
        assertEquals(listOf(listOf(0), listOf(1)), opaquePlan.waves.map { it.indices })
    }

    @Test
    fun failureIsolationPausesDependentsWhileDisjointBranchesContinue() {
        val registry = RigModifierRegistry(
            listOf(
                RigModifierDefinition(
                    type = "failing.root",
                    version = 1,
                    provides = setOf("cap.fail"),
                    plugin = ModifierAlgorithmPlugin { _, _, _ ->
                        throw IllegalStateException("Simulated modifier crash")
                    },
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "dependent.node",
                    version = 1,
                    requires = setOf("cap.fail"),
                    plugin = meshOpacityFullPlugin(0.1f),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
                RigModifierDefinition(
                    type = "disjoint.healthy",
                    version = 1,
                    plugin = meshOpacityReadingPlugin(0.33f),
                    changeWrites = setOf("mesh"),
                    dagReads = setOf("mesh"),
                    dagWrites = setOf("mesh"),
                ),
            ),
        )

        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("fail_a", "failing.root", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("dep_a", "dependent.node", 1, listOf(ModifierTarget("mesh", "mesh_a"))),
                RigModifierInstance("ok_c", "disjoint.healthy", 1, listOf(ModifierTarget("mesh", "mesh_c"))),
            ),
        )

        val parallelResult = RigModifierEvaluator(registry, parallelExecution = true)
            .evaluate(baseRig, stack, isolateFailures = true)
        val serialResult = RigModifierEvaluator(registry, parallelExecution = false)
            .evaluate(baseRig, stack, isolateFailures = true)

        assertEquals(ModifierStatus.FAILED, parallelResult.entries[0].status)
        assertEquals(ModifierStatus.MISSING_DEPENDENCY, parallelResult.entries[1].status)
        assertEquals(ModifierStatus.ACTIVE, parallelResult.entries[2].status)

        assertEquals(1.0f, parallelResult.rig.meshes.single { it.id == "mesh_a" }.opacity)
        assertEquals(0.33f, parallelResult.rig.meshes.single { it.id == "mesh_c" }.opacity)
        assertEquals(serialResult.rig, parallelResult.rig)
        assertEquals(
            serialResult.entries.map { it.instance.id to it.status },
            parallelResult.entries.map { it.instance.id to it.status },
        )
    }
}
