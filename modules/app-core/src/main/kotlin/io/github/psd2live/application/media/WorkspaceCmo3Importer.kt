/** Imports authored `.cmo3` models into lazy `AssetPool`-backed workspace documents and commits them via the runtime. */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceAuxiliaryCodec
import io.github.psd2live.project.WorkspaceAuxiliaryData
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.rawConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Authored `.cmo3` model import wired directly onto [Cmo3ModelImport.prepareLazyScene]:
 * - Stores raw CMO3 atlas pages lazily in [AssetPool] (`EncodedPngPixelData`, 0 eager page decodes).
 * - Populates authoritative [WorkspaceDocument.scene] and [WorkspaceDocument.atlas] (`AtlasMode.EXTERNAL`).
 * - Stores raw atlas pages as lazy `EncodedPngPixelData` in `AssetPool` with zero legacy blobs.
 */
class WorkspaceCmo3Importer(
    private val runtime: WorkspaceRuntime<RigPreviewModel>,
    private val build: suspend (WorkspaceDocument, RigPreviewModel?) -> RigPreviewModel = { document, current -> WorkspacePreviewBuilder().build(document, current) },
    private val read: suspend (Path) -> ByteArray = { path -> runInterruptible(Dispatchers.IO) { Files.readAllBytes(path) } },
    private val newProjectId: () -> String = { UUID.randomUUID().toString() },
    private val initialWorkspaceIds: () -> List<String> = { emptyList() },
) {
    suspend fun import(
        path: Path,
        mode: Cmo3ImportMode,
        projectId: String?,
        state: String,
        author: MutationAuthor,
        discardUnsaved: Boolean = false,
        initialConfig: PipelineConfig = PipelineConfig(),
        sourceAuxiliary: JsonObject = JsonObject(emptyMap()),
        project: (WorkspaceCapture<RigPreviewModel>?, WorkspaceDocument, RigPreviewModel, String) -> Unit = { _, _, _, _ -> },
    ): WorkspaceCommit<RigPreviewModel> {
        val before = runtime.state.value
        WorkspaceExecution(projectId, state, author).check(before.capture?.projectId, before.state)
        require(path.isAbsolute && Files.isRegularFile(path) && path.fileName.toString().endsWith(".cmo3", true)) {
            "Provide an absolute local CMO3 path"
        }
        val replacing = mode == Cmo3ImportMode.REPLACE
        require(!replacing || before.capture != null) { "CMO3 replacement requires a loaded workspace" }
        if (!replacing && !discardUnsaved && before.capture?.dirty == true) throw WorkspaceUnsavedChanges()
        suspend fun progress(fraction: Float, message: String) {
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[WorkspaceJobContext]?.progress(fraction, message)
        }
        progress(0.1f, "Reading authored model")
        val bytes = read(path)
        progress(0.3f, "Preparing lazy CMO3 scene and asset pool")
        val current = before.capture?.takeIf { replacing }
        val base = current?.document?.rawConfig() ?: initialConfig.copy(hairSimulationFront = false, hairSimulationBack = false)
        val lazyImport = runInterruptible(Dispatchers.Default) {
            Cmo3ModelImport.prepareLazyScene(
                bytes = bytes,
                folderName = path.fileName.toString(),
                sourceUri = path.fileName.toString(),
                config = base,
            )
        }
        val mergedAssets = if (current == null) lazyImport.assets else {
            var pool = current.document.assets
            for (folder in lazyImport.assets.folders) pool = pool.putFolder(folder)
            for (asset in lazyImport.assets.assets) pool = pool.putAsset(asset)
            pool
        }
        val preservedPhysics = if (current == null) {
            lazyImport.physics
        } else {
            val active = io.github.psd2live.core.PhysicsCatalog.active(current.model)
            val incomingById = lazyImport.physics.associateBy { it.id }
            val activeIds = active.mapTo(HashSet()) { it.id }
            active.map { incomingById[it.id] ?: it } + lazyImport.physics.filter { it.id !in activeIds }
        }
        val baseEdits = RigEditOverlay(
            physicsEdits = preservedPhysics,
            physicsOrder = preservedPhysics.map { it.id },
            physicsFps = lazyImport.fps ?: current?.document?.rigEdits?.physicsFps
                ?: if (preservedPhysics.isNotEmpty()) RigEditOverlay.UNLIMITED_FPS else RigEditOverlay.DEFAULT_PHYSICS_FPS,
            expressions = current?.document?.rigEdits?.expressions,
            hitAreas = current?.document?.rigEdits?.hitAreas.orEmpty(),
            pose = current?.document?.rigEdits?.pose,
            modifierStack = if (!replacing || current?.document?.rigEdits?.modifierStack != null) {
                RigModifierStack().toJson()
            } else null,
        )
        val document = WorkspaceDocument(
            source = lazyImport.source.withAssets(mergedAssets),
            layerVisibility = emptyMap(),
            layerOverrides = emptyMap(),
            parentOverrides = emptyMap(),
            rigEdits = baseEdits,
            settings = WorkspaceSettingsCodec.encode(lazyImport.config),
            meshOverrides = emptyMap(),
            layout = current?.document?.layout?.let(::replacedLayout) ?: WorkspaceLayout.Empty,
            assets = mergedAssets,
            scene = if (current == null || current.document.scene.references.isEmpty()) lazyImport.scene
                else lazyImport.scene.copy(references = current.document.scene.references),
            atlas = lazyImport.atlas,
        )
        progress(0.6f, "Building lazy scene preview")
        val preview = build(document, current?.model)
        progress(0.9f, "Committing imported document")
        val summary = "Imported CMO3 ${path.fileName}"
        val result = if (current != null) {
            val posed = current.auxiliary["posesByWorkspace"]?.jsonObject?.let { poses ->
                val pose = PreviewSessions.encode(WorkspacePose(preview.rig.puppet.parameters.associate { it.id to it.default }, emptySet()))
                JsonObject(current.auxiliary + ("posesByWorkspace" to JsonObject(poses.mapValues { pose })))
            } ?: current.auxiliary
            val auxiliary = CanvasVisibilityProcessor.endSolos(posed)
            runtime.commitPrepared(current.projectId, state, summary, author, document, preview, auxiliary = auxiliary) { _, next, model ->
                project(current, next, model, current.projectId)
            }
        } else {
            val id = newProjectId()
            val installed = runtime.install(
                state,
                id,
                document,
                preview,
                auxiliary = JsonObject(
                    sourceAuxiliary + WorkspaceAuxiliaryCodec.encode(WorkspaceAuxiliaryData()) +
                        PreviewSessions.initial(preview.rig.puppet.parameters, initialWorkspaceIds()),
                ),
                discardUnsaved = discardUnsaved,
                dirty = true,
            ) {
                project(before.capture, document, preview, id)
            }
            WorkspaceCommit(installed, true)
        }
        currentCoroutineContext()[WorkspaceJobCompletion]?.committed(WorkspaceOperationOutput(result.mutation(summary).lifecycleResult()))
        return result
    }
}

/**
 * What a CMO3 replacement keeps of the [replaced] document's Layout: the drawing kit (reference images stay on `scene.references`).
 */
fun replacedLayout(replaced: WorkspaceLayout): WorkspaceLayout =
    WorkspaceLayout(drawingKit = replaced.drawingKit)

fun WorkspaceCommit<RigPreviewModel>.mutation(summary: String) = WorkspaceMutationResult(
    capture.historyHead,
    capture.revision,
    if (applied) capture.document.source.layers.map { it.id.raw } else emptyList(),
    summary,
    affectedObjectIds = if (applied) capture.model.rig.puppet.drawables.map { "mesh:${it.id.raw}" } else emptyList(),
    applied = applied,
    state = capture.state,
    projectId = capture.projectId,
)
