/**
 * End-to-end ViewModel and workspace regression tests for atomic cut/paste of meshes and deformers,
 * rapid atlas drag convergence, and purging unused assets.
 */
package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.testing.onEdt
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end ViewModel + DesktopWorkspace regression tests for:
 * 1. Live `cutObjects` on BOTH ArtMesh AND Warp/Rotation deformers + immediate self-contained `pasteObjects` restore.
 * 2. Rapid drag-out + drag-back in `AtlasWorkspaceController.placeTextureTiles` converging to the final spot without snapping back.
 * 3. Atomic `purgeUnusedAssets` via `PSD2LiveViewModel` removing unreferenced assets while preserving referenced ones.
 */
@Tag("integration")
class ClipboardAndAtlasDragRegressionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun cutObjectsRemovesArtMeshAndDeformerAtomicallyAndPasteRestoresBoth() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-cut")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "initial head preview ready",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val initialPreview = assertNotNull(vm.state.value.previewModel)
				val puppetBefore = initialPreview.rig.puppet
				val meshTarget = puppetBefore.drawables.first { d ->
					d.mesh != null && initialPreview.rig.ownLayerIdByDrawableId[d.id.raw] != null
				}
				val deformerTarget = puppetBefore.deformers.firstOrNull()
				assertNotNull(deformerTarget, "Expected generated head rig to have at least one deformer")
				val defKind = if (deformerTarget is Deformer.Warp) "warp" else "rotation"
				val targets = listOf("mesh:${meshTarget.id.raw}", "$defKind:${deformerTarget.id.raw}")
				val historyBeforeCut = workspace.history().nodes.size

				val cutAccepted = onEdt { vm.cutObjects(targets) }
				assertTrue(cutAccepted, "cutObjects must accept valid mesh + deformer selection")

				awaitState(
					description = "cutObjects commit completed",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					workspace.history().nodes.size == historyBeforeCut + 1 &&
						!s.workspaceEditBusy && !s.isBusy &&
						s.previewModel?.rig?.puppet?.deformers?.none { it.id == deformerTarget.id } == true
				}
				assertNull(vm.state.value.errorMessage, "cutObjects must succeed with zero errors")
				val afterCutPuppet = assertNotNull(vm.state.value.previewModel).rig.puppet
				assertTrue(afterCutPuppet.drawables.none { it.id == meshTarget.id }, "Cut ArtMesh must be removed")
				assertTrue(afterCutPuppet.deformers.none { it.id == deformerTarget.id }, "Cut deformer must be removed")

				// Immediate Paste restores from the self-contained snapshot even though originals are deleted!
				val historyBeforePaste = workspace.history().nodes.size
				val pasteAccepted = onEdt { vm.pasteObjects() }
				assertTrue(pasteAccepted, "pasteObjects after cut must succeed from self-contained snapshot")

				awaitState(
					description = "pasteObjects after cut completed",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					workspace.history().nodes.size == historyBeforePaste + 1 &&
						!s.workspaceEditBusy && !s.isBusy
				}
				assertNull(vm.state.value.errorMessage)
				val afterPastePuppet = assertNotNull(vm.state.value.previewModel).rig.puppet
				assertTrue(
					afterPastePuppet.drawables.size > afterCutPuppet.drawables.size,
					"Paste after Cut must restore the cut ArtMesh",
				)
				assertTrue(
					afterPastePuppet.deformers.size > afterCutPuppet.deformers.size,
					"Paste after Cut must restore the cut deformer",
				)
			}
		}
	}

	@Test
	fun rapidDragOutAndDragBackConvergesToOriginalCoordinatesWithoutSnapping() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-drag")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for atlas drag",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val snapshot = assertNotNull(onEdt { vm.atlasWorkspace.textureSnapshot() })
				val tile = snapshot.atlas.tiles.first()
				val page = snapshot.atlas.pages[tile.page]
				// Find a guaranteed free destination away from (tile.x, tile.y) on the same page.
				val moved = (page.width - tile.width - 8 downTo 8 step 16).firstNotNullOfOrNull { x ->
					(page.height - tile.height - 8 downTo 8 step 16).firstNotNullOfOrNull { y ->
						if (x == tile.x && y == tile.y) null
						else {
							val candidate = tile.copy(x = x, y = y)
							if (!vm.atlasWorkspace.texturePlacementCollides(snapshot, mapOf(tile.layerId to candidate))) candidate else null
						}
					}
				}
				assertNotNull(moved, "Expected a free destination spot on 512x512 atlas page")

				// Enqueue Drag 1 (out to moved) and IMMEDIATELY Drag 2 (back to original) using the same pre-commit snapshot!
				val acceptedOut = onEdt { vm.atlasWorkspace.placeTextureTiles(snapshot, mapOf(tile.layerId to moved)) }
				assertTrue(acceptedOut, "First drag out must be accepted")
				val acceptedBack = onEdt { vm.atlasWorkspace.placeTextureTiles(snapshot, mapOf(tile.layerId to tile)) }
				assertTrue(acceptedBack, "Immediate drag back while first batch is pending must be accepted")

				vm.atlasWorkspace.awaitTextureEdits()
				awaitState(
					description = "atlas drag batches settled",
					failureMessage = { vm.state.value.textureWorkspace.error ?: vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					!s.textureWorkspace.busy && !s.canvasEditBusy && !s.workspaceEditBusy
				}

				val finalTile = workspace.captureTextures().atlas().tiles.single { it.layerId == tile.layerId }
				assertEquals(tile.x, finalTile.x, "Rapid drag-out + drag-back must converge back to original X")
				assertEquals(tile.y, finalTile.y, "Rapid drag-out + drag-back must converge back to original Y")
			}
		}
	}

	@Test
	fun purgeUnusedAssetsRemovesOnlyUnreferencedAssetsAtomically() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-purge")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for purge",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				// Import one standalone unused PNG material into the AssetPool.
				val unusedPng = temp.resolve("unused_swatch.png")
				val rgba = ByteArray(16 * 16 * 4) { idx -> if (idx % 4 == 3) 255.toByte() else 120 }
				Files.write(unusedPng, PngCodec.write(RasterImage(16, 16, rgba)))
				val countBeforeImport = vm.state.value.assets.assets.size
				onEdt { vm.importMaterials(listOf(unusedPng), folderId = null) }
				awaitState(
					description = "unused material imported",
					failureMessage = { vm.state.value.errorMessage },
				) {
					!vm.state.value.workspaceEditBusy && vm.state.value.assets.assets.size == countBeforeImport + 1
				}

				val importedId = vm.state.value.assets.assets.single { it.name.contains("unused_swatch") }.id
				val historyBeforePurge = workspace.history().nodes.size
				onEdt { vm.purgeUnusedAssets() }
				awaitState(
					description = "purgeUnusedAssets committed",
					failureMessage = { vm.state.value.errorMessage },
				) {
					workspace.history().nodes.size == historyBeforePurge + 1 && !vm.state.value.workspaceEditBusy
				}

				assertNull(vm.state.value.errorMessage)
				assertNull(vm.state.value.assets.asset(importedId), "Unreferenced asset must be purged")
				assertEquals(countBeforeImport, vm.state.value.assets.assets.size, "Referenced layer assets must stay intact")
				assertFalse(WorkspaceMaterialEdits.PURGE_UNUSED.isBlank())
			}
		}
	}
}
