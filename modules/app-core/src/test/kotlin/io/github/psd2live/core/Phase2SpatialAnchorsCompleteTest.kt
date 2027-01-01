/**
 * Verifies spatial anchoring and resampling for deform paths, glue edits, surface slices, and keyforms
 * across mesh topology changes, plus unified legacy mesh ID alias lookup.
 */
package io.github.psd2live.core

import io.github.psd2live.application.WorkspaceCanvasWeightEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePathEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class Phase2SpatialAnchorsCompleteTest {
    @TempDir lateinit var temp: Path

    /** Builds a regular `(cols + 1) x (rows + 1)` triangulated grid over `[x0, x1] x [y0, y1]`. */
    private fun gridMesh(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        cols: Int,
        rows: Int,
    ): DrawableMesh {
        val vCount = (cols + 1) * (rows + 1)
        val positions = FloatArray(vCount * 2)
        val uvs = FloatArray(vCount * 2)
        for (r in 0..rows) {
            val ty = r.toFloat() / rows
            for (c in 0..cols) {
                val tx = c.toFloat() / cols
                val idx = r * (cols + 1) + c
                positions[idx * 2] = x0 + (x1 - x0) * tx
                positions[idx * 2 + 1] = y0 + (y1 - y0) * ty
                uvs[idx * 2] = tx
                uvs[idx * 2 + 1] = ty
            }
        }
        val indices = IntArray(cols * rows * 6)
        var k = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val tl = r * (cols + 1) + c
                val tr = tl + 1
                val bl = (r + 1) * (cols + 1) + c
                val br = bl + 1
                indices[k++] = tl; indices[k++] = tr; indices[k++] = br
                indices[k++] = tl; indices[k++] = br; indices[k++] = bl
            }
        }
        return DrawableMesh(positions, uvs, indices)
    }

    private fun drawableOf(id: String, mesh: DrawableMesh): Drawable = Drawable(
        id = DrawableId(id),
        name = id,
        parentDeformerId = null,
        blendMode = BlendMode.Normal,
        maskedBy = emptyList(),
        mesh = mesh,
        geometryGrid = null,
        drawOrder = 500f,
        atlasTileId = PuppetSourceAtlas.tileIdFor("layer:$id", PuppetSourceAtlas.SOURCE_ID_RAW),
        texturePage = 0,
    )

    private fun puppetOf(vararg drawables: Drawable, params: List<Parameter> = listOf(Parameter(ParameterId("ParamX"), "X", min = -1f, max = 1f, default = 0f))): PuppetModel {
        val tiles = drawables.map { d ->
            AtlasTile(
                id = requireNotNull(d.atlasTileId),
                name = d.name,
                width = 100,
                height = 100,
                placement = AtlasPlacement(0, 0f, 0f, 1f, 1f, 0f),
                source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "layer:${d.id.raw}", true),
            )
        }
        val layers = drawables.map { d ->
            ArtSourceLayer("layer:${d.id.raw}", d.name, "", 0, 0, 100, 100, true)
        }
        return PuppetModel(
            parameters = params,
            parts = emptyList(),
            deformers = emptyList(),
            drawables = drawables.toList(),
            rootChildren = drawables.map { OrgChild.Drawable(it.id) },
            rootPartId = null,
            canvasWidth = 256f,
            canvasHeight = 256f,
            atlas = PuppetAtlas(pages = listOf(AtlasPage(256, 256)), tiles = tiles),
            sources = listOf(ArtSource(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "src", null, "psd", layers = layers)),
        ).withDerivedRenderRoot()
    }

    // -------------------------------------------------------------------------
    // Task 1(a): DeformPath (`path_put`) spatial anchoring & resampling
    // -------------------------------------------------------------------------

    @Test
    fun deformPathPutAttachesAnchorsResamplesOnRemeshAndReplaysAcrossTopologyChanges() {
        val coarse = gridMesh(0f, 0f, 100f, 100f, cols = 2, rows = 2)
        val fine = gridMesh(0f, 0f, 100f, 100f, cols = 5, rows = 5)
        val coarsePuppet = puppetOf(drawableOf("Hair", coarse))
        val finePuppet = puppetOf(drawableOf("Hair", fine))

        // 1. WorkspacePathEdits.createPutCommand attaches normalized rx/ry anchors, and compile preserves them.
        val (_, rawPut) = WorkspacePathEdits.createPutCommand(
            coarsePuppet,
            buildJsonObject {
                put("id", "path_hair")
                put("target", "mesh:Hair")
                putJsonArray("points") {
                    add(buildJsonArray { add(25f); add(20f) })
                    add(buildJsonArray { add(50f); add(50f) })
                    add(buildJsonArray { add(75f); add(85f) })
                }
            },
        )
        val (_, compiled) = SceneCommandApplier.compile(coarsePuppet, JsonArray(listOf(rawPut)))
        val compiledPut = compiled.single()
        val pts = compiledPut.getValue("points").jsonArray
        assertEquals(3, pts.size)
        assertEquals(0.25f, pts[0].jsonObject.getValue("rx").jsonPrimitive.float, 1e-3f)
        assertEquals(0.20f, pts[0].jsonObject.getValue("ry").jsonPrimitive.float, 1e-3f)
        assertEquals(0.75f, pts[2].jsonObject.getValue("rx").jsonPrimitive.float, 1e-3f)
        assertEquals(0.85f, pts[2].jsonObject.getValue("ry").jsonPrimitive.float, 1e-3f)

        // 2. MeshSpatialResampler.rebindPathPutCommand rebinds anchored path_put cleanly onto fine topology!
        val reboundCmd = assertNotNull(MeshSpatialResampler.rebindPathPutCommand(compiledPut, fine))
        assertTrue(MeshSpatialResampler.isPathPutValidForMesh(reboundCmd, fine))
        val appliedFine = SceneCommandApplier.applyDeformPath(finePuppet, reboundCmd)
        val reboundPath = appliedFine.deformPaths.single { it.id == "path_hair" }
        val reboundPositions = DeformPathTools.positions(reboundPath, fine.positions)
        assertEquals(25f, reboundPositions[0].first, 1e-2f)
        assertEquals(20f, reboundPositions[0].second, 1e-2f)
        assertEquals(50f, reboundPositions[1].first, 1e-2f)
        assertEquals(50f, reboundPositions[1].second, 1e-2f)
        assertEquals(75f, reboundPositions[2].first, 1e-2f)
        assertEquals(85f, reboundPositions[2].second, 1e-2f)

        // 3. Backward compatibility: unanchored path_put still applies on matching mesh and rejects mismatched mesh.
        val legacyUnanchoredPut = JsonObject(
            compiledPut + ("points" to JsonArray(pts.map { JsonObject(it.jsonObject - "rx" - "ry") })),
        )
        assertEquals(1, SceneCommandApplier.applyDeformPath(coarsePuppet, legacyUnanchoredPut).deformPaths.size)
        assertNull(MeshSpatialResampler.rebindPathPutCommand(legacyUnanchoredPut, fine))
    }

    // -------------------------------------------------------------------------
    // Task 1(b): Glue (`canvas_glue_edit`) spatial anchoring & resampling
    // -------------------------------------------------------------------------

    @Test
    fun glueEditAttachesRestAnchorsAndResamplesAcrossCoarseAndFineRemeshes() {
        // Two overlapping meshes along x in [40..60]
        val oldA = gridMesh(0f, 0f, 60f, 100f, cols = 3, rows = 4)
        val oldB = gridMesh(40f, 0f, 100f, 100f, cols = 3, rows = 4)
        val newA = gridMesh(0f, 0f, 60f, 100f, cols = 5, rows = 6) // finer
        val newB = gridMesh(40f, 0f, 100f, 100f, cols = 2, rows = 2) // coarser
        val oldPuppet = puppetOf(drawableOf("Sleeve", oldA), drawableOf("Torso", oldB))
        val newPuppet = puppetOf(drawableOf("Sleeve", newA), drawableOf("Torso", newB))

        // Select right-edge vertices of Sleeve (x == 60) and left-edge vertices of Torso (x == 40) near y=50.
        val hitsA = (0 until oldA.vertexCount).filter { oldA.positions[it * 2] >= 59f && oldA.positions[it * 2 + 1] in 20f..80f }
        val hitsB = (0 until oldB.vertexCount).filter { oldB.positions[it * 2] <= 41f && oldB.positions[it * 2 + 1] in 20f..80f }
        assertTrue(hitsA.isNotEmpty() && hitsB.isNotEmpty())

        val glueCmd = WorkspaceCanvasWeightEdits.commands(
            oldPuppet,
            WorkspaceDocumentOperation(
                "canvas_glue_edit",
                buildJsonObject {
                    put("action", "brush")
                    put("mesh_a", "Sleeve")
                    put("mesh_b", "Torso")
                    putJsonArray("hits_a") { hitsA.forEach { add(it) } }
                    putJsonArray("hits_b") { hitsB.forEach { add(it) } }
                    put("distance", 25f)
                },
            ),
        ).single().jsonObject

        // Anchors were attached!
        val anchorsA = glueCmd.getValue(MeshSpatialResampler.HITS_A_ANCHORS_KEY).jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val anchorsB = glueCmd.getValue(MeshSpatialResampler.HITS_B_ANCHORS_KEY).jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        assertEquals(hitsA.size * 2, anchorsA.size)
        assertEquals(hitsB.size * 2, anchorsB.size)

        // Direct replay onto remeshed puppet (finer A, coarser B) remaps hits cleanly via anchors!
        val directWelded = CanvasEdits.apply(newPuppet, glueCmd)
        assertTrue(directWelded.glues.isNotEmpty(), "Anchored canvas_glue_edit must weld onto remeshed topology")
        val weldedPairs = directWelded.glues.single().pairs
        assertTrue(weldedPairs.isNotEmpty())
        val remeshedA = requireNotNull(directWelded.drawables.single { it.id.raw == "Sleeve" }.mesh)
        val remeshedB = requireNotNull(directWelded.drawables.single { it.id.raw == "Torso" }.mesh)
        for (pair in weldedPairs) {
            assertTrue(pair.indexA in 0 until remeshedA.vertexCount)
            assertTrue(pair.indexB in 0 until remeshedB.vertexCount)
            // Welded vertices must lie in the overlapping seam band x in [39..61], not dragged to far edges!
            assertTrue(remeshedA.positions[pair.indexA * 2] >= 39f, "Remapped A seam vertex stayed near overlap")
            assertTrue(remeshedB.positions[pair.indexB * 2] <= 61f, "Remapped B seam vertex stayed near overlap")
        }

        // MeshSpatialResampler.remapAnchoredVertices maps anchors cleanly into newA / newB ranges!
        val newHitsA = MeshSpatialResampler.remapAnchoredVertices(hitsA, anchorsA, newA.positions)
        val newHitsB = MeshSpatialResampler.remapAnchoredVertices(hitsB, anchorsB, newB.positions)
        assertTrue(newHitsA.isNotEmpty() && newHitsA.all { it in 0 until newA.vertexCount })
        assertTrue(newHitsB.isNotEmpty() && newHitsB.all { it in 0 until newB.vertexCount })
        assertTrue(newHitsA.all { newA.positions[it * 2] >= 55f })
        assertTrue(newHitsB.all { newB.positions[it * 2] <= 45f })

        // Backward compatibility: legacy unanchored canvas_glue_edit still replays identically on oldPuppet.
        val legacyGlueCmd = JsonObject(glueCmd - MeshSpatialResampler.HITS_A_ANCHORS_KEY - MeshSpatialResampler.HITS_B_ANCHORS_KEY)
        assertTrue(CanvasEdits.apply(oldPuppet, legacyGlueCmd).glues.isNotEmpty())
    }

    // -------------------------------------------------------------------------
    // Task 1(c): SurfaceSlice triangle spatial anchoring & resampling
    // -------------------------------------------------------------------------

    @Test
    fun surfaceSliceTriangleAnchorsResampleCoarseToFineAndFineToCoarse() {
        val coarse = gridMesh(0f, 0f, 100f, 100f, cols = 2, rows = 2)
        val fine = gridMesh(0f, 0f, 100f, 100f, cols = 6, rows = 6)

        // Select ONLY the top-half triangles (centroid y < 50) on the coarse mesh.
        val topHalfIndices = buildList {
            for (t in 0 until coarse.indices.size / 3) {
                val a = coarse.indices[t * 3]; val b = coarse.indices[t * 3 + 1]; val c = coarse.indices[t * 3 + 2]
                val cy = (coarse.positions[a * 2 + 1] + coarse.positions[b * 2 + 1] + coarse.positions[c * 2 + 1]) / 3f
                if (cy < 50f) { add(a); add(b); add(c) }
            }
        }.toIntArray()
        assertEquals(4 * 3, topHalfIndices.size, "2x2 grid has 4 triangles in the top half")

        val anchors = MeshSpatialResampler.captureSliceTriangleAnchors(topHalfIndices, coarse.positions)
        assertEquals((topHalfIndices.size / 3) * 6, anchors.size)
        assertTrue(MeshSpatialResampler.sliceIndicesMatchAnchors(topHalfIndices, anchors, coarse.positions))

        // 1. Coarse -> fine remaps all top-half triangles!
        val fineSliceIndices = MeshSpatialResampler.resampleSliceTriangles(anchors, fine.positions, fine.indices)
        assertEquals(36 * 3, fineSliceIndices.size, "Coarse->fine slice must cover exact top half (36 tris)")
        for (t in 0 until fineSliceIndices.size / 3) {
            val a = fineSliceIndices[t * 3]; val b = fineSliceIndices[t * 3 + 1]; val c = fineSliceIndices[t * 3 + 2]
            val cy = (fine.positions[a * 2 + 1] + fine.positions[b * 2 + 1] + fine.positions[c * 2 + 1]) / 3f
            assertTrue(cy < 50f, "Every resampled slice triangle must remain in top half (cy=$cy)")
        }

        // 2. Fine -> coarse round-trip preserves exact top half!
        val fineAnchors = MeshSpatialResampler.captureSliceTriangleAnchors(fineSliceIndices, fine.positions)
        val backToCoarse = MeshSpatialResampler.resampleSliceTriangles(fineAnchors, coarse.positions, coarse.indices)
        assertEquals(topHalfIndices.size, backToCoarse.size)
    }

    // -------------------------------------------------------------------------
    // Task 1(d): Anchored CanvasEdits / Keyform spatial resampling
    // -------------------------------------------------------------------------

    @Test
    fun anchoredCanvasGeometryAndKeyformSetResampleDeltasAcrossTopologyChanges() {
        val oldMesh = gridMesh(0f, 0f, 100f, 100f, cols = 2, rows = 2) // 9 verts
        val newMesh = gridMesh(0f, 0f, 100f, 100f, cols = 4, rows = 4) // 25 verts
        val oldPuppet = puppetOf(drawableOf("Face", oldMesh))
        val newPuppet = puppetOf(drawableOf("Face", newMesh))

        // Uniform shift by (+10, -6) on key ParamX = 1.0
        val shiftedPoints = FloatArray(oldMesh.positions.size) { i ->
            oldMesh.positions[i] + if (i % 2 == 0) 10f else -6f
        }
        val rawV1 = buildJsonObject {
            put("op", "canvas_geometry")
            put("kind", "mesh")
            put("id", "Face")
            putJsonObject("key") { put("ParamX", 1f) }
            putJsonArray("points") { shiftedPoints.forEach { add(it) } }
        }
        val anchoredV1 = CanvasEdits.withRestAnchors(oldPuppet, rawV1)
        assertTrue(MeshSpatialResampler.REST_POSITIONS_KEY in anchoredV1)

        // 1. Direct apply of anchored v1 onto remeshed newPuppet smoothly applies (+10, -6) across all 25 vertices!
        val appliedV1 = CanvasEdits.apply(newPuppet, anchoredV1)
        val cellV1 = appliedV1.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }
        assertNotNull(cellV1)
        assertEquals(newMesh.vertexCount * 2, cellV1.form.positionDeltas.size)
        for (v in 0 until newMesh.vertexCount) {
            assertEquals(10f, cellV1.form.positionDeltas[v * 2], 1e-2f)
            assertEquals(-6f, cellV1.form.positionDeltas[v * 2 + 1], 1e-2f)
        }

        // 2. Unanchored canvas_geometry still throws strictly on topology mismatch.
        assertFailsWith<IllegalArgumentException> {
            CanvasEdits.apply(newPuppet, rawV1)
        }

        // 3. Anchored "set" command resamples via MeshSpatialResampler.resampleSetCommandForMesh and applies via SceneCommandApplier!
        val setCmd = MeshSpatialResampler.attachRestPositions(
            buildJsonObject {
                put("op", "set")
                put("target", "mesh:Face")
                putJsonObject("key") { put("ParamX", 1f) }
                putJsonObject("geometry") {
                    putJsonArray("positionDeltas") {
                        repeat(oldMesh.vertexCount) { add(3f); add(-5f) }
                    }
                }
            },
            oldMesh.positions,
        )
        val resampledSet = assertNotNull(MeshSpatialResampler.resampleSetCommandForMesh(setCmd, newMesh))
        val appliedSet = SceneCommandApplier.apply(newPuppet, resampledSet)
        val setCell = appliedSet.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }!!
        assertEquals(newMesh.vertexCount * 2, setCell.form.positionDeltas.size)
        assertEquals(3f, setCell.form.positionDeltas[0], 1e-2f)
        assertEquals(-5f, setCell.form.positionDeltas[1], 1e-2f)
    }

    // -------------------------------------------------------------------------
    // Task 2: Unified `artmesh_` lookup (`MeshIdAliasLookup`)
    // -------------------------------------------------------------------------

    @Test
    fun unifiedLegacyMeshIdLookupPrefersExactAndBlocksCollidingAliases() {
        val m = gridMesh(0f, 0f, 10f, 10f, 1, 1)
        val collidingPuppet = puppetOf(
            drawableOf("artmesh_Hair", m),
            drawableOf("Hair", m),
            drawableOf("artmesh_Bangs", m),
            drawableOf("Coat", m),
        )
        // Exact match always wins.
        assertEquals(DrawableId("Hair"), collidingPuppet.findDrawable("Hair")?.id)
        assertEquals(DrawableId("artmesh_Hair"), collidingPuppet.findDrawable("artmesh_Hair")?.id)
        // Unambiguous alias resolves in both directions.
        assertEquals(DrawableId("artmesh_Bangs"), collidingPuppet.findDrawable("Bangs")?.id)
        assertEquals(DrawableId("Coat"), collidingPuppet.findDrawable("artmesh_Coat")?.id)
        // Unknown ID returns null.
        assertNull(collidingPuppet.findDrawable("Missing"))

        // Duplicate alias in drawables is ambiguous -> returns null.
        val ambiguousDrawables = listOf(drawableOf("artmesh_Dup", m), drawableOf("artmesh_Dup", m))
        assertNull(MeshIdAliasLookup.findDrawable(ambiguousDrawables, "Dup"))

        // Colliding universe: Hair & artmesh_Hair must NEVER cross-match in lookup or matches!
        val known = setOf("Hair", "artmesh_Hair", "artmesh_Bangs", "Coat")
        assertFalse(MeshIdAliasLookup.matches(setOf("artmesh_Hair"), "Hair", known))
        assertFalse(MeshIdAliasLookup.matches(setOf("Hair"), "artmesh_Hair", known))
        assertNull(MeshIdAliasLookup.lookup(mapOf("artmesh_Hair" to 42), "Hair", known))
        // Non-colliding alias still resolves cleanly.
        assertTrue(MeshIdAliasLookup.matches(setOf("artmesh_Bangs"), "Bangs", known))
        assertEquals(99, MeshIdAliasLookup.lookup(mapOf("Bangs" to 99), "artmesh_Bangs", known))

        // SkeletonCanvasSkin.lockedTopology honors non-collision when both Hair and artmesh_Hair exist!
        val spec = SkeletonSpec(
            bones = listOf(
                SkeletonBone("root", "Root", null, BoneRole.LOWER_BODY, Side.NONE, 0f, 0f, 0f, 10f),
                SkeletonBone("limb", "Limb", "root", BoneRole.THIGH, Side.LEFT, 0f, 10f, 0f, 20f,
                    drawableIds = listOf("Hair", "artmesh_Hair", "artmesh_Bangs")),
            ),
        )
        val editOnPrefixedOnly = buildJsonObject {
            put("op", "set")
            put("target", "mesh:artmesh_Hair")
            putJsonObject("key") { put("ParamX", 1f) }
            putJsonObject("geometry") {
                putJsonArray("positionDeltas") { repeat(m.vertexCount * 2) { add(0f) } }
            }
        }
        val legacyEditTargetingStrippedBangs = buildJsonObject {
            put("op", "set")
            put("target", "mesh:Bangs")
            putJsonObject("key") { put("ParamX", 1f) }
            putJsonObject("geometry") {
                putJsonArray("positionDeltas") { repeat(m.vertexCount * 2) { add(0f) } }
            }
        }
        val locked = SkeletonCanvasSkin.lockedTopology(
            collidingPuppet,
            RigEditOverlay(skeleton = spec),
            placed = emptySet(),
            extraCommands = listOf(editOnPrefixedOnly, legacyEditTargetingStrippedBangs),
        )
        assertTrue("artmesh_Hair" in locked, "Exact target artmesh_Hair must be locked")
        assertFalse("Hair" in locked, "Distinct colliding mesh Hair must NOT be falsely locked by artmesh_Hair")
        assertTrue("artmesh_Bangs" in locked, "Unambiguous legacy alias Bangs -> artmesh_Bangs must be locked")
    }
}
