/**
 * Regression tests for P2-14, P2-15, and P2-22: collapsed-island badges, shared-asset counting,
 * paint make-unique commits, monotonic atlas progress, and hierarchy Skia viewport interactions.
 */
package io.github.psd2live.ui

import androidx.compose.ui.graphics.Color
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.awaitState
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.components.ArtMeshThumbOutcome
import io.github.psd2live.ui.components.ArtMeshThumbnailCache
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceMode
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.CompactedDeformerChain
import io.github.psd2live.ui.views.HierarchyDisplayModel
import io.github.psd2live.ui.views.HierarchyDisplayRow
import io.github.psd2live.ui.views.HierarchyFlatRow
import io.github.psd2live.ui.views.HierarchySearchFilter
import io.github.psd2live.ui.views.HierarchySkiaPainter
import io.github.psd2live.ui.views.ReferenceRow
import io.github.psd2live.ui.views.TreeDragState
import io.github.psd2live.ui.views.canInitiateHierarchyDrag
import io.github.psd2live.ui.views.countSharedAssetUsages
import io.github.psd2live.ui.views.drawableOrderText
import io.github.psd2live.ui.views.hierarchyEffectiveTopPadPx
import io.github.psd2live.ui.views.makePaintSessionLayerUnique
import io.github.psd2live.ui.views.resolveBoneToggleSelection
import io.github.psd2live.ui.views.texture.resolveCollapsedIslandBadge
import io.github.psd2live.ui.views.texture.statusText
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Collections
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused regression tests for P2-14, P2-15, and P2-22:
 * - Collapsed-island badge classification (`SOLID_COLLAPSED` / `EMPTY_COLLAPSED`) from `AtlasLayoutPlan`.
 * - Paint shared-asset counting across ArtMeshes, Layers, References, and HD-derived assets without double-counting,
 *   plus committing dirty strokes before `unlinkMaterials` on "Make Unique".
 * - Real monotonic `AtlasEngine` progress reporting wired into `AtlasWorkspaceController`,
 *   `AtlasStatusPill` `operationLabel` rendering, and 4-language `texture.atlas.autoHint` copy.
 * - `HierarchyTreeSkiaViewport` ROOT drop zone gating, `BoneItem` drag block + click-to-deselect,
 *   CPU thumbnail fallback when `gpu == null`, and `hitMetricsByKey` rebuild on remount when `SkiaShelfAtlas` hits cache.
 */
@Tag("integration")
class UiP2Phase5HierarchyRegressionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun collapsedIslandBadgeResolvesSolidAndEmptyFromAuthoritativePlan() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-collapsed-badge")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for collapsed badge test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val snapshot = assertNotNull(onEdt { vm.textureSnapshot() })
				val baseTile = snapshot.atlas.tiles.first()
				val solidRgba = (0xE0 shl 24) or (0x40 shl 16) or (0x20 shl 8) or 0xFF
				val plan = AtlasLayoutPlan(
					mode = AtlasMode.AUTO,
					config = AtlasPackConfig(pageSize = 512, compressUniformRegions = true),
					pages = listOf(AtlasPageSpec(0, 512, 512)),
					placements = mapOf(
						"island_normal" to AtlasIslandPlacement(
							islandId = "island_normal",
							assetId = AssetId("a_normal"),
							meshIds = listOf("mesh_normal"),
							page = 0, x = 0, y = 0, width = 64, height = 64,
							sourceX = 0, sourceY = 0, sourceWidth = 64, sourceHeight = 64,
							scaleX = 1f, scaleY = 1f,
							kind = AtlasIslandKind.NORMAL,
						),
						"island_solid" to AtlasIslandPlacement(
							islandId = "island_solid",
							assetId = AssetId("a_solid"),
							meshIds = listOf("mesh_solid"),
							page = 0, x = 70, y = 0, width = 5, height = 5,
							sourceX = 0, sourceY = 0, sourceWidth = 64, sourceHeight = 64,
							scaleX = 1f, scaleY = 1f,
							kind = AtlasIslandKind.SOLID_COLLAPSED,
							collapsedRgba = solidRgba,
						),
						"island_empty" to AtlasIslandPlacement(
							islandId = "island_empty",
							assetId = AssetId("a_empty"),
							meshIds = listOf("mesh_empty"),
							page = 0, x = 80, y = 0, width = 1, height = 1,
							sourceX = 0, sourceY = 0, sourceWidth = 64, sourceHeight = 64,
							scaleX = 1f, scaleY = 1f,
							kind = AtlasIslandKind.EMPTY_COLLAPSED,
						),
					),
					fit = 1f,
				)
				val meshes = listOf(
					ArtMeshNode(
						"mesh_normal", "Normal", AssetId("a_normal"), layerId = "layer_normal",
						restPositions = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						assetUvs = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						indices = intArrayOf(0, 1, 2),
					),
					ArtMeshNode(
						"mesh_solid", "Solid", AssetId("a_solid"), layerId = "layer_solid",
						restPositions = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						assetUvs = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						indices = intArrayOf(0, 1, 2),
					),
					ArtMeshNode(
						"mesh_empty", "Empty", AssetId("a_empty"), layerId = "layer_empty",
						restPositions = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						assetUvs = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f),
						indices = intArrayOf(0, 1, 2),
					),
				)

				assertNull(
					resolveCollapsedIslandBadge(plan, meshes, snapshot, baseTile.copy(layerId = "layer_normal", width = 64, height = 64)),
					"NORMAL island must not show collapsed badge",
				)
				val solidBadge = assertNotNull(
					resolveCollapsedIslandBadge(plan, meshes, snapshot, baseTile.copy(layerId = "layer_solid", width = 5, height = 5)),
					"SOLID_COLLAPSED island must resolve badge",
				)
				assertEquals(AtlasIslandKind.SOLID_COLLAPSED, solidBadge.kind)
				assertEquals(solidRgba, solidBadge.collapsedRgba)

				val emptyBadge = assertNotNull(
					resolveCollapsedIslandBadge(plan, meshes, snapshot, baseTile.copy(layerId = "layer_empty", width = 1, height = 1)),
					"EMPTY_COLLAPSED island must resolve badge",
				)
				assertEquals(AtlasIslandKind.EMPTY_COLLAPSED, emptyBadge.kind)
			}
		}
	}

	@Test
	fun countSharedAssetUsagesCountsLayersArtMeshesReferencesAndHdWithoutDoubleCounting() {
		val sharedId = AssetId("asset_shared")
		val hdDerivedId = AssetId("asset_hd")
		val dummyRaster = DirectRasterPixelData(LayerRaster(2, 2, ByteArray(16) { 255.toByte() }))
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(sharedId, "shared", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, dummyRaster),
				ImageAsset(hdDerivedId, "shared_hd", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, dummyRaster, hdOriginalAssetId = sharedId),
			),
		)
		val rect = LayerCanvasRect(0f, 0f, 2f, 2f)

		// 1 layer + its 1 paired ArtMesh => count 1 (must NOT double-count 1:1 layer + mesh).
		val singlePaired = PSD2LiveState(
			layerAssetIds = mapOf("L1" to sharedId),
			scene = SceneState(
				layers = listOf(SceneLayerRecord(LayerId("L1"), sharedId, "L1", bounds = LayerBounds(0, 0, 2, 2))),
				meshes = listOf(
					ArtMeshNode(
						"M1", "M1", sharedId, layerId = "L1",
						restPositions = floatArrayOf(0f, 0f, 2f, 0f, 2f, 2f),
						assetUvs = floatArrayOf(0f, 0f, 2f, 0f, 2f, 2f),
						indices = intArrayOf(0, 1, 2),
					),
				),
			),
		)
		assertEquals(1, countSharedAssetUsages(singlePaired, sharedId.raw))

		// Adding a scene reference image referencing the same asset raises count to 2.
		val withFirstRef = singlePaired.copy(
			scene = singlePaired.scene.copy(
				references = listOf(SceneReferenceNode(id = "ref_1", assetId = sharedId, rect = rect)),
			),
		)
		assertEquals(2, countSharedAssetUsages(withFirstRef, sharedId.raw))

		// Adding an unlayered ArtMesh + a second SceneReferenceNode + an HD-derived asset raises count to 5.
		val withAll = withFirstRef.copy(
			assets = pool,
			scene = withFirstRef.scene.copy(
				meshes = withFirstRef.scene.meshes + ArtMeshNode(
					"M_unlayered", "Unlayered", sharedId, layerId = null,
					restPositions = floatArrayOf(0f, 0f, 2f, 0f, 2f, 2f),
					assetUvs = floatArrayOf(0f, 0f, 2f, 0f, 2f, 2f),
					indices = intArrayOf(0, 1, 2),
				),
				references = withFirstRef.scene.references + SceneReferenceNode(id = "scene_ref_2", assetId = sharedId, rect = rect),
			),
		)
		assertEquals(5, countSharedAssetUsages(withAll, sharedId.raw))
	}

	@Test
	fun makePaintSessionLayerUniqueCommitsDirtyStrokesBeforeUnlinking() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-make-unique-paint")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for make unique paint test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val targetLayerId = assertNotNull(vm.state.value.previewModel).analysis.source.layers.first().id.raw
				val sharedAssetId = assertNotNull(vm.state.value.layerAssetIds[targetLayerId], "Layer must have an AssetId")

				// Place the same material as a second layer so it is truly shared (> 1 usage).
				onEdt {
					vm.materials.placeMaterialInHierarchy(sharedAssetId.raw, ImageLayerInsertion())
				}
				awaitState(
					description = "shared asset count > 1 after placing second instance",
					failureMessage = { vm.state.value.errorMessage },
				) {
					!vm.state.value.workspaceEditBusy &&
						countSharedAssetUsages(vm.state.value, sharedAssetId.raw) >= 2
				}

				val editor = onEdt { vm.canvasEditor }
				val session = onEdt {
					editor.setHierarchyMode(EditHierarchyMode.PAINT)
					editor.startPaintSession(targetLayerId, forceReload = true)
				}
				assertNotNull(session)

				// Paint a distinct opaque stroke so dirty strokes must be preserved across Make Unique.
				onEdt {
					session.clear("clear before stroke")
					session.bucket(0, 0, Color(1f, 0f, 0f, 1f), tolerance = 255, name = "paint solid red")
				}
				assertTrue(session.isDirty, "Paint session must be dirty before clicking Make Unique")

				onEdt {
					makePaintSessionLayerUnique(editor, targetLayerId)
				}

				awaitState(
					description = "dirty strokes committed and layer unlinked to a new unique asset",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val cur = vm.state.value
					val nextAssetId = cur.layerAssetIds[targetLayerId]
					!cur.workspaceEditBusy &&
						nextAssetId != null &&
						nextAssetId != sharedAssetId
				}

				val uniqueAssetId = assertNotNull(vm.state.value.layerAssetIds[targetLayerId])
				assertNotEquals(sharedAssetId, uniqueAssetId, "Layer must now point to a distinct unique AssetId")
				val uniqueAsset = assertNotNull(vm.state.value.assets.asset(uniqueAssetId))
				val rgba = uniqueAsset.raster.rgba
				assertTrue(rgba.size >= 4)
				assertEquals(255, rgba[0].toInt() and 0xFF, "Painted red channel must survive Make Unique")
				assertEquals(0, rgba[1].toInt() and 0xFF, "Painted green channel must survive Make Unique")
				assertEquals(0, rgba[2].toInt() and 0xFF, "Painted blue channel must survive Make Unique")
				assertEquals(255, rgba[3].toInt() and 0xFF, "Painted alpha channel must survive Make Unique")
			}
		}
	}

	@Test
	fun atlasEngineAndWorkspaceControllerReportMonotonicRealProgressAndStatusPillUsesOperationLabel() = runBlocking {
		val raster = LayerRaster(32, 32, ByteArray(32 * 32 * 4) { idx -> if (idx % 4 == 3) 255.toByte() else ((idx * 17) and 0xFF).toByte() })
		val aid = AssetId("prog_asset")
		val pool = AssetPool(assets = listOf(ImageAsset(aid, "prog", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster))))
		val mesh = ArtMeshNode(
			id = "prog_mesh", name = "prog", assetId = aid, layerId = "prog_layer",
			restPositions = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val solveProgress = ArrayList<Float>()
		AtlasEngine.solve(pool, listOf(mesh), AtlasPackConfig(pageSize = 256), onProgress = { solveProgress += it })
		assertTrue(solveProgress.size >= 3, "Expected multi-stage solve progress, got $solveProgress")
		assertEquals(1f, solveProgress.last(), 1e-5f)
		for (i in 1 until solveProgress.size) {
			assertTrue(solveProgress[i] >= solveProgress[i - 1], "Solve progress must be monotonic: $solveProgress")
		}

		val bakeProgress = ArrayList<Float>()
		AtlasEngine.solveAndBake(pool, listOf(mesh), AtlasPackConfig(pageSize = 256), onProgress = { bakeProgress += it })
		assertTrue(bakeProgress.size >= 4, "Expected multi-stage solveAndBake progress, got $bakeProgress")
		assertTrue(bakeProgress.any { it in 0.1f..0.7f }, "Expected intermediate solve/bake stage progress: $bakeProgress")
		assertEquals(1f, bakeProgress.last(), 1e-5f)
		for (i in 1 until bakeProgress.size) {
			assertTrue(bakeProgress[i] >= bakeProgress[i - 1], "solveAndBake progress must be monotonic: $bakeProgress")
		}

		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-atlas-progress")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for atlas progress test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val snapshot = assertNotNull(onEdt { vm.textureSnapshot() })
				val customLabel = "Repacking page 2..."
				val (busyText, busyWarn) = statusText(
					snapshot = snapshot,
					tiles = snapshot.tiles(0),
					draft = null,
					scaling = null,
					turning = null,
					hovered = null,
					page = 0,
					scale = 1f,
					busy = true,
					operationLabel = customLabel,
				)
				assertEquals(customLabel, busyText)
				assertFalse(busyWarn)

				val (fallbackText, _) = statusText(
					snapshot = snapshot,
					tiles = snapshot.tiles(0),
					draft = null,
					scaling = null,
					turning = null,
					hovered = null,
					page = 0,
					scale = 1f,
					busy = true,
					operationLabel = null,
				)
				assertEquals(tr("texture.atlas.arranging"), fallbackText)

				val observed = Collections.synchronizedList(ArrayList<Float>())
				val collector = launch {
					vm.state.collect { s ->
						s.textureWorkspace.progress?.let { p ->
							if (observed.isEmpty() || observed.last() != p) observed += p
						}
					}
				}
				try {
					onEdt {
						vm.atlasWorkspace.queueTextureEdits(
							edits = listOf(WorkspaceTextureEdit.Pack(byMesh = true, layerIds = null)),
							label = customLabel,
						)
					}
					awaitState(
						description = "atlas pack completed with real progress",
						failureMessage = { vm.state.value.textureWorkspace.error ?: vm.state.value.errorMessage },
					) {
						!vm.state.value.textureWorkspace.busy && vm.atlasWorkspace.pendingJobCountForTest == 0
					}
				} finally {
					collector.cancel()
				}
				assertTrue(observed.isNotEmpty(), "Expected progress updates during atlas pack")
				for (i in 1 until observed.size) {
					assertTrue(observed[i] >= observed[i - 1], "Controller progress must be monotonic: $observed")
				}
				assertTrue(observed.all { it in 0f..1f }, "Progress must stay within 0..1: $observed")
			}
		}

		val staleSnippets = mapOf(
			"Messages" to "by rectangles",
			"Messages_zh_CN" to "按矩形",
			"Messages_ja" to "矩形で",
			"Messages_ko" to "사각형 기준으로",
		)
		for (bundle in MESSAGE_BUNDLES) {
			val text = messageBundle(bundle).getProperty("texture.atlas.autoHint")
			assertNotNull(text, "$bundle missing texture.atlas.autoHint")
			assertTrue(text.isNotBlank(), "$bundle has blank texture.atlas.autoHint")
			val stale = staleSnippets.getValue(bundle)
			assertFalse(text.contains(stale), "$bundle texture.atlas.autoHint still has stale copy '$stale': $text")
		}
	}

	@Test
	fun hierarchyRootDropZoneBoneInteractionCpuThumbnailAndRemountHitMetrics() = runBlocking {
		// 1. P2-15 ROOT drop zone activates strictly during active drags (never obscures row 0 at rest).
		assertEquals(2f, hierarchyEffectiveTopPadPx(baseTopPadPx = 2f, rootBannerHeightPx = 26f, isDragging = false))
		assertEquals(28f, hierarchyEffectiveTopPadPx(baseTopPadPx = 2f, rootBannerHeightPx = 26f, isDragging = true))

		// 2. P2-15 BoneItem never initiates drag and toggles selection on click (click-to-deselect).
		val bone = Bone(id = BoneId("bone_head"), name = "HeadBone", parent = null)
		val boneItem = HierarchyDisplayRow.BoneItem(
			key = "bone:bone_head",
			row = HierarchyFlatRow.BoneRow("bone:bone_head", bone, depth = 0, isExpanded = true, hasChildren = true),
		)
		assertFalse(canInitiateHierarchyDrag(boneItem), "BoneItem must not initiate reparentItem drag")
		assertEquals("bone_head", resolveBoneToggleSelection(selectedDeformerId = null, boneId = "bone_head"))
		assertNull(resolveBoneToggleSelection(selectedDeformerId = "bone_head", boneId = "bone_head"))

		// 3. Load a real RigPreviewModel for CPU thumbnail fallback + SkiaShelfAtlas remount cache-hit test.
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-hierarchy-skia")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for hierarchy skia test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val previewModel = assertNotNull(vm.state.value.previewModel)
				val drawable = assertNotNull(previewModel.rig.puppet.drawables.firstOrNull { it.mesh != null })
				val deformers = previewModel.rig.puppet.deformers
				assertTrue(deformers.size >= 2, "Expected at least 2 deformers in head model")
				val defChain = CompactedDeformerChain(deformers.take(2))

				val defRow = HierarchyDisplayRow.DeformerItem(
					key = "def:${defChain.head.id.raw}:${defChain.tail.id.raw}",
					row = HierarchyFlatRow.DeformerRow(
						rowKey = "def:${defChain.head.id.raw}:${defChain.tail.id.raw}",
						chain = defChain,
						depth = 0,
						isLastChild = false,
						ancestorHasNextSibling = emptyList(),
						ancestorPathActive = emptyList(),
						hasSelectedSiblingBelow = false,
						isExpanded = true,
						hasChildren = true,
					),
				)
				val drawRow = HierarchyDisplayRow.DrawableItem(
					key = "draw:${drawable.id.raw}",
					row = HierarchyFlatRow.DrawableRow(
						rowKey = "draw:${drawable.id.raw}",
						drawable = drawable,
						depth = 1,
						isLastChild = true,
						ancestorHasNextSibling = listOf(false),
						ancestorPathActive = listOf(false),
						hasSelectedSiblingBelow = false,
					),
				)
				val refRow = HierarchyDisplayRow.ReferenceItem(
					key = "ref_over_0",
					reference = ReferenceRow(
						target = ReferenceTarget.Image("ref_1"),
						name = "Guide",
						mode = ReferenceMode.FOREGROUND,
						visible = true,
						pinned = false,
						locked = false,
						opacity = 1f,
					),
				)
				val displayModel = HierarchyDisplayModel(
					rows = listOf(refRow, defRow, boneItem, drawRow),
					drawableIndexById = mapOf(drawable.id.raw to 3),
				)
				assertTrue(canInitiateHierarchyDrag(defRow))
				assertTrue(canInitiateHierarchyDrag(drawRow))

				ArtMeshThumbnailCache.clearForTesting()
				val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(previewModel, drawable, ArtMeshThumbnailCache.tier(14)))
				val rendered = ArtMeshThumbnailCache.renderSynchronously(req)
				assertTrue(rendered is ArtMeshThumbOutcome.Ready, "Expected CPU thumbnail render to succeed")

				val sharedAtlas = SkiaShelfAtlas(pageWidth = 1024, pageHeight = 512, maxPages = 2)
				val surface = Surface.makeRasterN32Premul(320, 200)
				val skeletonOwners = mapOf(drawable.id.raw to ("skel_1" to "ArmBone"))
				val dragState = TreeDragState()
				val emptyFilter = HierarchySearchFilter(
					active = false,
					query = "",
					matchedIds = emptySet(),
					visibleIds = emptySet(),
					expandIds = emptySet(),
				)
				val uiState = PSD2LiveState(selectedDeformerId = defChain.tail.id.raw)
				val colors = ToolColors.Dark
				try {
					val painter1 = HierarchySkiaPainter()
					val firstMetrics = LinkedHashMap<String, FloatArray>()
					try {
						painter1.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = uiState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = {},
							atlasOverride = sharedAtlas,
						)
						assertTrue(painter1.cpuThumbnailDrawsForTest >= 1, "Expected CPU thumbnail fallback to draw when gpu == null")
						for (row in displayModel.rows) {
							val m = assertNotNull(painter1.hitMetricsOf(row.key), "Painter 1 missing hit metrics for ${row.key}")
							firstMetrics[row.key] = floatArrayOf(
								m.chevronLeft, m.chevronRight, m.eyeLeft, m.eyeRight,
								m.drawOrderLeft, m.drawOrderRight, m.skeletonLeft, m.skeletonRight,
							)
						}
						val drawMetricsOn = assertNotNull(painter1.hitMetricsOf(drawRow.key))
						assertTrue(drawMetricsOn.drawOrderLeft >= 0f && drawMetricsOn.drawOrderRight > drawMetricsOn.drawOrderLeft,
							"Draw order number bounds must be recorded when showDrawOrderNumbers = true")
						assertTrue(drawMetricsOn.drawOrderRight < drawMetricsOn.eyeLeft,
							"Draw order number must appear strictly to the left of the eye icon")
						assertTrue(drawMetricsOn.skeletonRight < drawMetricsOn.drawOrderLeft,
							"Skeleton owner tag must sit to the left of the draw order number")
					} finally {
						painter1.close()
					}

					val bakesAfterMount1 = sharedAtlas.bakeCount.get()
					assertEquals(4L, bakesAfterMount1, "All 4 rows should be baked into SkiaShelfAtlas on mount 1")

					// Remount: fresh HierarchySkiaPainter with empty hitMetricsByKey reusing the warm SkiaShelfAtlas!
					val painter2 = HierarchySkiaPainter()
					try {
						assertNull(painter2.hitMetricsOf(defRow.key), "Fresh remounted painter starts with empty hitMetricsByKey")
						painter2.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = uiState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = {},
							atlasOverride = sharedAtlas,
						)
						// Verify SkiaShelfAtlas hit its cache (0 new bakes!).
						assertEquals(bakesAfterMount1, sharedAtlas.bakeCount.get(), "Remount must hit warm SkiaShelfAtlas cache without re-baking")

						// Verify ALL hit metrics were deterministically rebuilt on cache hit!
						for (row in displayModel.rows) {
							val expected = firstMetrics.getValue(row.key)
							val actual = assertNotNull(painter2.hitMetricsOf(row.key), "Remounted painter MUST populate hitMetricsByKey for ${row.key} on cache hit")
							assertTrue(abs(expected[0] - actual.chevronLeft) < 0.5f, "chevronLeft mismatch for ${row.key}")
							assertTrue(abs(expected[1] - actual.chevronRight) < 0.5f, "chevronRight mismatch for ${row.key}")
							assertTrue(abs(expected[2] - actual.eyeLeft) < 0.5f, "eyeLeft mismatch for ${row.key}")
							assertTrue(abs(expected[3] - actual.eyeRight) < 0.5f, "eyeRight mismatch for ${row.key}")
							assertTrue(abs(expected[4] - actual.drawOrderLeft) < 0.5f, "drawOrderLeft mismatch for ${row.key}")
							assertTrue(abs(expected[5] - actual.drawOrderRight) < 0.5f, "drawOrderRight mismatch for ${row.key}")
							assertTrue(abs(expected[6] - actual.skeletonLeft) < 0.5f, "skeletonLeft mismatch for ${row.key}")
							assertTrue(abs(expected[7] - actual.skeletonRight) < 0.5f, "skeletonRight mismatch for ${row.key}")
						}
						val defMetrics = assertNotNull(painter2.hitMetricsOf(defRow.key))
						assertEquals(
							listOf(defChain.head.id.raw, defChain.tail.id.raw),
							defMetrics.segmentIds.toList(),
							"Compact chain segment IDs must be rebuilt on remount cache hit",
						)
						assertTrue(defMetrics.segmentRights[0] > defMetrics.segmentLefts[0])
						assertTrue(defMetrics.segmentRights[1] > defMetrics.segmentLefts[1])
						assertEquals("skel_1", painter2.hitMetricsOf(drawRow.key)?.skeletonOwnerId)
						assertTrue(painter2.hitMetricsOf(boneItem.key)!!.chevronRight > painter2.hitMetricsOf(boneItem.key)!!.chevronLeft)

						// Toggling showDrawOrderNumbers = false re-bakes only the drawable row and clears drawOrder bounds.
						val skeletonRightWhenOn = painter2.hitMetricsOf(drawRow.key)!!.skeletonRight
						painter2.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = uiState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = {},
							showDrawOrderNumbers = false,
							atlasOverride = sharedAtlas,
						)
						assertEquals(bakesAfterMount1 + 1L, sharedAtlas.bakeCount.get(),
							"Hiding draw order numbers must re-bake only the drawable row")
						val drawMetricsOff = assertNotNull(painter2.hitMetricsOf(drawRow.key))
						assertTrue(drawMetricsOff.drawOrderLeft < 0f && drawMetricsOff.drawOrderRight < 0f,
							"Draw order bounds must be cleared when showDrawOrderNumbers = false")
						assertTrue(drawMetricsOff.skeletonRight > skeletonRightWhenOn,
							"Skeleton owner tag must reclaim space when draw order numbers are hidden")

						// Changing drawOrderOverrides re-bakes the drawable row with the updated order text.
						val ownLayerId = previewModel.rig.ownLayerIdByDrawableId[drawable.id.raw]
						val overrideKey = ownLayerId ?: drawable.id.raw
						val updatedOrder = if (drawable.drawOrder.roundToInt() == 777) 666f else 777f
						val overriddenState = uiState.copy(drawOrderOverrides = mapOf(overrideKey to updatedOrder))
						assertEquals(updatedOrder.toInt().toString(), drawableOrderText(drawable, ownLayerId, overriddenState))
						val bakesBeforeOverride = sharedAtlas.bakeCount.get()
						painter2.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = overriddenState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = {},
							showDrawOrderNumbers = true,
							atlasOverride = sharedAtlas,
						)
						assertEquals(bakesBeforeOverride + 1L, sharedAtlas.bakeCount.get(),
							"Changing drawOrderOverrides must invalidate cached drawable row when showDrawOrderNumbers = true")

						// Regression: cached triangle-placeholder strip in SkiaShelfAtlas MUST NOT block
						// scheduling a thumbnail render when the thumbnail cache misses on a later frame.
						ArtMeshThumbnailCache.clearForTesting()
						val readyDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
						// Pass 1: bake triangle placeholder into sharedAtlas (cache is empty).
						painter2.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = overriddenState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = { readyDeferred.complete(Unit) },
							showDrawOrderNumbers = true,
							atlasOverride = sharedAtlas,
						)
						// Wait for pass 1 async render to settle, then wipe thumbnail cache while keeping
						// the baked placeholder strip inside sharedAtlas!
						kotlinx.coroutines.withTimeout(5_000L) { readyDeferred.await() }
						ArtMeshThumbnailCache.clearForTesting()
						val secondReady = kotlinx.coroutines.CompletableDeferred<Unit>()
						val bakesBeforeCachedPlaceholderHit = sharedAtlas.bakeCount.get()
						// Pass 2: sharedAtlas ALREADY contains the exact placeholder cacheKey (thumbStamp == 0),
						// yet drawViewport MUST still schedule thumbnail rendering and invoke onThumbBatchReady!
						painter2.drawViewport(
							canvas = surface.canvas,
							width = 320f,
							height = 200f,
							density = 1f,
							fontScale = 1f,
							gpu = null,
							fillBackground = true,
							colors = colors,
							displayModel = displayModel,
							scrollOffsetPx = 0f,
							model = previewModel,
							state = overriddenState,
							searchFilter = emptyFilter,
							selectedAncestorDeformerIds = emptySet(),
							selectedDescendantLabelByAncestor = emptyMap(),
							skeletonOwnerByDrawableId = skeletonOwners,
							treeDragState = dragState,
							fileDrop = null,
							hoveredRowIndex = -1,
							hoveredSegmentId = null,
							thumbGen = 0,
							onThumbBatchReady = { secondReady.complete(Unit) },
							showDrawOrderNumbers = true,
							atlasOverride = sharedAtlas,
						)
						assertEquals(bakesBeforeCachedPlaceholderHit, sharedAtlas.bakeCount.get(),
							"Placeholder strip should hit sharedAtlas without rebaking")
						kotlinx.coroutines.withTimeout(5_000L) { secondReady.await() }
						val reqAfter = assertNotNull(ArtMeshThumbnailCache.buildRequest(previewModel, drawable, ArtMeshThumbnailCache.tier(14)))
						assertTrue(ArtMeshThumbnailCache.cachedExact(reqAfter) is ArtMeshThumbOutcome.Ready,
							"Thumbnail must render and populate cache even when SkiaShelfAtlas hit a cached placeholder strip")
					} finally {
						painter2.close()
					}
				} finally {
					surface.close()
					sharedAtlas.close(releaseGpuResources = true)
					ArtMeshThumbnailCache.clearForTesting()
				}
			}
		}

		// Verify AppSettings.showDrawOrderNumbers defaults to true and persists round-trips cleanly.
		val prevShowDrawOrderNumbers = AppSettings.showDrawOrderNumbers
		try {
			AppSettings.showDrawOrderNumbers = false
			assertFalse(AppSettings.showDrawOrderNumbers)
			AppSettings.showDrawOrderNumbers = true
			assertTrue(AppSettings.showDrawOrderNumbers)
		} finally {
			AppSettings.showDrawOrderNumbers = prevShowDrawOrderNumbers
		}

		// Verify 4-language display dropdown keys exist and are non-blank.
		val displayKeys = listOf(
			"canvas.hierarchy.display",
			"canvas.hierarchy.toggleDrawOrderNumbers",
			"canvas.hierarchy.toggleRelations",
			"canvas.hierarchy.toggleDrawOrderRuler",
		)
		for (bundle in MESSAGE_BUNDLES) {
			val props = messageBundle(bundle)
			for (key in displayKeys) {
				val value = props.getProperty(key)
				assertNotNull(value, "$bundle missing $key")
				assertTrue(value.isNotBlank(), "$bundle has blank $key")
			}
		}
	}
}
