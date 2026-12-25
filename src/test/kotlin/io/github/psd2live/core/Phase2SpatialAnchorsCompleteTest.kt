package io.github.psd2live.core

import io.github.psd2live.application.WorkspaceCanvasWeightEdits
import io.github.psd2live.application.WorkspaceDeformPrimitiveEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePathEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.legacy.StubTolerance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.*
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.rig.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.hypot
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
        val (_, compiled) = RigAuthoringJournal.compile(coarsePuppet, JsonArray(listOf(rawPut)))
        val compiledPut = compiled.single()
        val pts = compiledPut.getValue("points").jsonArray
        assertEquals(3, pts.size)
        assertEquals(0.25f, pts[0].jsonObject.getValue("rx").jsonPrimitive.float, 1e-3f)
        assertEquals(0.20f, pts[0].jsonObject.getValue("ry").jsonPrimitive.float, 1e-3f)
        assertEquals(0.75f, pts[2].jsonObject.getValue("rx").jsonPrimitive.float, 1e-3f)
        assertEquals(0.85f, pts[2].jsonObject.getValue("ry").jsonPrimitive.float, 1e-3f)

        // 2. Direct replay onto a remeshed (fine) puppet via RigEditOverlay rebinds automatically with zero notes!
        val overlay = RigEditOverlay(
            meshSeeds = mapOf("layer:Hair" to buildJsonObject { put("id", "seed") }),
            authoringJournal = listOf(compiledPut),
        )
        val replayed = overlay.applyToReporting(finePuppet)
        assertTrue(replayed.notes.isEmpty(), "Anchored path_put must replay cleanly without notes: ${replayed.notes}")
        val reboundPath = replayed.model.deformPaths.single { it.id == "path_hair" }
        val reboundPositions = DeformPathTools.positions(reboundPath, fine.positions)
        assertEquals(25f, reboundPositions[0].first, 1e-2f)
        assertEquals(20f, reboundPositions[0].second, 1e-2f)
        assertEquals(50f, reboundPositions[1].first, 1e-2f)
        assertEquals(50f, reboundPositions[1].second, 1e-2f)
        assertEquals(75f, reboundPositions[2].first, 1e-2f)
        assertEquals(85f, reboundPositions[2].second, 1e-2f)

        // 3. MeshSpatialResampler.resampleOverlay(resampleJournal = true) resamples path_put coarse->fine and fine->coarse.
        val c2f = MeshSpatialResampler.transitionsBetween(coarsePuppet, finePuppet)
        val resampledOverlay = MeshSpatialResampler.resampleOverlay(overlay, c2f, resampleJournal = true)
        val resampledCmd = resampledOverlay.authoringJournal.single()
        assertTrue(MeshSpatialResampler.isPathPutValidForMesh(resampledCmd, fine))
        val appliedFine = DeformPathJournal.apply(finePuppet, resampledCmd)
        val finePos = DeformPathTools.positions(appliedFine.deformPaths.single(), fine.positions)
        assertEquals(75f, finePos[2].first, 1e-2f)
        assertEquals(85f, finePos[2].second, 1e-2f)

        // 4. Backward compatibility: legacy unanchored path_put (no rx/ry) still replays on matching mesh,
        //    resamples via MeshSpatialResampler when transition has old mesh, and fails cleanly on mismatched mesh.
        val legacyUnanchoredPut = JsonObject(
            compiledPut + ("points" to JsonArray(pts.map { JsonObject(it.jsonObject - "rx" - "ry") })),
        )
        assertEquals(1, DeformPathJournal.apply(coarsePuppet, legacyUnanchoredPut).deformPaths.size)
        val legacyResampled = MeshSpatialResampler.resampleOverlay(
            RigEditOverlay(authoringJournal = listOf(legacyUnanchoredPut)),
            c2f,
            resampleJournal = true,
        ).authoringJournal.single()
        assertTrue(MeshSpatialResampler.isPathPutValidForMesh(legacyResampled, fine))
        assertFailsWith<IllegalArgumentException> {
            RigEditOverlay(
                meshSeeds = mapOf("layer:Hair" to buildJsonObject { put("id", "seed") }),
                authoringJournal = listOf(legacyUnanchoredPut),
            ).applyTo(finePuppet)
        }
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
        assertEquals(hitsA.size * 2, glueCmd.getValue(MeshSpatialResampler.HITS_A_ANCHORS_KEY).jsonArray.size)
        assertEquals(hitsB.size * 2, glueCmd.getValue(MeshSpatialResampler.HITS_B_ANCHORS_KEY).jsonArray.size)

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

        // MeshSpatialResampler.resampleOverlay(resampleJournal = true) also resamples canvas_glue_edit!
        val transitions = MeshSpatialResampler.transitionsBetween(oldPuppet, newPuppet)
        val resampledOverlay = MeshSpatialResampler.resampleOverlay(
            RigEditOverlay(authoringJournal = listOf(glueCmd)),
            transitions,
            resampleJournal = true,
        )
        val resampledGlue = resampledOverlay.authoringJournal.single()
        val newHitsA = resampledGlue.getValue("hits_a").jsonArray.map { it.jsonPrimitive.int }
        val newHitsB = resampledGlue.getValue("hits_b").jsonArray.map { it.jsonPrimitive.int }
        assertTrue(newHitsA.isNotEmpty() && newHitsA.all { it in 0 until newA.vertexCount })
        assertTrue(newHitsB.isNotEmpty() && newHitsB.all { it in 0 until newB.vertexCount })
        assertTrue(newHitsA.all { newA.positions[it * 2] >= 55f })
        assertTrue(newHitsB.all { newB.positions[it * 2] <= 45f })

        // Backward compatibility: legacy unanchored canvas_glue_edit still replays identically on oldPuppet.
        val legacyGlueCmd = JsonObject(glueCmd - MeshSpatialResampler.HITS_A_ANCHORS_KEY - MeshSpatialResampler.HITS_B_ANCHORS_KEY)
        assertTrue(CanvasEdits.apply(oldPuppet, legacyGlueCmd).glues.isNotEmpty())
    }

    // -------------------------------------------------------------------------
    // Task 1(c): SurfaceSlice (`SLICE_PUT`) spatial anchoring & resampling
    // -------------------------------------------------------------------------

    @Test
    fun surfaceSlicePutAttachesTriangleAnchorsResamplesCoarseFineAndSurvivesMaterializedMeshRebuild() = runBlocking {
        val coarse = gridMesh(0f, 0f, 100f, 100f, cols = 2, rows = 2)
        val fine = gridMesh(0f, 0f, 100f, 100f, cols = 6, rows = 6)
        val coarsePuppet = puppetOf(drawableOf("Skirt", coarse))
        val finePuppet = puppetOf(drawableOf("Skirt", fine))

        // Select ONLY the top-half triangles (centroid y < 50) on the coarse mesh.
        val topHalfIndices = buildList {
            for (t in 0 until coarse.indices.size / 3) {
                val a = coarse.indices[t * 3]; val b = coarse.indices[t * 3 + 1]; val c = coarse.indices[t * 3 + 2]
                val cy = (coarse.positions[a * 2 + 1] + coarse.positions[b * 2 + 1] + coarse.positions[c * 2 + 1]) / 3f
                if (cy < 50f) { add(a); add(b); add(c) }
            }
        }
        assertEquals(4 * 3, topHalfIndices.size, "2x2 grid has 4 triangles in the top half")

        val customUvs = FloatArray(coarse.positions.size) { i -> coarse.uvs[i] * 0.5f + 0.25f }
        val sliceCmd = WorkspaceDeformPrimitiveEdits.commands(
            coarsePuppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT,
                buildJsonObject {
                    put("id", "Slice_Skirt_Top")
                    put("name", "Skirt Top")
                    put("mesh_id", "Skirt")
                    putJsonArray("indices") { topHalfIndices.forEach { add(it) } }
                    putJsonArray("uvs") { customUvs.forEach { add(it) } }
                    put("draw_order", 620f)
                },
            ),
        ).single().jsonObject

        // Verify triangle_anchors and rest_positions were emitted.
        assertEquals((topHalfIndices.size / 3) * 6, sliceCmd.getValue(MeshSpatialResampler.TRIANGLE_ANCHORS_KEY).jsonArray.size)
        assertEquals(coarse.positions.size, sliceCmd.getValue(MeshSpatialResampler.REST_POSITIONS_KEY).jsonArray.size)

        // 1. Direct replay onto finePuppet (coarse -> fine) remaps all top-half triangles and resamples uvs!
        val appliedFine = DeformInfluenceJournal.apply(finePuppet, sliceCmd)
        val fineSlice = appliedFine.surfaceSlices.single { it.id.raw == "Slice_Skirt_Top" }
        assertEquals(fine.positions.size, fineSlice.uvs?.size)
        // 6x6 grid has 72 triangles -> top half (rows 0..2) has 36 triangles!
        assertEquals(36 * 3, fineSlice.indices.size, "Coarse->fine slice must cover exact top half (36 tris)")
        for (t in 0 until fineSlice.indices.size / 3) {
            val a = fineSlice.indices[t * 3]; val b = fineSlice.indices[t * 3 + 1]; val c = fineSlice.indices[t * 3 + 2]
            val cy = (fine.positions[a * 2 + 1] + fine.positions[b * 2 + 1] + fine.positions[c * 2 + 1]) / 3f
            assertTrue(cy < 50f, "Every resampled slice triangle must remain in top half (cy=$cy)")
        }

        // 2. MeshSpatialResampler.resampleOverlay(resampleJournal = true) fine -> coarse also preserves exact top half!
        val fineToCoarse = MeshSpatialResampler.transitionsBetween(finePuppet, coarsePuppet)
        val fineSliceCmd = DeformInfluenceJournal.encodeSurfaceSlicePut(
            id = "Slice_Skirt_Top",
            meshId = "Skirt",
            name = "Skirt Top",
            indices = fineSlice.indices,
            meshPositions = fine.positions,
            uvs = fineSlice.uvs,
            drawOrder = 620f,
        )
        val resampledBack = MeshSpatialResampler.resampleOverlay(
            RigEditOverlay(authoringJournal = listOf(fineSliceCmd)),
            fineToCoarse,
            resampleJournal = true,
        ).authoringJournal.single()
        val appliedBack = DeformInfluenceJournal.apply(coarsePuppet, resampledBack)
        assertEquals(topHalfIndices.size, appliedBack.surfaceSlices.single().indices.size)

        // 3. Backward compatibility: legacy unanchored SLICE_PUT still replays on matching mesh and rejects OOB on smaller mesh.
        val legacySliceCmd = JsonObject(sliceCmd - MeshSpatialResampler.TRIANGLE_ANCHORS_KEY - MeshSpatialResampler.REST_POSITIONS_KEY - "uvs")
        assertEquals(topHalfIndices.size, DeformInfluenceJournal.apply(coarsePuppet, legacySliceCmd).surfaceSlices.single().indices.size)
        val tinyMesh = gridMesh(0f, 0f, 100f, 100f, cols = 1, rows = 1) // only 4 vertices
        assertFailsWith<IllegalArgumentException> {
            DeformInfluenceJournal.apply(puppetOf(drawableOf("Skirt", tinyMesh)), legacySliceCmd)
        }

        // 4. End-to-end MaterializedMeshRebuild: a subset SurfaceSlice survives remesh instead of dropping BarycentricOf triangles!
        val project = SyntheticProject(temp.resolve("slice-remesh"), 1, 96, 1)
        val baseDoc = project.tree.head().snapshot
        val baseConfig = PipelineConfig(
            atlasSize = 256,
            meshMaxEdgeDistance = 20f,
            meshInteriorDensity = 20f,
            rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()),
        )
        val builder = WorkspacePreviewBuilder(modifierCachesEnabled = false)
        val initialDoc = baseDoc.copy(settings = WorkspaceSettingsCodec.encode(baseConfig), rigEdits = baseConfig.rigEdits)
        val initialPreview = builder.build(initialDoc)
        val hostDrawable = initialPreview.rig.puppet.drawables.single()
        val hostMesh = requireNotNull(hostDrawable.mesh)
        val midY = (0 until hostMesh.vertexCount).map { hostMesh.positions[it * 2 + 1] }.let { (it.min() + it.max()) / 2f }
        val upperIndices = buildList {
            for (t in 0 until hostMesh.indices.size / 3) {
                val a = hostMesh.indices[t * 3]; val b = hostMesh.indices[t * 3 + 1]; val c = hostMesh.indices[t * 3 + 2]
                val cy = (hostMesh.positions[a * 2 + 1] + hostMesh.positions[b * 2 + 1] + hostMesh.positions[c * 2 + 1]) / 3f
                if (cy <= midY) { add(a); add(b); add(c) }
            }
        }
        assertTrue(upperIndices.isNotEmpty() && upperIndices.size < hostMesh.indices.size)
        val slicePut = WorkspaceDeformPrimitiveEdits.commands(
            initialPreview.rig.puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT,
                buildJsonObject {
                    put("id", "Slice_Upper")
                    put("mesh_id", hostDrawable.id.raw)
                    putJsonArray("indices") { upperIndices.forEach { add(it) } }
                },
            ),
        ).single().jsonObject
        val docWithSlice = initialDoc.copy(rigEdits = initialDoc.rigEdits.copy(authoringJournal = listOf(slicePut)))
        val previewWithSlice = builder.build(docWithSlice)
        assertEquals(1, previewWithSlice.rig.puppet.surfaceSlices.size)

        // Remesh to a coarser density so vertex topology completely changes.
        val coarserConfig = baseConfig.copy(meshMaxEdgeDistance = 48f, meshInteriorDensity = 48f)
        val coarserDoc = docWithSlice.copy(settings = WorkspaceSettingsCodec.encode(coarserConfig))
        val normalized = builder.normalizeMeshEdits(coarserDoc, previewWithSlice)
        val rebuilt = builder.build(normalized)
        val rebuiltSlice = rebuilt.rig.puppet.surfaceSlices.singleOrNull { it.id.raw == "Slice_Upper" }
        assertNotNull(rebuiltSlice)
        assertTrue(rebuiltSlice.indices.isNotEmpty(), "Subset SurfaceSlice must not lose its triangles on MaterializedMeshRebuild")
        val rebuiltMesh = requireNotNull(rebuilt.rig.puppet.drawables.single { it.id == hostDrawable.id }.mesh)
        assertTrue(rebuiltSlice.indices.all { it in 0 until rebuiltMesh.vertexCount })
    }

    // -------------------------------------------------------------------------
    // Task 1(d): Unbaselined CanvasGeometryJournal / Keyform edits
    // -------------------------------------------------------------------------

    @Test
    fun unbaselinedCanvasGeometryAndKeyformSetResampleDeltasWhileBaselinedStillEnforcesStrictCheck() {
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

        // Encode to v2 (CanvasGeometryJournal.encode preserves rest_positions!).
        val anchoredV2 = CanvasGeometryJournal.encode(oldPuppet, anchoredV1)
        assertTrue(CanvasGeometryJournal.isEncoded(anchoredV2))
        assertTrue(MeshSpatialResampler.REST_POSITIONS_KEY in anchoredV2)

        // 1. Direct replay of anchored v2 onto remeshed newPuppet smoothly applies (+10, -6) across all 25 vertices!
        val appliedV2 = CanvasEdits.apply(newPuppet, anchoredV2)
        val cellV2 = appliedV2.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }
        assertNotNull(cellV2)
        assertEquals(newMesh.vertexCount * 2, cellV2.form.positionDeltas.size)
        for (v in 0 until newMesh.vertexCount) {
            assertEquals(10f, cellV2.form.positionDeltas[v * 2], 1e-2f)
            assertEquals(-6f, cellV2.form.positionDeltas[v * 2 + 1], 1e-2f)
        }

        // 2. Direct replay of anchored v1 onto remeshed newPuppet also preserves (+10, -6)!
        val appliedV1 = CanvasEdits.apply(newPuppet, anchoredV1)
        val cellV1 = appliedV1.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }
        assertNotNull(cellV1)
        for (v in 0 until newMesh.vertexCount) {
            assertEquals(10f, cellV1.form.positionDeltas[v * 2], 1e-2f)
            assertEquals(-6f, cellV1.form.positionDeltas[v * 2 + 1], 1e-2f)
        }

        // 3. Sparse v2 (only top-left vertex moved by (+8, +4)) with full rest_positions does not bleed to bottom-right!
        val sparsePoints = oldMesh.positions.copyOf()
        sparsePoints[0] += 8f; sparsePoints[1] += 4f
        val sparseV2 = CanvasGeometryJournal.encode(
            oldPuppet,
            CanvasEdits.withRestAnchors(
                oldPuppet,
                buildJsonObject {
                    put("op", "canvas_geometry")
                    put("kind", "mesh")
                    put("id", "Face")
                    putJsonObject("key") { put("ParamX", 1f) }
                    putJsonArray("points") { sparsePoints.forEach { add(it) } }
                },
            ),
        )
        assertTrue("i" in sparseV2, "Single moved vertex must encode sparsely")
        val appliedSparse = CanvasEdits.apply(newPuppet, sparseV2)
        val sparseCell = appliedSparse.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }!!
        assertEquals(8f, sparseCell.form.positionDeltas[0], 1e-2f) // top-left corner (0, 0)
        assertEquals(4f, sparseCell.form.positionDeltas[1], 1e-2f)
        val br = newMesh.vertexCount - 1 // bottom-right corner (100, 100)
        assertEquals(0f, sparseCell.form.positionDeltas[br * 2], 1e-2f)
        assertEquals(0f, sparseCell.form.positionDeltas[br * 2 + 1], 1e-2f)

        // 4. Baselined canvas_geometry MUST still fail strictly on topology mismatch even if rest_positions is present!
        val baselined = JsonObject(
            anchoredV2 + mapOf(
                "mesh_baseline" to JsonPrimitive(RasterMeshJournal.fingerprint(oldMesh)),
                "mesh_parent" to JsonNull,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            CanvasEdits.apply(newPuppet, baselined)
        }

        // 5. Legacy unanchored canvas_geometry (no rest_positions) still throws on topology mismatch.
        val unanchoredV2 = JsonObject(anchoredV2 - MeshSpatialResampler.REST_POSITIONS_KEY)
        assertFailsWith<IllegalArgumentException> {
            CanvasEdits.apply(newPuppet, unanchoredV2)
        }

        // 6. Anchored "set" journal entry and RigKeyformSetEdit resample via RigEditOverlay & MeshSpatialResampler!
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
        val setOutcome = RigEditOverlay(
            meshSeeds = mapOf("layer:Face" to buildJsonObject { put("id", "seed") }),
            authoringJournal = listOf(setCmd),
        ).applyToReporting(newPuppet)
        assertTrue(setOutcome.notes.isEmpty())
        val setCell = setOutcome.model.drawables.single().geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamX" to 1f)) }!!
        assertEquals(newMesh.vertexCount * 2, setCell.form.positionDeltas.size)
        assertEquals(3f, setCell.form.positionDeltas[0], 1e-2f)
        assertEquals(-5f, setCell.form.positionDeltas[1], 1e-2f)

        val transitions = MeshSpatialResampler.transitionsBetween(oldPuppet, newPuppet)
        val legacyKeyformOverlay = RigEditOverlay(
            keyformSetEdits = listOf(
                RigKeyformSetEdit(
                    target = RigTargetRef(RigTargetKind.ART_MESH, "Face"),
                    coordinate = mapOf("ParamX" to 1f),
                    geometry = RigKeyformGeometryEdit(positionDeltas = List(oldMesh.vertexCount * 2) { if (it % 2 == 0) 4f else 2f }),
                ),
            ),
            authoringJournal = listOf(unanchoredV2),
        )
        val resampledAll = MeshSpatialResampler.resampleOverlay(legacyKeyformOverlay, transitions, resampleJournal = true)
        assertEquals(newMesh.vertexCount * 2, resampledAll.keyformSetEdits.single().geometry!!.positionDeltas!!.size)
        assertEquals(newMesh.vertexCount * 2, CanvasGeometryJournal.size(resampledAll.authoringJournal.single()))
        // Replaying the resampled overlay on newPuppet succeeds with zero notes!
        val fullOutcome = resampledAll.applyToReporting(newPuppet)
        assertTrue(fullOutcome.notes.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Task 2: Unified `artmesh_` lookup (`LegacyMeshIdLookup`)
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
        // Unambiguous legacy alias resolves in both directions.
        assertEquals(DrawableId("artmesh_Bangs"), collidingPuppet.findDrawable("Bangs")?.id)
        assertEquals(DrawableId("Coat"), collidingPuppet.findDrawable("artmesh_Coat")?.id)
        // Unknown ID returns null.
        assertNull(collidingPuppet.findDrawable("Missing"))

        // Duplicate alias in drawables is ambiguous -> returns null.
        val ambiguousDrawables = listOf(drawableOf("artmesh_Dup", m), drawableOf("artmesh_Dup", m))
        assertNull(LegacyMeshIdLookup.findDrawable(ambiguousDrawables, "Dup"))

        // Colliding universe: Hair & artmesh_Hair must NEVER cross-match in lookup or matches!
        val known = setOf("Hair", "artmesh_Hair", "artmesh_Bangs", "Coat")
        assertFalse(LegacyMeshIdLookup.matches(setOf("artmesh_Hair"), "Hair", known))
        assertFalse(LegacyMeshIdLookup.matches(setOf("Hair"), "artmesh_Hair", known))
        assertNull(LegacyMeshIdLookup.lookup(mapOf("artmesh_Hair" to 42), "Hair", known))
        // Non-colliding alias still resolves cleanly.
        assertTrue(LegacyMeshIdLookup.matches(setOf("artmesh_Bangs"), "Bangs", known))
        assertEquals(99, LegacyMeshIdLookup.lookup(mapOf("Bangs" to 99), "artmesh_Bangs", known))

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
            RigEditOverlay(skeleton = spec, authoringJournal = listOf(editOnPrefixedOnly, legacyEditTargetingStrippedBangs)),
            placed = emptySet(),
        )
        assertTrue("artmesh_Hair" in locked, "Exact target artmesh_Hair must be locked")
        assertFalse("Hair" in locked, "Distinct colliding mesh Hair must NOT be falsely locked by artmesh_Hair")
        assertTrue("artmesh_Bangs" in locked, "Unambiguous legacy alias Bangs -> artmesh_Bangs must be locked")
    }

    // -------------------------------------------------------------------------
    // Task 3: StubTolerance isolation off the modern solidified hot path
    // -------------------------------------------------------------------------

    @Test
    fun stubToleranceBypassesModernSolidifiedDocumentsAndAlwaysEmitsDiagnosticNoteOnLegacyFallback() {
        val m = gridMesh(0f, 0f, 64f, 64f, 1, 1)
        val oldDrawable = drawableOf("ArtMeshOld", m)
        val partDrawable = drawableOf("ArtMeshPart", m)
        val basePuppet = puppetOf(oldDrawable, partDrawable).let { full ->
            full.copy(drawables = listOf(oldDrawable), rootChildren = listOf(OrgChild.Drawable(oldDrawable.id))).withDerivedRenderRoot()
        }
        val partCanvasMesh = DrawableMesh(m.positions, m.positions, m.indices)
        val skins = PrimitiveSkins(drawables = mapOf(partDrawable.id to partDrawable.copy(mesh = partCanvasMesh)), glues = emptyList())

        val failingSet = buildJsonObject {
            put("op", "set")
            put("target", "mesh:ArtMeshOld")
            putJsonObject("key") { put("ParamX", 1f) }
            putJsonObject("geometry") { put("positionDeltas", JsonArray(List(40) { JsonPrimitive(1.0) })) }
        }
        val v2Split = buildJsonObject {
            put("op", ArtPrimitiveV2.OP)
            put("v", ArtPrimitiveV2.VERSION_V2)
            put("origin", ArtPrimitiveV2.ORIGIN_SPLIT)
            put("texture_source_id", PuppetSourceAtlas.SOURCE_ID_RAW)
            putJsonArray("supersedes") { add("ArtMeshOld") }
            putJsonArray("supersedes_layers") { add("layer:ArtMeshOld") }
            putJsonObject("replace") { putJsonArray("ArtMeshOld") { add("ArtMeshPart") } }
            putJsonArray("primitives") {
                addJsonObject {
                    put("id", "ArtMeshPart"); put("layer_id", "layer:ArtMeshPart"); put("source_id", PuppetSourceAtlas.SOURCE_ID_RAW)
                    put("name", "ArtMeshPart")
                    putJsonArray("source_bounds") { listOf(0f, 0f, 64f, 64f).forEach { add(it) } }
                    putJsonArray("neutral_bounds") { listOf(0f, 0f, 64f, 64f).forEach { add(it) } }
                    putJsonObject("classification") {
                        put("type", "PRESET"); put("tag", "FRONT_HAIR"); put("side", "NONE"); put("parameter", ""); put("switch", 0)
                    }
                    putJsonObject("mesh") {
                        putJsonArray("canvas_positions") { m.positions.forEach { add(it) } }
                        putJsonArray("canvas_uvs") { m.positions.forEach { add(it) } }
                        putJsonArray("triangles") { m.indices.forEach { add(it) } }
                    }
                    put("fixed_topology", false)
                    putJsonArray("frozen_axes") {}
                    putJsonObject("authored") {}
                }
            }
            putJsonObject("glues") { putJsonArray("replaced") {}; putJsonArray("appended") {} }
        }
        val seed = mapOf("layer:ArtMeshOld" to buildJsonObject { put("id", "seed") })

        // 1. Modern solidified document with NO legacy v2 stub candidates: zero-work fast path!
        val modernNoStubs = RigEditOverlay(meshSeeds = seed, authoringJournal = listOf(failingSet))
        assertFalse(StubTolerance.isEnabledFor(modernNoStubs))
        assertSame(StubTolerance.EMPTY, StubTolerance.of(modernNoStubs.authoringJournal))
        assertFailsWith<IllegalArgumentException> { modernNoStubs.applyToReporting(basePuppet, skins) }

        // 2. Modern solidified modifier-stack document (checkpointIndex < 0): isolated off hot path -> NEVER silently drops edits!
        val modernModifierSolidified = RigEditOverlay(
            modifierStack = RigModifierStack().toJson(),
            meshSeeds = seed,
            authoringJournal = listOf(failingSet, v2Split),
        )
        assertFalse(StubTolerance.isEnabledFor(modernModifierSolidified))
        assertFailsWith<IllegalArgumentException> { modernModifierSolidified.applyToReporting(basePuppet, skins) }

        // 3. Checkpointed document whose post-checkpoint suffix has no v2 splits: fast-path disabled!
        val fakeCheckpoint = buildJsonObject { put("op", RigCheckpoint.OP) }
        val checkpointedOverlay = RigEditOverlay(
            authoringJournal = listOf(failingSet, v2Split, fakeCheckpoint, failingSet),
        )
        assertFalse(StubTolerance.hasLegacyStubCandidates(checkpointedOverlay.authoringJournal, checkpointedOverlay.checkpointIndex))
        assertFalse(StubTolerance.isEnabledFor(checkpointedOverlay))

        // 4. Legacy document with superseded v2 stub: enabled, recovers cleanly, and emits a clear diagnostic note!
        val legacyOverlay = RigEditOverlay(meshSeeds = seed, authoringJournal = listOf(failingSet, v2Split))
        assertTrue(StubTolerance.isEnabledFor(legacyOverlay))
        val outcome = legacyOverlay.applyToReporting(basePuppet, skins)
        assertEquals(1, outcome.notes.size)
        val note = outcome.notes.single()
        assertFalse(note.dataLost)
        assertEquals("set", note.op)
        assertEquals(listOf("ArtMeshOld"), note.targets)
        assertTrue(note.detail.isNotBlank())
        assertTrue(note.describe().contains("ArtMeshOld") && note.describe().contains("set"))
    }
}
