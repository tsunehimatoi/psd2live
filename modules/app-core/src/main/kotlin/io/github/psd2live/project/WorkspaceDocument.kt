/** Immutable workspace document aggregate uniting source, asset pool, scene graph, atlas state, and settings policy. */
package io.github.psd2live.project

import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.SceneState
import kotlinx.serialization.json.JsonObject

/**
 * Immutable aggregate captured by each append-only history node.
 *
 * Single Source of Truth:
 * - All image and vector pixels live exclusively in [assets] ([AssetPool]).
 * - Canvas layers in [source] ([AssetBackedSourceArt]) hold lightweight [AssetId] references pointing directly
 *   into [assets], with zero duplicate pixel buffers and zero post-hoc reconciliation.
 * - All scene/rig topology and asset-space UVs live in [scene] ([SceneState]).
 * - All atlas packing policy, overrides, and geometric placements live in [atlas] ([AtlasState]).
 */
data class WorkspaceDocument(
	val source: SourceArt,
	val layerVisibility: Map<String, Boolean>,
	val layerOverrides: Map<String, LayerClassificationOverride>,
	val parentOverrides: Map<String, String?>,
	val rigEdits: RigEditOverlay,
	val settings: JsonObject = JsonObject(emptyMap()),
	val meshOverrides: Map<String, io.github.psd2live.document.MeshSettings> = emptyMap(),
	/** User tags, generation state, reference overlays/pins and drawing kit ([WorkspaceLayout]). */
	val layout: WorkspaceLayout = WorkspaceLayout.Empty,
	/** The single authoritative pool of all image and vector assets in this document. */
	val assets: AssetPool = AssetPool.Empty,
	/** The single authoritative atlas-decoupled scene & rig graph (parts, deformers, ArtMeshes with `assetUvs`). */
	val scene: SceneState = SceneState.Empty,
	/** The single authoritative atlas layout state (mode, pack config, island overrides, geometric plan). */
	val atlas: AtlasState = AtlasState(),
) {

	/** Live layerId -> AssetId mapping derived directly from [source] (never stored separately). */
	fun layerAssetIds(): Map<String, AssetId> = when (source) {
		is AssetBackedSourceArt -> source.layerAssetIds()
		else -> buildMap {
			for (layer in source.layers) {
				(layer as? AssetBackedSourceLayer)?.assetId?.let { put(layer.id.raw, it) }
			}
		}
	}

	/** Authoritative [AssetId] bound to [layerId], or null when [source] is not asset-backed. */
	fun assetIdOfLayer(layerId: String): AssetId? = when (source) {
		is AssetBackedSourceArt -> source.assetIdOf(layerId)
		else -> (source.layers.firstOrNull { it.id.raw == layerId } as? AssetBackedSourceLayer)?.assetId
	}

	/** Authoritative [ImageAsset] backing [layerId], or null when absent. */
	fun assetOfLayer(layerId: String): ImageAsset? = assetIdOfLayer(layerId)?.let(assets::asset)

	/** Replaces [assets] with [nextAssets] and rebinds [source] in O(1) pointer update when asset-backed so every
	 * layer referencing an edited asset sees the new pixels immediately with zero copying.
	 */
	fun withAssets(nextAssets: AssetPool): WorkspaceDocument {
		if (nextAssets === assets) return this
		val nextSource = if (source is AssetBackedSourceArt) source.withAssets(nextAssets) else source
		return copy(source = nextSource, assets = nextAssets)
	}

	/** Replaces [scene] directly in Immediate-Mode without touching [assets] or [atlas]. */
	fun withScene(nextScene: SceneState): WorkspaceDocument =
		if (nextScene === scene) this else copy(scene = nextScene)

	/** Replaces [atlas] directly without mutating [assets] or [scene]. */
	fun withAtlas(nextAtlas: AtlasState): WorkspaceDocument =
		if (nextAtlas === atlas) this else copy(atlas = nextAtlas)

	/** Mutates one asset's pixels in [assets]; all referencing layers update immediately via structural sharing. */
	fun withAssetPixels(
		assetId: AssetId,
		nextPixels: AssetPixelData,
		origin: AssetOrigin? = null,
		clearVector: Boolean = true,
	): WorkspaceDocument = withAssets(assets.updatePixels(assetId, nextPixels, origin, clearVector))

	/** Rebinds [layerId] to point directly to an existing [assetId] in [assets] with zero pixel copy. */
	fun rebindLayerAsset(layerId: String, assetId: AssetId): WorkspaceDocument {
		val nextAsset = assets.require(assetId)
		val current = source
		val nextScene = if (scene.meshes.any { it.layerId == layerId && it.assetId != assetId }) {
			scene.copy(
				meshes = scene.meshes.map { mesh ->
					if (mesh.layerId == layerId && mesh.assetId != assetId) {
						val oldAsset = assets.asset(mesh.assetId)
						val nextUvs = if (oldAsset != null &&
							(oldAsset.pixels.width != nextAsset.pixels.width || oldAsset.pixels.height != nextAsset.pixels.height)
						) {
							val sx = nextAsset.pixels.width.toFloat() / oldAsset.pixels.width.coerceAtLeast(1)
							val sy = nextAsset.pixels.height.toFloat() / oldAsset.pixels.height.coerceAtLeast(1)
							FloatArray(mesh.assetUvs.size) { i -> if (i % 2 == 0) mesh.assetUvs[i] * sx else mesh.assetUvs[i] * sy }
						} else mesh.assetUvs
						mesh.copy(assetId = assetId, assetUvs = nextUvs)
					} else mesh
				},
			)
		} else scene
		val nextSource = if (current is AssetBackedSourceArt) {
			current.withAssets(assets).withLayerAsset(layerId, assetId)
		} else {
			val (_, backed) = AssetPoolBuilder.rebind(
				source = current,
				pool = assets,
				layerAssetIds = layerAssetIds() + (layerId to assetId),
				referenceLayerIds = layout.referenceLayerIds,
			)
			return copy(source = backed, assets = backed.assets, scene = nextScene)
		}
		return copy(source = nextSource, scene = nextScene)
	}

	/** Ensures every layer in [source] is backed by an entry in [assets]. */
	fun withIngestedAssets(
		origin: AssetOrigin = AssetOrigin.PSD_LAYER,
		folderName: String? = null,
		sourceUri: String = "",
	): WorkspaceDocument {
		if (source is AssetBackedSourceArt && source.assets === assets) return this
		val (pool, backed) = AssetPoolBuilder.ingest(
			source = source,
			existingPool = assets,
			origin = origin,
			folderName = folderName,
			sourceUri = sourceUri,
			referenceLayerIds = layout.referenceLayerIds,
			existingLayerAssetIds = layerAssetIds(),
		)
		return copy(source = backed, assets = pool)
	}

	/** HD raster recipe linked to [asset], if any referencing layer holds a matching [HdLayerCandidate]. */
	fun hdRasterRecipe(asset: ImageAsset): HdLayerCandidate? {
		if (asset.kind != AssetKind.BITMAP || asset.hdOriginal == null) return null
		for ((layerId, assetId) in layerAssetIds()) {
			if (assetId == asset.id) {
				layout.hdCandidates[layerId]?.let { return it }
			}
		}
		return null
	}

	fun canSetResolution(asset: ImageAsset): Boolean = asset.kind == AssetKind.VECTOR || hdRasterRecipe(asset) != null
}

/**
 * The document stores raw v1 settings: what the user or Agent chose, never the value generation derived from
 * them. [WorkspaceSettingsPolicy.effective] is applied only where generation, export or queries consume them.
 */
fun WorkspaceDocument.rawConfig(base: PipelineConfig = PipelineConfig()): PipelineConfig {
	val decoded = WorkspaceSettingsCodec.decode(settings, base)
	return decoded.copy(
		layerVisibility = layerVisibility,
		layerOverrides = layerOverrides,
		parentOverrides = parentOverrides,
		rigEdits = rigEdits,
		meshOverrides = meshOverrides,
		atlas = if (atlas == AtlasState()) decoded.atlas else atlas,
		allowEmptyArt = true,
		deferRig = !layout.generation.generated,
		rigPendingLayerIds = (if (layout.generation.generated) layout.generation.pendingLayerIds
			else source.layers.mapTo(LinkedHashSet()) { it.id.raw }) + layout.referenceLayerIds,
		referencePins = layout.referencePins,
	)
}

/** The document, rather than a renderer or UI projection, supplies all durable generation inputs. */
fun WorkspaceDocument.config(base: PipelineConfig = PipelineConfig()): PipelineConfig =
	WorkspaceSettingsPolicy.effective(rawConfig(base))

/** The one raw-to-effective rule for the three settings that other settings gate. */
object WorkspaceSettingsPolicy {
	/** The generated-motion switches the desktop has always kept exportMotions in step with. */
	fun motionOptionOn(config: PipelineConfig): Boolean = config.motionIdle || config.motionBlink ||
		config.motionNod || config.motionShake || config.motionSkeleton

	fun hasMotion(config: PipelineConfig): Boolean =
		(config.motionBasic && (config.motionIdle || config.motionBlink || config.motionNod || config.motionShake)) ||
			config.motionSkeleton || config.rigEdits.motionClips.any { it.enabled && (it.builtin == null || config.rigEdits.modifierStack != null) }

	/**
	 * Mesh-only gates deformers, motions and physics. A raw false is honoured except where v1 files cannot tell
	 * it from the old derived value: exportMotions=false with every generated motion off was written by the
	 * desktop itself, and custom clips still exported then, so that combination keeps exporting them.
	 */
	fun effective(raw: PipelineConfig): PipelineConfig = raw.copy(
		generateDeformers = if (raw.atlas.mode == AtlasMode.EXTERNAL) raw.generateDeformers else !raw.meshOnly && raw.generateDeformers,
		exportMotions = !raw.meshOnly && hasMotion(raw) && (raw.exportMotions || !motionOptionOn(raw)),
		generatePhysics = raw.generatePhysics && !raw.meshOnly,
	)

	/** Undo [effective] on a config generation returned, so it can be stored as the document's raw settings. */
	fun restoreRaw(generated: PipelineConfig, raw: PipelineConfig): PipelineConfig = generated.copy(
		meshOnly = raw.meshOnly, generateDeformers = raw.generateDeformers,
		exportMotions = raw.exportMotions, generatePhysics = raw.generatePhysics)
}
