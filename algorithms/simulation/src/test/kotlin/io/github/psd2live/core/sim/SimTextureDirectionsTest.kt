package io.github.psd2live.core.sim

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.bridge.PuppetIr
import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import org.umamo.runtime.model.DrawableId
import org.umamo.runtime.model.DrawableMesh
import org.umamo.runtime.model.VertexGroup
import org.umamo.runtime.model.VertexGroupKind
import kotlin.test.*

class SimTextureDirectionsTest {
    private val positions = Floats.values(0f, 0f, 30f, 0f, 0f, 40f, 30f, 40f, 0f, 80f, 30f, 80f)
    private val topology = Ints.values(0, 1, 2, 1, 3, 2, 2, 3, 4, 3, 5, 4)
    private val parameter = "Input"
    private val model = PuppetIr.toPuppet(RigIR(Canvas(90f, 100f), listOf(Parameter(parameter, parameter, -1f, 1f, 0f)),
        meshes = listOf(Mesh("cloth", "Cloth", null, geometry = MeshGeometry(positions, positions, topology),
            offsets = KeyGrid(listOf(KeyAxis(parameter, Floats.values(-1f, 0f, 1f))),
                listOf(-15f, 0f, 15f).mapIndexed { i, offset ->
                    KeyCell(Ints.values(i), MeshOffsets(Floats.of(FloatArray(positions.size) { if (it % 2 == 0) offset else 0f })))
                }))))).let { it.copy(vertexGroups = listOf(VertexGroup("pins", DrawableId("cloth"), VertexGroupKind.PIN,
                    floatArrayOf(1f, 1f, 0f, 0f, 0f, 0f)))) }
    private val base = RigSimEdit("cloth", "Cloth", SimKind.CLOTH, listOf("cloth"),
        material = SimMaterial.preset(SimKind.CLOTH).copy(anisotropy = 1f), inputs = listOf(PhysicsInput(parameter)))
    private val mesh = requireNotNull(model.drawables.single().mesh)
    private val signature = SimTextureDirections.topology(mesh)

    @Test fun partialPaintChangesOnlyEdgesThatTouchPaintAndFeedsBothBakers() {
        val raw = patch(field("cloth", 2, 1f, 0f))
        val painted = base.withTextureDirectionPatch(raw)
        assertEquals(painted, RigSimEdit.fromJson(painted.toJson()))
        val original = SimScene.build(model, base)
        val edited = SimScene.build(model, painted)
        val stretch = original.solver.stretch
        fun edge(a: Int, b: Int) = stretch.a.indices.single { i -> setOf(stretch.a[i], stretch.b[i]) == setOf(a, b) }
        assertEquals(original.edgeAlong[edge(0, 1)], edited.edgeAlong[edge(0, 1)])
        assertTrue(edited.edgeAlong[edge(2, 4)] < original.edgeAlong[edge(2, 4)])
        assertNotEquals(stretch.compliance[edge(2, 4)], edited.solver.stretch.compliance[edge(2, 4)])

        val oldBake = SimBaker.bake(model, base)
        val newBake = SimBaker.bake(model, painted)
        assertTrue(newBake.modes.isNotEmpty())
        assertNotEquals(oldBake.toJson()["modes"], newBake.toJson()["modes"], "Direction must reach the normal direct cloth bake")
        assertTrue(SimBake.stale(model, painted.copy(bake = oldBake)))

        val reversed = base.withTextureDirectionPatch(patch(field("cloth", 2, -3f, 0f)))
        assertEquals(painted, reversed)
        assertEquals(newBake.fingerprint, SimBake.fingerprint(model, reversed))
    }

    @Test fun topologyChangesInvalidateAStoredBakeWithoutApplyingTheOldPaint() {
        val edit = base.withTextureDirectionPatch(patch(field("cloth", 2, 1f, 0f)))
        val changed = mesh.indices.copyOf().apply { val first = this[6]; this[6] = this[7]; this[7] = first }
        val changedMesh = DrawableMesh(mesh.positions, mesh.uvs, changed)
        val changedModel = model.copy(drawables = model.drawables.map { it.copy(mesh = changedMesh) })
        assertNotEquals(signature, SimTextureDirections.topology(changedMesh))
        assertEquals(signature, SimTextureDirections.topology(DrawableMesh(mesh.positions.copyOf(), mesh.uvs.copyOf(), mesh.indices.copyOf())))
        assertNotEquals(SimBake.fingerprint(model, edit), SimBake.fingerprint(changedModel, edit))
        assertEquals(SimBake.fingerprint(model, base), SimBake.fingerprint(changedModel, base),
            "An unpainted document retains the previous fingerprint")
        val scene = SimScene.build(changedModel, edit)
        assertContentEquals(SimScene.build(changedModel, base).edgeAlong, scene.edgeAlong)
        assertTrue(scene.notes.any { it.contains("Texture direction topology has changed") })
        assertFailsWith<IllegalArgumentException> { SimTextureDirections.validatePaint(changedModel, edit, patch(field("cloth", 2, 1f, 0f))) }
        assertEquals(edit, RigSimEdit.fromJson(edit.toJson()))
    }

    @Test fun patchUpdatesOnlyNamedMeshesAndClearsOneOrAllFields() {
        val both = base.copy(targets = listOf("cloth", "other")).withTextureDirectionPatch(
            patch(field("other", 0, 1f, 0f), field("cloth", 2, 1f, 0f)))
        assertEquals(both, both.patched(buildJsonObject { put("name", both.name) }))
        val updated = both.withTextureDirectionPatch(patch(field("cloth", 2, 0f, 1f)))
        assertEquals(both.textureDirections.single { it.mesh == "other" }, updated.textureDirections.single { it.mesh == "other" })
        assertNotEquals(both.textureDirections, updated.textureDirections)
        val clearOne = updated.withTextureDirectionPatch(patch(field("cloth")))
        assertEquals(listOf("other"), clearOne.textureDirections.map { it.mesh })
        val clearAll = clearOne.withTextureDirectionPatch(JsonArray(emptyList()))
        assertFalse(SimTextureDirections.FIELD in clearAll.toJson())
        assertEquals(base.toJson(), base.withTextureDirectionPatch(JsonArray(emptyList())).toJson())
        assertFailsWith<IllegalArgumentException> { base.withTextureDirectionPatch(patch(field("unknown", 1, 1f, 0f))) }
        assertFailsWith<IllegalArgumentException> { base.withTextureDirectionPatch(patch(field("cloth", 0, 0f, 0f))) }
    }

    private fun field(id: String, triangle: Int? = null, u: Float = 0f, v: Float = 0f) = buildJsonObject {
        put("mesh", id)
        put("topology", signature)
        putJsonArray("triangles") {
            triangle?.let { addJsonObject { put("triangle", it); put("u", u); put("v", v) } }
        }
    }
    private fun patch(vararg fields: JsonObject) = JsonArray(fields.toList())
}
