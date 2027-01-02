/** Verifies that the operations which answer an edit in short form publish every field of that answer. */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EditResultContractTest {
	@TempDir lateinit var temp: Path

	/** An answer with `changed` is a [compact] one, which reports the geometry it checked too. */
	@Test
	fun everyShortAnswerMayReportTheGeometryOfItsEdit() = withHost { _, operations ->
		val missing = operations.registry.definitions().filter { it.kind == WorkspaceOperationKind.DOCUMENT }.filter { definition ->
			val fields = (definition.jobResultSchema ?: definition.resultSchema)?.get("properties")?.jsonObject?.keys.orEmpty()
			"changed" in fields && "geometry_diagnostics" !in fields
		}
		assertEquals(emptyList(), missing.map { it.id })
	}

	@Test
	fun anObjectEditThatMovesGeometryAnswersWithItsResult() = withHost { host, operations ->
		host.importPsd(Characters.headPsd(temp).toString(), discardUnsaved = true)
		suspend fun edit(operation: String, request: JsonObjectBuilder.() -> Unit): JsonObject =
			operations.registry.invoke(operation, buildJsonObject {
				put("state", host.stateToken()); put("project_id", host.snapshot().projectId); put("request_id", operation); request()
			}, WorkspaceOperationContext(MutationAuthor.AGENT)).data
		val (first, second) = host.runtime.capture().model.rig.puppet.drawables.filter { it.mesh != null }.map { it.id.raw }

		for ((answer, field) in listOf(
			edit("object_paste") { putJsonArray("sources") { add("mesh:$first") } } to "ids",
			edit("mesh_duplicate") { put("source", "mesh:$first"); putJsonArray("targets") { add("mesh:$second") } } to "targets",
			edit("object_convert_id") { putJsonArray("renames") { addJsonObject { put("target", "mesh:$first"); put("id", "Renamed") } } } to "ids",
			edit("object_rename") { put("field", "id"); put("find", "Renamed"); put("replace", "Again") } to "renamed",
		)) assertTrue(field in answer && "geometry_diagnostics" in answer, answer.toString())
	}

	private fun withHost(check: suspend (WorkspaceHost<*>, WorkspaceOperations) -> Unit) = runBlocking {
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("store")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { check(host, it) }
			}
		}
	}
}
