package io.github.psd2live.application

import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSettingsCodec
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkspaceSettingsResultTypesTest {
    @Test
    fun settingsInspectionAcceptsBothSavedMeshGenerationVersions() {
        for (fullCoverage in listOf(false, true)) {
            val settings = WorkspaceSettingsCodec.encode(PipelineConfig(meshAlphaCoverage = fullCoverage))
            // The inspection schema does not list drawOrderStep, which the codec writes; that is outside this setting.
            validateOperationSchema(kotlinx.serialization.json.JsonObject(settings - "drawOrderStep"),
                WorkspaceSettingsResultTypes.settings, "settings")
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
        validateOperationSchema(kotlinx.serialization.json.JsonObject(settings - "drawOrderStep"),
            WorkspaceSettingsResultTypes.settings, "settings")
    }
}
