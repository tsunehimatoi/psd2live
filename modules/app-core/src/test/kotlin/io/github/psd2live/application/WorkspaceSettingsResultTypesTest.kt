/**
 * Verifies workspace settings inspection result schemas, codec round-trips,
 * and legacy draw-order step fallback behavior.
 */
package io.github.psd2live.application

import io.github.psd2live.document.DRAW_ORDER_STEP
import io.github.psd2live.document.LEGACY_DRAW_ORDER_STEP
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkspaceSettingsResultTypesTest {
    @Test
    fun settingsInspectionAcceptsBothSavedMeshGenerationVersions() {
        for (fullCoverage in listOf(false, true)) {
            val settings = WorkspaceSettingsCodec.encode(PipelineConfig(meshAlphaCoverage = fullCoverage))
            validateOperationSchema(settings, WorkspaceSettingsResultTypes.settings, "settings")
            assertEquals(fullCoverage, WorkspaceSettingsCodec.decode(settings).meshAlphaCoverage, "the saved setting reads back")
        }
    }

    @Test
    fun perLayerMeshOverrideSchemaAcceptsAlphaCoverageAndThreshold() {
        val settings = WorkspaceSettingsCodec.encode(
            PipelineConfig(
                meshOverrides = mapOf(
                    "inherited" to MeshSettings(outerMargin = 2f),
                    "covered" to MeshSettings(outerMargin = 2f, alphaCoverage = true),
                    "clipped" to MeshSettings(outerMargin = 2f, alphaCoverage = false, alphaThreshold = 2),
                ),
            ),
        )
        validateOperationSchema(settings, WorkspaceSettingsResultTypes.settings, "settings")
    }

    @Test
    fun workspaceInspectionReturnsDrawOrderStepFromCurrentAndLegacySettings() {
        val current = WorkspaceSettingsCodec.encode(PipelineConfig())
        val legacy = JsonObject(current - "drawOrderStep")
        val schema = requireNotNull(WorkspaceInspectionResultSchemas.forOperation("workspace_inspect"))
        for ((saved, expectedStep) in listOf(current to DRAW_ORDER_STEP, legacy to LEGACY_DRAW_ORDER_STEP)) {
            val settings = WorkspaceSettingsCodec.encode(WorkspaceSettingsCodec.decode(saved))
            val result = buildJsonObject {
                put("state", "state-1")
                put("project_id", "project-1")
                put("scope", "settings")
                put("settings", settings)
            }
            validateOperationSchema(result, schema, "result")
            assertEquals(expectedStep, settings.getValue("drawOrderStep").jsonPrimitive.int)
        }
    }
}
