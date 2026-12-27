package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceMaterialStaging
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("integration")
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ReferenceOpacityTest {
	@TempDir lateinit var temp: Path

	@Test fun aScrubPreviewsWithoutHistoryAndCommitsOnlyItsFinalValue() = runBlocking {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("workspace")).use { workspace ->
					vm.attachWorkspace(workspace)
					workspace.createLayoutProject(32, 32, discardUnsaved = true)
					val disc = Characters.disc(Files.createDirectories(temp.resolve("mat")), size = 8)
					val staged = WorkspaceMaterialStaging.stage(WorkspaceMaterialFiles.read(listOf(disc)))
					workspace.applyDocumentEdits(
						workspace.snapshot().state,
						"Add material",
						listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD, buildJsonObject { put("staging", staged) })),
						MutationAuthor.USER,
					)
					val material = vm.state.value.layout.materials.items.first().id
					workspace.applyDocumentEdits(
						workspace.snapshot().state,
						"Reference",
						listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD_REFERENCE, buildJsonObject { put("material_id", material) })),
						MutationAuthor.USER,
					)
					val before = assertNotNull(vm.state.value.historySnapshot)
					val reference = vm.state.value.layout.references.single()
					for (value in listOf(0f, 0.12f, 0.37f, 0.63f)) {
						vm.previewReferenceOpacity(reference.id, value)
						assertEquals(ReferenceOpacityDraft(ReferenceTarget.Image(reference.id), value), vm.referenceOpacityDraft.value)
						assertEquals(reference.opacity, vm.state.value.layout.references.single().opacity)
						assertEquals(before.nodes.size, vm.state.value.historySnapshot?.nodes?.size)
					}
					vm.commitReferenceOpacity(reference.id, 0.63f)
					awaitState(
						description = "reference opacity commit",
						timeoutMs = 10_000L,
						failureMessage = { vm.state.value.errorMessage },
					) { vm.referenceOpacityDraft.value == null && !vm.state.value.workspaceEditBusy }
					assertEquals(0.63f, vm.state.value.layout.references.single().opacity)
					val after = assertNotNull(vm.state.value.historySnapshot)
					assertEquals(before.nodes.size + 1, after.nodes.size)
					workspace.checkoutHistory(before.headNodeId, MutationAuthor.USER)
					assertEquals(reference.opacity, vm.state.value.layout.references.single().opacity)
					workspace.checkoutHistory(after.headNodeId, MutationAuthor.USER)
					assertEquals(0.63f, vm.state.value.layout.references.single().opacity)

					// Failure clears transient feedback too, without publishing a history node.
					vm.previewReferenceOpacity("missing", 0.4f)
					vm.commitReferenceOpacity("missing", 0.4f)
					awaitState(
						description = "failed reference opacity commit to settle",
						timeoutMs = 10_000L,
					) { vm.referenceOpacityDraft.value == null && !vm.state.value.workspaceEditBusy }
					assertNotNull(vm.state.value.errorMessage)
					assertEquals(after.nodes.size, vm.state.value.historySnapshot?.nodes?.size)
				}
			}
		}
	}
}
