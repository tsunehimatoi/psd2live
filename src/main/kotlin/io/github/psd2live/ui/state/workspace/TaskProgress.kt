/** Bottom status bar task progress indicator model and priority resolver. */
package io.github.psd2live.ui.state

import io.github.psd2live.i18n.tr

/** The single task indicator displayed in the bottom status bar. */
internal data class TaskProgress(
    val text: String,
    val fraction: Float? = null,
    val canCancelBake: Boolean = false,
)

internal fun taskProgress(
    state: PSD2LiveState,
    baking: PSD2LiveViewModel.SimulationBaking?,
    project: PSD2LiveViewModel.ProjectProgress? = null,
    guide: TaskProgress? = null,
): TaskProgress? {
    // Baking may run inside another workspace operation; prefer its detailed progress.
    if (baking != null) {
        val text = if (baking.count > 1) {
            tr("sim.bakingBatch", baking.id, baking.index + 1, baking.count)
        } else tr("sim.bakingOne", baking.id)
        return TaskProgress(text, baking.overall.coerceIn(0f, 1f), canCancelBake = true)
    }
    if (project != null) return TaskProgress(project.text, project.fraction)
    return when {
        state.isBusy || state.isExportingPsd -> TaskProgress(
            state.statusText,
            if (state.isIndeterminateProgress) null else state.progress.coerceIn(0f, 1f),
        )
        state.canvasEditBusy -> TaskProgress(state.statusText)
        else -> guide
    }
}
