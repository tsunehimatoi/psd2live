package io.github.psd2live.core.atlas

import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.scene.ArtMeshNode
import java.util.Collections
import java.util.WeakHashMap

/**
 * Lightweight structural fingerprint of all inputs that affect atlas extraction, packing, and page baking.
 *
 * Excludes mesh `restPositions`, deformers, keyforms, parameters, drawOrder, visibility, opacity, masks,
 * physics, and motions so editing any of those hits the resident cache in O(1) with 0 pixel scans, 0 bitmask
 * solves, 0 page bakes, 0 `BufferedImage` allocations, and 0 GPU VRAM texture re-uploads.
 */
internal class AtlasInputSignature(
	private val mode: AtlasMode,
	private val config: AtlasPackConfig,
	private val overrides: Map<String, AtlasIslandOverride>,
	private val plan: AtlasLayoutPlan?,
	private val meshFootprints: List<MeshFootprint>,
) {
	class MeshFootprint(
		val meshId: String,
		val layerId: String?,
		val assetId: AssetId,
		val pixelToken: Any,
		val pixelWidth: Int,
		val pixelHeight: Int,
		val assetUvs: FloatArray,
		val indices: IntArray,
	) {
		override fun equals(other: Any?): Boolean {
			if (this === other) return true
			if (other !is MeshFootprint) return false
			return meshId == other.meshId &&
				layerId == other.layerId &&
				assetId == other.assetId &&
				samePixelToken(pixelToken, other.pixelToken) &&
				pixelWidth == other.pixelWidth &&
				pixelHeight == other.pixelHeight &&
				(assetUvs === other.assetUvs || assetUvs.contentEquals(other.assetUvs)) &&
				(indices === other.indices || indices.contentEquals(other.indices))
		}

		override fun hashCode(): Int {
			var r = meshId.hashCode()
			r = 31 * r + (layerId?.hashCode() ?: 0)
			r = 31 * r + assetId.hashCode()
			r = 31 * r + pixelTokenHash(pixelToken)
			r = 31 * r + pixelWidth
			r = 31 * r + pixelHeight
			r = 31 * r + assetUvs.contentHashCode()
			r = 31 * r + indices.contentHashCode()
			return r
		}
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is AtlasInputSignature) return false
		return mode == other.mode &&
			config == other.config &&
			overrides == other.overrides &&
			plan == other.plan &&
			meshFootprints == other.meshFootprints
	}

	override fun hashCode(): Int {
		var r = mode.hashCode()
		r = 31 * r + config.hashCode()
		r = 31 * r + overrides.hashCode()
		r = 31 * r + (plan?.hashCode() ?: 0)
		r = 31 * r + meshFootprints.hashCode()
		return r
	}

	companion object {
		fun samePixelToken(a: Any, b: Any): Boolean = a === b || (a is String && b is String && a == b)
		fun pixelTokenHash(t: Any): Int = if (t is String) t.hashCode() else System.identityHashCode(t)

		fun pixelToken(pixels: AssetPixelData): Any = when (pixels) {
			is DirectRasterPixelData -> pixels.raster.rgba
			is EncodedPngPixelData -> pixels.canonicalSha256OrNull ?: pixels.pngSha256
			else -> pixels
		}

		fun of(
			assets: AssetPool,
			meshes: List<ArtMeshNode>,
			mode: AtlasMode,
			config: AtlasPackConfig,
			overrides: Map<String, AtlasIslandOverride>,
			plan: AtlasLayoutPlan?,
		): AtlasInputSignature {
			val footprints = ArrayList<MeshFootprint>(meshes.size)
			for (mesh in meshes) {
				val px = assets.asset(mesh.assetId)?.pixels
				footprints += MeshFootprint(
					meshId = mesh.id,
					layerId = mesh.layerId,
					assetId = mesh.assetId,
					pixelToken = if (px != null) pixelToken(px) else Unit,
					pixelWidth = px?.width ?: 0,
					pixelHeight = px?.height ?: 0,
					assetUvs = mesh.assetUvs,
					indices = mesh.indices,
				)
			}
			return AtlasInputSignature(mode, config, overrides, plan, footprints)
		}
	}
}

/**
 * Resident Immediate-Mode cache for atlas extraction, solving, and baked [AtlasPage] identity preservation.
 *
 * Strictly derived & transparent: never changes output geometry or pixels, only preserves identical
 * [AtlasPage] / `BufferedImage` instances for unchanged pages so GPU renderers retain VRAM textures across edits.
 */
internal class AtlasBuildCache {
	private data class MeshUniformityEntry(
		val pixelToken: Any,
		val assetUvs: FloatArray,
		val indices: IntArray,
		val stateOrdinal: Int,
		val rgba: Int,
	)

	internal data class CachedBuild(
		val signature: AtlasInputSignature,
		val output: AtlasBuildOutput,
		val packedAtlas: PackedAtlas,
	)

	internal data class CachedExternalPage(
		val contentKey: String,
		val page: AtlasPage,
	)

	private val buildLock = Any()
	private val recentBuilds = ArrayDeque<CachedBuild>(4)
	private val maxRecentBuilds = 4

	private val pagesByRecipe: MutableMap<String, AtlasPage> = Collections.synchronizedMap(
		object : LinkedHashMap<String, AtlasPage>(16, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AtlasPage>?) = size > 16
		},
	)

	private val externalPagesByAsset: MutableMap<String, CachedExternalPage> = Collections.synchronizedMap(
		object : LinkedHashMap<String, CachedExternalPage>(16, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedExternalPage>?) = size > 16
		},
	)

	private val uniformityCache: MutableMap<String, MeshUniformityEntry> = Collections.synchronizedMap(
		object : LinkedHashMap<String, MeshUniformityEntry>(256, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MeshUniformityEntry>?) = size > 2048
		},
	)

	/**
	 * Lightweight memo for [io.github.psd2live.core.CharacterAnalyzer.classify] results keyed by layer id
	 * and pixel token identity + transform/config parameters, eliminating full-layer pixel scans on edit.
	 */
	internal data class ClassifiedLayerKey(
		val layerId: String,
		val pixelToken: Any,
		val width: Int,
		val height: Int,
		val left: Int,
		val top: Int,
		val opacityBits: Int,
		val blend: io.github.psd2live.document.art.LayerBlend,
		val visible: Boolean,
		val name: String,
		val groupPath: String,
		val override: Any?,
		val alphaThreshold: Int,
		val alphaCoverage: Boolean,
		val rect: Any?,
		val transform: Any?,
		val record: Any?,
	)

	private val classifiedCache: MutableMap<ClassifiedLayerKey, Any> = Collections.synchronizedMap(
		object : LinkedHashMap<ClassifiedLayerKey, Any>(256, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ClassifiedLayerKey, Any>?) = size > 2048
		},
	)

	/** Weak identity cache for `SceneStateMapper.decodeRigExtensions` avoiding duplicate Base64 decodes. */
	private val rigExtensionCache: MutableMap<List<String>, Any> = Collections.synchronizedMap(WeakHashMap())

	private class KeyedValue(val key: Any, val value: Any)
	@Volatile
	private var lastSeeThrough: KeyedValue? = null
	@Volatile
	private var lastSemantics: KeyedValue? = null

	@Suppress("UNCHECKED_CAST")
	fun <T : Any> getOrComputeSeeThrough(key: Any, compute: () -> T): T {
		val cur = lastSeeThrough
		if (cur != null && cur.key == key) return cur.value as T
		return compute().also { lastSeeThrough = KeyedValue(key, it) }
	}

	/** The last [io.github.psd2live.core.CharacterAnalyzer.inferSemantics] result: an edit that leaves the art alone keeps its layers. */
	@Suppress("UNCHECKED_CAST")
	fun <T : Any> getOrInferSemantics(key: Any, compute: () -> T): T {
		val cur = lastSemantics
		if (cur != null && cur.key == key) return cur.value as T
		return compute().also { lastSemantics = KeyedValue(key, it) }
	}

	fun lookupBuild(signature: AtlasInputSignature): CachedBuild? = synchronized(buildLock) {
		val it = recentBuilds.iterator()
		while (it.hasNext()) {
			val entry = it.next()
			if (entry.signature == signature) {
				it.remove()
				recentBuilds.addFirst(entry)
				return@synchronized entry
			}
		}
		null
	}

	fun recordBuild(signature: AtlasInputSignature, output: AtlasBuildOutput, packedAtlas: PackedAtlas) {
		val activeRecipes = HashSet<String>(output.pages.size * 2)
		val slimPages = ArrayList<BakedAtlasPage>(output.pages.size)
		for (i in output.pages.indices) {
			val baked = output.pages[i]
			val page = packedAtlas.pages.getOrNull(i)
			if (page != null && baked.recipe.isNotEmpty() && !baked.recipe.startsWith("external:")) {
				activeRecipes += baked.recipe
				pagesByRecipe[baked.recipe] = page
				slimPages += if (baked.hasEncodedPng) baked else BakedAtlasPage.fromResidentPage(baked.index, page, baked.recipe)
			} else {
				slimPages += baked
			}
		}
		val entry = CachedBuild(signature, output.copy(pages = slimPages), packedAtlas)
		val activeExternalAssets = HashSet<String>()
		synchronized(buildLock) {
			recentBuilds.removeIf { it.signature == signature }
			recentBuilds.addFirst(entry)
			while (recentBuilds.size > maxRecentBuilds) recentBuilds.removeLast()
			for (b in recentBuilds) {
				for (p in b.output.pages) {
					if (p.recipe.isNotEmpty() && !p.recipe.startsWith("external:")) activeRecipes += p.recipe
				}
				for (pl in b.output.plan.placements.values) activeExternalAssets += pl.assetId.raw
			}
		}
		synchronized(pagesByRecipe) { pagesByRecipe.keys.retainAll(activeRecipes) }
		synchronized(externalPagesByAsset) { externalPagesByAsset.keys.retainAll(activeExternalAssets) }
	}

	fun previousBakedPages(): List<BakedAtlasPage>? = synchronized(buildLock) {
		recentBuilds.firstOrNull()?.output?.pages
	}

	/** Resolves an unchanged resident [AtlasPage] by its deterministic bake [recipe], or creates and records one. */
	fun getOrCreateBakedPage(baked: BakedAtlasPage): AtlasPage {
		pagesByRecipe[baked.recipe]?.let { existing ->
			if (existing.width == baked.width && existing.height == baked.height) return existing
		}
		val created = if (baked.hasEncodedPng) {
			AtlasPage.fromEncodedPng(baked.pngBytes, contentKey = baked.recipe)
		} else {
			AtlasPage.fromStraightRgba(baked.width, baked.height, baked.rgba, contentKey = baked.recipe)
		}
		pagesByRecipe[baked.recipe] = created
		return created
	}

	/**
	 * Resolves a resident lazy [AtlasPage] for an [AtlasMode.EXTERNAL] asset without triggering PNG decoding.
	 * Preserves the exact same [AtlasPage] instance across edits so once GPU upload decodes it, it is never
	 * decoded or re-uploaded again.
	 */
	fun getOrCreateExternalPage(assetId: AssetId, pngBytes: ByteArray, contentKey: String): AtlasPage {
		val key = assetId.raw
		externalPagesByAsset[key]?.let { existing ->
			if (existing.contentKey == contentKey) return existing.page
		}
		val created = AtlasPage.fromEncodedPng(pngBytes, contentKey = contentKey)
		externalPagesByAsset[key] = CachedExternalPage(contentKey, created)
		return created
	}

	/** Returns cached uniformity `(stateOrdinal, rgba)` for [mesh] if pixels, UVs, and indices match. */
	fun lookupUniformity(mesh: ArtMeshNode, pixelToken: Any): Pair<Int, Int>? {
		val entry = uniformityCache[mesh.id] ?: return null
		if (!AtlasInputSignature.samePixelToken(entry.pixelToken, pixelToken)) return null
		if (entry.assetUvs !== mesh.assetUvs && !entry.assetUvs.contentEquals(mesh.assetUvs)) return null
		if (entry.indices !== mesh.indices && !entry.indices.contentEquals(mesh.indices)) return null
		return entry.stateOrdinal to entry.rgba
	}

	fun storeUniformity(mesh: ArtMeshNode, pixelToken: Any, stateOrdinal: Int, rgba: Int) {
		uniformityCache[mesh.id] = MeshUniformityEntry(
			pixelToken = pixelToken,
			assetUvs = mesh.assetUvs,
			indices = mesh.indices,
			stateOrdinal = stateOrdinal,
			rgba = rgba,
		)
	}

	@Suppress("UNCHECKED_CAST")
	fun <T : Any> getOrClassify(key: ClassifiedLayerKey, compute: () -> T): T {
		classifiedCache[key]?.let { return it as T }
		return compute().also { classifiedCache[key] = it }
	}

	fun clear() {
		synchronized(buildLock) { recentBuilds.clear() }
		pagesByRecipe.clear()
		externalPagesByAsset.clear()
		uniformityCache.clear()
		classifiedCache.clear()
		rigExtensionCache.clear()
		lastSeeThrough = null
		lastSemantics = null
	}
}
