package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.TutorialPath
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What the app's pages do outside themselves: files to pick, tutorials to start, folders to reveal. */
@Stable
internal class PageActions(
	val onOpenTutorialCatalog: (() -> Unit)?,
	val onStartTutorial: ((TutorialId) -> Unit)?,
	val onStartTutorialPath: ((TutorialId, TutorialPath) -> Unit)?,
	val onOpenAny: (() -> Unit)?,
	val onOpenProject: (() -> Unit)?,
	val onOpenPsd: (() -> Unit)?,
	val onOpenCmo3: (() -> Unit)?,
	val onReplaceCmo3: (() -> Unit)?,
	val onRevealFile: (String) -> Unit,
	/** A file is being dragged over the window; the start page shows where it will land. */
	val filesDragging: Boolean,
	val start: StartPageModel,
)

/** The content of one panel of an app page. */
@Composable
internal fun PageModuleContent(id: String, state: PSD2LiveState, viewModel: PSD2LiveViewModel, actions: PageActions) {
	when (id) {
		START_MAIN -> StartMainPanel(state, viewModel, actions)
		START_DETAILS -> StartDetailsPanel(state, viewModel, actions)
		PSD_GUIDE_CONTENT -> PsdGuideContentPanel(viewModel)
		PSD_GUIDE_CONTROLS -> PsdGuideControlsPanel(viewModel, actions)
		TEXTURE_ENHANCE_CONTENT -> io.github.psd2live.ui.components.TextureEnhancePage(state, viewModel)
		LOGIC_GRAPH_CONTENT -> LogicGraphPanel(state, viewModel)
	}
}

/** A dock panel's title on an app page: a topic panel is named after the topic it shows, a contents panel after its page. */
internal fun pageModuleTitle(id: String, viewModel: PSD2LiveViewModel): String = when (id) {
	START_MAIN -> startSectionTitle(viewModel.startSection)
	START_DETAILS -> startDetailsTitle(viewModel.startSection)
	PSD_GUIDE_CONTENT -> pageTitle(AppPage.PSD_GUIDE)
	PSD_GUIDE_CONTROLS -> psdGuideControlsTitle(viewModel)
	TEXTURE_ENHANCE_CONTENT -> pageTitle(AppPage.TEXTURE_ENHANCE)
	LOGIC_GRAPH_CONTENT -> pageTitle(AppPage.LOGIC_GRAPH)
	else -> moduleTitle(id)
}

/** The help content panel's title: the page shown in the manual and the tutorials, the topic otherwise. */
internal fun helpContentTitle(viewModel: PSD2LiveViewModel): String =
	if (viewModel.helpTab == HelpTab.MANUAL || viewModel.helpTab == HelpTab.TUTORIALS)
		Manual.texts(io.github.psd2live.i18n.I18n.currentLanguage)[viewModel.helpPage]?.title ?: tr(viewModel.helpTab.labelKey)
	else tr(viewModel.helpTab.labelKey)

/** A page's name, for its tab. */
internal fun pageTitle(page: AppPage): String = tr(when (page) {
	AppPage.START -> "start.page.tab"
	AppPage.PSD_GUIDE -> "psdGuide.title"
	AppPage.TEXTURE_ENHANCE -> "enhance.page.tab"
	AppPage.LOGIC_GRAPH -> "logicGraph.page.tab"
})

/** A page's icon, for its tab and the links to it. */
@Composable
internal fun PageIcon(page: AppPage, tint: Color, modifier: Modifier = Modifier.size(12.dp)) {
	when (page) {
		AppPage.START, AppPage.PSD_GUIDE -> StartIcon(modifier, tint)
		AppPage.TEXTURE_ENHANCE -> EnhancePageIcon(modifier, tint)
		AppPage.LOGIC_GRAPH -> LogicGraphPageIcon(modifier, tint)
	}
}

/** Connected node-graph icon on the 18-unit pen grid. */
@Composable
private fun LogicGraphPageIcon(modifier: Modifier, tint: Color) {
	GridIcon(modifier, tint) {
		val nodes = path {
			m(4.25f, 2.5f); l(6.5f, 4.75f); l(4.25f, 7f); l(2f, 4.75f); z()
			m(13.75f, 2.5f); l(16f, 4.75f); l(13.75f, 7f); l(11.5f, 4.75f); z()
			m(9f, 11.5f); l(11.25f, 13.75f); l(9f, 16f); l(6.75f, 13.75f); z()
		}
		shape(nodes)
		line(6.5f, 4.75f, 11.5f, 4.75f)
		line(5.2f, 6.8f, 8.0f, 11.7f)
		line(12.8f, 6.8f, 10.0f, 11.7f)
	}
}

/** Upscaling / enhance sparkle-frame icon on the 18-unit pen grid. */
@Composable
private fun EnhancePageIcon(modifier: Modifier, tint: Color) {
	GridIcon(modifier, tint) {
		val spark = path {
			m(9f, 2.5f)
			q(9f, 9f, 15.5f, 9f)
			q(9f, 9f, 9f, 15.5f)
			q(9f, 9f, 2.5f, 9f)
			q(9f, 9f, 9f, 2.5f)
			z()
		}
		shape(spark)
		outline(spark)
		line(14.5f, 2.5f, 14.5f, 5.5f)
		line(13f, 4f, 16f, 4f)
	}
}

/** Settings cog icon shared across the title bar and start hub navigation. */
@Composable
internal fun SettingsIcon(tint: Color, modifier: Modifier = Modifier.size(12.dp)) {
	GridIcon(modifier, tint) {
		// A cog as one closed outline: six broad teeth on a round body, the axle hole open. Broad teeth and
		// rounded joins keep it apart from the sun's eight thin rays beside it in the title bar.
		val cog = Path()
		for (i in 0 until 6) {
			val a = i * PI / 3 - PI / 2
			fun at(r: Float, offset: Double) = p(9f + r * cos(a + offset).toFloat(), 9f + r * sin(a + offset).toFloat())
			val base = at(5.9f, -0.36)
			if (i == 0) cog.moveTo(base.x, base.y) else cog.lineTo(base.x, base.y)
			at(7.6f, -0.2).let { cog.lineTo(it.x, it.y) }
			at(7.6f, 0.2).let { cog.lineTo(it.x, it.y) }
			at(5.9f, 0.36).let { cog.lineTo(it.x, it.y) }
			// The body between teeth follows the circle rather than cutting a chord across it.
			val r = 5.9f * s
			val c = p(9f, 9f)
			cog.arcTo(Rect(c, r), Math.toDegrees(a + 0.36).toFloat(), Math.toDegrees(PI / 3 - 0.72).toFloat(), false)
		}
		cog.close()
		val hole = circlePath(9f, 9f, 2.3f)
		behind(hole) { fill(cog, soft) }
		outline(cog)
		ring(9f, 9f, 2.3f)
	}
}
