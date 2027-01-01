/**
 * Floating top/bottom toolbars, external-atlas banner, progress pill, notices, heatmap legend, and options rail for the atlas viewport.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.IconMeshWireframe
import io.github.psd2live.ui.components.IconTextureView
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.TextureWorkspaceState
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.frostedGlass
import io.github.psd2live.ui.views.CanvasOptionsRail
import io.github.psd2live.ui.views.RailDivider
import io.github.psd2live.ui.views.RailToggle

/** Floating top/bottom toolbars, external-atlas banner, real progress bar, notices, heatmap legend, and options rail. */
@Composable
internal fun BoxScope.AtlasViewportChrome(
	vm: PSD2LiveViewModel,
	snapshot: TextureSnapshot,
	texture: TextureWorkspaceState,
	page: Int,
	selection: List<String>,
	layoutBusy: Boolean,
	externalReadOnly: Boolean,
	live: AtlasLiveState,
	colors: ToolColors,
) {
	val atlas = snapshot.atlas
	val canEditLayout = !layoutBusy && !externalReadOnly

	FloatingBar(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp)) {
		var arrangeMenu by remember { mutableStateOf(false) }
		Box {
			AccentSplitButton(
				label = tr("texture.atlas.arrange"),
				icon = { if (texture.arrangeByMesh) IconArrangeMesh(it) else IconArrangeRect(it) },
				onClick = { vm.arrangeAtlas(snapshot, selection) },
				open = arrangeMenu,
				onMenu = { arrangeMenu = !arrangeMenu },
				enabled = canEditLayout,
				tooltip = tr(if (texture.busy) "texture.atlas.arranging" else "texture.atlas.arrangeHint"),
				menuTooltip = tr("texture.atlas.arrangeMenu"),
			)
			FloatingMenu(arrangeMenu, { arrangeMenu = false }, width = 270.dp) {
				FloatingMenuSection(tr("texture.atlas.arrangeMethod"))
				FloatingMenuRadio(
					tr("texture.atlas.arrangeByMesh"),
					texture.arrangeByMesh,
					{ vm.setTextureArrangeOptions(true, texture.arrangeSelectionOnly) },
					hint = tr("texture.atlas.arrangeMeshHint"),
					icon = { IconArrangeMesh(it) },
				)
				FloatingMenuRadio(
					tr("texture.atlas.arrangeByRect"),
					!texture.arrangeByMesh,
					{ vm.setTextureArrangeOptions(false, texture.arrangeSelectionOnly) },
					hint = tr("texture.atlas.arrangeRectHint"),
					icon = { IconArrangeRect(it) },
				)
				FloatingMenuDivider()
				FloatingMenuSection(tr("texture.atlas.arrangeScope"))
				FloatingMenuRadio(
					tr("texture.atlas.arrangeAll"),
					!texture.arrangeSelectionOnly,
					{ vm.setTextureArrangeOptions(texture.arrangeByMesh, false) },
					hint = tr("texture.atlas.arrangeAllHint"),
					icon = { IconAtlasPages(it) },
				)
				FloatingMenuRadio(
					tr("texture.atlas.arrangeSelection"),
					texture.arrangeSelectionOnly,
					{ vm.setTextureArrangeOptions(texture.arrangeByMesh, true) },
					hint = tr("texture.atlas.arrangeSelectionHint"),
					icon = { IconArrangeSelection(it) },
				)
			}
		}
		BarDivider()
		BarChip(
			tr("texture.atlas.auto"),
			atlas.auto && !externalReadOnly,
			{ vm.setAtlasAuto(snapshot, !atlas.auto) },
			enabled = canEditLayout,
			tooltip = tr("texture.atlas.autoHint"),
			icon = { IconArrangeAuto(it) },
		)
		BarChip(
			tr("texture.atlas.localAvoidance"),
			texture.localAvoidance,
			{ vm.setTextureLocalAvoidance(!texture.localAvoidance) },
			enabled = !externalReadOnly,
			tooltip = tr("texture.atlas.localAvoidanceHint"),
			icon = { IconLocalAvoidance(it) },
		)
	}

	FloatingBar(Modifier.align(Alignment.TopEnd).padding(end = 8.dp, top = 8.dp)) {
		BarChip(
			label = "P${page + 1}/${atlas.pages.size}",
			selected = texture.showPageStrip,
			onClick = { vm.setTextureShowPageStrip(!texture.showPageStrip) },
			tooltip = tr("texture.pageStrip.toggleHint"),
			icon = { IconPageStrip(it) },
		)
		BarDivider()
		var budgetMenu by remember { mutableStateOf(false) }
		Box {
			BarChip(
				tr("texture.atlas.budgetSummary", atlas.budget.pageSize, atlas.pages.size, atlas.budget.maxPages),
				false,
				{ budgetMenu = !budgetMenu },
				tooltip = tr("texture.atlas.budget"),
				chevron = true,
				open = budgetMenu,
				icon = { IconAtlasPages(it) },
			)
			FloatingMenu(budgetMenu, { budgetMenu = false }, width = 278.dp, alignment = Alignment.TopEnd) {
				FloatingMenuSection(tr("texture.atlas.budget"))
				Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
					AtlasPackConfigControls(vm, snapshot, canEditLayout, labelWidth = 104.dp)
				}
			}
		}
	}

	Column(
		modifier = Modifier.align(Alignment.TopCenter).padding(top = 42.dp, start = 8.dp, end = 8.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
		verticalArrangement = Arrangement.spacedBy(6.dp),
	) {
		if (externalReadOnly) {
			ExternalAtlasBanner(
				enabled = !layoutBusy,
				onTakeOver = { vm.takeOverExternalAtlas(snapshot) },
			)
		}
		if (texture.busy) {
			AtlasProgressPill(
				label = texture.operationLabel ?: tr("texture.atlas.arranging"),
				progress = texture.progress,
				onCancel = { vm.cancelTextureOperation() },
			)
		}
		val messages = (texture.error?.let { listOf(it to colors.error) }.orEmpty() + atlas.notices.map { it to colors.warning }).take(3)
		var dismissed by remember(snapshot.state) { mutableStateOf(false) }
		if (messages.isNotEmpty() && (!dismissed || texture.error != null)) {
			NoticeBanner(
				messages,
				onClose = { dismissed = true; vm.clearTextureError() },
			)
		}
	}

	if (texture.showPageStrip && atlas.pages.isNotEmpty()) {
		AtlasPageStrip(
			snapshot = snapshot,
			selectedPage = page,
			selection = selection,
			busy = layoutBusy,
			externalReadOnly = externalReadOnly,
			live = live,
			vm = vm,
			modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 42.dp),
		)
	}

	if (texture.heatmap) {
		Box(
			Modifier.align(Alignment.BottomEnd).padding(end = 50.dp, bottom = 8.dp).width(170.dp)
				.frostedGlass(RoundedCornerShape(6.dp), elevation = 2.dp, alpha = 0.82f)
				.padding(horizontal = 8.dp, vertical = 5.dp),
		) { HeatLegend() }
	}
	CanvasOptionsRail(Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 8.dp)) {
		RailToggle(tr("texture.atlas.showPage"), texture.showPage, { IconTextureView(tint = it) }) { vm.setTextureShowPage(!texture.showPage) }
		RailToggle(tr("texture.atlas.meshes"), texture.showMeshes, { IconMeshWireframe(tint = it) }) { vm.setTextureShowMeshes(!texture.showMeshes) }
		RailToggle(tr("texture.atlas.outlines"), texture.showOutlines, { IconTileOutlines(it) }) { vm.setTextureOutlines(!texture.showOutlines) }
		RailDivider()
		RailToggle(tr("texture.atlas.heatmap"), texture.heatmap, { IconHeatmap() }) { vm.setTextureHeatmap(!texture.heatmap) }
	}
}
