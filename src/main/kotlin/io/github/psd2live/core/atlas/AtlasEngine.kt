package io.github.psd2live.core.atlas

import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneState
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/** Complete output of [AtlasEngine.solveAndBake]: pure geometric plan + decoupled lazily-encoded baked pages. */
internal data class AtlasBuildOutput(
	val plan: AtlasLayoutPlan,
	val islands: List<UvIsland>,
	val pages: List<BakedAtlasPage>,
) {
	/**
	 * Projects [mesh]'s invariant asset-pixel-space [ArtMeshNode.assetUvs] onto normalized `[0..1]` atlas page UVs
	 * without mutating [mesh] or any [SceneState] node.
	 */
	fun projectMeshPageUvs(mesh: ArtMeshNode): FloatArray {
		val placement = requireNotNull(plan.placementForMesh(mesh.id)) {
			"Mesh ${mesh.id} has no placement in atlas plan"
		}
		val page = plan.pages[placement.page]
		val invW = 1f / page.width.toFloat()
		val invH = 1f / page.height.toFloat()
		val uvs = mesh.assetUvs
		val out = FloatArray(uvs.size)
		val pt = FloatArray(2)
		var i = 0
		while (i + 1 < uvs.size) {
			placement.assetPixelToPagePixel(uvs[i], uvs[i + 1], pt)
			out[i] = pt[0] * invW
			out[i + 1] = pt[1] * invH
			i += 2
		}
		return out
	}
}

/**
 * Single authoritative entry point for PSD2Live's unified hollow-aware texture atlas engine.
 *
 * Serves both `AUTO` and `MANUAL` modes through the exact same extractor -> angle selector -> dual-level
 * hollow bitmask packer -> parallel polygon-masked bleed baker pipeline.
 */
internal object AtlasEngine {
	private val solvedPlanTopologies: MutableMap<AtlasLayoutPlan, Map<String, String>> =
		Collections.synchronizedMap(WeakHashMap())
	private val progressListeners = CopyOnWriteArrayList<(Float) -> Unit>()

	/**
	 * Registers a listener receiving monotonic stage progress fractions (`0f..1f`) from active [AtlasEngine]
	 * solves/bakes. Caller must close the returned handle in a `finally` block.
	 */
	internal fun addProgressListener(listener: (Float) -> Unit): AutoCloseable {
		progressListeners.add(listener)
		return AutoCloseable { progressListeners.remove(listener) }
	}

	private fun reportProgress(fraction: Float, onProgress: ((Float) -> Unit)?, emitGlobal: Boolean) {
		val clamped = fraction.coerceIn(0f, 1f)
		onProgress?.invoke(clamped)
		if (emitGlobal) {
			for (listener in progressListeners) {
				listener(clamped)
			}
		}
	}

	/** Pure geometric solve (fast, no pixel baking) for live UI drag/preview/repacking. */
	fun solve(
		assets: AssetPool,
		meshes: List<ArtMeshNode>,
		config: AtlasPackConfig = AtlasPackConfig(),
		mode: AtlasMode = AtlasMode.AUTO,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlan: AtlasLayoutPlan? = null,
		repackOnlyIds: Set<String>? = null,
		cache: AtlasBuildCache? = null,
		checkCancelled: () -> Unit = {},
		onProgress: ((Float) -> Unit)? = null,
	): Pair<AtlasLayoutPlan, List<UvIsland>> = solveInternal(
		assets = assets,
		meshes = meshes,
		config = config,
		mode = mode,
		overrides = overrides,
		existingPlan = existingPlan,
		repackOnlyIds = repackOnlyIds,
		cache = cache,
		checkCancelled = checkCancelled,
		onProgress = onProgress,
		emitGlobal = true,
	)

	private fun solveInternal(
		assets: AssetPool,
		meshes: List<ArtMeshNode>,
		config: AtlasPackConfig,
		mode: AtlasMode,
		overrides: Map<String, AtlasIslandOverride>,
		existingPlan: AtlasLayoutPlan?,
		repackOnlyIds: Set<String>?,
		cache: AtlasBuildCache?,
		checkCancelled: () -> Unit,
		onProgress: ((Float) -> Unit)?,
		emitGlobal: Boolean,
	): Pair<AtlasLayoutPlan, List<UvIsland>> {
		checkAtlasCancelled(checkCancelled)
		reportProgress(0.05f, onProgress, emitGlobal)
		val existing = if (mode == AtlasMode.MANUAL) existingPlan?.placements.orEmpty() else emptyMap()
		val islands = UvIslandExtractor.extractFromMeshes(
			assets = assets,
			meshes = meshes,
			config = config,
			overrides = overrides,
			existingPlacements = existing,
			cache = cache,
			checkCancelled = checkCancelled,
		)
		reportProgress(0.35f, onProgress, emitGlobal)
		if (existingPlan != null && repackOnlyIds == null && canReuseSolvedPlan(existingPlan, islands, config, mode)) {
			reportProgress(1.0f, onProgress, emitGlobal)
			return existingPlan to islands
		}
		val plan = HollowBitmaskPacker.pack(islands, config, mode, existing, repackOnlyIds, checkCancelled)
		reportProgress(0.95f, onProgress, emitGlobal)
		recordPlanTopologies(plan, islands)
		reportProgress(1.0f, onProgress, emitGlobal)
		return plan to islands
	}

	private fun islandContourFingerprint(island: UvIsland): String =
		"${island.topologySha256}:${island.hasHollowInterior}"

	private fun recordPlanTopologies(plan: AtlasLayoutPlan, islands: List<UvIsland>) {
		if (plan.lockedConflicts.isNotEmpty()) return
		val map = HashMap<String, String>(islands.size * 2)
		for (island in islands) {
			map[island.id] = islandContourFingerprint(island)
		}
		solvedPlanTopologies[plan] = map
	}

	private fun canReuseSolvedPlan(
		plan: AtlasLayoutPlan,
		islands: List<UvIsland>,
		config: AtlasPackConfig,
		mode: AtlasMode,
	): Boolean {
		if (plan.mode != mode || plan.config != config || plan.lockedConflicts.isNotEmpty()) return false
		if (plan.placements.size != islands.size) return false
		val recordedTopologies = solvedPlanTopologies[plan]
		if (recordedTopologies != null && recordedTopologies.size != islands.size) return false
		for (island in islands) {
			val p = plan.placements[island.id] ?: return false
			if (p.page !in plan.pages.indices) return false
			if (p.assetId != island.assetId || p.meshIds != island.meshIds ||
				p.kind != island.kind || p.collapsedRgba != island.collapsedRgba
			) return false
			if (p.sourceX != island.sourceX || p.sourceY != island.sourceY ||
				p.sourceWidth != island.sourceWidth || p.sourceHeight != island.sourceHeight ||
				p.shaped != island.shaped
			) return false
			if (island.kind == AtlasIslandKind.NORMAL) {
				val expectedScale = island.density * (if (island.locked) 1f else plan.fit)
				if (abs(p.scaleX - expectedScale) > 1e-3f ||
					abs(p.scaleY - expectedScale) > 1e-3f
				) return false
			}
			if (recordedTopologies != null && recordedTopologies[island.id] != islandContourFingerprint(island)) {
				return false
			}
		}
		if (recordedTopologies == null) {
			if (!verifyPlanNonOverlapping(plan, islands, config)) return false
			recordPlanTopologies(plan, islands)
		}
		return true
	}

	private fun verifyPlanNonOverlapping(
		plan: AtlasLayoutPlan,
		islands: List<UvIsland>,
		config: AtlasPackConfig,
	): Boolean {
		val cell = config.cellSizePx
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
		val grids = HashMap<Int, PageBitmaskGrid>(plan.pages.size * 2)
		for (island in islands) {
			val p = plan.placements[island.id] ?: return false
			val pageSpec = plan.pages.getOrNull(p.page) ?: return false
			if (p.x < 0 || p.y < 0 || p.x + p.width > pageSpec.width || p.y + p.height > pageSpec.height) {
				return false
			}
			val mask = IslandMaskBuilder.buildMask(island, p.rotationDeg, p.scaleX, p.scaleY, config)
			if (abs(p.width - mask.corePixelW) > 1 || abs(p.height - mask.corePixelH) > 1 ||
				abs(p.rotatedOffsetX - mask.rotatedOffsetX) > 1e-3f ||
				abs(p.rotatedOffsetY - mask.rotatedOffsetY) > 1e-3f
			) {
				return false
			}
			val grid = grids.getOrPut(p.page) {
				PageBitmaskGrid((pageSpec.width / cell).coerceAtLeast(1), (pageSpec.height / cell).coerceAtLeast(1))
			}
			val placeCx = (p.x / cell) - marginCells
			val placeCy = (p.y / cell) - marginCells
			if (grid.collidesClipped(mask, placeCx, placeCy)) return false
			grid.stamp(mask, placeCx, placeCy)
		}
		return true
	}

	/** Full solve + parallel incremental dirty-page bake. */
	fun solveAndBake(
		assets: AssetPool,
		scene: SceneState,
		config: AtlasPackConfig = AtlasPackConfig(),
		mode: AtlasMode = AtlasMode.AUTO,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlan: AtlasLayoutPlan? = null,
		previousPages: List<BakedAtlasPage>? = null,
		repackOnlyIds: Set<String>? = null,
		cache: AtlasBuildCache? = null,
		checkCancelled: () -> Unit = {},
		onProgress: ((Float) -> Unit)? = null,
	): AtlasBuildOutput = solveAndBake(
		assets = assets,
		meshes = scene.meshes,
		config = config,
		mode = mode,
		overrides = overrides,
		existingPlan = existingPlan,
		previousPages = previousPages,
		repackOnlyIds = repackOnlyIds,
		cache = cache,
		checkCancelled = checkCancelled,
		onProgress = onProgress,
	)

	fun solveAndBake(
		assets: AssetPool,
		meshes: List<ArtMeshNode>,
		config: AtlasPackConfig = AtlasPackConfig(),
		mode: AtlasMode = AtlasMode.AUTO,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlan: AtlasLayoutPlan? = null,
		previousPages: List<BakedAtlasPage>? = null,
		repackOnlyIds: Set<String>? = null,
		cache: AtlasBuildCache? = null,
		checkCancelled: () -> Unit = {},
		onProgress: ((Float) -> Unit)? = null,
	): AtlasBuildOutput = solveAndBakeInternal(
		assets = assets,
		meshes = meshes,
		config = config,
		mode = mode,
		overrides = overrides,
		existingPlan = existingPlan,
		previousPages = previousPages,
		repackOnlyIds = repackOnlyIds,
		cache = cache,
		checkCancelled = checkCancelled,
		onProgress = onProgress,
		emitGlobal = true,
	)

	private fun solveAndBakeInternal(
		assets: AssetPool,
		meshes: List<ArtMeshNode>,
		config: AtlasPackConfig,
		mode: AtlasMode,
		overrides: Map<String, AtlasIslandOverride>,
		existingPlan: AtlasLayoutPlan?,
		previousPages: List<BakedAtlasPage>?,
		repackOnlyIds: Set<String>?,
		cache: AtlasBuildCache?,
		checkCancelled: () -> Unit,
		onProgress: ((Float) -> Unit)?,
		emitGlobal: Boolean,
	): AtlasBuildOutput {
		val (plan, islands) = solveInternal(
			assets = assets,
			meshes = meshes,
			config = config,
			mode = mode,
			overrides = overrides,
			existingPlan = existingPlan,
			repackOnlyIds = repackOnlyIds,
			cache = cache,
			checkCancelled = checkCancelled,
			onProgress = { p -> reportProgress(p * 0.60f, onProgress, emitGlobal) },
			emitGlobal = false,
		)
		reportProgress(0.65f, onProgress, emitGlobal)
		val pages = AtlasPageBaker.bake(plan, islands, previousPages, checkCancelled)
		reportProgress(1.0f, onProgress, emitGlobal)
		return AtlasBuildOutput(plan, islands, pages)
	}

	/**
	 * Packs raw [io.github.psd2live.core.ClassifiedLayer]s through the unified [AtlasEngine] pipeline
	 * (used during initial PSD/rig generation and modifier raster attachment).
	 */
	fun packClassifiedLayers(
		layers: List<io.github.psd2live.core.ClassifiedLayer>,
		config: AtlasPackConfig = AtlasPackConfig(),
		mode: AtlasMode = AtlasMode.AUTO,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlan: AtlasLayoutPlan? = null,
		checkCancelled: () -> Unit = {},
		onProgress: ((Float) -> Unit)? = null,
	): io.github.psd2live.core.PackedAtlas {
		val nonEmpty = layers.filter { it.source.raster.width > 0 && it.source.raster.height > 0 && it.opaquePixels > 0 }
		if (nonEmpty.isEmpty()) {
			reportProgress(1.0f, onProgress, emitGlobal = true)
			return io.github.psd2live.core.PackedAtlas(emptyList(), emptyMap(), 1f, emptyList(), mode != AtlasMode.AUTO)
		}
		reportProgress(0.05f, onProgress, emitGlobal = true)
		val assetsList = ArrayList<io.github.psd2live.document.asset.ImageAsset>(nonEmpty.size)
		val meshes = ArrayList<ArtMeshNode>(nonEmpty.size)
		for (layer in nonEmpty) {
			val src = layer.source
			val lid = src.id.raw
			val assetId = io.github.psd2live.document.asset.AssetId("layer_$lid")
			val w = src.raster.width
			val h = src.raster.height
			assetsList += io.github.psd2live.document.asset.ImageAsset(
				id = assetId,
				name = src.name,
				folderId = null,
				kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
				origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER,
				pixels = io.github.psd2live.document.asset.DirectRasterPixelData(src.raster),
			)
			val wf = w.toFloat()
			val hf = h.toFloat()
			meshes += ArtMeshNode(
				id = lid,
				name = src.name,
				assetId = assetId,
				layerId = lid,
				restPositions = floatArrayOf(0f, 0f, wf, 0f, wf, hf, 0f, hf),
				assetUvs = floatArrayOf(0f, 0f, wf, 0f, wf, hf, 0f, hf),
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			)
		}
		val pool = AssetPool(assets = assetsList)
		val output = solveAndBakeInternal(
			assets = pool,
			meshes = meshes,
			config = config,
			mode = mode,
			overrides = overrides,
			existingPlan = existingPlan,
			previousPages = null,
			repackOnlyIds = null,
			cache = null,
			checkCancelled = checkCancelled,
			onProgress = { p -> reportProgress(0.05f + p * 0.85f, onProgress, emitGlobal = true) },
			emitGlobal = false,
		)
		val pages = output.pages.map { page ->
			io.github.psd2live.core.AtlasPage(io.github.psd2live.core.PreviewRenderer.rasterImage(page.width, page.height, page.rgba))
		}
		val placements = LinkedHashMap<String, io.github.psd2live.core.AtlasPlacement>(output.plan.placements.size)
		val collapsed = LinkedHashSet<String>()
		for (p in output.plan.placements.values) {
			val isCollapsed = p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED ||
				p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED
			val ap = io.github.psd2live.core.AtlasPlacement(
				page = p.page,
				x = p.x,
				y = p.y,
				width = p.width,
				height = p.height,
				scaleX = p.scaleX,
				scaleY = p.scaleY,
				rotation = p.rotationDeg,
				sourceX = p.sourceX,
				sourceY = p.sourceY,
				sourceWidth = p.sourceWidth,
				sourceHeight = p.sourceHeight,
				rotatedOffsetX = p.rotatedOffsetX,
				rotatedOffsetY = p.rotatedOffsetY,
				collapsed = isCollapsed,
			)
			for (mid in p.meshIds) {
				placements[mid] = ap
				if (isCollapsed) collapsed += mid
			}
		}
		reportProgress(1.0f, onProgress, emitGlobal = true)
		return io.github.psd2live.core.PackedAtlas(
			pages = pages,
			placementByLayerId = placements,
			fit = output.plan.fit,
			notices = output.plan.notices,
			arranged = mode != AtlasMode.AUTO,
			collapsedLayerIds = collapsed,
		)
	}
}
