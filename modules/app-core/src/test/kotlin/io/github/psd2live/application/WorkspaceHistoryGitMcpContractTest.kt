/**
 * Verifies strict schemas and end-to-end execution for Git-style
 * workspace history operations (branch, tag, diff, cherry-pick, squash, gc).
 */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceHistoryGitMcpContractTest {
	@TempDir
	lateinit var tempDir: Path

	@Test
	fun gitHistoryOperationsPublishStrictSchemasAndWorkEndToEnd() = runBlocking {
		val customHook = object : WorkspaceHistoryStorageHook {
			override fun inspectStats(projectFile: Path?, nodeCount: Int) = WorkspaceHistoryPackStats(
				formatVersion = 3,
				archiveSizeBytes = 1024L * nodeCount,
				packCount = 2,
				looseObjectCount = 1,
				looseRatio = 0.05,
				estimatedHistoryBytes = 2048L * nodeCount,
			)

			override fun runGcAndRepack(projectFile: Path?, reachableNodeIds: Set<String>, repack: Boolean, dryRun: Boolean) =
				WorkspaceHistoryStorageGcOutcome(reclaimedBytes = if (dryRun) 0L else 4096L, repacked = !dryRun && repack)
		}

		WorkspaceHost(HeadlessPresentation(), tempDir, historyStorageHook = customHook).use { host ->
			WorkspaceOperations(host).use { ops ->
				val registry = ops.registry
				val ctx = WorkspaceOperationContext(MutationAuthor.AGENT)

				// Verify all legacy & new Git history operation definitions are registered with strict schemas
				val expectedOps = listOf(
					"history_list",
					"history_checkpoint",
					"history_checkout",
					"history_annotation_put",
					"history_annotation_get",
					"history_annotation_delete",
					"history_log",
					"history_status",
					"history_branch",
					"history_tag",
					"history_diff",
					"history_cherry_pick",
					"history_reset",
					"history_squash",
					"history_gc",
				)
				for (id in expectedOps) {
					val def = registry.definition(id)
					assertEquals(JsonPrimitive(false), def.requestSchema["additionalProperties"], "$id requestSchema must be strict")
					assertEquals(JsonPrimitive(false), def.resultSchema["additionalProperties"], "$id resultSchema must be strict")
					if (id == "history_gc") {
						assertTrue(def.jobBacked, "history_gc must be jobBacked")
						assertNotNull(def.jobResultSchema, "history_gc must declare jobResultSchema")
					}
				}

				// Create an empty layout project so we have a real loaded workspace
				val created = host.createLayoutProject(512, 512, discardUnsaved = true)
				val projectId = requireNotNull(created.projectId)
				val initialNodeId = created.historyNodeId
				var state = requireNotNull(created.state)
				var reqSeq = 0
				suspend fun callMutating(op: String, body: JsonObject = JsonObject(emptyMap())): JsonObject =
					registry.invoke(
						op,
						JsonObject(
							body + mapOf(
								"request_id" to JsonPrimitive("req-${++reqSeq}"),
								"project_id" to JsonPrimitive(projectId),
								"state" to JsonPrimitive(state),
							),
						),
						ctx,
					).data

				// Commit 1: settings change
				val s1 = host.updateProjectSettings(state, buildJsonObject { put("atlasSize", 2048) })
				state = requireNotNull(s1.state)
				val n1 = s1.historyNodeId

				// Commit 2: explicit checkpoint (backward-compatible)
				val cp = callMutating("history_checkpoint", buildJsonObject { put("summary", "Milestone A") })
				val n2 = cp.getValue("history_node_id").jsonPrimitive.content
				state = cp.getValue("state").jsonPrimitive.content

				// Commit 3: another settings change
				val s3 = host.updateProjectSettings(state, buildJsonObject { put("meshSpacing", 64) })
				state = requireNotNull(s3.state)
				val n3 = s3.historyNodeId

				// Backward-compatible history_list
				val listed = registry.invoke("history_list", JsonObject(emptyMap()), ctx).data
				assertEquals(n3, listed.getValue("headNodeId").jsonPrimitive.content)
				assertEquals(4, listed.getValue("nodes").jsonArray.size)

				// history_status
				val status = registry.invoke("history_status", JsonObject(emptyMap()), ctx).data
				assertEquals("main", status.getValue("active_branch").jsonPrimitive.content)
				assertFalse(status.getValue("detached_head").jsonPrimitive.boolean)
				assertEquals(4, status.getValue("node_count").jsonPrimitive.int)
				assertEquals(3, status.getValue("pack_stats").jsonObject.getValue("format_version").jsonPrimitive.int)

				// history_branch: create, list
				val brCreate = callMutating(
					"history_branch",
					buildJsonObject {
						put("action", "create")
						put("name", "feature/test")
						put("target_ref", "HEAD~1")
					},
				)
				assertEquals("feature/test", brCreate.getValue("changed_branch").jsonPrimitive.content)
				assertEquals(2, brCreate.getValue("branches").jsonArray.size)

				// history_tag: create & list
				val tagCreate = callMutating(
					"history_tag",
					buildJsonObject {
						put("action", "create")
						put("name", "v1.0")
						put("target_ref", n1)
						put("message", "Atlas 2048")
					},
				)
				assertEquals("v1.0", tagCreate.getValue("changed_tag").jsonPrimitive.content)

				// history_log
				val log = registry.invoke("history_log", buildJsonObject { put("ref", "HEAD"); put("limit", 10) }, ctx).data
				assertEquals(4, log.getValue("total").jsonPrimitive.int)

				// history_diff between v1.0 and HEAD
				val diff = registry.invoke(
					"history_diff",
					buildJsonObject {
						put("from_ref", "v1.0")
						put("to_ref", "HEAD")
					},
					ctx,
				).data
				assertFalse(diff.getValue("identical").jsonPrimitive.boolean)
				assertTrue(diff.getValue("changed_settings").jsonArray.any { it.jsonPrimitive.content == "meshSpacing" })

				// history_checkout with relative ref (HEAD~2 -> n1)
				val checkedOut = callMutating("history_checkout", buildJsonObject { put("node_id", "HEAD~2") })
				assertEquals(n1, checkedOut.getValue("history_node_id").jsonPrimitive.content)
				state = checkedOut.getValue("state").jsonPrimitive.content

				// history_cherry_pick n3 (meshSpacing=64) onto current HEAD (n1)
				val picked = callMutating(
					"history_cherry_pick",
					buildJsonObject {
						put("ref", n3)
						put("summary", "Cherry-pick meshSpacing")
					},
				)
				assertTrue(picked.getValue("applied").jsonPrimitive.boolean)
				assertEquals(n3, picked.getValue("source_node_id").jsonPrimitive.content)
				state = picked.getValue("state").jsonPrimitive.content
				assertEquals(64, host.captureQueries().projectSettings().getValue("meshSpacing").jsonPrimitive.int)

				// Checkout main branch again, then squash [initialNodeId..HEAD]
				val backMain = callMutating("history_checkout", buildJsonObject { put("node_id", "main") })
				state = backMain.getValue("state").jsonPrimitive.content
				val squashed = callMutating(
					"history_squash",
					buildJsonObject {
						put("base_ref", initialNodeId)
						put("summary", "Squashed main tweaks")
					},
				)
				assertTrue(squashed.getValue("applied").jsonPrimitive.boolean)
				assertEquals(initialNodeId, squashed.getValue("base_node_id").jsonPrimitive.content)
				assertTrue(squashed.getValue("preserved_milestone_ids").jsonArray.any { it.jsonPrimitive.content == n2 })
				state = squashed.getValue("state").jsonPrimitive.content

				// history_reset back to initialNodeId
				val reset = callMutating(
					"history_reset",
					buildJsonObject {
						put("ref", initialNodeId)
					},
				)
				assertEquals(initialNodeId, reset.getValue("history_node_id").jsonPrimitive.content)
				assertEquals("main", reset.getValue("active_branch").jsonPrimitive.content)
				state = reset.getValue("state").jsonPrimitive.content

				// history_gc async job (dry_run=false, reflog_retention_days=0)
				val gcJob = callMutating(
					"history_gc",
					buildJsonObject {
						put("dry_run", false)
						put("repack", true)
						put("reflog_retention_days", 0)
					},
				)
				val jobId = gcJob.getValue("id").jsonPrimitive.content
				val waited = registry.invoke("job_wait", buildJsonObject { put("id", jobId) }, ctx).data
				assertEquals("completed", waited.getValue("status").jsonPrimitive.content)
				val gcResult = waited.getValue("result").jsonObject
				assertTrue(gcResult.getValue("repacked").jsonPrimitive.boolean)
				assertEquals(4096, gcResult.getValue("reclaimed_bytes").jsonPrimitive.int)
				assertTrue(gcResult.getValue("pruned_nodes").jsonArray.isNotEmpty())

				// Edge cases: HEAD~0 identical diff, out-of-range HEAD~999, empty range squash.
				val selfDiff = registry.invoke(
					"history_diff",
					buildJsonObject {
						put("from_ref", "HEAD~0")
						put("to_ref", "HEAD")
					},
					ctx,
				).data
				assertTrue(selfDiff.getValue("identical").jsonPrimitive.boolean)
				assertEquals(0, selfDiff.getValue("steps_from_ancestor").jsonPrimitive.int)
				assertFailsWith<IllegalArgumentException> {
					registry.invoke("history_diff", buildJsonObject { put("from_ref", "HEAD~999"); put("to_ref", "HEAD") }, ctx)
				}
				assertFailsWith<IllegalArgumentException> {
					callMutating("history_squash", buildJsonObject { put("base_ref", "HEAD"); put("tip_ref", "HEAD"); put("summary", "Empty") })
				}
			}
		}
	}
}
