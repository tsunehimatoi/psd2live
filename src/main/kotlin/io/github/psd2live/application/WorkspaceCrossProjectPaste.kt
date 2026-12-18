package io.github.psd2live.application

import io.github.psd2live.core.Cmo3ModelImport
import io.github.psd2live.core.PuppetSourceAtlas
import io.github.psd2live.core.RigCrossProjectTransfer
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Extracts and commits cross-project Rig object clipboard transfers inside the standard
 * candidate -> isolated rebuild -> CAS -> single history node transaction boundary.
 */
internal class WorkspaceCrossProjectPaste(
    private val runtime: WorkspaceRuntime<RigPreviewModel>,
    private val clipboard: CrossProjectClipboard = CrossProjectClipboard.shared,
) {
    private val commands = WorkspaceDocumentCommands(runtime)

    data class PasteOutcome(
        val result: WorkspaceMutationResult,
        val pastedCount: Int,
        val createdParameterCount: Int,
        val model: RigPreviewModel? = null,
    )

    /** Extracts [targets] from the currently loaded project and writes a portable package to [clipboard]. */
    suspend fun copyFromCurrentProject(targets: List<String>): CrossProjectClipboard.SlotMeta? {
        val capture = runtime.capture()
        val document = capture.document
        val rig = capture.model.authored.rig
        return runInterruptible(Dispatchers.Default) {
            val rastersByLayer = document.source.layers.associate { layer ->
                layer.id.raw to RigCrossProjectTransfer.SourceRasterInput(layer.raster, layer.bounds, layer.name)
            }
            val pkg = runCatching {
                RigCrossProjectTransfer.extract(rig, rastersByLayer, targets)
            }.getOrNull() ?: return@runInterruptible null
            clipboard.writeObjectPackage(capture.projectId, pkg.manifest, pkg.rasters)
        }
    }

    /**
     * Pastes the latest cross-project Rig object package from [clipboard] into the current project as one
     * atomic, undoable history step.
     */
    suspend fun pasteIntoCurrentProject(
        targetParent: String? = null,
        summary: String = "Paste objects from another project",
        author: MutationAuthor = MutationAuthor.USER,
        expectedCapture: WorkspaceCapture<RigPreviewModel>? = null,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
    ): PasteOutcome {
        val pkg = runInterruptible(Dispatchers.IO) { clipboard.readLatestObjectPackage() }
            ?: throw IllegalStateException("Cross-project clipboard is empty")
        val before = expectedCapture ?: runtime.capture()
        var pastedCount = 0
        var createdParams = 0
        val committed = commands.executeCandidate(
            projectId = before.projectId,
            state = before.state,
            summary = summary,
            author = author,
            mutation = { document, model ->
                val sourceIdRaw = if (document.rigEdits.importedCmo3 == null) {
                    PuppetSourceAtlas.SOURCE_ID_RAW
                } else {
                    Cmo3ModelImport.PAINT_SOURCE_ID
                }
                val compiled = RigCrossProjectTransfer.compilePaste(
                    targetModel = model,
                    existingLayerIds = document.source.layers.mapTo(HashSet()) { it.id.raw },
                    manifest = pkg.manifest,
                    rasters = pkg.rasters,
                    targetParent = targetParent,
                    sourceIdRaw = sourceIdRaw,
                )
                pastedCount = compiled.pastedCount
                createdParams = compiled.createdParameterCount
                var candidate = if (compiled.newLayers.isNotEmpty()) {
                    val frozen = WorkspaceLayerInsertionEdits.freeze(document, model)
                    val baseOrder = (frozen.source.layers.maxOfOrNull { it.order } ?: 0) + 1
                    val addedLayers = compiled.newLayers.mapIndexed { idx, prep ->
                        WorkspaceSourceLayer(
                            id = LayerId(prep.layerId),
                            name = prep.name,
                            groupPath = "",
                            kind = SourceLayerKind.Raster,
                            visible = true,
                            order = baseOrder + idx,
                            bounds = prep.bounds,
                            opacity = 1f,
                            clipped = false,
                            blend = LayerBlend.Normal,
                            channelMask = ChannelMask.ALL,
                            raster = prep.raster,
                            sourceAssetId = null,
                            sourceSpatialReferenceId = null,
                            derived = true,
                        )
                    }
                    frozen.copy(
                        source = WorkspaceSourceArt(
                            frozen.source.widthPx,
                            frozen.source.heightPx,
                            frozen.source.layers + addedLayers,
                            frozen.source.groups,
                        ),
                    )
                } else {
                    document
                }
                candidate = candidate.copy(
                    rigEdits = candidate.rigEdits.copy(
                        authoringJournal = candidate.rigEdits.authoringJournal + compiled.journalCommands,
                    ),
                )
                candidate
            },
            beforeCommit = beforeCommit,
        )
        val mutation = WorkspaceMutationResult(
            committed.capture.historyHead,
            committed.capture.revision,
            emptyList(),
            summary,
            applied = committed.applied,
            state = committed.capture.state,
            projectId = committed.capture.projectId,
        )
        return PasteOutcome(mutation, pastedCount, createdParams, committed.capture.model)
    }
}
