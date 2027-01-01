/** Verifies material hierarchy drop placement commands and open-field suppression. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MaterialHierarchyAndReferenceTest {
	private class RecordingDocumentPort : WorkspaceDocumentPort {
		val batches = mutableListOf<List<WorkspaceDocumentOperation>>()

		override suspend fun applyDocumentEdits(
			state: String,
			summary: String,
			edits: List<WorkspaceDocumentOperation>,
			author: MutationAuthor,
		): WorkspaceMutationResult {
			batches += edits
			return WorkspaceMutationResult(historyNodeId = "n-${batches.size}", revisionId = "r-${batches.size}", summary = summary)
		}

		override suspend fun previewDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject =
			JsonObject(emptyMap())

		override suspend fun previewRegeneration(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject =
			JsonObject(emptyMap())
	}

	@Test
	fun hierarchyDropUsesOneCommandForParentAndOrderAndRespectsOpenFields() = runBlocking {
		val port = RecordingDocumentPort()
		var fieldsOpen = false
		val actions = mutableListOf<suspend (String) -> WorkspaceMutationResult>()
		MaterialController(
			{ PSD2LiveState(recentFiles = emptyList()) },
			{ port },
			{ fieldsOpen },
			{ _, action -> actions.add(action) },
			{},
			{},
			{},
			{},
			FileDropRouter({ null }, { null }),
			{ _, _ -> },
		).use { controller ->
			controller.placeMaterialInHierarchy("mat_1", ImageLayerInsertion("DropParent", "anchor", inFront = false))
			assertEquals(1, actions.size)
			assertTrue(actions.removeAt(0)("state-1").applied)
			val op = port.batches.single().single()
			assertEquals(WorkspaceMaterialEdits.PLACE, op.operation)
			assertEquals("mat_1", op.request.getValue("material_id").jsonPrimitive.content)
			assertEquals("DropParent", op.request.getValue("parent_deformer_id").jsonPrimitive.content)
			assertEquals("anchor", op.request.getValue("anchor_layer_id").jsonPrimitive.content)
			assertEquals(false, op.request.getValue("in_front").jsonPrimitive.boolean)

			// When editor fields are open, drop placement is suppressed without submitting a command.
			fieldsOpen = true
			controller.placeMaterialInHierarchy("mat_1", ImageLayerInsertion("DropParent", "anchor", inFront = true))
			assertTrue(actions.isEmpty())
		}
	}
}
