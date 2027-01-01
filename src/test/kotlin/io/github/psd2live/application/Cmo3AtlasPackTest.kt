/**
 * Verifies lazy import, mesh/rect packing, budget/auto transitions, undo/redo,
 * v3 persistence, and export parity for unpacked CMO3 atlas pages.
 */
package io.github.psd2live.application

import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.ExportService
import io.github.psd2live.core.IrFrameRenderer
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.cmo3AtlasPages
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Cmo3AtlasPackTest {
    @TempDir lateinit var temp: Path

    @Test
    fun desktopArrangeReportsAnImpossibleBudgetAndRecoversOnRetry() = runBlocking {
        val path = writeUnpackedCmo3(temp.resolve("desktop.cmo3"))
        PSD2LiveViewModel().use { vm ->
            DesktopWorkspace(vm, temp.resolve("desktop-store")).use { workspace ->
                onEdt { vm.attachWorkspace(workspace) }
                workspace.importCmo3(path, Cmo3ImportMode.NEW)
                fun snapshot() = assertNotNull(vm.textureSnapshot())
                suspend fun arrange() {
                    onEdt { vm.arrangeAtlas(snapshot()) }
                    withTimeout(30_000) { vm.awaitTextureEdits() }
                }
                val layers = List(8) { "Quad$it" }
                vm.commitTextureEditNow(snapshot().state, WorkspaceTextureEdit.SetPixelDensity(layers, 4f, lock = true))
                vm.commitTextureEditNow(snapshot().state, WorkspaceTextureEdit.SetBudget(pageSize = 256, maxPages = 1))
                val before = snapshot()
                arrange()
                val failed = vm.state.value
                assertEquals(before.state, snapshot().state)
                val error = assertNotNull(failed.textureWorkspace.error)
                assertTrue(error.contains("atlas budget"), error)
                assertEquals(error, failed.statusText)

                vm.commitTextureEditNow(snapshot().state, WorkspaceTextureEdit.SetBudget(pageSize = 1024))
                arrange()
                assertNull(vm.state.value.textureWorkspace.error)
                val packed = snapshot().atlas
                assertEquals(11, packed.tiles.size)
                assertFalse(packed.auto)
                assertEquals(tr("texture.atlas.arranged", packed.pages.size, packed.tiles.size), vm.state.value.statusText)
            }
        }
    }

    @Test
    fun unpackedCmo3KeepsRawPagesLazilyThenPacksMeshAndRectWithPixelParity() = runBlocking {
        val cmo3Path = writeUnpackedCmo3(temp.resolve("unpacked-12.cmo3"))
        CapturingPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-pack")).use { host ->
                presentation.attach(host)
                host.importCmo3(cmo3Path, Cmo3ImportMode.NEW, discardUnsaved = true)

                val initialPreview = assertNotNull(presentation.latestPreview)
                assertEquals(11, initialPreview.atlas.pages.size, "Expected 11 distinct raw CMO3 pages (> default max_pages 8)")
                assertTrue(initialPreview.atlas.pages.none { it.hasDecodedImage }, "Initial import must not decode all raw pages eagerly")

                WorkspaceOperations(host).use { operations ->
                    val beforeAtlas = operations.query("atlas_get")
                    assertEquals(11, beforeAtlas.getValue("pages").jsonArray.size)
                    assertEquals(0, beforeAtlas.getValue("tiles").jsonArray.size)
                    assertFalse(beforeAtlas.getValue("auto").jsonPrimitive.boolean, "Unpacked imported CMO3 must report auto=false")
                    val beforeNotices = beforeAtlas.getValue("notices").jsonArray.map { it.jsonPrimitive.content }
                    assertTrue(beforeNotices.any { it.contains("11") && it.contains("8") }, "Expected max_pages warning, got: $beforeNotices")
                    assertTrue(initialPreview.atlas.pages.none { it.hasDecodedImage }, "atlas_get must not eagerly decode raw pages")

                    val baselineFrame = renderModel(initialPreview)

                    // 1) Mesh pack (mirrors Issue #118 reproduction)
                    val meshPack = operations.runJob(host, "atlas_pack", buildJsonObject {
                        put("shape", "mesh")
                    })
                    assertTrue(meshPack.getValue("applied").jsonPrimitive.boolean, "atlas_pack(mesh) must apply: $meshPack")
                    val packedLayerIds = meshPack.getValue("layers").jsonArray.map { it.jsonPrimitive.content }
                    assertEquals(11, packedLayerIds.size, "All 11 meshed layers (including stretched swatch, rotated UV, faint alpha) must be packed")
                    assertTrue("SwatchStretched" in packedLayerIds)
                    assertTrue("RotatedUv" in packedLayerIds)
                    assertTrue("FaintAlpha" in packedLayerIds)

                    val afterMeshAtlas = operations.query("atlas_get")
                    val meshPages = afterMeshAtlas.getValue("pages").jsonArray
                    val meshTiles = afterMeshAtlas.getValue("tiles").jsonArray
                    assertTrue(meshPages.size in 1..8, "Expected <= 8 packed pages, got ${meshPages.size}")
                    assertEquals(11, meshTiles.size)
                    assertFalse(afterMeshAtlas.getValue("auto").jsonPrimitive.boolean)
                    assertTrue(afterMeshAtlas.getValue("notices").jsonArray.isEmpty(), "Expected no budget notices after pack")
                    assertTrue(meshPages.sumOf { it.jsonObject.getValue("tile_count").jsonPrimitive.int } == 11)
                    assertTrue(meshPages.any { it.jsonObject.getValue("occupancy").jsonPrimitive.double > 0.0 })
                    assertTrue(meshTiles.all { it.jsonObject.getValue("shaped").jsonPrimitive.boolean }, "Mesh pack must produce shaped tiles")

                    val meshPreview = assertNotNull(presentation.latestPreview)
                    assertPixelParity(baselineFrame, renderModel(meshPreview), label = "after atlas_pack(mesh)")

                    // 2) Follow-up rect pack (must also apply and keep pixels)
                    val rectPack = operations.runJob(host, "atlas_pack", buildJsonObject {
                        put("shape", "rect")
                    })
                    assertTrue(rectPack.getValue("applied").jsonPrimitive.boolean, "Follow-up atlas_pack(rect) must apply: $rectPack")
                    assertEquals(11, rectPack.getValue("layers").jsonArray.size)

                    val afterRectAtlas = operations.query("atlas_get")
                    val rectTiles = afterRectAtlas.getValue("tiles").jsonArray
                    assertEquals(11, rectTiles.size)
                    assertTrue(rectTiles.none { it.jsonObject.getValue("shaped").jsonPrimitive.boolean }, "Rect pack must produce unshaped tiles")
                    assertTrue(afterRectAtlas.getValue("pages").jsonArray.size in 1..8)
                    assertPixelParity(baselineFrame, renderModel(assertNotNull(presentation.latestPreview)), label = "after atlas_pack(rect)")

                    // 3) Partial pack, tile pin, and pixel density edit on the packed CMO3
                    val partialPack = operations.runJob(host, "atlas_pack", buildJsonObject {
                        put("shape", "mesh")
                        putJsonArray("layer_ids") { add(JsonPrimitive("Quad0")) }
                    })
                    assertTrue(partialPack.getValue("applied").jsonPrimitive.boolean)
                    val partialTiles = operations.query("atlas_get").getValue("tiles").jsonArray.associateBy {
                        it.jsonObject.getValue("layer_id").jsonPrimitive.content
                    }
                    assertTrue(partialTiles.getValue("Quad0").jsonObject.getValue("shaped").jsonPrimitive.boolean)
                    assertFalse(partialTiles.getValue("Quad1").jsonObject.getValue("shaped").jsonPrimitive.boolean)

                    val pinResult = operations.runJob(host, "atlas_set_tile", buildJsonObject {
                        put("layer_id", "Quad0")
                        putJsonObject("pin") {
                            put("page", 0)
                            put("x", 1500)
                            put("y", 1500)
                        }
                    })
                    assertTrue(pinResult.getValue("applied").jsonPrimitive.boolean)
                    val movedTile = operations.query("atlas_get").getValue("tiles").jsonArray.single {
                        it.jsonObject.getValue("layer_id").jsonPrimitive.content == "Quad0"
                    }.jsonObject
                    assertEquals(0, movedTile.getValue("page").jsonPrimitive.int)
                    assertEquals(1500, movedTile.getValue("x").jsonPrimitive.int)
                    assertEquals(1500, movedTile.getValue("y").jsonPrimitive.int)

                    val densityResult = operations.runJob(host, "layer_set_pixel_density", buildJsonObject {
                        putJsonArray("layer_ids") { add(JsonPrimitive("Quad0")) }
                        put("density", 1.5)
                        put("lock", true)
                    })
                    assertTrue(densityResult.getValue("applied").jsonPrimitive.boolean)
                    val scaledTile = operations.query("atlas_get").getValue("tiles").jsonArray.single {
                        it.jsonObject.getValue("layer_id").jsonPrimitive.content == "Quad0"
                    }.jsonObject
                    assertTrue(scaledTile.getValue("locked").jsonPrimitive.boolean)
                    assertEquals(1.5, scaledTile.getValue("density").jsonPrimitive.double, 0.05)
                }
            }
        }
    }

    @Test
    fun budgetAndAutoTransitionsOnImportedCmo3StayPackedAndReportImpossibleConstraints() = runBlocking {
        val cmo3Path = writeUnpackedCmo3(temp.resolve("unpacked-budget.cmo3"))

        // Case A: fresh imported CMO3 -> atlas_set_budget(auto = true)
        CapturingPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-auto-true")).use { host ->
                presentation.attach(host)
                host.importCmo3(cmo3Path, Cmo3ImportMode.NEW, discardUnsaved = true)
                WorkspaceOperations(host).use { operations ->
                    val res = operations.runJob(host, "atlas_set_budget", buildJsonObject {
                        put("auto", true)
                    })
                    assertTrue(res.getValue("applied").jsonPrimitive.boolean)
                    val atlas = operations.query("atlas_get")
                    assertTrue(atlas.getValue("auto").jsonPrimitive.boolean)
                    assertTrue(atlas.getValue("pages").jsonArray.size in 1..8)
                    assertEquals(11, atlas.getValue("tiles").jsonArray.size)
                    assertTrue(atlas.getValue("pages").jsonArray.any { it.jsonObject.getValue("occupancy").jsonPrimitive.double > 0.0 })
                }
            }
        }

        // Case B: fresh imported CMO3 -> atlas_set_budget(auto = false)
        CapturingPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-auto-false")).use { host ->
                presentation.attach(host)
                host.importCmo3(cmo3Path, Cmo3ImportMode.NEW, discardUnsaved = true)
                WorkspaceOperations(host).use { operations ->
                    val res = operations.runJob(host, "atlas_set_budget", buildJsonObject {
                        put("auto", false)
                    })
                    assertTrue(res.getValue("applied").jsonPrimitive.boolean)
                    val atlas = operations.query("atlas_get")
                    assertFalse(atlas.getValue("auto").jsonPrimitive.boolean)
                    assertTrue(atlas.getValue("pages").jsonArray.size in 1..8)
                    assertEquals(11, atlas.getValue("tiles").jsonArray.size)
                }
            }
        }

        // Case C: packed CMO3 -> atlas_set_budget(auto = true) must NOT revert to 11 raw pages
        CapturingPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-pack-then-auto")).use { host ->
                presentation.attach(host)
                host.importCmo3(cmo3Path, Cmo3ImportMode.NEW, discardUnsaved = true)
                WorkspaceOperations(host).use { operations ->
                    assertTrue(operations.runJob(host, "atlas_pack", buildJsonObject { put("shape", "mesh") })
                        .getValue("applied").jsonPrimitive.boolean)
                    val autoRes = operations.runJob(host, "atlas_set_budget", buildJsonObject {
                        put("auto", true)
                    })
                    assertTrue(autoRes.getValue("applied").jsonPrimitive.boolean)
                    val atlas = operations.query("atlas_get")
                    assertTrue(atlas.getValue("auto").jsonPrimitive.boolean)
                    assertTrue(atlas.getValue("pages").jsonArray.size in 1..8, "Enabling auto on packed CMO3 must stay packed")
                    assertEquals(11, atlas.getValue("tiles").jsonArray.size)

                    // Case D: impossible budget with oversized locked tiles must report notices/error cleanly, never empty atlas
                    val densityRes = operations.runJob(host, "layer_set_pixel_density", buildJsonObject {
                        putJsonArray("layer_ids") {
                            for (i in 0 until 8) add(JsonPrimitive("Quad$i"))
                        }
                        put("density", 4.0)
                        put("lock", true)
                    })
                    assertTrue(densityRes.getValue("applied").jsonPrimitive.boolean)
                    val tightBudget = operations.runJobRaw(host, "atlas_set_budget", buildJsonObject {
                        put("page_size", 256)
                        put("max_pages", 1)
                    })
                    val status = tightBudget.getValue("status").jsonPrimitive.content
                    assertTrue(status == "completed" || status == "failed", "Unexpected status: $tightBudget")
                    val afterTight = operations.query("atlas_get")
                    assertEquals(11, afterTight.getValue("tiles").jsonArray.size, "Impossible budget must never leave atlas empty")
                    if (status == "completed") {
                        val notices = tightBudget.getValue("result").jsonObject.getValue("notices").jsonArray
                        assertTrue(notices.isNotEmpty(), "Expected budget pressure notices when locked tiles exceed 256x256x1")
                    }
                }
            }
        }
    }

    @Test
    fun prePackRigCheckpointUndoRedoV3PersistenceAndExportsWorkOnPackedCmo3() = runBlocking {
        val cmo3Path = writeUnpackedCmo3(temp.resolve("unpacked-checkpoint.cmo3"))
        val projectPath = temp.resolve("packed-cmo3.psd2live")
        val baselineFrame: io.github.psd2live.format.compile.RasterImage

        CapturingPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-checkpoint")).use { host ->
                presentation.attach(host)
                host.importCmo3(cmo3Path, Cmo3ImportMode.NEW, discardUnsaved = true)

                // Author edits before packing, including a layer deletion so the modern modifier-stack journal
                // materializes a real rig_checkpoint referencing the pre-pack raw CMO3 pages.
                host.applyDocumentEdits(
                    requireNotNull(host.stateToken()),
                    "Add test parameter before pack",
                    listOf(WorkspaceDocumentOperation("parameter_create", buildJsonObject {
                        put("parameter_id", "ParamBeforePack")
                        put("name", "Before Pack")
                        put("min", -1.0)
                        put("max", 1.0)
                        put("default", 0.0)
                    })),
                    MutationAuthor.USER,
                )

                WorkspaceOperations(host).use { operations ->
                    val deleteRes = operations.runJob(host, "layer_delete", buildJsonObject {
                        put("layer_id", "Quad7")
                    })
                    assertTrue(deleteRes.getValue("applied").jsonPrimitive.boolean)

                    val previewBeforePack = assertNotNull(presentation.latestPreview)
                    assertTrue(
                        previewBeforePack.rig.puppet.parameters.any { it.id.raw == "ParamBeforePack" },
                        "Expected ParamBeforePack in puppet before atlas_pack",
                    )
                    assertFalse(
                        previewBeforePack.rig.puppet.drawables.any { it.id.raw == "Quad7" },
                        "Expected Quad7 deleted before atlas_pack",
                    )
                    assertEquals(10, previewBeforePack.rig.puppet.drawables.size)
                    val beforePackHead = host.history().headNodeId
                    baselineFrame = renderModel(previewBeforePack)

                    val packRes = operations.runJob(host, "atlas_pack", buildJsonObject {
                        put("shape", "mesh")
                    })
                    assertTrue(packRes.getValue("applied").jsonPrimitive.boolean)

                    val packedPreview = assertNotNull(presentation.latestPreview)
                    val packedPlan = assertNotNull(presentation.latestDocument?.atlas?.plan)
                    assertTrue(packedPreview.atlas.pages.size in 1..8)
                    assertEquals(10, packedPreview.rig.puppet.drawables.size)
                    assertTrue(packedPreview.rig.puppet.parameters.any { it.id.raw == "ParamBeforePack" })
                    for (drawable in packedPreview.rig.puppet.drawables) {
                        assertTrue(drawable.texturePage in packedPreview.atlas.pages.indices,
                            "Drawable ${drawable.id.raw} bound to out-of-range page ${drawable.texturePage}")
                        assertNotNull(packedPlan.placementForMesh(drawable.id.raw), "Meshed drawable ${drawable.id.raw} must bind to packed island")
                    }
                    assertPixelParity(baselineFrame, renderModel(packedPreview), label = "after pre-pack checkpoint + atlas_pack")

                    // History checkout undo & redo
                    val afterPackHead = host.history().headNodeId
                    host.checkoutHistory(beforePackHead, MutationAuthor.USER)
                    val undoneAtlas = operations.query("atlas_get")
                    assertEquals(11, undoneAtlas.getValue("pages").jsonArray.size)
                    assertEquals(0, undoneAtlas.getValue("tiles").jsonArray.size)

                    host.checkoutHistory(afterPackHead, MutationAuthor.USER)
                    val redoneAtlas = operations.query("atlas_get")
                    assertTrue(redoneAtlas.getValue("pages").jsonArray.size in 1..8)
                    assertEquals(10, redoneAtlas.getValue("tiles").jsonArray.size)
                    assertPixelParity(baselineFrame, renderModel(assertNotNull(presentation.latestPreview)), label = "after history redo")

                    // Save v3 project
                    host.saveProjectAt(projectPath)
                    assertTrue(Files.isRegularFile(projectPath))

                    // Export .moc3 and .cmo3 and verify readback
                    val currentPreview = assertNotNull(presentation.latestPreview)
                    val registry = ExportService.registry(currentPreview.config)

                    val moc3Dir = temp.resolve("export-moc3")
                    val moc3Target = registry["moc3"]
                    val moc3Report = ExportService.export(
                        currentPreview,
                        moc3Target,
                        ExportService.options(moc3Target, "packed", currentPreview.config),
                        moc3Dir,
                    )
                    assertFalse(
                        moc3Report.losses.any { it.note.contains("atlas page", ignoreCase = true) },
                        "Unexpected atlas page loss in moc3 export: ${moc3Report.losses}",
                    )
                    val model3Json = Json.parseToJsonElement(Files.readString(moc3Dir.resolve("packed.model3.json"))).jsonObject
                    val textures = model3Json.getValue("FileReferences").jsonObject.getValue("Textures").jsonArray
                    assertEquals(currentPreview.atlas.pages.size, textures.size)
                    assertTrue(textures.size in 1..8)

                    val cmo3Dir = temp.resolve("export-cmo3")
                    val cmo3Target = registry["cmo3"]
                    val cmo3Report = ExportService.export(
                        currentPreview,
                        cmo3Target,
                        ExportService.options(cmo3Target, "packed", currentPreview.config),
                        cmo3Dir,
                    )
                    assertFalse(
                        cmo3Report.losses.any {
                            it.note.contains("atlas page", ignoreCase = true) ||
                                it.note.contains("source art", ignoreCase = true)
                        },
                        "Unexpected texture/source art loss in cmo3 export: ${cmo3Report.losses}",
                    )
                    val exportedCmo3Bytes = Files.readAllBytes(cmo3Dir.resolve("packed.cmo3"))
                    val parsed = Cmo3.read(exportedCmo3Bytes)
                    val root = parsed.root as CModelSource
                    val exportedPages = cmo3AtlasPages(root, parsed::extractLayerPng)
                    assertTrue(exportedPages.pageBytes.isNotEmpty())
                    val decodedPages = exportedPages.pageBytes.map { ImageIO.read(it.inputStream()) }
                    for (drawable in currentPreview.rig.puppet.drawables) {
                        val boundPage = exportedPages.atlasIndexByDrawableId[drawable.id.raw]
                        assertNotNull(boundPage, "Exported cmo3 missing page binding for ${drawable.id.raw}")
                        assertTrue(boundPage in decodedPages.indices)
                    }
                }
            }
        }

        // Reopen saved .psd2live v3 archive in a fresh host and verify lossless persistence
        CapturingPresentation().use { reopenedPresentation ->
            WorkspaceHost(reopenedPresentation, temp.resolve("store-reopen")).use { reopenedHost ->
                reopenedPresentation.attach(reopenedHost)
                reopenedHost.openProjectAt(projectPath, discardUnsaved = true)
                WorkspaceOperations(reopenedHost).use { operations ->
                    val atlas = operations.query("atlas_get")
                    assertTrue(atlas.getValue("pages").jsonArray.size in 1..8)
                    assertEquals(10, atlas.getValue("tiles").jsonArray.size)
                    assertFalse(atlas.getValue("auto").jsonPrimitive.boolean)
                    assertTrue(atlas.getValue("pages").jsonArray.any { it.jsonObject.getValue("occupancy").jsonPrimitive.double > 0.0 })
                }
                val reopenedPreview = assertNotNull(reopenedPresentation.latestPreview)
                assertEquals(10, reopenedPreview.rig.puppet.drawables.size)
                assertTrue(reopenedPreview.rig.puppet.parameters.any { it.id.raw == "ParamBeforePack" })
                assertPixelParity(baselineFrame, renderModel(reopenedPreview), label = "after v3 reopen")
            }
        }
    }

    @Test
    fun emptyMeshDrawableGetsSafePageFallbackWhenCmo3IsRepacked() {
        val pages = ArrayList<AtlasPage>()
        val drawables = ArrayList<Drawable>()
        val pageMap = LinkedHashMap<String, Int>()
        for (i in 0 until 9) {
            val rgba = solidQuadrantRgba(32, 32, rBase = 40 + i * 20, gBase = 90, bBase = 200 - i * 15)
            pages += AtlasPage.fromEncodedPng(PngCodec.write(RasterImage(32, 32, rgba)))
            val x = (i % 3) * 40f
            val y = (i / 3) * 40f
            val mesh = DrawableMesh(
                positions = floatArrayOf(x, y, x + 32f, y, x + 32f, y + 32f, x, y + 32f),
                uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            val id = "Mesh$i"
            drawables += Drawable(DrawableId(id), id, null, BlendMode.Normal, emptyList(), mesh, null, texturePage = i)
            pageMap[id] = i
        }
        // 10th page belongs solely to an empty-mesh placeholder drawable.
        pages += AtlasPage.fromEncodedPng(PngCodec.write(RasterImage(32, 32, ByteArray(32 * 32 * 4))))
        val emptyMesh = DrawableMesh(FloatArray(0), FloatArray(0), IntArray(0))
        drawables += Drawable(DrawableId("EmptyPlaceholder"), "EmptyPlaceholder", null, BlendMode.Normal, emptyList(), emptyMesh, null, texturePage = 9)
        pageMap["EmptyPlaceholder"] = 9

        val doc = Cmo3ModelImport.Document(
            puppet = PuppetModel(
                parameters = emptyList(),
                parts = emptyList(),
                deformers = emptyList(),
                drawables = drawables,
                rootChildren = drawables.map { OrgChild.Drawable(it.id) },
                rootPartId = null,
                canvasWidth = 256f,
                canvasHeight = 256f,
            ),
            atlas = PackedAtlas(pages, emptyMap()),
            pages = pageMap,
            physics = emptyList(),
            fps = null,
        )
        val layerIds = drawables.associate { it.id.raw to it.id.raw }
        val layers = Cmo3ModelImport.layers(doc, layerIds)
        val source = object : io.github.psd2live.document.art.SourceArt {
            override val widthPx = 256
            override val heightPx = 256
            override val layers = layers
            override val groups = emptyList<io.github.psd2live.document.art.SourceGroup>()
        }
        // Encode a baseline document and inject it into Cmo3ModelImport cache via prepare-style setup on a real Cmo3 byte stream
        // is unnecessary because we can verify baseRig directly using a serialized Cmo3 + empty drawable check.
        val converted = Cmo3Conversion.freshCmo3(
            RigIrMapper.toIr(doc.puppet),
            pages.map { Cmo3Conversion.AtlasPage(it.png, it.width, it.height) },
            pageMap,
            "EmptyPlaceholderTest",
            0L,
            0,
        )
        val bytes = Cmo3.write(converted.model)
        val lazy = Cmo3ModelImport.prepareLazyScene(bytes, folderName = "EmptyPlaceholderTest")
        val (repackedPreview, atlasOutput) = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreviewFromScene(
            assets = lazy.assets,
            scene = lazy.scene,
            atlas = AtlasState(mode = AtlasMode.AUTO, config = AtlasPackConfig()),
            rigEdits = lazy.config.rigEdits,
            config = lazy.config,
            source = lazy.source,
        )
        val repackedAtlas = repackedPreview.atlas
        val repackedRig = repackedPreview.rig

        assertTrue(repackedAtlas.pages.size in 1..8, "Expected <= 8 repacked pages, got ${repackedAtlas.pages.size}")
        for (drawable in repackedRig.puppet.drawables) {
            assertTrue(
                drawable.texturePage in repackedAtlas.pages.indices,
                "Drawable ${drawable.id.raw} must never retain stale page index ${drawable.texturePage}",
            )
            val placement = assertNotNull(atlasOutput.plan.placementForMesh(drawable.id.raw))
            if ((drawable.mesh?.indices?.size ?: 0) < 3) {
                assertEquals(0, drawable.texturePage)
                assertEquals(AtlasIslandKind.EMPTY_COLLAPSED, placement.kind)
            } else {
                assertEquals(placement.page, drawable.texturePage)
            }
        }
    }

    private fun writeUnpackedCmo3(path: Path): Path {
        val pages = ArrayList<Cmo3Conversion.AtlasPage>()
        val drawables = ArrayList<Drawable>()
        val pageIndexByDrawableId = LinkedHashMap<String, Int>()

        // 8 ordinary 48x48 textured quads, each on its own 64x64 page with unique 4-quadrant colors.
        for (i in 0 until 8) {
            val rgba = solidQuadrantRgba(64, 64, rBase = 30 + i * 24, gBase = 210 - i * 18, bBase = 50 + i * 20)
            pages += Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, rgba)), 64, 64)
            val x = 16f + (i % 4) * 56f
            val y = 16f + (i / 4) * 56f
            val mesh = DrawableMesh(
                positions = floatArrayOf(x, y, x + 48f, y, x + 48f, y + 48f, x, y + 48f),
                uvs = floatArrayOf(
                    8f / 64f, 8f / 64f,
                    56f / 64f, 8f / 64f,
                    56f / 64f, 56f / 64f,
                    8f / 64f, 56f / 64f,
                ),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            val id = "Quad$i"
            drawables += Drawable(DrawableId(id), id, null, BlendMode.Normal, emptyList(), mesh, null, texturePage = pages.lastIndex)
            pageIndexByDrawableId[id] = pages.lastIndex
        }

        // Page 8: Sparse/stretched swatch (8x8 colored swatch on 64x64 page stretched across a 48x48 canvas quad).
        run {
            val rgba = ByteArray(64 * 64 * 4)
            for (y in 4 until 12) {
                for (x in 4 until 12) {
                    val o = (y * 64 + x) * 4
                    rgba[o] = (if (x < 8) 230 else 40).toByte()
                    rgba[o + 1] = (if (y < 8) 70 else 210).toByte()
                    rgba[o + 2] = 160.toByte()
                    rgba[o + 3] = 255.toByte()
                }
            }
            pages += Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, rgba)), 64, 64)
            val x = 16f; val y = 140f
            val mesh = DrawableMesh(
                positions = floatArrayOf(x, y, x + 48f, y, x + 48f, y + 48f, x, y + 48f),
                uvs = floatArrayOf(
                    4f / 64f, 4f / 64f,
                    12f / 64f, 4f / 64f,
                    12f / 64f, 12f / 64f,
                    4f / 64f, 12f / 64f,
                ),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            drawables += Drawable(DrawableId("SwatchStretched"), "SwatchStretched", null, BlendMode.Normal, emptyList(), mesh, null, texturePage = pages.lastIndex)
            pageIndexByDrawableId["SwatchStretched"] = pages.lastIndex
        }

        // Page 9: 90-degree rotated UV mesh (32x48 canvas mapped to 48x32 region on 64x64 page).
        run {
            val rgba = ByteArray(64 * 64 * 4)
            for (y in 8 until 40) {
                for (x in 8 until 56) {
                    val o = (y * 64 + x) * 4
                    rgba[o] = (if (x < 32) 240 else 30).toByte()
                    rgba[o + 1] = (if (y < 24) 190 else 60).toByte()
                    rgba[o + 2] = (if (x < 32) 40 else 230).toByte()
                    rgba[o + 3] = 255.toByte()
                }
            }
            pages += Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, rgba)), 64, 64)
            val x = 80f; val y = 140f
            val mesh = DrawableMesh(
                positions = floatArrayOf(x, y, x + 32f, y, x + 32f, y + 48f, x, y + 48f),
                uvs = floatArrayOf(
                    8f / 64f, 40f / 64f,
                    8f / 64f, 8f / 64f,
                    56f / 64f, 8f / 64f,
                    56f / 64f, 40f / 64f,
                ),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            drawables += Drawable(DrawableId("RotatedUv"), "RotatedUv", null, BlendMode.Normal, emptyList(), mesh, null, texturePage = pages.lastIndex)
            pageIndexByDrawableId["RotatedUv"] = pages.lastIndex
        }

        // Page 10: Very faint translucent layer (alpha = 4, below Analyzer's alpha > 8 threshold).
        run {
            val rgba = ByteArray(64 * 64 * 4)
            for (y in 8 until 40) {
                for (x in 8 until 40) {
                    val o = (y * 64 + x) * 4
                    rgba[o] = 250.toByte()
                    rgba[o + 1] = 120.toByte()
                    rgba[o + 2] = 200.toByte()
                    rgba[o + 3] = 4.toByte()
                }
            }
            pages += Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, rgba)), 64, 64)
            val x = 136f; val y = 140f
            val mesh = DrawableMesh(
                positions = floatArrayOf(x, y, x + 32f, y, x + 32f, y + 32f, x, y + 32f),
                uvs = floatArrayOf(
                    8f / 64f, 8f / 64f,
                    40f / 64f, 8f / 64f,
                    40f / 64f, 40f / 64f,
                    8f / 64f, 40f / 64f,
                ),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            drawables += Drawable(DrawableId("FaintAlpha"), "FaintAlpha", null, BlendMode.Normal, emptyList(), mesh, null, texturePage = pages.lastIndex)
            pageIndexByDrawableId["FaintAlpha"] = pages.lastIndex
        }

        val puppet = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = drawables,
            rootChildren = drawables.map { OrgChild.Drawable(it.id) },
            rootPartId = null,
            canvasWidth = 256f,
            canvasHeight = 256f,
        )
        val converted = Cmo3Conversion.freshCmo3(
            RigIrMapper.toIr(puppet),
            pages,
            pageIndexByDrawableId,
            "Unpacked11",
            0L,
            0,
        )
        path.parent?.let(Files::createDirectories)
        Files.write(path, Cmo3.write(converted.model))
        return path
    }

    private fun solidQuadrantRgba(width: Int, height: Int, rBase: Int, gBase: Int, bBase: Int): ByteArray {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val o = (y * width + x) * 4
                val top = y < height / 2
                val left = x < width / 2
                rgba[o] = (if (left) rBase else (255 - rBase)).coerceIn(0, 255).toByte()
                rgba[o + 1] = (if (top) gBase else (255 - gBase)).coerceIn(0, 255).toByte()
                rgba[o + 2] = (if (top == left) bBase else (255 - bBase)).coerceIn(0, 255).toByte()
                rgba[o + 3] = 255.toByte()
            }
        }
        return rgba
    }

    private fun renderModel(preview: RigPreviewModel): io.github.psd2live.format.compile.RasterImage {
        val ir = RigIrCompiler.compile(preview)
        val frame = FrameSpec.canvas(ir, 256)
        return IrFrameRenderer.open(ir, physics = false).use { session ->
            session.render(emptyMap(), 0f, frame)
        }
    }

    private fun assertPixelParity(
        expected: io.github.psd2live.format.compile.RasterImage,
        actual: io.github.psd2live.format.compile.RasterImage,
        label: String,
    ) {
        assertEquals(expected.width, actual.width, "Width mismatch $label")
        assertEquals(expected.height, actual.height, "Height mismatch $label")
        val pixels = expected.width * expected.height
        var totalAbsDiff = 0L
        var largeDiffPixels = 0
        for (i in 0 until pixels) {
            val a = expected.argb[i]
            val b = actual.argb[i]
            var maxChannelDiff = 0
            for (shift in intArrayOf(0, 8, 16, 24)) {
                val diff = abs(((a ushr shift) and 0xFF) - ((b ushr shift) and 0xFF))
                totalAbsDiff += diff
                if (diff > maxChannelDiff) maxChannelDiff = diff
            }
            if (maxChannelDiff > 16) largeDiffPixels++
        }
        val meanDiff = totalAbsDiff.toDouble() / (pixels * 4.0)
        val largeDiffRatio = largeDiffPixels.toDouble() / pixels.toDouble()
        assertTrue(
            meanDiff < 1.5 && largeDiffRatio < 0.02,
            "Rendered pixel drift $label: meanChannelDiff=${"%.3f".format(meanDiff)}, largeDiffPixels=$largeDiffPixels/$pixels",
        )
    }

    private suspend fun WorkspaceOperations.query(id: String, fields: JsonObject = JsonObject(emptyMap())): JsonObject =
        registry.invoke(id, fields, WorkspaceOperationContext(MutationAuthor.AGENT)).data

    private suspend fun WorkspaceOperations.runJob(host: WorkspaceHost<*>, id: String, fields: JsonObject): JsonObject {
        val result = runJobRaw(host, id, fields)
        assertEquals("completed", result.getValue("status").jsonPrimitive.content, result.toString())
        return result.getValue("result").jsonObject
    }

    private suspend fun WorkspaceOperations.runJobRaw(host: WorkspaceHost<*>, id: String, fields: JsonObject): JsonObject {
        val context = WorkspaceOperationContext(MutationAuthor.AGENT)
        val handle = registry.invoke(id, JsonObject(fields + mapOf(
            "state" to JsonPrimitive(requireNotNull(host.stateToken())),
            "project_id" to JsonPrimitive(host.snapshot().projectId),
            "request_id" to JsonPrimitive("cmo3-atlas-pack-test-$id-${System.nanoTime()}"),
        )), context).data.getValue("id").jsonPrimitive.content
        return registry.invoke("job_wait", buildJsonObject {
            put("id", handle)
            put("timeout_ms", 30_000)
        }, context).data
    }

    private class CapturingPresentation(
        private val delegate: HeadlessPresentation = HeadlessPresentation(),
    ) : WorkspaceHostPresentation<HeadlessPresentation.View> by delegate, AutoCloseable by delegate {
        @Volatile var latestPreview: RigPreviewModel? = null
        @Volatile var latestDocument: WorkspaceDocument? = null

        fun attach(host: WorkspaceHost<HeadlessPresentation.View>) = delegate.attach(host)

        override fun show(
            view: HeadlessPresentation.View,
            preview: RigPreviewModel,
            base: WorkspaceDocument?,
            next: WorkspaceDocument,
            status: String,
        ) {
            latestPreview = preview
            latestDocument = next
            delegate.show(view, preview, base, next, status)
        }

        override fun cmo3Installed(
            view: HeadlessPresentation.View,
            document: WorkspaceDocument,
            preview: RigPreviewModel,
            path: Path,
            projectId: String,
            replacing: Boolean,
        ) {
            latestPreview = preview
            latestDocument = document
            delegate.cmo3Installed(view, document, preview, path, projectId, replacing)
        }

        override fun projectInstalled(
            view: HeadlessPresentation.View,
            expected: HeadlessPresentation.View,
            projectId: String,
            file: Path?,
            source: Path,
            document: WorkspaceDocument,
            preview: RigPreviewModel,
            dirty: Boolean,
        ) {
            latestPreview = preview
            latestDocument = document
            delegate.projectInstalled(view, expected, projectId, file, source, document, preview, dirty)
        }

        override fun modelPublished(model: RigPreviewModel) {
            latestPreview = model
            delegate.modelPublished(model)
        }
    }
}
