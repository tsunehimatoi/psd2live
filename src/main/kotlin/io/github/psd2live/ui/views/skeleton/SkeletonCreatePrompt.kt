/** Canvas prompt offering skeleton creation and atomic paired-layer splitting when no armature exists. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.document.Side
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.frostedGlass

/** Skeleton mode on a project without an armature: the canvas offers to create one rather than proposing it unasked. */
@Composable
internal fun SkeletonCreatePrompt(editor: CanvasEditor, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(
		modifier = modifier
			.widthIn(max = 280.dp)
			.frostedGlass(shape = RoundedCornerShape(8.dp), isHovered = false, elevation = 4.dp, alpha = 0.86f)
			.padding(horizontal = 16.dp, vertical = 12.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
		verticalArrangement = Arrangement.spacedBy(10.dp),
	) {
		SkeletonSplitAction(editor)
		Text(tr("skeleton.tree.emptyHint"), style = typography.caption.copy(fontSize = 12.sp),
			color = colors.textMuted, textAlign = TextAlign.Center)
		CompactButton(
			text = tr("skeleton.tree.create"),
			onClick = { editor.createSkeleton() },
			enabled = !editor.busy && !editor.skeletonCreating,
			isPrimary = true,
		)
	}
}

/** Offer one atomic split and bind only for unassigned paired artwork with two disjoint sides. */
@Composable
internal fun SkeletonSplitAction(editor: CanvasEditor) {
    val model = editor.state.previewModel ?: return
    val splits by produceState(emptyList<WorkspacePsdGuide.Split>(), model) {
        value = runInterruptible(Dispatchers.Default) {
            model.analysis.layers.filter { WorkspacePsdGuide.isPairedSkeletonArt(it.semantic.tag, it.semantic.side) }.mapNotNull { layer ->
                val id = layer.source.id.raw
                val plan = WorkspacePartitionEdits.componentPlan(model, id) ?: return@mapNotNull null
                WorkspacePsdGuide.defaultSplit(id, layer.source.name, plan).takeIf { it.sides.toSet() == setOf(Side.LEFT, Side.RIGHT) }
            }
        }
    }
    if (splits.isEmpty()) return
    val label = tr("skeleton.splitAndBind", splits.size)
    CompactButton(text = label, enabled = !editor.state.workspaceEditBusy, onClick = {
        val vm = editor.viewModel
        val expected = vm.currentWorkspaceState() ?: return@CompactButton
        if (editor.state.previewModel !== model || editor.committedSkeleton != null) return@CompactButton
        vm.saveDocumentEdits(expected, label, splits.map { it.operation() } +
            WorkspaceDocumentOperation("skeleton_auto", JsonObject(emptyMap()))) { failure ->
            if (failure != null) vm.setErrorMessage(failure)
        }
    })
}
