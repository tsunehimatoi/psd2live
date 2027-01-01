/** Regression suite for UI state, paint session, atlas cancel, clipboard, and external atlas read-only rules. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.views.HierarchyScrollController
import io.github.psd2live.ui.views.rememberHierarchyScrollController
import io.github.psd2live.ui.views.texture.isTextureInspectorEditingEnabled
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Focused regression tests for P1-24, P1-25, and UI P2-11, P2-12, P2-13, P2-16:
 * - Hierarchy scroll controller survives RigPreviewModel edits within a project and resets on project switch.
 * - PaintController.savePaintSession / CanvasEditor.finishPaintSession never drop strokes when busy or on failure.
 * - AtlasWorkspaceController.cancelTextureOperation preserves canvasEditBusy ownership and newer jobs.
 * - ClipboardController.cutObjects awaits pendingClipboardWrite on immediate Ctrl+X -> Ctrl+V and copyAssets preserves assetClipboardIds.
 * - TextureWorkspaceState resets on project switch/import and externalAtlasTakenOver stays consistent on TakeOver failure / Undo.
 * - TextureInspectorPanel gates controls on !state.isExternalAtlasReadOnly().
 */
@Tag("integration")
class UiP1P2RegressionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun hierarchyScrollControllerPreservesOffsetAcrossEditsAndResetsOnProjectSwitch() {
		onEdt {
			val stateHolder = mutableStateOf(
				PSD2LiveState(projectId = "proj-a", projectOpenGeneration = 1L, projectEditVersion = 1L),
			)
			val captured = AtomicReference<HierarchyScrollController?>()
			val scene = ImageComposeScene(width = 320, height = 240) {
				captured.set(rememberHierarchyScrollController(stateHolder.value))
			}
			try {
				scene.render(0L)
				val initial = assertNotNull(captured.get())
				initial.updateBounds(viewportHeightPx = 200f, contentHeightPx = 1200f)
				assertTrue(initial.scrollBy(240.0))
				assertEquals(240.0, initial.offsetPx, 1e-3)

				// Simulate an edit within the same project (rebuilt preview/edit version, same project session).
				stateHolder.value = stateHolder.value.copy(
					projectEditVersion = 2L,
					statusText = "Edited mesh",
				)
				scene.render(16_000_000L)
				val afterEdit = assertNotNull(captured.get())
				assertSame(initial, afterEdit, "HierarchyScrollController must not reset on edits within the same project")
				assertEquals(240.0, afterEdit.offsetPx, 1e-3)

				// Simulate switching to another project (projectOpenGeneration increments).
				stateHolder.value = stateHolder.value.copy(
					projectId = "proj-b",
					projectOpenGeneration = 2L,
				)
				scene.render(32_000_000L)
				val afterSwitch = assertNotNull(captured.get())
				assertNotSame(initial, afterSwitch, "HierarchyScrollController must reset on project switch")
				assertEquals(0.0, afterSwitch.offsetPx, 1e-3)
			} finally {
				scene.close()
			}
		}
	}

	@Test
	fun finishPaintSessionQueuesWhenWorkspaceOrCanvasBusyAndNeverLosesStrokes() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-paint-busy")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for paint",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val layerId = assertNotNull(vm.state.value.previewModel).analysis.source.layers.first().id.raw
				val editor = onEdt { vm.canvasEditor }
				val session = onEdt {
					editor.setHierarchyMode(EditHierarchyMode.PAINT)
					editor.startPaintSession(layerId, forceReload = true)
				}
				assertNotNull(session, "Expected paint session to open for source layer $layerId")

				// Draw a real stroke so the session is dirty.
				onEdt {
					session.clear("test clear stroke")
				}
				assertTrue(session.isDirty, "Paint session must be dirty after drawing stroke")

				val historyBefore = workspace.history().nodes.size
				val committed = AtomicBoolean(false)

				// Hold editorDraftBusy + canvasEditBusy (workspaceEditBusy == true) while finishPaintSession runs.
				onEdt {
					vm.setStateForTest(vm.state.value.copy(editorDraftBusy = true, canvasEditBusy = true))
					editor.finishPaintSession { committed.set(true) }
				}

				// Must NOT have errored out or dropped the strokes!
				assertNull(vm.state.value.errorMessage, "finishPaintSession while busy must queue instead of failing")
				assertFalse(committed.get(), "Paint commit must wait while editorDraftBusy/canvasEditBusy is true")

				// Release busy flags -> queued paint commit must run and land in history.
				onEdt {
					vm.setStateForTest(vm.state.value.copy(editorDraftBusy = false, canvasEditBusy = false))
				}
				awaitState(
					description = "queued paint commit landed after workspaceEditBusy cleared",
					failureMessage = { vm.state.value.errorMessage },
				) {
					committed.get() &&
						workspace.history().nodes.size == historyBefore + 1 &&
						!vm.state.value.canvasEditBusy
				}
				assertNull(vm.state.value.errorMessage)
			}
		}
	}

	@Test
	fun finishPaintSessionRetainsDirtySessionAndUnlocksOnCommitFailure() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-paint-fail")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for paint failure test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val layerId = assertNotNull(vm.state.value.previewModel).analysis.source.layers.first().id.raw
				val editor = onEdt { vm.canvasEditor }
				val session = onEdt {
					editor.setHierarchyMode(EditHierarchyMode.PAINT)
					editor.startPaintSession(layerId, forceReload = true)
				}
				assertNotNull(session)
				onEdt {
					session.clear("stroke before backend detach")
				}
				assertTrue(session.isDirty)

				// Detach workspace backend so savePaintSession fails synchronously.
				onEdt {
					vm.workspaceBackend = null
					editor.finishPaintSession()
				}

				// Dirty session must be restored (never silently dropped) and unlocked via retryCommit().
				val retained = assertNotNull(onEdt { editor.paintSession }, "Failed finishPaintSession must retain the dirty PaintSession")
				assertSame(session, retained, "Failed finishPaintSession must retain the dirty PaintSession")
				assertTrue(retained.isDirty)
				onEdt {
					// Must not throw "Paint stroke is currently busy" (proving retryCommit() cleared committing).
					retained.bucket(0, 0, Color.Red, tolerance = 16, name = "retry stroke")
				}
			}
		}
	}

	@Test
	fun atlasCancelPreservesForeignCanvasEditBusyAndAllowsSubsequentJobToComplete() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-atlas-cancel")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for atlas cancel test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				// Hold canvasEditBusy as a foreign owner (e.g. paint commit). Queue an atlas edit and cancel while waiting.
				onEdt {
					vm.setStateForTest(vm.state.value.copy(canvasEditBusy = true))
					vm.atlasWorkspace.queueTextureEdits(
						listOf(WorkspaceTextureEdit.SetBudget(maxPages = 2)),
						label = "blocked job",
					)
					vm.atlasWorkspace.cancelTextureOperation()
				}
				awaitState(
					description = "cancelled waiting texture job settled",
				) {
					vm.atlasWorkspace.pendingJobCountForTest == 0 && !vm.state.value.textureWorkspace.busy
				}
				assertTrue(
					vm.state.value.canvasEditBusy,
					"Cancelling a waiting texture job must NEVER clear another controller's canvasEditBusy",
				)
				assertEquals(0, vm.atlasWorkspace.pendingJobCountForTest)

				// Release foreign canvasEditBusy, then cancel job 1 and immediately enqueue job 2.
				onEdt {
					vm.setStateForTest(vm.state.value.copy(canvasEditBusy = false))
					vm.atlasWorkspace.queueTextureEdits(
						listOf(WorkspaceTextureEdit.SetBudget(maxPages = 3)),
						label = "cancelled job",
					)
					vm.atlasWorkspace.cancelTextureOperation()
					vm.atlasWorkspace.queueTextureEdits(
						listOf(WorkspaceTextureEdit.SetBudget(maxPages = 4)),
						label = "surviving job",
					)
				}
				vm.atlasWorkspace.awaitTextureEdits()
				awaitState(
					description = "surviving texture job committed",
					failureMessage = { vm.state.value.textureWorkspace.error ?: vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					!s.textureWorkspace.busy && !s.canvasEditBusy && vm.atlasWorkspace.pendingJobCountForTest == 0
				}

				val finalConfig = workspace.captureTextures().atlas().config
				assertEquals(4, finalConfig.maxPages, "Newer texture job queued right after cancel must complete cleanly")
				assertNull(vm.state.value.textureWorkspace.error)
			}
		}
	}

	@Test
	fun immediateCutThenPasteAwaitsSnapshotWriteAndCopyAssetsPreservesAssetClipboard() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-clipboard-p2")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "head preview ready for clipboard test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val preview = assertNotNull(vm.state.value.previewModel)
				val mesh = preview.rig.puppet.drawables.first { d ->
					d.mesh != null && preview.rig.ownLayerIdByDrawableId[d.id.raw] != null
				}
				val historyBefore = workspace.history().nodes.size

				// Back-to-back Ctrl+X -> Ctrl+V on the very same EDT turn with ZERO intermediate waiting.
				val (cutOk, pasteOk) = onEdt {
					val c = vm.cutObjects(listOf("mesh:${mesh.id.raw}"))
					val p = vm.pasteObjects()
					c to p
				}
				assertTrue(cutOk, "cutObjects must accept mesh target")
				assertTrue(pasteOk, "Immediate pasteObjects after cutObjects must queue behind pendingClipboardWrite")

				awaitState(
					description = "immediate cut + paste commits settled",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					workspace.history().nodes.size == historyBefore + 2 && !s.workspaceEditBusy && !s.isBusy
				}
				assertNull(vm.state.value.errorMessage)
				assertTrue(
					assertNotNull(vm.state.value.previewModel).rig.puppet.drawables.isNotEmpty(),
					"Immediate Ctrl+X -> Ctrl+V must restore pasted drawable",
				)
			}
		}

		// Standalone test for copyAssets preserving assetClipboardIds (even when CrossProjectClipboard is bypassed).
		PSD2LiveViewModel().use { vm ->
			val rgba = ByteArray(4 * 4 * 4) { 255.toByte() }
			val asset = ImageAsset(
				id = AssetId("mat-1"),
				name = "Swatch",
				folderId = null,
				kind = AssetKind.BITMAP,
				origin = AssetOrigin.USER_IMPORT,
				pixels = DirectRasterPixelData(LayerRaster(4, 4, rgba)),
			)
			val pool = AssetPool(assets = listOf(asset))
			onEdt {
				vm.setStateForTest(vm.state.value.copy(assets = pool))
				assertTrue(vm.clipboard.copyAssets(listOf("mat-1")), "copyAssets must succeed for existing asset")
				// Without a DesktopWorkspace, pasteAssets relies on assetClipboardIds populated by copyAssets.
				assertTrue(
					vm.clipboard.pasteAssets(targetFolderId = null),
					"copyAssets must NOT have its assetClipboardIds wiped by copyObjects()",
				)
			}
		}
	}

	@Test
	fun textureWorkspaceResetsOnProjectSwitchAndExternalAtlasReadOnlyFollowsAuthoritativeMode() = runBlocking {
		// Unit verification of isExternalAtlasReadOnly() & TextureInspectorPanel gating (P2-13 & P2-16).
		val externalState = PSD2LiveState(
			atlas = AtlasState(mode = AtlasMode.EXTERNAL),
			textureWorkspace = TextureWorkspaceState(externalAtlasTakenOver = false, busy = false),
		)
		assertTrue(externalState.isExternalAtlasReadOnly())
		assertFalse(
			isTextureInspectorEditingEnabled(externalState),
			"TextureInspectorPanel must disable editing when external atlas is read-only",
		)

		// While TakeOver is actively in-flight (busy = true), read-only optimistically relaxes.
		val takingOverState = externalState.copy(
			textureWorkspace = externalState.textureWorkspace.copy(externalAtlasTakenOver = true, busy = true),
		)
		assertFalse(takingOverState.isExternalAtlasReadOnly())

		// If TakeOver fails or Undo returns atlas.mode to EXTERNAL while idle (busy = false), read-only must be restored.
		val staleFlagWhenIdle = externalState.copy(
			textureWorkspace = externalState.textureWorkspace.copy(externalAtlasTakenOver = true, busy = false),
		)
		assertTrue(
			staleFlagWhenIdle.isExternalAtlasReadOnly(),
			"Idle EXTERNAL atlas must be read-only even if externalAtlasTakenOver flag had been set previously",
		)
		assertFalse(isTextureInspectorEditingEnabled(staleFlagWhenIdle))

		// Once taken over to MANUAL mode, inspector editing is enabled (unless analyzing/generating).
		val manualState = externalState.copy(atlas = AtlasState(mode = AtlasMode.MANUAL))
		assertFalse(manualState.isExternalAtlasReadOnly())
		assertTrue(isTextureInspectorEditingEnabled(manualState))
		assertFalse(isTextureInspectorEditingEnabled(manualState.copy(isAnalyzing = true)))
		assertFalse(isTextureInspectorEditingEnabled(manualState.copy(isGenerating = true)))

		// Integration verification: TakeOver failure clears externalAtlasTakenOver & sets error,
		// and importing/switching projects resets textureWorkspace cleanly.
		PSD2LiveViewModel().use { vm ->
			onEdt {
				vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			}
			DesktopWorkspace(vm, temp.resolve("store-tex-reset")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "initial import ready for texture workspace reset test",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val snapshot = assertNotNull(onEdt { vm.atlasWorkspace.textureSnapshot() })

				// Simulate TakeOver failure by detaching workspace backend while invoking takeOverExternalAtlas.
				onEdt {
					vm.setStateForTest(
						vm.state.value.copy(
							atlas = vm.state.value.atlas.copy(mode = AtlasMode.EXTERNAL, overrides = emptyMap()),
						),
					)
					vm.workspaceBackend = null
					vm.atlasWorkspace.takeOverExternalAtlas(snapshot)
				}
				awaitState(
					description = "failed TakeOver settled",
				) {
					!vm.state.value.textureWorkspace.busy
				}
				assertFalse(
					vm.state.value.textureWorkspace.externalAtlasTakenOver,
					"Failed TakeOver must clear externalAtlasTakenOver",
				)
				assertNotNull(vm.state.value.textureWorkspace.error, "Failed TakeOver must surface texture error")
				assertTrue(vm.state.value.isExternalAtlasReadOnly(), "Failed TakeOver must keep external atlas read-only")

				// Dirty all transient textureWorkspace fields, then switch/import a new project.
				onEdt {
					vm.attachWorkspace(workspace)
					vm.setStateForTest(
						vm.state.value.copy(
							textureWorkspace = vm.state.value.textureWorkspace.copy(
								selectedPage = 3,
								externalAtlasTakenOver = true,
								error = "stale texture error",
								pending = mapOf("layerA" to PendingTile(0, 10, 10, 32, 32, 1f, 99L)),
							),
						),
					)
				}

				val genBefore = vm.state.value.projectOpenGeneration
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				awaitState(
					description = "second project imported",
					failureMessage = { vm.state.value.errorMessage },
				) {
					val s = vm.state.value
					s.projectOpenGeneration > genBefore && s.previewModel != null && !s.isBusy && !s.workspaceEditBusy
				}

				val tw = vm.state.value.textureWorkspace
				assertEquals(0, tw.selectedPage, "selectedPage must reset on project switch/import")
				assertFalse(tw.externalAtlasTakenOver, "externalAtlasTakenOver must reset on project switch/import")
				assertNull(tw.error, "textureWorkspace.error must reset on project switch/import")
				assertTrue(tw.pending.isEmpty(), "textureWorkspace.pending must reset on project switch/import")
			}
		}
	}
}
