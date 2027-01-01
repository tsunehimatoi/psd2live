/**
 * Compiles and commits approved asset bridge enhancements as atomic workspace edit batches.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.atlas.WorkspaceImageFit
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureImage
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** One user-approved enhanced asset ready to commit atomically into the workspace. */
data class EnhanceCommitItem(
    val itemKey: String,
    val materialId: String? = null,
    val layerIds: List<String> = emptyList(),
    val raster: LayerRaster,
    val fit: WorkspaceImageFit = WorkspaceImageFit.STRETCH,
    val rebuildMesh: Boolean = false,
)

/** One vector item routed to lossless built-in `material_set_resolution` re-rasterization. */
data class VectorRerasterCommitItem(
    val materialId: String,
    val targetWidth: Int,
    val targetHeight: Int,
)

/** Compiled atomic commit payload bridging `application/assetbridge` outputs to workspace edits. */
data class EnhanceCommitPlan(
    val textureEdits: List<WorkspaceTextureEdit>,
    val documentOperations: List<WorkspaceDocumentOperation>,
    val replacedLayerIds: List<String>,
    val replacedMaterialIds: List<String>,
    val autoPackAtlas: Boolean,
)

/**
 * Translates approved enhancement results into atomic `WorkspaceTextureEdit.ReplaceImage` /
 * `WorkspaceDocumentOperation` batches plus optional `WorkspaceTextureEdit.Pack` (`atlas_pack`),
 * guaranteeing 1 undoable history node when committed via [WorkspaceDocumentPort.applyDocumentEdits].
 */
object AssetBridgeCommitter {
    /** Maximum edits per `workspace_apply_edits` batch (matches `WorkspaceDocumentCommands`). */
    const val MAX_BATCH_OPERATIONS: Int = 128

    /** Builds typed [WorkspaceTextureEdit] instances (`ReplaceImage` + optional `Pack`). */
    fun buildTextureEdits(
        items: List<EnhanceCommitItem>,
        autoPackAtlas: Boolean = true,
        packByMesh: Boolean = true,
    ): List<WorkspaceTextureEdit> {
        val edits = mutableListOf<WorkspaceTextureEdit>()
        for (item in items) {
            validateCommitRaster(item.raster, item.itemKey)
            val clean = AlphaSafePipeline.zeroTransparentRgb(item.raster)
            for (layerId in item.layerIds.distinct()) {
                edits += WorkspaceTextureEdit.ReplaceImage(
                    layerId = layerId,
                    image = WorkspaceTextureImage.Raster(clean),
                    fit = item.fit,
                    rebuildMesh = item.rebuildMesh,
                )
            }
        }
        if (autoPackAtlas && edits.isNotEmpty()) {
            edits += WorkspaceTextureEdit.Pack(byMesh = packByMesh)
        }
        return edits
    }

    /**
     * Builds atomic [WorkspaceDocumentOperation] entries (`layer_replace_image` or `material_replace_image`,
     * optional `material_set_resolution` for vectors, and optional trailing `atlas_pack`).
     */
    fun buildPlan(
        items: List<EnhanceCommitItem>,
        vectorRerasterItems: List<VectorRerasterCommitItem> = emptyList(),
        autoPackAtlas: Boolean = true,
        packByMesh: Boolean = true,
        preferMaterialReplace: Boolean = false,
    ): EnhanceCommitPlan {
        val textureEdits = buildTextureEdits(items, autoPackAtlas = autoPackAtlas, packByMesh = packByMesh)
        val ops = mutableListOf<WorkspaceDocumentOperation>()
        val replacedLayers = LinkedHashSet<String>()
        val replacedMaterials = LinkedHashSet<String>()

        for (item in items) {
            validateCommitRaster(item.raster, item.itemKey)
            val clean = AlphaSafePipeline.zeroTransparentRgb(item.raster)
            val pngBase64 = Base64.getEncoder().encodeToString(AssetBridgeImageIo.encodePng(clean))

            if (preferMaterialReplace && item.materialId != null) {
                ops += WorkspaceDocumentOperation(
                    operation = "material_replace_image",
                    request = buildJsonObject {
                        put("id", item.materialId)
                        put("png_base64", pngBase64)
                        put("fit", item.fit.name.lowercase())
                        put("rebuild_mesh", item.rebuildMesh)
                    },
                )
                replacedMaterials += item.materialId
                replacedLayers.addAll(item.layerIds)
            } else {
                for (layerId in item.layerIds.distinct()) {
                    ops += WorkspaceDocumentOperation(
                        operation = "layer_replace_image",
                        request = buildJsonObject {
                            put("layer_id", layerId)
                            put("png_base64", pngBase64)
                            put("fit", item.fit.name.lowercase())
                            put("rebuild_mesh", item.rebuildMesh)
                        },
                    )
                    replacedLayers += layerId
                }
                item.materialId?.let { replacedMaterials += it }
            }
        }

        for (vec in vectorRerasterItems) {
            ops += WorkspaceDocumentOperation(
                operation = "material_set_resolution",
                request = buildJsonObject {
                    put("id", vec.materialId)
                    put("width", vec.targetWidth)
                    put("height", vec.targetHeight)
                },
            )
            replacedMaterials += vec.materialId
        }

        if (autoPackAtlas && ops.isNotEmpty()) {
            ops += WorkspaceDocumentOperation(
                operation = "atlas_pack",
                request = buildJsonObject {
                    put("shape", if (packByMesh) "mesh" else "rect")
                },
            )
        }

        return EnhanceCommitPlan(
            textureEdits = textureEdits,
            documentOperations = ops,
            replacedLayerIds = replacedLayers.toList(),
            replacedMaterialIds = replacedMaterials.toList(),
            autoPackAtlas = autoPackAtlas,
        )
    }

    /**
     * Commits all approved items as a single atomic workspace edit batch (1 undoable history node).
     * If more than [MAX_BATCH_OPERATIONS] operations are required, commits in deterministic sequential chunks
     * advancing `state` between chunks.
     */
    suspend fun commitAtomic(
        documentPort: WorkspaceDocumentPort,
        state: String,
        items: List<EnhanceCommitItem>,
        vectorRerasterItems: List<VectorRerasterCommitItem> = emptyList(),
        summary: String = "Enhanced ${items.size + vectorRerasterItems.size} texture(s)",
        autoPackAtlas: Boolean = true,
        packByMesh: Boolean = true,
        preferMaterialReplace: Boolean = false,
        author: MutationAuthor = MutationAuthor.USER,
    ): WorkspaceMutationResult {
        val plan = buildPlan(
            items = items,
            vectorRerasterItems = vectorRerasterItems,
            autoPackAtlas = autoPackAtlas,
            packByMesh = packByMesh,
            preferMaterialReplace = preferMaterialReplace,
        )
        require(plan.documentOperations.isNotEmpty()) { "No texture edits to commit" }

        if (plan.documentOperations.size <= MAX_BATCH_OPERATIONS) {
            return documentPort.applyDocumentEdits(state, summary, plan.documentOperations, author)
        }

        var currentState = state
        var lastResult: WorkspaceMutationResult? = null
        val chunks = plan.documentOperations.chunked(MAX_BATCH_OPERATIONS)
        for ((index, chunk) in chunks.withIndex()) {
            val chunkSummary = "$summary (${index + 1}/${chunks.size})"
            val result = documentPort.applyDocumentEdits(currentState, chunkSummary, chunk, author)
            currentState = result.state ?: currentState
            lastResult = result
        }
        return requireNotNull(lastResult)
    }

    private fun validateCommitRaster(raster: LayerRaster, itemKey: String) {
        require(raster.width > 0 && raster.height > 0) { "Invalid dimensions for '$itemKey': ${raster.width}x${raster.height}" }
        val pixels = raster.width.toLong() * raster.height.toLong()
        require(pixels <= AssetBridgeConstants.MAX_OUTPUT_PIXELS) {
            "Output for '$itemKey' (${raster.width}x${raster.height} = $pixels px) exceeds 16 MP limit"
        }
        require(raster.rgba.size == raster.width * raster.height * 4) {
            "RGBA buffer size mismatch for '$itemKey'"
        }
    }
}
