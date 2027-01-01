/** Verifies simulation texture-direction baking, persistence, and canonical revision invariance across scene and modifier-stack modes. */
package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceSimulationEdits
import io.github.psd2live.application.WorkspaceSimulationResultSchemas
import io.github.psd2live.application.validateOperationSchema
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.document.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.rig.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class SimulationTextureDirectionsWorkspaceTest {
    @TempDir lateinit var temp: Path
    private val parameter = "ParamClothInput"
    private val body = "cloth"
    private val field = SimTextureDirections.FIELD

    @Test fun sceneAndModifierStackBakeAndReopenTheSamePaintedGeometry(): Unit = runBlocking {
        for (explicitStack in listOf(false, true)) {
            val project = SyntheticProject(temp.resolve(if (explicitStack) "stack" else "scene"), 1, 32, 1)
            val builder = WorkspacePreviewBuilder()
            var document = authored(project, builder, explicitStack)
            var preview = builder.build(document)
            val target = preview.rig.puppet.drawables.single()
            val mesh = requireNotNull(target.mesh)
            val signature = SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh))
            val meshId = target.id.raw
            fun modifiers(doc: WorkspaceDocument) = RigModifierStack.fromJson(requireNotNull(doc.rigEdits.modifierStack))
            fun simInstance(doc: WorkspaceDocument) = modifiers(doc).instances.single { it.id == body }
            fun stored(doc: WorkspaceDocument): RigSimEdit =
                if (explicitStack) RigSimEdit.fromJson(simInstance(doc).config) else doc.rigEdits.simEdits.single()
            suspend fun put(request: JsonObject) {
                val args = JsonObject(mapOf("id" to JsonPrimitive(body)) + request)
                document = WorkspaceSimulationEdits.apply(WorkspaceDocumentOperation("simulation_put", args), document, preview).document
                preview = builder.build(document, preview)
            }
            put(buildJsonObject {
                put("name", "Cloth")
                put("kind", "cloth")
                putJsonArray("targets") { add(meshId) }
                putJsonObject("material") { put("anisotropy", 1f) }
                putJsonArray("inputs") { addJsonObject { put("parameter", parameter) } }
                putJsonArray("force_inputs") { add(parameter) }
                put("modes", 1)
            })
            val baseline = assertNotNull(stored(document).bake)
            assertTrue(baseline.modes.isNotEmpty())
            val currentPackage = if (explicitStack) assertNotNull(simInstance(document).plugin) else null
            if (currentPackage != null) {
                val prePaintPackage = currentPackage.copy(version = "1.0.13", digest = "a".repeat(64))
                val pinned = modifiers(document).rebind(body, prePaintPackage)
                document = document.copy(rigEdits = document.rigEdits.copy(modifierStack = pinned.toJson()))
                put(buildJsonObject { put("name", "Unpainted Cloth") })
                assertEquals(prePaintPackage, simInstance(document).plugin)
            }
            val baseRevision = WorkspaceRevisions.of(document)
            val beforePaint = document

            fun paint(u: Int, v: Int, topology: String = signature) = buildJsonArray {
                addJsonObject {
                    put("mesh", meshId); put("topology", topology)
                    putJsonArray("triangles") {
                        repeat(mesh.indices.size / 3) { i -> addJsonObject { put("triangle", i); put("u", u); put("v", v) } }
                    }
                }
            }
            validateOperationSchema(paint(1, 0), WorkspaceSimulationResultSchemas.textureDirections, field)
            put(buildJsonObject { put(field, paint(1, 0)) })
            if (currentPackage != null) assertEquals(currentPackage, simInstance(document).plugin)
            val painted = stored(document)
            val first = assertNotNull(painted.bake)
            assertTrue(painted.textureDirections.isNotEmpty())
            assertNotEquals(baseline.fingerprint, first.fingerprint)
            assertNotEquals(baseline.toJson()["modes"], first.toJson()["modes"])

            put(buildJsonObject { put("name", "Painted Cloth") })
            assertEquals(painted.textureDirections, stored(document).textureDirections)
            assertEquals(first.fingerprint, stored(document).bake?.fingerprint)

            put(buildJsonObject { put(field, paint(0, 1)) })
            val changed = stored(document)
            val second = assertNotNull(changed.bake)
            assertNotEquals(first.fingerprint, second.fingerprint)
            assertNotEquals(first.toJson()["modes"], second.toJson()["modes"])
            if (explicitStack) assertEquals(
                ModifierStatus.ACTIVE,
                preview.modifierEvaluation?.entries?.single { it.instance.id == body }?.status,
            )
            val written = document

            if (currentPackage != null) {
                val paintAwarePackage = currentPackage.copy(digest = "b".repeat(64))
                val pinned = modifiers(document).rebind(body, paintAwarePackage)
                document = document.copy(rigEdits = document.rigEdits.copy(modifierStack = pinned.toJson()))
                put(buildJsonObject { put("name", "Keep the worker for settings") })
                assertEquals(paintAwarePackage, simInstance(document).plugin)
                put(buildJsonObject { put(field, paint(1, 0)) })
                assertEquals(paintAwarePackage, simInstance(document).plugin)
                document = written
                preview = builder.build(written, preview)
            }

            assertFailsWith<IllegalArgumentException> {
                put(buildJsonObject { put(field, paint(1, 0, "v1:" + "0".repeat(64))) })
            }
            assertSame(written, document)

            fun append(snapshot: WorkspaceDocument) {
                val revision = WorkspaceRevisions.of(snapshot)
                project.tree.commit(project.tree.head().node.id, snapshot, revision, revision, "Edit cloth grain", "user")
            }
            append(beforePaint)
            val oldNode = project.tree.head().node.id
            append(written)
            project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
            val path = project.directory.resolve("cloth.psd2live")
            ProjectRepository(writeHeadCache = false).save(project.capture().copy(persistFullHistory = true), path)
            ProjectRepository().open(path, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
                val reopened = opened.history.head().snapshot
                assertEquals(changed.toJson(), stored(reopened).toJson())
                assertEquals(WorkspaceRevisions.of(written), WorkspaceRevisions.of(reopened))
                assertEquals(baseRevision, WorkspaceRevisions.of(opened.history.selectionAt(oldNode).snapshot))
                val rebuilt = WorkspacePreviewBuilder().build(reopened)
                assertTrue(rebuilt.rig.puppet.drawables.single().geometryGrid != null)
                document = reopened
                preview = rebuilt
            }

            put(buildJsonObject { putJsonArray(field) {} })
            val cleared = stored(document)
            assertTrue(cleared.textureDirections.isEmpty())
            assertFalse(field in cleared.toJson())
            assertEquals(baseline.fingerprint, cleared.bake?.fingerprint)
            assertEquals(baseline.toJson()["modes"], cleared.bake?.toJson()?.get("modes"))
            if (explicitStack) {
                val raw = simInstance(document).config
                assertFalse(field in raw)
            }
        }
    }

    @Test fun unpaintedDocumentsKeepDeterministicCanonicalRevision() {
        val source = WorkspaceSourceArt(16, 12, emptyList(), emptyList())
        val sim = RigSimEdit("legacy", "Suffix, textureDirections=[])", SimKind.CLOTH, listOf("ArtMeshCloth"))
        val motion = MotionClip("idle", "Legacy motion")
        val overlay = RigEditOverlay(simEdits = listOf(sim), motionClips = listOf(motion))
        val document = WorkspaceDocument(source, emptyMap(), emptyMap(), emptyMap(), overlay)
        val expected = WorkspaceRevisions.reference(document)
        assertEquals(expected, WorkspaceRevisions.of(document))
        assertEquals(expected, WorkspaceRevisions.of(document.copy(rigEdits = overlay.copy(simEdits = listOf(sim.copy(textureDirections = emptyList()))))))
    }

    private suspend fun authored(project: SyntheticProject, builder: WorkspacePreviewBuilder, stack: Boolean): WorkspaceDocument {
        val base = project.tree.head().snapshot
        val settings = PipelineConfig(
            atlasSize = 64,
            meshSpacing = 12,
            generateDeformers = false,
            rigEdits = RigEditOverlay(modifierStack = if (stack) RigModifierStack().toJson() else null),
        )
        val document = base.copy(settings = WorkspaceSettingsCodec.encode(settings), rigEdits = settings.rigEdits)
        val built = builder.build(document)
        val model = built.authored.rig.puppet
        val target = model.drawables.single()
        val mesh = requireNotNull(target.mesh)
        val top = mesh.positions.indices.filter { it % 2 == 1 }.minOf { mesh.positions[it] }
        val weights = FloatArray(mesh.vertexCount) { v -> if (mesh.positions[v * 2 + 1] <= top + 4f) 1f else 0f }

        if (!stack) {
            val pose = ParameterId(parameter)
            val param = Parameter(pose, "Cloth input", -1f, 1f, 0f)
            val geometry = KeyformGrid(
                listOf(KeyformAxis(pose, floatArrayOf(-1f, 0f, 1f))),
                listOf(-18f, 0f, 18f).mapIndexed { key, distance ->
                    KeyformCell(intArrayOf(key), MeshDeltaForm(FloatArray(mesh.positions.size) { i -> if (i % 2 == 0) distance else 0f }))
                },
            )
            val pinned = VertexGroup("pins", target.id, VertexGroupKind.PIN, weights)
            val rig = model.copy(
                parameters = model.parameters + param,
                parameterTree = model.parameterTree + ParameterNode.Param(pose),
                drawables = listOf(target.copy(geometryGrid = geometry)),
                vertexGroups = listOf(pinned),
            )
            val scene = SceneStateMapper.fromRig(built.authored.rig.copy(puppet = rig), document.source, document.assets, built.atlas)
            return document.withScene(scene)
        }

        val overrides = buildList {
            add(buildJsonObject {
                put("op", "structure")
                putJsonArray("edits") {
                    addJsonObject {
                        put("action", "create")
                        put("kind", "parameter")
                        put("id", parameter)
                        put("name", "Cloth input")
                        put("min", -1f)
                        put("max", 1f)
                        put("default", 0f)
                    }
                }
            })
            for ((keyVal, distance) in listOf(-1f to -18f, 0f to 0f, 1f to 18f)) {
                add(buildJsonObject {
                    put("op", "set")
                    put("target", "mesh:${target.id.raw}")
                    putJsonObject("key") { put(parameter, keyVal) }
                    putJsonObject("geometry") {
                        putJsonArray("positionDeltas") {
                            for (i in mesh.positions.indices) {
                                add(JsonPrimitive(if (i % 2 == 0) distance else 0f))
                            }
                        }
                    }
                })
            }
            add(buildJsonObject {
                put("op", SceneCommandApplier.VERTEX_GROUP_PUT)
                put("target", "mesh:${target.id.raw}")
                put("name", "pins")
                put("kind", VertexGroupKind.PIN.jsonName)
                putJsonArray("weights") { weights.forEach { add(JsonPrimitive(it)) } }
            })
        }
        val authoredStack = ModifierAuthorEdits.insert(RigModifierStack(), listOf(io.github.psd2live.core.modifier.ModifierTarget("mesh", target.id.raw)), id = "cloth_base")
            .withOverrides("cloth_base", overrides)
        return document.copy(rigEdits = document.rigEdits.copy(modifierStack = authoredStack.toJson()))
    }
}
