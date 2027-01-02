/**
 * Material browser dock panel with folder tree, thumbnail grid/list views, drag-and-drop import/placement,
 * and cascading context menu actions backed by undoable document edits.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.asset.AssetUsages
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconCmo3
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconManualEdits
import io.github.psd2live.ui.components.IconPsd
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.cutScissors
import io.github.psd2live.ui.components.pasteBoard
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.texture.FloatingMenuAction
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.tooloptions.CascadingContextMenu
import io.github.psd2live.ui.views.tooloptions.ContextMenuBuilder
import io.github.psd2live.ui.views.tooloptions.contextMenuItems
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.psd2live.document.art.LayerRaster

/**
 * Non-decoding content hash key for [AssetPixelData]: uses `canonicalSha256OrNull` when available,
 * falls back to `pngSha256` on lazy [EncodedPngPixelData] without decoding PNG bytes on the EDT,
 * and otherwise uses `sha256` (already eager for [io.github.psd2live.document.asset.DirectRasterPixelData]).
 */
internal fun AssetPixelData.lazyContentKey(): String =
	canonicalSha256OrNull ?: (this as? EncodedPngPixelData)?.pngSha256 ?: sha256

/**
 * Thumbnails of materials, decoded and downsampled strictly off the UI thread and keyed by
 * `(assetId, contentSha256, tier)` in a bounded LRU cache (max 128 entries, cleared on project switch/close).
 */
internal object MaterialThumbnails {
	internal const val MAX_ENTRIES = 128
	private const val MAX_BYTES: Long = 32L * 1024L * 1024L
	private val tiers = intArrayOf(64, 128, 256, 512)

	internal data class CacheKey(val assetId: String, val contentKey: String, val tier: Int)

	private val cache = LinkedHashMap<CacheKey, ImageBitmap>(64, 0.75f, true)
	private var cacheBytes: Long = 0L

	private fun putCached(key: CacheKey, bitmap: ImageBitmap) {
		val cost = bitmap.width.toLong() * bitmap.height.toLong() * 4L
		synchronized(cache) {
			cache.remove(key)?.let { old -> cacheBytes -= old.width.toLong() * old.height.toLong() * 4L }
			cache[key] = bitmap
			cacheBytes += cost
			val it = cache.entries.iterator()
			while ((cache.size > MAX_ENTRIES || cacheBytes > MAX_BYTES) && it.hasNext()) {
				val eldest = it.next()
				cacheBytes -= eldest.value.width.toLong() * eldest.value.height.toLong() * 4L
				it.remove()
			}
		}
	}

	fun tier(px: Int): Int = tiers.firstOrNull { it >= px } ?: tiers.last()

	fun size(): Int = synchronized(cache) { cache.size }

	fun clear() = synchronized(cache) { cache.clear(); cacheBytes = 0L }

	fun keyFor(asset: ImageAsset, px: Int): CacheKey =
		CacheKey(asset.id.raw, asset.pixels.lazyContentKey(), tier(px))

	fun cached(asset: ImageAsset, px: Int): ImageBitmap? =
		synchronized(cache) { cache[keyFor(asset, px)] }

	private val rasterKeys = java.util.WeakHashMap<ByteArray, String>()
	private var nextRasterKeyId = 0L

	private fun keyFor(raster: LayerRaster, px: Int): CacheKey {
		val id = synchronized(rasterKeys) {
			rasterKeys.getOrPut(raster.rgba) { "r${++nextRasterKeyId}:${raster.width}x${raster.height}" }
		}
		return CacheKey("raster", id, tier(px))
	}

	fun cached(raster: LayerRaster, px: Int): ImageBitmap? {
		val key = keyFor(raster, px)
		return synchronized(cache) { cache[key] }
	}

	fun make(asset: ImageAsset, px: Int): ImageBitmap {
		val key = keyFor(asset, px)
		synchronized(cache) { cache[key] }?.let { return it }
		val raster = asset.raster
		return scaled(trimmed(raster) ?: raster, key.tier).also { putCached(key, it) }
	}

	fun make(raster: LayerRaster, px: Int): ImageBitmap {
		val key = keyFor(raster, px)
		synchronized(cache) { cache[key] }?.let { return it }
		return scaled(trimmed(raster) ?: raster, key.tier).also { putCached(key, it) }
	}

	private fun scaled(raster: LayerRaster, tier: Int): ImageBitmap {
		val scale = minOf(1.0, tier.toDouble() / maxOf(raster.width, raster.height))
		val width = (raster.width * scale).toInt().coerceAtLeast(1); val height = (raster.height * scale).toInt().coerceAtLeast(1)
		val rgba = if (scale == 1.0) raster.rgba else ByteArray(width * height * 4).also { out ->
			// Box filter over each output pixel's footprint: small thumbnails of fine line art stay legible.
			for (y in 0 until height) {
				val y0 = (y / scale).toInt(); val y1 = (((y + 1) / scale).toInt()).coerceIn(y0 + 1, raster.height)
				for (x in 0 until width) {
					val x0 = (x / scale).toInt(); val x1 = (((x + 1) / scale).toInt()).coerceIn(x0 + 1, raster.width)
					var r = 0L; var g = 0L; var b = 0L; var a = 0L; var n = 0
					for (sy in y0 until y1) for (sx in x0 until x1) {
						val o = (sy * raster.width + sx) * 4
						val alpha = raster.rgba[o + 3].toInt() and 255
						r += (raster.rgba[o].toInt() and 255) * alpha; g += (raster.rgba[o + 1].toInt() and 255) * alpha
						b += (raster.rgba[o + 2].toInt() and 255) * alpha; a += alpha; n++
					}
					val o = (y * width + x) * 4
					if (a > 0) { out[o] = (r / a).toByte(); out[o + 1] = (g / a).toByte(); out[o + 2] = (b / a).toByte() }
					out[o + 3] = (a / n).toByte()
				}
			}
		}
		return rgbaImageBitmap(width, height, rgba)
	}

	/**
	 * [raster] cut to its visible pixels when a clear margin takes much of it - a PSD layer kept at the size of its
	 * canvas - so the thumbnail shows the drawing rather than empty space; null when there is little to cut.
	 */
	private fun trimmed(raster: LayerRaster): LayerRaster? {
		var left = raster.width; var top = raster.height; var right = -1; var bottom = -1
		for (y in 0 until raster.height) for (x in 0 until raster.width) if (raster.rgba[(y * raster.width + x) * 4 + 3].toInt() != 0) {
			if (x < left) left = x; if (x > right) right = x; if (y < top) top = y; if (y > bottom) bottom = y
		}
		if (right < 0) return null
		val width = right - left + 1; val height = bottom - top + 1
		if (width.toLong() * height * 10 > raster.width.toLong() * raster.height * 8) return null
		val rgba = ByteArray(width * height * 4)
		for (y in 0 until height) System.arraycopy(raster.rgba, ((top + y) * raster.width + left) * 4, rgba, y * width * 4, width * 4)
		return LayerRaster(width, height, rgba)
	}
}

/** A material's thumbnail at [px] pixels, decoded strictly off the EDT with a lightweight placeholder until ready. */
@Composable
private fun MaterialThumbnail(asset: ImageAsset, px: Int, modifier: Modifier) {
	val contentKey = asset.pixels.lazyContentKey()
	val tier = MaterialThumbnails.tier(px)
	val image by produceState(MaterialThumbnails.cached(asset, px), asset.id.raw, contentKey, tier) {
		if (value == null) value = withContext(Dispatchers.Default) { MaterialThumbnails.make(asset, px) }
	}
	val colors = LocalToolColors.current
	Box(modifier.background(colors.checkerLight).checkerboard(colors.checkerDark), contentAlignment = Alignment.Center) {
		image?.let { Image(it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(2.dp)) }
	}
}

/** A light checkerboard behind transparent pixels using theme tokens. */
private fun Modifier.checkerboard(dark: Color, cell: Dp = 6.dp): Modifier =
	this.drawBehind { checker(dark, cell.toPx()) }

private fun DrawScope.checker(dark: Color, cell: Float) {
	var y = 0f; var row = 0
	while (y < size.height) {
		var x = if (row % 2 == 0) 0f else cell
		while (x < size.width) {
			drawRect(dark, Offset(x, y), androidx.compose.ui.geometry.Size(minOf(cell, size.width - x), minOf(cell, size.height - y)))
			x += cell * 2
		}
		y += cell; row++
	}
}

/** Where the panel's first entry and the generation button sit, in root pixels, for the window tools that drive them. */
internal object MaterialsPanelProbe {
	@Volatile var firstEntry: androidx.compose.ui.geometry.Rect? = null
	@Volatile var generateButton: androidx.compose.ui.geometry.Rect? = null
}

private enum class MaterialView { GRID, LIST }

/** What a material panel row or tile stands for. */
private sealed interface MaterialEntry {
	val id: String
	val name: String
	data class Folder(val folder: AssetFolder) : MaterialEntry { override val id get() = folder.id; override val name get() = folder.name }
	data class Item(val item: ImageAsset) : MaterialEntry { override val id get() = item.id.raw; override val name get() = item.name }
}

/** The kind of file a folder was read from, by its extension: "PSD", "CMO3", or null for a plain folder. */
private fun fileKind(folder: AssetFolder): String? = folder.origin.substringAfterLast('.', "").uppercase().takeIf { it == "PSD" || it == "CMO3" }

/**
 * Adds the row locating the layers a material is used by: one action for a single layer, otherwise a submenu naming
 * every layer, so the label's count and the rows it opens agree. Missing/deleted layers are omitted.
 */
private fun ContextMenuBuilder.addMaterialLocate(
	users: List<String>,
	layerNames: Map<String, String>,
	locate: (String) -> Unit,
) {
	val located = users.filter { it in layerNames }
	when (located.size) {
		0 -> Unit
		1 -> action(
			label = tr("materials.menu.locate", 1),
			onClick = { locate(located.single()) },
			icon = { IconSearch(Modifier.size(12.dp), it) },
		)
		else -> submenu(
			id = "locate",
			label = tr("materials.menu.locate", located.size),
			icon = { IconSearch(Modifier.size(12.dp), it) },
		) {
			section(tr("materials.menu.locate", located.size))
			for (id in located) {
				action(layerNames[id]?.takeIf { it.isNotBlank() } ?: id, onClick = { locate(id) })
			}
		}
	}
}

/** Items affected by an entry action, including all descendants of a folder. */
internal fun materialMenuItems(library: AssetPool, id: String): List<ImageAsset> =
	library.asset(id)?.let(::listOf) ?: library.folder(id)?.let { folder ->
		val descendants = library.subtree(folder.id)
		library.assets.filter { it.folderId in descendants }
	}.orEmpty()

/** Descendant entry handlers consume their press before the background sees the final event pass. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.materialBackgroundMenu(onMenu: (Offset) -> Unit): Modifier =
	onPointerEvent(PointerEventType.Press, PointerEventPass.Final) { event ->
		if (event.button == PointerButton.Secondary && event.changes.none { it.isConsumed }) {
			onMenu(event.changes.first().position)
			event.changes.forEach { it.consume() }
		}
	}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.materialEntryMenu(onMenu: (Offset) -> Unit): Modifier =
	onPointerEvent(PointerEventType.Press) { event ->
		if (event.button == PointerButton.Secondary) {
			onMenu(event.changes.first().position)
			event.changes.forEach { it.consume() }
		}
	}

/**
 * The material browser: a slim folder tree beside the open folder's contents - its folders, then its items, as a grid
 * or a list - under a path bar that walks back up; the divider between them drags to share the width. Double-click
 * opens a folder, or an item in the material window to look at and paint; an item or folder dragged onto an edit
 * canvas is placed where it lands, onto a folder (tile, tree row or path segment) it moves there. Files dropped from
 * the system import into the folder under the pointer. A folder read from a PSD or CMO3 shows that file. Every change
 * is one undoable document edit.
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MaterialsPanel(state: PSD2LiveState, vm: PSD2LiveViewModel) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val window = LocalAwtWindow.current
	val density = androidx.compose.ui.platform.LocalDensity.current
	val library = state.assets
	val referenceGraph = remember(library, state.layerAssetIds, state.scene, state.atlas) {
		vm.assetReferenceGraph(state)
	}
	val references = remember(library, referenceGraph) {
		if (referenceGraph == null) emptyMap()
		else library.assets.associate { it.id.raw to referenceGraph.layersUsing(it.id) }.filterValues { it.isNotEmpty() }
	}
	val unusedCount = remember(library, referenceGraph) {
		referenceGraph?.unusedAssets()?.size ?: 0
	}
	var folderId by remember { mutableStateOf<String?>(null) }
	if (folderId != null && library.folder(folderId!!) == null) folderId = null
	var view by remember { mutableStateOf(MaterialView.GRID) }
	var query by remember { mutableStateOf("") }
	var thumb by remember { mutableStateOf(88f) }
	var selected by remember { mutableStateOf<String?>(null) }
	var showTree by remember { mutableStateOf(true) }
	var treeWidth by remember { mutableStateOf(140f) }
	// Every folder starts unfolded; a folder folded by hand stays folded, unless the open folder is inside it.
	val expanded = remember { mutableStateMapOf<String, Boolean>() }
	LaunchedEffect(folderId) { library.ancestry(folderId).drop(1).forEach { expanded.remove(it.id) } }
	var menuShown by remember { mutableStateOf(false) }
	var menuTarget by remember { mutableStateOf<String?>(null) }
	var menuBackground by remember { mutableStateOf(false) }
	var menuAt by remember { mutableStateOf(Offset.Zero) }
	var renaming by remember { mutableStateOf<String?>(null) }
	var tagging by remember { mutableStateOf<String?>(null) }
	var cascadeDeleteTarget by remember { mutableStateOf<Pair<String, List<AssetUsages>>?>(null) }
	val focusRequester = remember { FocusRequester() }
	val loaded = state.analysis != null
	val editable = loaded && !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy

	fun requestDeleteEntry(targetId: String) {
		val item = library.asset(targetId)
		val folder = library.folder(targetId)
		if (item?.isReadOnly == true || folder?.systemReadOnly == true) return
		val affected = materialMenuItems(library, targetId)
		val blockers = referenceGraph?.deletionBlockers(affected.mapTo(HashSet()) { it.id })?.values?.toList().orEmpty()
		if (blockers.isEmpty()) {
			vm.deleteMaterials(listOf(targetId))
		} else {
			cascadeDeleteTarget = targetId to blockers
		}
	}

	// Where each folder target sits in the window, by slot ("tile:", "tree:", "crumb:" and the folder id, ROOT for the top).
	// Plain HashMap so scrolling tiles/folders does not mutate SnapshotState on every pixel.
	val targets = remember { HashMap<String, androidx.compose.ui.geometry.Rect>() }
	fun targetAt(at: Offset): String? = targets.entries.firstOrNull { at in it.value }?.key?.substringAfter(':')
	var panelCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
	// A folder cannot move into itself or below itself.
	fun accepts(carried: String, target: String): Boolean {
		if (target == ROOT) return true
		if (target == carried) return false
		return library.folder(carried) == null || library.ancestry(target).none { it.id == carried }
	}
	// The folder a carried material would move into, lit while the pointer is over it.
	val drag by vm.materialDrag.collectAsState()
	val dropFolder = drag?.let { carried -> targetAt(carried.position)?.takeIf { accepts(carried.id, it) } }
	fun drop(): Boolean {
		val carried = vm.materialDrag.value ?: return false
		val target = targetAt(carried.position) ?: return false
		vm.cancelMaterialDrag()
		val into = target.takeUnless { it == ROOT }
		val from = library.asset(carried.id)?.folderId ?: library.folder(carried.id)?.parentId
		if (accepts(carried.id, target) && into != from) vm.moveMaterials(listOf(carried.id), into)
		return true
	}
	fun track(slot: String) = Modifier.onGloballyPositioned { c ->
		if (c.isAttached) targets[slot] = androidx.compose.ui.geometry.Rect(c.positionInWindow(),
			androidx.compose.ui.geometry.Size(c.size.width.toFloat(), c.size.height.toFloat()))
	}
	fun openMenu(id: String, root: Offset, background: Boolean = false) {
		selected = id.takeUnless { background || it == ROOT }; menuTarget = id; menuBackground = background
		menuAt = root - (panelCoordinates?.takeIf { it.isAttached }?.positionInRoot() ?: Offset.Zero)
		menuShown = true
	}

	val shown = remember(library, folderId, query) {
		val needle = query.trim()
		val folders = library.folders.filter { if (needle.isEmpty()) it.parentId == folderId else it.name.contains(needle, true) || it.tags.any { t -> t.equals(needle, true) } }
		val items = library.assets.filter {
			if (needle.isEmpty()) it.folderId == folderId
			else it.name.contains(needle, true) || (it.tags + library.ancestry(it.folderId).flatMap { f -> f.tags }).any { t -> t.equals(needle, true) }
		}
		folders.map { MaterialEntry.Folder(it) } + items.map { MaterialEntry.Item(it) }
	}
	val expandedSnapshot = expanded.toMap()
	val treeRows = remember(library, expandedSnapshot) { flattenTree(library, expandedSnapshot) }
	// Targets that no longer show do not linger.
	val live = remember(shown, treeRows, folderId, showTree) {
		buildSet {
			shown.forEach { add("tile:${it.id}") }
			if (showTree) { add("tree:$ROOT"); treeRows.forEach { if (it is TreeLine.Folder) add("tree:${it.folder.id}") } }
			add("crumb:$ROOT"); library.ancestry(folderId).forEach { add("crumb:${it.id}") }
		}
	}
	SideEffect { targets.keys.retainAll { it in live } }
	// What each folder holds directly, for its tile's count.
	val held = remember(library) { library.folders.groupingBy { it.parentId }.eachCount() to library.assets.groupingBy { it.folderId }.eachCount() }
	fun counts(id: String) = (held.first[id] ?: 0) + (held.second[id] ?: 0)

	// Files dropped from the system go into the folder under the pointer, else the open one.
	val dropZone = Modifier.fileDropZone(vm.fileDrops, "materials") { carried, _, window ->
		if (!loaded || !carried.unknown && !carried.materials) return@fileDropZone null
		val folder = when (val hit = targetAt(window)) { null -> folderId; ROOT -> null; else -> hit }
		FileDropIntent.ImportMaterials(folder, tr("drop.intent.importMaterials", folder?.let { library.folder(it)?.name } ?: tr("drop.intent.materialsRoot")))
	}
	Box(
		Modifier
			.fillMaxSize()
			.focusRequester(focusRequester)
			.focusable()
			.onPreviewKeyEvent { event ->
				if (event.type != KeyEventType.KeyDown || state.keyCapture != null || renaming != null || tagging != null) return@onPreviewKeyEvent false
				val action = state.keymap.match(event, ShortcutScope.CANVAS) ?: state.keymap.match(event, ShortcutScope.APP)
				val targetId = selected?.takeUnless { it == ROOT }
				when (action) {
					ShortcutAction.COPY -> targetId != null && vm.copyAssets(listOf(targetId))
					ShortcutAction.CUT -> editable && targetId != null && vm.cutAssets(listOf(targetId))
					ShortcutAction.PASTE -> editable && vm.pasteAssets(folderId)
					ShortcutAction.DELETE_SELECTION -> if (editable && targetId != null) { requestDeleteEntry(targetId); true } else false
					else -> false
				}
			}
			.onGloballyPositioned { panelCoordinates = it }
			.then(dropZone)
			.fileDropOutline(vm.fileDrops, "materials"),
	) {
		Column(Modifier.fillMaxSize()) {
			val labels = listOf(tr("materials.import"), tr("materials.importFolder"), tr("materials.folder.new"))
			PanelToolbar(labels = labels, search = PanelSearch(query, { query = it }, tr("materials.search"))) { labelsShown ->
				PanelToolButton(labels[0], showLabel = labelsShown > 0, enabled = loaded, tooltip = tr("materials.import.tip"), onClick = {
					val files = NativeFilePicker.chooseMaterialFiles(window)
					if (files.isNotEmpty()) vm.importMaterials(files.map { it.toPath() }, folderId)
				}) { IconAdd(Modifier.size(11.dp), colors.textPrimary) }
				// A whole folder, its subfolders kept as material folders; the file picker would open it instead.
				PanelToolButton(labels[1], showLabel = labelsShown > 1, enabled = loaded, tooltip = tr("materials.importFolder.tip"), onClick = {
					NativeFilePicker.chooseDirectory(window, title = tr("materials.importFolder.title"))?.let { vm.importMaterials(listOf(java.nio.file.Path.of(it)), folderId) }
				}) { ImportFolderGlyph(colors.textPrimary) }
				PanelToolButton(labels[2], showLabel = labelsShown > 2, enabled = loaded, tooltip = tr("materials.folder.new"), onClick = {
					vm.createMaterialFolder(uniqueName(library, folderId, tr("materials.folder.default")), folderId)
				}) { IconFolder(Modifier.size(12.dp), colors.textPrimary) }
				Spacer(Modifier.weight(1f))
				PanelToolButton(tr("materials.view.tree"), showLabel = false, enabled = true, tooltip = tr("materials.view.tree"), active = showTree,
					onClick = { showTree = !showTree }) { TreeGlyph(colors.textPrimary) }
				PanelToolButton(tr("materials.view.grid"), showLabel = false, enabled = true, tooltip = tr("materials.view.grid"), active = view == MaterialView.GRID,
					onClick = { view = MaterialView.GRID }) { GridGlyph(colors.textPrimary) }
				PanelToolButton(tr("materials.view.list"), showLabel = false, enabled = true, tooltip = tr("materials.view.list"), active = view == MaterialView.LIST,
					onClick = { view = MaterialView.LIST }) { ListGlyph(colors.textPrimary) }
			}
			// The path to the open folder: back up a level, or to any folder above; each segment takes a dragged material.
			Row(Modifier.fillMaxWidth().height(24.dp).background(colors.windowBackground).padding(horizontal = 4.dp),
				verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
				val parent = folderId?.let { library.folder(it)?.parentId }
				val up = folderId != null && query.isBlank()
				Box(Modifier.size(20.dp).clip(RoundedCornerShape(3.dp)).clickable(enabled = up) { folderId = parent }, contentAlignment = Alignment.Center) {
					Text("↑", color = if (up) colors.textPrimary else colors.textMuted.copy(alpha = 0.4f), fontSize = 12.sp)
				}
				if (query.isNotBlank()) Text(tr("materials.searching", query.trim()), color = colors.textMuted, fontSize = 10.5.sp, maxLines = 1,
					overflow = TextOverflow.Ellipsis)
				else {
					Crumb(tr("materials.root"), folderId == null, dropFolder == ROOT, track("crumb:$ROOT")) { folderId = null }
					for (folder in library.ancestry(folderId).reversed()) {
						Text("›", color = colors.textMuted, fontSize = 10.sp)
						Crumb(folder.name, folder.id == folderId, dropFolder == folder.id, track("crumb:${folder.id}")) { folderId = folder.id }
					}
				}
			}
			// Projects made before every layer had an AssetPool entry: offer to ingest the rest (dimension check avoids EDT PNG decode).
			val unlinked = remember(state.layerAssetIds, library, state.analysis?.source) {
				state.analysis?.source?.layers?.count { layer ->
					layer.bounds.width > 0 && layer.bounds.height > 0 &&
						state.layerAssetIds[layer.id.raw]?.let(library::asset) == null
				} ?: 0
			}
			if (unlinked > 0) Row(Modifier.fillMaxWidth().background(colors.windowBackground).padding(horizontal = 8.dp, vertical = 3.dp),
				verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				Text(tr("materials.adopt.notice", unlinked), color = colors.textMuted, fontSize = 10.5.sp, maxLines = 2,
					overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
				io.github.psd2live.ui.components.CompactButton(tr("materials.adopt.action"), onClick = { vm.adoptLayerAssets() }, height = 22.dp)
			}
			Divider(color = colors.divider)
			if (!loaded) {
				Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
					Text(tr("canvas.preview.empty"), style = typography.caption.copy(fontSize = 11.sp), color = colors.textMuted)
				}
				return@Column
			}
			Row(Modifier.weight(1f).fillMaxWidth()) {
				if (showTree) {
					// The folder tree: every folder at a glance, a drop target for files and materials alike.
					var treeOrigin by remember { mutableStateOf(Offset.Zero) }
					LazyColumn(Modifier.width(treeWidth.dp).fillMaxHeight().background(colors.panelElevated.copy(alpha = 0.35f))
						.onGloballyPositioned { treeOrigin = it.positionInRoot() }
						.materialBackgroundMenu { openMenu(ROOT, treeOrigin + it, background = true) }) {
						item(key = ROOT) {
							var origin by remember { mutableStateOf(Offset.Zero) }
							FolderRow(tr("materials.root"), null, 0, folderId == null, dropFolder == ROOT, false, null,
								track("tree:$ROOT").onGloballyPositioned { origin = it.positionInRoot() }, { folderId = null; query = "" }, {},
								{ at -> openMenu(ROOT, origin + at) })
						}
						items(treeRows, key = { it.key }) { line ->
							when (line) {
								is TreeLine.Folder -> {
									val folder = line.folder
									var origin by remember { mutableStateOf(Offset.Zero) }
									FolderRow(folder.name, fileKind(folder), line.depth + 1, folder.id == folderId, dropFolder == folder.id,
										counts(folder.id) > 0, expanded[folder.id] != false,
										track("tree:${folder.id}").onGloballyPositioned { origin = it.positionInRoot() },
										{ folderId = folder.id; query = "" }, { expanded[folder.id] = expanded[folder.id] == false }, { at -> openMenu(folder.id, origin + at) })
								}
								is TreeLine.Item -> TreeItemRow(line.item, line.depth + 1, line.item.id.raw == selected, vm,
									{ runQuietly { focusRequester.requestFocus() }; selected = line.item.id.raw; vm.showInMaterialEditor(line.item.id.raw) }, { vm.openMaterialEditor(line.item.id.raw) },
									{ at -> openMenu(line.item.id.raw, at) }, ::drop)
							}
						}
					}
					// The divider drags to share the width between the tree and the contents.
					val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
					val hovered by interaction.collectIsHoveredAsState()
					var resizing by remember { mutableStateOf(false) }
					Box(Modifier.width(5.dp).fillMaxHeight().hoverable(interaction)
						.pointerHoverIcon(PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.E_RESIZE_CURSOR)))
						.drawBehind {
							drawLine(if (hovered || resizing) colors.accent else colors.divider, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx())
						}
						.pointerInput(Unit) {
							detectDragGestures(onDragStart = { resizing = true }, onDragEnd = { resizing = false }, onDragCancel = { resizing = false }) { change, delta ->
								change.consume()
								treeWidth = (treeWidth + delta.x / density.density).coerceIn(72f, 360f)
							}
						})
				}
				var contentOrigin by remember { mutableStateOf(Offset.Zero) }
				Box(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { contentOrigin = it.positionInRoot() }
					.materialBackgroundMenu { openMenu(folderId ?: ROOT, contentOrigin + it, background = true) }) {
					if (shown.isEmpty()) Text(if (query.isBlank()) tr("materials.empty") else tr("materials.noMatch"), style = typography.caption.copy(fontSize = 11.sp),
						color = colors.textMuted, modifier = Modifier.align(Alignment.Center).padding(12.dp))
					val select: (MaterialEntry) -> Unit = { entry ->
						runQuietly { focusRequester.requestFocus() }
						selected = entry.id
						if (entry is MaterialEntry.Item) vm.showInMaterialEditor(entry.id)
					}
					val open: (MaterialEntry) -> Unit = { entry -> if (entry is MaterialEntry.Folder) { folderId = entry.id; query = "" } else vm.openMaterialEditor(entry.id) }
					val materialCacheWindow = remember { LazyLayoutCacheWindow(ahead = 320.dp, behind = 240.dp) }
					when (view) {
						MaterialView.GRID -> {
							val gridState = rememberLazyGridState()
							LazyVerticalGrid(GridCells.Adaptive(thumb.dp + 14.dp), Modifier.fillMaxSize().padding(4.dp), state = gridState, cacheWindow = materialCacheWindow) {
								items(shown, key = { it.id }) { entry ->
									MaterialTile(entry, thumb.dp, entry.id == selected, entry.id == dropFolder, references[entry.id].orEmpty(), state,
										counts(entry.id), vm, if (entry is MaterialEntry.Folder) track("tile:${entry.id}") else Modifier,
										{ select(entry) }, { open(entry) }, { at -> openMenu(entry.id, at) }, ::drop, first = entry == shown.first())
								}
							}
						}
						MaterialView.LIST -> {
							val listState = rememberLazyListState()
							LazyColumn(Modifier.fillMaxSize(), state = listState, cacheWindow = materialCacheWindow) {
								items(shown, key = { it.id }) { entry ->
									MaterialRow(entry, entry.id == selected, entry.id == dropFolder, references[entry.id].orEmpty(), state, counts(entry.id), vm,
										if (entry is MaterialEntry.Folder) track("tile:${entry.id}") else Modifier,
										{ select(entry) }, { open(entry) }, { at -> openMenu(entry.id, at) }, ::drop)
								}
							}
						}
					}
				}
			}
			Divider(color = colors.divider)
			Row(Modifier.fillMaxWidth().height(22.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				val chosen = selected?.let(library::asset)
				Text(chosen?.let { "${it.name} · ${it.width}×${it.height}" } ?: tr("materials.count", library.assets.size, library.folders.size),
					style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted,
					modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
				if (unusedCount > 0 && editable) {
					CompactButton(tr("materials.purgeUnusedCount", unusedCount), onClick = { vm.purgeUnusedAssets() }, height = 18.dp)
				}
				if (view == MaterialView.GRID) CompactSlider(thumb, { thumb = it }, valueRange = 48f..200f, modifier = Modifier.width(90.dp), height = 12.dp)
			}
		}

		// Unified cascading context menu for the clicked material/folder or background.
		val target = menuTarget
		if (menuShown) {
			val close = { menuShown = false }
			fun importInto(into: String?) {
				close()
				val files = NativeFilePicker.chooseMaterialFiles(window)
				if (files.isNotEmpty()) vm.importMaterials(files.map { it.toPath() }, into)
			}
			fun importFolderInto(into: String?) {
				close()
				NativeFilePicker.chooseDirectory(window, title = tr("materials.importFolder.title"))?.let { vm.importMaterials(listOf(java.nio.file.Path.of(it)), into) }
			}
			val isBg = target == ROOT || menuBackground
			val item = if (isBg) null else target?.let(library::asset)
			val folder = if (isBg) null else target?.let(library::folder)
			val readOnly = item?.isReadOnly == true || folder?.systemReadOnly == true

			val topActions = if (!isBg && (item != null || folder != null) && !readOnly) {
				val entryTarget = requireNotNull(target)
				val pasteTargetFolder = folder?.id ?: item?.folderId
				val affectedForDelete = materialMenuItems(library, entryTarget)
				val usageCount = affectedForDelete.sumOf { referenceGraph?.refCount(it.id) ?: (references[it.id.raw].orEmpty().size) }
				val deleteTooltip = if (usageCount > 0) tr("materials.menu.deleteCascade") else tr("materials.menu.delete")
				listOf(
					FloatingMenuAction(
						label = tr("objectOps.cut"),
						tooltip = shortcutTooltip(tr("objectOps.cut"), state.keymap.labelFor(ShortcutAction.CUT)),
						enabled = editable,
						icon = { GridIcon(Modifier.size(13.dp), it) { cutScissors() } },
						onClick = { close(); vm.cutAssets(listOf(entryTarget)) },
					),
					FloatingMenuAction(
						label = tr("objectOps.copy"),
						tooltip = shortcutTooltip(tr("objectOps.copy"), state.keymap.labelFor(ShortcutAction.COPY)),
						enabled = true,
						icon = { GridIcon(Modifier.size(13.dp), it) { copySheets() } },
						onClick = { close(); vm.copyAssets(listOf(entryTarget)) },
					),
					FloatingMenuAction(
						label = tr("objectOps.paste"),
						tooltip = shortcutTooltip(tr("objectOps.paste"), state.keymap.labelFor(ShortcutAction.PASTE)),
						enabled = editable && vm.hasObjectClipboard(),
						icon = { GridIcon(Modifier.size(13.dp), it) { pasteBoard() } },
						onClick = { close(); vm.pasteAssets(pasteTargetFolder) },
					),
					FloatingMenuAction(
						label = tr("materials.menu.rename"),
						tooltip = tr("materials.menu.rename"),
						enabled = editable,
						icon = { IconManualEdits(Modifier.size(13.dp), it) },
						onClick = { close(); renaming = entryTarget },
					),
					FloatingMenuAction(
						label = tr("canvas.hierarchy.action.delete"),
						tooltip = deleteTooltip,
						enabled = editable,
						danger = true,
						icon = { IconTrash(Modifier.size(13.dp), it) },
						onClick = { close(); requestDeleteEntry(entryTarget) },
					),
				)
			} else emptyList()

			val items = contextMenuItems {
				if (isBg) {
					val into = target?.takeUnless { it == ROOT }
					section(into?.let(library::folder)?.name ?: tr("materials.root"))
					action(tr("materials.folder.new"), enabled = editable, icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = {
						close(); vm.createMaterialFolder(uniqueName(library, into, tr("materials.folder.default")), into)
					})
					action(tr("materials.import"), enabled = editable, icon = { IconAdd(Modifier.size(12.dp), it) }, onClick = { importInto(into) })
					action(tr("materials.importFolder"), enabled = editable, icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = { importFolderInto(into) })
					if (unusedCount > 0) {
						divider()
						action(
							label = tr("materials.purgeUnused"),
							enabled = editable,
							danger = true,
							trailing = "$unusedCount",
							icon = { IconTrash(Modifier.size(12.dp), it) },
							onClick = { close(); vm.purgeUnusedAssets() },
						)
					}
				} else if (item != null || folder != null) {
					val entryTarget = requireNotNull(target)
					val affected = materialMenuItems(library, entryTarget)
					val ids = affected.mapTo(HashSet()) { it.id.raw }
					val users = affected.flatMap { references[it.id.raw].orEmpty() }.distinct()
					val layerNames = state.analysis?.source?.layers?.associate { it.id.raw to it.name }.orEmpty()

					section(item?.name ?: folder!!.name)
					if (item != null && !item.isReadOnly) {
						action(tr("materials.menu.edit"), icon = { IconManualEdits(Modifier.size(12.dp), it) }, onClick = {
							close(); vm.openMaterialEditor(item.id.raw)
						})
					}
					if (folder != null) {
						action(tr("materials.menu.open"), trailing = fileKind(folder), icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = {
							close(); folderId = folder.id; query = ""
						})
					}
					if (!readOnly && affected.isNotEmpty()) {
						action(tr("materials.menu.place"), enabled = editable, icon = { IconAdd(Modifier.size(12.dp), it) }, onClick = {
							close(); vm.placeMaterial(entryTarget, reference = false)
						})
					}
					val layer = state.selectedLayerId?.takeIf { id -> state.analysis?.source?.layers?.any { it.id.raw == id } == true }
					if (item != null && !item.isReadOnly && layer != null) {
						action(tr("materials.menu.replace"), enabled = editable, onClick = { close(); vm.replaceLayerWithMaterial(layer, item.id.raw) })
					}
					if (!readOnly && (item != null || affected.isNotEmpty())) {
						val out = tr("references.notInModel")
						submenu(
							id = "addReference",
							label = tr("materials.menu.addReference"),
							enabled = editable,
							icon = { IconReferenceImage(it, 12.dp) },
						) {
							section(tr("materials.menu.addReference"))
							if (item != null) action(tr("references.mode.background"), enabled = editable, trailing = out, onClick = { close(); vm.setLayoutReference(item.id.raw, under = true) })
							if (affected.isNotEmpty()) action(tr("references.mode.layer"), enabled = editable, trailing = tr("references.inModel"), onClick = { close(); vm.placeMaterial(entryTarget, reference = true) })
							if (item != null) action(tr("references.mode.foreground"), enabled = editable, trailing = out, onClick = { close(); vm.setLayoutReference(item.id.raw) })
						}
					}
					addMaterialLocate(users, layerNames) { close(); vm.selectLayer(it) }

					divider()
					if (item != null && item.kind == AssetKind.VECTOR) {
						if (state.canSetResolution(item)) {
							action(tr("materials.menu.resolution"), enabled = editable, trailing = "${item.width}×${item.height}", onClick = {
								close(); vm.requestSvgResolution(item.id.raw)
							})
						}
						action(tr("svg.order.title"), onClick = { close(); vm.showSvgOrder(materialId = item.id.raw) })
						action(tr("materials.menu.splitSvg"), enabled = editable, onClick = { close(); vm.requestSvgSplit(item.id.raw) })
					} else if (item != null && !item.isReadOnly) {
						action(tr("materials.menu.enhance"), enabled = editable, onClick = {
							close()
							vm.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Materials(setOf(item.id.raw)))
						})
					} else if (folder != null && !folder.systemReadOnly && affected.isNotEmpty()) {
						val bitmapItems = affected.filter { it.kind != AssetKind.VECTOR }
						if (bitmapItems.isNotEmpty()) {
							action(tr("materials.menu.enhance"), enabled = editable, onClick = {
								close()
								vm.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Materials(affected.mapTo(LinkedHashSet()) { it.id.raw }))
							})
						} else if (affected.size == 1 && state.canSetResolution(affected.single())) {
							action(tr("materials.menu.resolution"), enabled = editable, trailing = "${affected.single().width}×${affected.single().height}", onClick = {
								close(); vm.requestSvgResolution(affected.single().id.raw)
							})
						}
					}

					if (!readOnly) {
						divider()
						action(tr("materials.menu.tags"), enabled = editable, onClick = { close(); tagging = entryTarget })
						if (affected.isNotEmpty()) {
							val allReference = affected.all { it.defaultReference }
							action(tr("materials.menu.defaultReference"), enabled = editable, selected = allReference, onClick = {
								close(); vm.markMaterialsReference(listOf(entryTarget), !allReference)
							})
						}
						if (folder != null) {
							submenu(id = "folderOps", label = tr("materials.menu.importHere"), enabled = editable, icon = { IconFolder(Modifier.size(12.dp), it) }) {
								action(tr("materials.folder.new"), enabled = editable, onClick = { close(); vm.createMaterialFolder(uniqueName(library, folder.id, tr("materials.folder.default")), folder.id) })
								action(tr("materials.menu.importHere"), enabled = editable, onClick = { importInto(folder.id) })
								action(tr("materials.menu.importFolderHere"), enabled = editable, onClick = { importFolderInto(folder.id) })
								if (affected.isNotEmpty()) {
									divider()
									action(tr("materials.menu.exportPsd"), enabled = editable, onClick = {
										close()
										NativeFilePicker.chooseSavePsdFile(window, folder.name)?.let { vm.exportMaterialFolder(folder.id, java.nio.file.Path.of(it)) }
									})
								}
							}
						}
						val parent = item?.folderId ?: folder?.parentId
						if (parent != null) {
							action(tr("materials.menu.moveUp"), enabled = editable, onClick = {
								close(); vm.moveMaterials(listOf(entryTarget), library.folder(parent)?.parentId)
							})
						}
					}
				}
			}

			if (topActions.isNotEmpty() || items.isNotEmpty()) {
				PressMenu(expanded = true, press = menuAt, onDismissRequest = close) {
					key(menuTarget, menuBackground, menuShown) {
						CascadingContextMenu(items = items, topActions = topActions, width = 236.dp)
					}
				}
			}
		}

		cascadeDeleteTarget?.let { (targetId, blockers) ->
			val targetName = library.asset(targetId)?.name ?: library.folder(targetId)?.name ?: targetId
			val layerNames = state.analysis?.source?.layers?.associate { it.id.raw to it.name }.orEmpty()
			val drawableNames = state.previewModel?.rig?.puppet?.drawables?.associate { it.id.raw to it.name }.orEmpty()
			AssetCascadeDeleteDialog(
				targetName = targetName,
				blockers = blockers,
				layerNames = layerNames,
				drawableNames = drawableNames,
				onDismiss = { cascadeDeleteTarget = null },
				onConfirmCascade = {
					cascadeDeleteTarget = null
					vm.deleteMaterials(listOf(targetId), cascade = true)
				},
			)
		}

		tagging?.let { id ->
			val tags = library.asset(id)?.tags ?: library.folder(id)?.tags ?: run { tagging = null; return@let }
			NameDialog(tr("materials.menu.tags"), tags.joinToString(", "), onDismiss = { tagging = null }, allowEmpty = true,
				hint = tr("materials.tags.hint")) { text ->
				tagging = null
				vm.tagMaterials(listOf(id), text.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet())
			}
		}
		renaming?.let { id ->
			val current = library.asset(id)?.name ?: library.folder(id)?.name ?: run { renaming = null; return@let }
			NameDialog(tr("materials.menu.rename"), current, onDismiss = { renaming = null }) { name -> renaming = null; vm.renameMaterial(id, name) }
		}
	}
}

private const val ROOT = "#root"

private fun uniqueName(library: AssetPool, parent: String?, base: String): String {
	val names = library.folders.filter { it.parentId == parent }.mapTo(HashSet()) { it.name }
	return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it !in names }
}

/** A line of the folder tree: a folder, or an item in one. */
private sealed interface TreeLine {
	val key: String
	val depth: Int
	data class Folder(val folder: AssetFolder, override val depth: Int) : TreeLine { override val key get() = "f:" + folder.id }
	data class Item(val item: ImageAsset, override val depth: Int) : TreeLine { override val key get() = "i:" + item.id.raw }
}

/**
 * The tree in display order with depth: in each folder its folders, then its items, below unfolded folders only (all
 * but those folded by hand).
 */
private fun flattenTree(library: AssetPool, expanded: Map<String, Boolean>): List<TreeLine> {
	val folders = library.folders.groupBy { it.parentId }
	val items = library.assets.groupBy { it.folderId }
	val out = ArrayList<TreeLine>()
	fun visit(parent: String?, depth: Int) {
		for (folder in folders[parent].orEmpty()) {
			out += TreeLine.Folder(folder, depth)
			if (expanded[folder.id] != false) visit(folder.id, depth + 1)
		}
		for (item in items[parent].orEmpty()) out += TreeLine.Item(item, depth)
	}
	visit(null, 0)
	return out
}

/** An item of the tree: its thumbnail and name; it drags, opens and has its menu as a tile does. */
@Composable
private fun TreeItemRow(item: ImageAsset, depth: Int, selected: Boolean, vm: PSD2LiveViewModel, onSelect: () -> Unit, onOpen: () -> Unit,
                        onMenu: (Offset) -> Unit, onDrop: () -> Boolean) {
	val colors = LocalToolColors.current
	var origin by remember { mutableStateOf(Offset.Zero) }
	Row(Modifier.fillMaxWidth().height(22.dp).background(if (selected) colors.selection else Color.Transparent)
		.onGloballyPositioned { origin = it.positionInRoot() }
		.materialGestures(MaterialEntry.Item(item), vm, onSelect, onOpen, onMenu, onDrop) { origin }
		.padding(start = (2 + depth * 9 + 12).dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
		MaterialThumbnail(item, 32, Modifier.size(14.dp).clip(RoundedCornerShape(2.dp)))
		Spacer(Modifier.width(4.dp))
		Text(item.name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
	}
}

@Composable
private fun Crumb(label: String, current: Boolean, dropping: Boolean, modifier: Modifier, onClick: () -> Unit) {
	val colors = LocalToolColors.current
	Text(label, color = if (current) colors.textPrimary else colors.textMuted, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
		modifier = modifier.widthIn(max = 140.dp).clip(RoundedCornerShape(3.dp)).background(if (dropping) colors.accent.copy(alpha = 0.25f) else Color.Transparent)
			.clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 2.dp))
}

/** A tree row: the disclosure chevron, the folder's icon (its file's for a PSD or CMO3) and its name. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun FolderRow(name: String, kind: String?, depth: Int, selected: Boolean, dropping: Boolean, hasChildren: Boolean, open: Boolean?,
                      modifier: Modifier, onSelect: () -> Unit, onToggle: () -> Unit, onMenu: (Offset) -> Unit) {
	val colors = LocalToolColors.current
	Row(modifier.fillMaxWidth().height(22.dp)
		.background(when { dropping -> colors.accent.copy(alpha = 0.25f); selected -> colors.selection; else -> Color.Transparent })
		.materialEntryMenu(onMenu)
		.clickable(onClick = onSelect).padding(start = (2 + depth * 9).dp, end = 4.dp),
		verticalAlignment = Alignment.CenterVertically) {
		Box(Modifier.size(12.dp).clickable(enabled = hasChildren, onClick = onToggle), contentAlignment = Alignment.Center) {
			if (hasChildren) IconChevron(open == true, Modifier.size(10.dp))
		}
		val tint = if (selected) colors.selectionText else colors.textMuted
		when (kind) {
			"PSD" -> IconPsd(Modifier.size(12.dp), tint)
			"CMO3" -> IconCmo3(Modifier.size(12.dp), tint)
			else -> IconFolder(Modifier.size(12.dp), tint)
		}
		Spacer(Modifier.width(4.dp))
		Text(name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
	}
}

/**
 * Press, drag to an edit canvas to place or onto a folder to move, click to select, double-click to open, right-click
 * for the menu (at the press, in root coordinates). [onDrop] takes a drop the panel handles itself (onto a folder) and
 * says so.
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.materialGestures(entry: MaterialEntry, vm: PSD2LiveViewModel, onSelect: () -> Unit, onOpen: () -> Unit,
                                      onMenu: (Offset) -> Unit, onDrop: () -> Boolean, origin: () -> Offset): Modifier = this
	.materialEntryMenu { onMenu(origin() + it) }
	.pointerInput(entry.id) { detectTapGestures(onPress = { onSelect() }, onDoubleTap = { onOpen() }) }
	.pointerInput(entry.id) {
		detectDragGestures(
			onDragStart = { at -> onSelect(); vm.startMaterialDrag(entry.id, entry.name, origin() + at) },
			onDrag = { change, _ -> change.consume(); vm.moveMaterialDrag(origin() + change.position) },
			onDragEnd = { if (!onDrop()) vm.endMaterialDrag() },
			onDragCancel = { vm.cancelMaterialDrag() },
		)
	}

/**
 * A folder's face in the grid: a folder, or for one read from a PSD or CMO3 the file itself - a page with its kind on
 * a band - over a second page behind it, so it reads as something holding more; the count of what it holds sits in
 * the corner with an arrow that says it opens.
 */
@Composable
private fun FolderFace(kind: String?, size: Dp, count: Int, dropping: Boolean) {
	val colors = LocalToolColors.current
	val tint = if (dropping) colors.accent else colors.textMuted
	Box(Modifier.size(size).clip(RoundedCornerShape(3.dp)).background(colors.panelElevated.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
		if (kind == null) IconFolder(Modifier.size(size * 0.45f), tint)
		else {
			val band = if (kind == "PSD") colors.accent else colors.warning
			val page = size * 0.46f
			Box(Modifier.size(page * 1.1f, page * 1.3f)) {
				// The page behind: there is more inside.
				Box(Modifier.align(Alignment.TopEnd).size(page * 0.92f, page * 1.18f).clip(RoundedCornerShape(3.dp))
					.background(colors.textMuted.copy(alpha = 0.18f)).border(1.dp, colors.textMuted.copy(alpha = 0.35f), RoundedCornerShape(3.dp)))
				Column(Modifier.align(Alignment.BottomStart).size(page * 0.92f, page * 1.18f).clip(RoundedCornerShape(3.dp))
					.background(colors.panelBackground).border(1.dp, tint.copy(alpha = 0.8f), RoundedCornerShape(3.dp))) {
					Spacer(Modifier.weight(1f))
					Box(Modifier.fillMaxWidth().background(band).padding(vertical = 1.dp), contentAlignment = Alignment.Center) {
						Text(kind, color = Color.White, fontSize = (size.value * 0.11f).coerceIn(7f, 13f).sp, maxLines = 1,
							fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
					}
					Spacer(Modifier.height(page * 0.12f))
				}
			}
		}
		Row(Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(6.dp)).background(colors.panelBackground.copy(alpha = 0.85f))
			.padding(start = 4.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
			Text("$count", color = colors.textMuted, fontSize = 9.sp)
			IconChevron(false, Modifier.size(9.dp), colors.textMuted)
		}
	}
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MaterialTile(entry: MaterialEntry, size: Dp, selected: Boolean, dropping: Boolean, references: List<String>, state: PSD2LiveState, count: Int, vm: PSD2LiveViewModel,
                         target: Modifier, onSelect: () -> Unit, onOpen: () -> Unit, onMenu: (Offset) -> Unit, onDrop: () -> Boolean, first: Boolean = false) {
	val colors = LocalToolColors.current
	var origin by remember { mutableStateOf(Offset.Zero) }
	val px = with(androidx.compose.ui.platform.LocalDensity.current) { size.roundToPx() }
	val shape = RoundedCornerShape(5.dp)
	val tip = when (entry) {
		is MaterialEntry.Folder -> listOfNotNull(entry.folder.origin.takeIf { it.isNotEmpty() }, tr("materials.folder.openHint", count)).joinToString("\n")
		is MaterialEntry.Item -> listOfNotNull(entry.name, "${entry.item.width}×${entry.item.height}", entry.item.sourceUri.substringBefore('#').takeIf { it.isNotEmpty() },
			tr("materials.item.referenceHint").takeIf { entry.item.defaultReference }, tr("materials.item.openHint")).joinToString("\n")
	}
	Column(target.padding(3.dp).clip(shape)
		.background(when { dropping -> colors.accent.copy(alpha = 0.25f); selected -> colors.selection; else -> Color.Transparent })
		.border(if (dropping) 1.dp else 0.5.dp, if (dropping || selected) colors.accent.copy(alpha = 0.7f) else Color.Transparent, shape)
		.onGloballyPositioned {
			origin = it.positionInRoot()
			if (first) MaterialsPanelProbe.firstEntry = androidx.compose.ui.geometry.Rect(origin, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat()))
		}
		.materialGestures(entry, vm, onSelect, onOpen, onMenu, onDrop) { origin }
		.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
		Box(Modifier.size(size)) {
			// Sibling tooltip targets keep the image's text tip from covering the badge's mesh preview.
			io.github.psd2live.ui.views.texture.BarTooltip(tip) {
				when (entry) {
					is MaterialEntry.Item -> MaterialThumbnail(entry.item, px, Modifier.fillMaxSize().clip(RoundedCornerShape(3.dp)))
					is MaterialEntry.Folder -> FolderFace(fileKind(entry.folder), size, count, dropping)
				}
			}
			if (references.isNotEmpty()) MaterialUsageBadge(state, references, Modifier.align(Alignment.TopEnd).padding(3.dp))
			// Placed as a reference layer by default.
			if (entry is MaterialEntry.Item && entry.item.defaultReference) Box(Modifier.align(Alignment.TopStart).padding(2.dp).clip(RoundedCornerShape(3.dp))
				.background(colors.panelElevated.copy(alpha = 0.85f)).padding(1.dp)) { IconReferenceImage(colors.accent, 10.dp) }
			if (entry is MaterialEntry.Item && entry.item.kind == AssetKind.VECTOR) Text("SVG", color = colors.textMuted, fontSize = 8.sp,
				modifier = Modifier.align(Alignment.BottomStart).padding(2.dp).background(colors.panelElevated.copy(alpha = 0.8f)).padding(horizontal = 2.dp))
		}
		io.github.psd2live.ui.views.texture.BarTooltip(tip) {
			Text(entry.name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
				textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(size).padding(top = 3.dp))
		}
	}
}

@Composable
private fun MaterialRow(entry: MaterialEntry, selected: Boolean, dropping: Boolean, references: List<String>, state: PSD2LiveState, count: Int, vm: PSD2LiveViewModel, target: Modifier,
                        onSelect: () -> Unit, onOpen: () -> Unit, onMenu: (Offset) -> Unit, onDrop: () -> Boolean) {
	val colors = LocalToolColors.current
	var origin by remember { mutableStateOf(Offset.Zero) }
	Row(target.fillMaxWidth().height(30.dp)
		.background(when { dropping -> colors.accent.copy(alpha = 0.25f); selected -> colors.selection; else -> Color.Transparent })
		.onGloballyPositioned { origin = it.positionInRoot() }
		.materialGestures(entry, vm, onSelect, onOpen, onMenu, onDrop) { origin }
		.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		when (entry) {
			is MaterialEntry.Item -> MaterialThumbnail(entry.item, 48, Modifier.size(24.dp).clip(RoundedCornerShape(2.dp)))
			is MaterialEntry.Folder -> Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
				when (fileKind(entry.folder)) {
					"PSD" -> IconPsd(Modifier.size(16.dp), colors.textMuted)
					"CMO3" -> IconCmo3(Modifier.size(16.dp), colors.textMuted)
					else -> IconFolder(Modifier.size(16.dp), colors.textMuted)
				}
			}
		}
		val text = if (selected) colors.selectionText else colors.textPrimary
		Text(entry.name, color = text, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
		when (entry) {
			is MaterialEntry.Item -> {
				if (entry.item.defaultReference) io.github.psd2live.ui.views.texture.BarTooltip(tr("materials.item.referenceHint")) { IconReferenceImage(colors.accent, 12.dp) }
				Text(if (entry.item.kind == AssetKind.VECTOR) "SVG" else tr("materials.kind.bitmap"), color = colors.textMuted, fontSize = 10.sp)
				Text("${entry.item.width}×${entry.item.height}", color = colors.textMuted, fontSize = 10.sp)
				if (references.isNotEmpty()) MaterialUsageBadge(state, references)
				else Text(tr("materials.unused"), color = colors.textMuted, fontSize = 10.sp)
			}
			is MaterialEntry.Folder -> {
				fileKind(entry.folder)?.let { Text(it, color = colors.textMuted, fontSize = 10.sp) }
				Text("$count", color = colors.textMuted, fontSize = 10.sp)
				IconChevron(false, Modifier.size(10.dp), colors.textMuted)
			}
		}
	}
}

@Composable
private fun AssetCascadeDeleteDialog(
	targetName: String,
	blockers: List<AssetUsages>,
	layerNames: Map<String, String>,
	drawableNames: Map<String, String>,
	onDismiss: () -> Unit,
	onConfirmCascade: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val totalRefs = blockers.sumOf { it.totalCount }
	val referencedItems = remember(blockers, layerNames, drawableNames) {
		buildList {
			for (usage in blockers) {
				for (lid in usage.layerIds) add(tr("materials.cascade.layerRef", layerNames[lid]?.takeIf { it.isNotBlank() } ?: lid))
				for (did in usage.unlayeredDrawableIds) add(tr("materials.cascade.meshRef", drawableNames[did]?.takeIf { it.isNotBlank() } ?: did))
				for (rid in usage.referenceIds) add(tr("materials.cascade.overlayRef", rid))
			}
		}.distinct()
	}
	ModalDialogFrame(
		title = tr("materials.cascade.title"),
		onDismiss = onDismiss,
		width = 420.dp,
		onConfirm = onConfirmCascade,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss)
			CompactButton(tr("materials.cascade.confirm"), onClick = onConfirmCascade, isPrimary = true)
		},
	) {
		Text(
			text = tr("materials.cascade.body", targetName, totalRefs),
			style = typography.body,
			color = colors.textPrimary,
		)
		LazyColumn(
			modifier = Modifier
				.fillMaxWidth()
				.heightIn(max = 180.dp)
				.clip(RoundedCornerShape(4.dp))
				.background(colors.inputBackground)
				.border(1.dp, colors.border, RoundedCornerShape(4.dp))
				.padding(6.dp),
			verticalArrangement = Arrangement.spacedBy(3.dp),
		) {
			items(referencedItems) { line ->
				Text(line, style = typography.caption, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
			}
		}
	}
}

@Composable
private fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, allowEmpty: Boolean = false,
                       hint: String? = null, onConfirm: (String) -> Unit) {
	val colors = LocalToolColors.current
	var text by remember(title, initial) { mutableStateOf(initial) }
	val valid = allowEmpty || text.isNotBlank()
	val confirm = { if (valid) onConfirm(text.trim()) }
	ModalDialogFrame(title = title, onDismiss = onDismiss, width = 360.dp, onConfirm = confirm,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss)
			CompactButton(tr("dialog.ok"), onClick = confirm, enabled = valid, isPrimary = true)
		}) {
		if (hint != null) Text(hint, color = colors.textMuted, style = LocalToolTypography.current.caption)
		CompactTextField(text, { text = it }, selectAllOnFocus = true, onCommit = confirm, modifier = Modifier.fillMaxWidth())
	}
}

/** The material carried to a canvas, following the pointer over the window. */
@Composable
internal fun MaterialDragGhost(vm: PSD2LiveViewModel) {
	val drag by vm.materialDrag.collectAsState()
	val current = drag ?: return
	val colors = LocalToolColors.current
	androidx.compose.ui.window.Popup(offset = androidx.compose.ui.unit.IntOffset(current.position.x.toInt() + 12, current.position.y.toInt() + 12)) {
		Text(current.label, color = colors.textPrimary, fontSize = 11.sp, maxLines = 1,
			modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(colors.panelElevated.copy(alpha = 0.92f))
				.border(0.5.dp, colors.accent, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 3.dp))
	}
}

@Composable internal fun GridGlyph(tint: Color) = io.github.psd2live.ui.components.GridIcon(Modifier.size(12.dp), tint) {
	listOf(3f to 3f, 10f to 3f, 3f to 10f, 10f to 10f).forEach { (x, y) -> box(x, y, 5f, 5f, 1f) }
}
@Composable internal fun ListGlyph(tint: Color) = io.github.psd2live.ui.components.GridIcon(Modifier.size(12.dp), tint) {
	listOf(4f, 9f, 14f).forEach { y -> line(2.5f, y, 4f, y); line(6.5f, y, 15.5f, y) }
}
/** The folder tree's toggle: a trunk with two branches. */
@Composable private fun TreeGlyph(tint: Color) = io.github.psd2live.ui.components.GridIcon(Modifier.size(12.dp), tint) {
	line(4f, 3f, 4f, 14f); line(4f, 8f, 8f, 8f); line(4f, 14f, 8f, 14f)
	box(9f, 6f, 6f, 4f, 1f); box(9f, 12f, 6f, 4f, 1f)
}

/**
 * The mark of a layer showing a material: painting the layer paints the material, and the [shared] layers showing it
 * follow. A click opens the material in its window or unlinks the layer, whose pixels then become its own.
 */
@Composable
internal fun MaterialLinkChip(
	name: String,
	shared: Int,
	onOpen: () -> Unit,
	onUnlink: () -> Unit,
	onResolution: (() -> Unit)? = null,
	onSplitSvg: (() -> Unit)? = null,
	hdAction: Pair<String, () -> Unit>? = null,
) {
	val colors = LocalToolColors.current
	var open by remember { mutableStateOf(false) }
	Box {
		io.github.psd2live.ui.views.texture.BarTooltip(tr("materials.link.tip", name, shared)) {
			Box(Modifier.padding(start = 4.dp).size(16.dp).clip(RoundedCornerShape(3.dp)).clickable { open = !open }, contentAlignment = Alignment.Center) {
				LinkGlyph(colors.accent)
			}
		}
		io.github.psd2live.ui.views.texture.FloatingMenu(expanded = open, onDismiss = { open = false }) {
			FloatingMenuSection(name)
			FloatingMenuRow(tr("materials.menu.edit"), { open = false; onOpen() })
			if (onResolution != null) FloatingMenuRow(tr("materials.menu.resolution"), { open = false; onResolution() })
			if (onSplitSvg != null) FloatingMenuRow(tr("layers.menu.splitSvg"), { open = false; onSplitSvg() })
			hdAction?.let { (label, action) -> FloatingMenuRow(tr(label), { open = false; action() }) }
			FloatingMenuRow(tr("materials.link.unlink"), { open = false; onUnlink() })
		}
	}
}

/** Two links of a chain. */
@Composable private fun LinkGlyph(tint: Color) = io.github.psd2live.ui.components.GridIcon(Modifier.size(12.dp), tint) {
	box(2f, 6.5f, 8f, 5f, 2.5f); box(8f, 6.5f, 8f, 5f, 2.5f)
}

/** Import a folder: a folder with an arrow down into it. */
@Composable private fun ImportFolderGlyph(tint: Color) = io.github.psd2live.ui.components.GridIcon(Modifier.size(12.dp), tint) {
	box(2f, 6f, 14f, 9.5f, 1.6f); line(2.6f, 6f, 6.6f, 6f); line(9f, 1.6f, 9f, 11.2f); chevron(9f, 11.2f, 0f, 1f, 2.6f)
}
