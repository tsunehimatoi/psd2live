/**
 * Unified same-project and cross-project copy, cut, and paste backed by CrossProjectClipboard.
 */
package io.github.psd2live.application

import io.github.psd2live.application.clipboard.ClipboardSelection
import io.github.psd2live.application.clipboard.UnifiedClipboardCodec
import io.github.psd2live.application.clipboard.UnifiedClipboardEngine
import io.github.psd2live.application.clipboard.UnifiedClipboardSnapshot
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Unified same-project and cross-project Copy / Cut / Paste wired directly onto [UnifiedClipboardEngine],
 * persisting [UnifiedClipboardSnapshot] through [CrossProjectClipboard] across all 8 object types.
 */
class WorkspaceCrossProjectPaste(
    private val runtime: WorkspaceRuntime<RigPreviewModel>,
    private val clipboard: CrossProjectClipboard = CrossProjectClipboard.shared,
) {
    private val commands = WorkspaceDocumentCommands(runtime)
    private val engine = UnifiedClipboardEngine.create()

    data class PasteOutcome(
        val result: WorkspaceMutationResult,
        val pastedCount: Int,
        val createdParameterCount: Int,
        val model: RigPreviewModel? = null,
    )

    data class CutOutcome(
        val result: WorkspaceMutationResult,
        val copy: CrossProjectClipboard.SlotMeta?,
        val deletedCount: Int,
        val model: RigPreviewModel? = null,
    )

    /** Resolves authoritative [SceneState] from [document] (extracting from base authored rig when legacy empty). */
    fun resolveScene(document: WorkspaceDocument, model: RigPreviewModel): SceneState {
        if (document.scene.meshes.isNotEmpty()) return document.scene
        val baseModel = model.modifierBaseSnapshot?.model
        val baseRig = baseModel?.rig ?: model.authored.rig
        val baseAtlas = baseModel?.atlas ?: model.modifierAuthorAtlas ?: model.atlas
        return SceneStateMapper.fromRig(baseRig, document.source, document.assets, baseAtlas)
            .copy(references = document.scene.references)
    }

    /** Maps target specs (`mesh:id`, `warp:id`, `rotation:id`, `part:id`, `layer:id`, `reference:id`, `asset:id`, `folder:id`, `parameter:id`, or bare IDs) to [ClipboardSelection]. */
    fun parseSelections(targets: List<String>, document: WorkspaceDocument, scene: SceneState): List<ClipboardSelection> {
        val out = ArrayList<ClipboardSelection>(targets.size)
        for (raw in targets.distinct()) {
            val hasColon = ':' in raw
            val kind = if (hasColon) raw.substringBefore(':') else ""
            val id = if (hasColon) raw.substringAfter(':') else raw
            when (kind) {
                "mesh", "drawable" -> if (scene.mesh(id) != null) out += ClipboardSelection.Mesh(id)
                "warp", "rotation", "deformer" -> if (scene.deformer(id) != null) out += ClipboardSelection.Deformer(id)
                "part" -> if (scene.part(id) != null) out += ClipboardSelection.Part(id)
                "layer" -> if (document.source.layers.any { it.id.raw == id } || scene.layer(id) != null) {
                    out += ClipboardSelection.CanvasLayer(id)
                }
                "reference" -> if (scene.reference(id) != null) {
                    out += ClipboardSelection.Reference(id)
                }
                "asset", "material" -> if (document.assets.asset(id) != null) out += ClipboardSelection.Asset(AssetId(id))
                "folder" -> if (document.assets.folder(id) != null) out += ClipboardSelection.AssetFolder(id)
                "parameter" -> if (scene.parameter(id) != null) out += ClipboardSelection.Parameter(id)
                else -> when {
                    scene.mesh(id) != null -> out += ClipboardSelection.Mesh(id)
                    scene.deformer(id) != null -> out += ClipboardSelection.Deformer(id)
                    scene.part(id) != null -> out += ClipboardSelection.Part(id)
                    scene.parameter(id) != null -> out += ClipboardSelection.Parameter(id)
                    scene.reference(id) != null -> out += ClipboardSelection.Reference(id)
                    document.assets.asset(id) != null -> out += ClipboardSelection.Asset(AssetId(id))
                    document.assets.folder(id) != null -> out += ClipboardSelection.AssetFolder(id)
                    document.source.layers.any { it.id.raw == id } -> out += ClipboardSelection.CanvasLayer(id)
                }
            }
        }
        return out.distinct()
    }

    /** Captures [targets] via [UnifiedClipboardEngine.copy] and writes the snapshot to [clipboard]. */
    suspend fun copyFromCurrentProject(targets: List<String>): CrossProjectClipboard.SlotMeta? {
        val capture = runtime.capture()
        val document = capture.document
        return runInterruptible(Dispatchers.Default) {
            val scene = resolveScene(document, capture.model)
            val selections = parseSelections(targets, document, scene)
            if (selections.isEmpty()) return@runInterruptible null
            val snapshot = engine.copy(capture.projectId, document, scene, selections)
            if (snapshot.isEmpty) return@runInterruptible null
            val (manifest, rasters) = UnifiedClipboardCodec.encode(snapshot)
            clipboard.writeObjectPackage(capture.projectId, manifest, rasters)
        }
    }

    /**
     * Captures [targets] via [UnifiedClipboardEngine.cut], writes the self-contained snapshot to [clipboard] FIRST,
     * and atomically true-deletes the originals in one undoable history step.
     */
    suspend fun cutFromCurrentProject(
        targets: List<String>,
        summary: String = "Cut objects to clipboard",
        author: MutationAuthor = MutationAuthor.USER,
        expectedCapture: WorkspaceCapture<RigPreviewModel>? = null,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
    ): CutOutcome {
        val before = expectedCapture ?: runtime.capture()
        val preScene = resolveScene(before.document, before.model)
        val preSelections = parseSelections(targets, before.document, preScene)
        if (preSelections.isEmpty()) {
            return CutOutcome(
                result = WorkspaceMutationResult(
                    before.historyHead,
                    before.revision,
                    emptyList(),
                    summary,
                    applied = false,
                    state = before.state,
                    projectId = before.projectId,
                ),
                copy = null,
                deletedCount = 0,
            )
        }
        var pendingSnapshot: UnifiedClipboardSnapshot? = null
        var deletedCount = 0
        val committed = commands.executeCandidate(
            projectId = before.projectId,
            state = before.state,
            summary = summary,
            author = author,
            mutation = { document, model ->
                val scene = resolveScene(document, model)
                val selections = parseSelections(targets, document, scene)
                val cutResult = engine.cut(before.projectId, document, scene, selections)
                pendingSnapshot = cutResult.snapshot.takeUnless { it.isEmpty }
                deletedCount = cutResult.snapshot.meshes.size +
                    cutResult.snapshot.deformers.size +
                    cutResult.snapshot.parts.size +
                    cutResult.snapshot.parameters.size +
                    cutResult.snapshot.references.size +
                    cutResult.snapshot.explicitAssets.size +
                    cutResult.snapshot.folders.size +
                    cutResult.snapshot.layers.count { rec -> cutResult.snapshot.meshes.none { it.layerId == rec.id.raw } }
                val nextDoc = cutResult.document.withScene(cutResult.scene)
                nextDoc
            },
            beforeCommit = beforeCommit,
        )
        // Side-effect strictly AFTER CAS commit succeeds so failed/cancelled cuts never overwrite the clipboard.
        val slotMeta: CrossProjectClipboard.SlotMeta? = if (committed.applied && pendingSnapshot != null) {
            runInterruptible(Dispatchers.IO) {
                val (manifest, rasters) = UnifiedClipboardCodec.encode(requireNotNull(pendingSnapshot))
                clipboard.writeObjectPackage(before.projectId, manifest, rasters)
            }
        } else null
        val mutation = WorkspaceMutationResult(
            committed.capture.historyHead,
            committed.capture.revision,
            emptyList(),
            summary,
            applied = committed.applied,
            state = committed.capture.state,
            projectId = committed.capture.projectId,
        )
        return CutOutcome(mutation, slotMeta, if (committed.applied) deletedCount else 0, committed.capture.model)
    }

    /**
     * Pastes the latest [UnifiedClipboardSnapshot] from [clipboard] (or in-memory engine) into the current
     * project via [UnifiedClipboardEngine.paste] as one atomic, undoable history step.
     */
    suspend fun pasteIntoCurrentProject(
        targetParent: String? = null,
        summary: String = "Paste objects from clipboard",
        author: MutationAuthor = MutationAuthor.USER,
        expectedCapture: WorkspaceCapture<RigPreviewModel>? = null,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
    ): PasteOutcome {
        val snapshot: UnifiedClipboardSnapshot = runInterruptible(Dispatchers.IO) {
            val pkg = clipboard.readLatestObjectPackage()
            if (pkg != null) UnifiedClipboardCodec.decode(pkg.manifest, pkg.rasters) else null
        } ?: engine.latest()
            ?: throw IllegalStateException("Clipboard is empty")
        val before = expectedCapture ?: runtime.capture()
        var pastedCount = 0
        var createdParams = 0
        val committed = commands.executeCandidate(
            projectId = before.projectId,
            state = before.state,
            summary = summary,
            author = author,
            mutation = { document, model ->
                val scene = resolveScene(document, model)
                val targetDeformer = targetParent?.let { raw ->
                    val stripped = raw.substringAfter(':')
                    stripped.takeIf { scene.deformer(it) != null }
                }
                val targetPart = targetParent?.let { raw ->
                    val stripped = raw.substringAfter(':')
                    stripped.takeIf { scene.part(it) != null }
                }
                val targetFolder = targetParent?.let { raw ->
                    val stripped = raw.substringAfter(':')
                    stripped.takeIf { document.assets.folder(it) != null }
                }
                val pasted = engine.paste(
                    targetProjectId = before.projectId,
                    targetDocument = document,
                    targetScene = scene,
                    snapshot = snapshot,
                    targetParentDeformerId = targetDeformer,
                    targetPartId = targetPart,
                    targetFolderId = targetFolder,
                )
                pastedCount = pasted.pastedMeshIds.size +
                    pasted.pastedDeformerIds.size +
                    pasted.pastedPartIds.size +
                    pasted.pastedReferenceIds.size +
                    pasted.pastedAssetIds.size +
                    pasted.pastedFolderIds.size +
                    pasted.pastedParameterIds.size +
                    pasted.pastedLayerIds.values.count { lid -> pasted.scene.meshes.none { it.layerId == lid } }
                createdParams = pasted.autoCreatedParameterIds.size
                val nextDoc = pasted.document.withScene(pasted.scene)
                nextDoc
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
