/** Single source of truth defining the File > Export menu hierarchy and target IDs. */
package io.github.psd2live.ui.components

import io.github.psd2live.ui.state.ShortcutAction

/** What choosing a leaf under File > Export opens. */
internal sealed interface ExportMenuAction {
	data object Moc3 : ExportMenuAction
	data object Cmo3 : ExportMenuAction
	data object SourcePsd : ExportMenuAction
	data class Target(val targetId: String) : ExportMenuAction
}

/** One clickable export entry in the File > Export menu hierarchy. */
internal data class ExportMenuLeaf(
	val id: String,
	val labelKey: String,
	val action: ExportMenuAction,
	val shortcutAction: ShortcutAction? = null,
	/** Highlighted by the interactive tutorial's export step. */
	val isTutorialExportTarget: Boolean = false,
)

/** One entry directly inside the File > Export submenu. */
internal sealed interface ExportMenuNode {
	data class Group(
		val id: String,
		val labelKey: String,
		val items: List<ExportMenuLeaf>,
	) : ExportMenuNode

	data class Item(val leaf: ExportMenuLeaf) : ExportMenuNode
	data object Separator : ExportMenuNode
}

/**
 * Single source of truth for File > Export (in-window title bar, macOS screen menu bar and contract tests).
 * Every non-experimental [io.github.psd2live.format.compile.ExportTarget] appears in exactly one leaf;
 * experimental targets stay out of the menu.
 */
internal val exportMenuNodes: List<ExportMenuNode> = listOf(
	ExportMenuNode.Group(
		id = "runtime",
		labelKey = "export.group.runtime",
		items = listOf(
			ExportMenuLeaf("p2lrt", "export.menu.p2lrt", ExportMenuAction.Target("p2lrt")),
			ExportMenuLeaf(
				id = "moc3",
				labelKey = "export.menu.moc3",
				action = ExportMenuAction.Moc3,
				shortcutAction = ShortcutAction.GENERATE,
				isTutorialExportTarget = true,
			),
		),
	),
	ExportMenuNode.Item(
		ExportMenuLeaf("cmo3", "export.menu.cmo3", ExportMenuAction.Cmo3),
	),
	ExportMenuNode.Group(
		id = "packaged",
		labelKey = "export.group.packagedRuntime",
		items = listOf(
			ExportMenuLeaf("vtube-studio", "export.menu.vtube-studio", ExportMenuAction.Target("vtube-studio")),
			ExportMenuLeaf("web", "export.menu.web", ExportMenuAction.Target("web")),
			ExportMenuLeaf("unity", "export.menu.unity", ExportMenuAction.Target("unity")),
		),
	),
	ExportMenuNode.Separator,
	ExportMenuNode.Group(
		id = "image",
		labelKey = "export.group.image",
		items = listOf(
			ExportMenuLeaf("png-sequence", "export.menu.png-sequence", ExportMenuAction.Target("png-sequence")),
			ExportMenuLeaf("sprite-sheet", "export.menu.sprite-sheet", ExportMenuAction.Target("sprite-sheet")),
			ExportMenuLeaf("gif", "export.menu.gif", ExportMenuAction.Target("gif")),
			ExportMenuLeaf("apng", "export.menu.apng", ExportMenuAction.Target("apng")),
			ExportMenuLeaf("webp", "export.menu.webp", ExportMenuAction.Target("webp")),
		),
	),
	ExportMenuNode.Group(
		id = "video",
		labelKey = "export.group.video",
		items = listOf(
			ExportMenuLeaf("mp4", "export.menu.mp4", ExportMenuAction.Target("mp4")),
			ExportMenuLeaf("webm", "export.menu.webm", ExportMenuAction.Target("webm")),
			ExportMenuLeaf("mov", "export.menu.mov", ExportMenuAction.Target("mov")),
		),
	),
	ExportMenuNode.Group(
		id = "psd",
		labelKey = "export.group.psd",
		items = listOf(
			ExportMenuLeaf("psd-pose", "export.menu.psd-pose", ExportMenuAction.Target("psd-pose")),
			ExportMenuLeaf(
				id = "sourcePsd",
				labelKey = "export.menu.sourcePsd",
				action = ExportMenuAction.SourcePsd,
				shortcutAction = ShortcutAction.REEXPORT_PSD,
			),
		),
	),
)

/** Every [io.github.psd2live.format.compile.ExportTarget] id represented in [exportMenuNodes], in menu order. */
internal val exportMenuTargetIds: List<String> = exportMenuNodes.flatMap { node ->
	when (node) {
		is ExportMenuNode.Group -> node.items
		is ExportMenuNode.Item -> listOf(node.leaf)
		ExportMenuNode.Separator -> emptyList()
	}
}.mapNotNull { leaf ->
	when (val action = leaf.action) {
		ExportMenuAction.Moc3 -> "moc3"
		ExportMenuAction.Cmo3 -> "cmo3"
		is ExportMenuAction.Target -> action.targetId
		ExportMenuAction.SourcePsd -> null
	}
}
