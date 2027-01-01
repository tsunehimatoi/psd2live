/**
 * Immediate-Mode atlas viewport displaying page tiles, interactive transforms, context menu, and status chrome.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.ui.TransformHandles
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.isExternalAtlasReadOnly
import io.github.psd2live.ui.state.shownTiles
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.LocalAwtWindow
import io.github.psd2live.ui.views.rememberWindowGpu

/** Standard Cubism power-of-two page size tiers the budget offers (`256..16384`). */
internal val ATLAS_PAGE_SIZES = listOf(256, 512, 1024, 2048, 4096, 8192, 16384)

/** The committed texture snapshot the texture views read, captured again after every commit, undo or rebuild. */
@Composable
internal fun rememberTextureSnapshot(state: PSD2LiveState, vm: PSD2LiveViewModel): TextureSnapshot? =
	remember(state.previewModel, state.historySnapshot?.headNodeId, state.textureWorkspace.revision, state.projectOpenGeneration) {
		vm.textureSnapshot()
	}

/** The selection as texture layer ids of [snapshot], primary first. */
internal fun textureSelection(state: PSD2LiveState, snapshot: TextureSnapshot): List<String> =
	(listOfNotNull(state.selectedLayerId) + state.selectedLayerIds)
		.mapNotNull { snapshot.textureLayerId(it, state.previewModel) }.distinct()
		.filter { snapshot.layer(it)?.deleted != true }

/**
 * Lock-free Immediate-Mode atlas viewport: every tile drag, scale, turn, and repack commits directly to
 * the single authoritative history (with optimistic live preview during background rebuilds and zero
 * secondary blocking session bar).
 */
@Composable
fun AtlasPageView(state: PSD2LiveState, vm: PSD2LiveViewModel, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val snapshot = rememberTextureSnapshot(state, vm)
	Box(modifier.fillMaxSize().background(colors.windowBackground)) {
		if (snapshot == null || snapshot.atlas.pages.isEmpty()) {
			Text(
				tr("texture.atlas.empty"),
				style = typography.body.copy(fontSize = 11.5.sp),
				color = colors.textMuted,
				modifier = Modifier.align(Alignment.Center).padding(12.dp),
			)
			return@Box
		}
		val page = state.textureWorkspace.selectedPage.coerceIn(0, snapshot.atlas.pages.lastIndex)
		AtlasPageCanvas(state, vm, snapshot, page)
	}
}

@Composable
private fun AtlasPageCanvas(state: PSD2LiveState, vm: PSD2LiveViewModel, snapshot: TextureSnapshot, page: Int) {
	val colors = LocalToolColors.current
	val texture = state.textureWorkspace
	val atlas = snapshot.atlas
	val pageInfo = atlas.pages[page]
	val overlay = texture.shown
	val tiles = remember(snapshot, page, overlay) { snapshot.shownTiles(page, overlay) }
	val softwareCanvas by AppSettings.softwareCanvasFlow.collectAsState()
	val awtWindow = LocalAwtWindow.current
	val gpu = rememberWindowGpu()
	val gpuReady = !softwareCanvas && gpu != null && !CanvasGpu.failed
	val renderKey = remember { "atlas-page-" + java.util.UUID.randomUUID() }
	DisposableEffect(renderKey) { onDispose { CanvasGpu.release(renderKey) } }

	val tileImages = rememberTileImages(snapshot, page, enabled = !gpuReady)
	val bakedPageImage = remember(snapshot, page) { snapshot.pageImage(page) }
	val bakedPageBitmap = rememberBakedPageBitmap(bakedPageImage, enabled = !gpuReady && texture.showPage)
	val hasPendingTiles = overlay.isNotEmpty()
	val rawPageRaster = rememberRawPageRaster(snapshot, page, enabled = tiles.isEmpty() && texture.showPage && bakedPageImage == null)
	val rawPageBitmap = remember(rawPageRaster, gpuReady) {
		if (gpuReady || rawPageRaster == null) null else rgbaImageBitmap(rawPageRaster.width, rawPageRaster.height, rawPageRaster.rgba)
	}

	val selection = remember(state.selectedLayerIds, state.selectedLayerId, snapshot) { textureSelection(state, snapshot) }
	val selected = remember(selection) { selection.toSet() }
	val meshes = rememberAtlasMeshes(state, snapshot, page)
	val busy = state.isAnalyzing || state.isGenerating
	val externalReadOnly = state.isExternalAtlasReadOnly()
	val layoutBusy = busy || texture.busy

	val live = remember { AtlasLiveState() }
	remember(page, snapshot) { live.syncPageAndSnapshot(page, snapshot, gpu) }
	LaunchedEffect(texture.busy) { live.notifyChange(gpu) }
	var menu by remember { mutableStateOf<AtlasMenu?>(null) }
	val canvasOriginState = remember { mutableStateOf(Offset.Zero) }
	val focusRequester = remember { FocusRequester() }
	val density = LocalDensity.current.density
	val handles = remember(density) { TransformHandles(edges = false, unit = density) }

	val gestures = remember(vm, live, focusRequester) {
		AtlasGestureController(vm, live, focusRequester) { menu = it }
	}
	gestures.gpu = gpu
	gestures.snapshot = snapshot
	gestures.tiles = tiles
	gestures.selected = selected
	gestures.selection = selection
	gestures.busy = busy
	gestures.externalReadOnly = externalReadOnly
	gestures.keymap = state.keymap
	gestures.keyCapture = state.keyCapture
	gestures.pageWidth = pageInfo.width
	gestures.pageHeight = pageInfo.height
	gestures.handles = handles
	gestures.canvasOrigin = canvasOriginState.value

	LaunchedEffect(busy, externalReadOnly, page, tiles) {
		gestures.refreshCursor()
	}

	Box(
		Modifier
			.fillMaxSize()
			.onSizeChanged { live.setViewSize(it, gpu) }
			.onGloballyPositioned { coords ->
				val pos = coords.positionInWindow()
				if (pos != canvasOriginState.value) {
					canvasOriginState.value = pos
					gestures.canvasOrigin = pos
				}
				AtlasPageProbe.origin = pos
			}
			.then(gestures.modifier(page, pageInfo.width, pageInfo.height, density)),
	) {
		AtlasCanvasSurface(
			vm = vm,
			snapshot = snapshot,
			texture = texture,
			page = page,
			pageWidth = pageInfo.width,
			pageHeight = pageInfo.height,
			tiles = tiles,
			selected = selected,
			busy = busy || externalReadOnly,
			live = live,
			colors = colors,
			handles = handles,
			awtWindow = awtWindow,
			gpu = gpu,
			gpuReady = gpuReady,
			renderKey = renderKey,
			canvasOriginState = canvasOriginState,
			tileImages = tileImages,
			rawPageRaster = rawPageRaster,
			rawPageBitmap = rawPageBitmap,
			bakedPageImage = bakedPageImage,
			bakedPageBitmap = bakedPageBitmap,
			hasPendingTiles = hasPendingTiles,
			meshes = meshes,
			hitGrip = gestures::hitGrip,
		)

		AtlasCursorHost(live.cursorState)

		AtlasViewportChrome(vm, snapshot, texture, page, selection, layoutBusy, externalReadOnly, live, colors)

		AtlasStatusPill(
			live = live,
			snapshot = snapshot,
			tiles = tiles,
			page = page,
			pageWidth = pageInfo.width,
			pageHeight = pageInfo.height,
			busy = texture.busy,
			colors = colors,
			gpu = gpu,
			viewId = "$renderKey/status",
			composited = gpuReady,
			modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
				.padding(start = 4.dp, bottom = 4.dp, end = if (texture.heatmap) 226.dp else 46.dp)
				.height(32.dp),
		)

		AtlasContextMenu(
			menu = menu,
			onDismiss = { menu = null },
			state = state,
			vm = vm,
			snapshot = snapshot,
			selection = selection,
			busy = layoutBusy || externalReadOnly,
			onFrame = gestures::frameSelection,
			onReset = gestures::resetView,
		)
	}
}
