package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiDir
import imgui.flag.ImGuiDockNodeFlags
import imgui.type.ImInt
import io.github.psd2live.ui.state.WorkspacePreset

/**
 * Pure declarative dock tree node used to compile [WorkspacePreset] layouts into Dear ImGui
 * `DockBuilder` splits without coupling preset definitions to live native handles.
 */
sealed interface DockPresetNode {
	data class Leaf(val panelIds: List<String>) : DockPresetNode
	data class Split(
		val horizontal: Boolean,
		val ratio: Float,
		val first: DockPresetNode,
		val second: DockPresetNode,
	) : DockPresetNode

	fun allPanelIds(): List<String> = when (this) {
		is Leaf -> panelIds
		is Split -> first.allPanelIds() + second.allPanelIds()
	}
}

/** Recorded split / dock operation emitted by [DockPresetCompiler] for verification and ImGui execution. */
sealed interface DockBuilderOp {
	data class SplitNode(
		val sourceNodeId: Int,
		val splitDir: Int,
		val sizeRatio: Float,
		val outAtDirId: Int,
		val outOppositeId: Int,
	) : DockBuilderOp

	data class DockWindow(
		val windowName: String,
		val nodeId: Int,
	) : DockBuilderOp
}

/**
 * Converts [WorkspacePreset] into structured [DockPresetNode] trees matching `DockLayout.kt` and
 * applies them to a Dear ImGui `DockSpace` via `imgui.internal.ImGui.dockBuilder*`.
 */
object DockingPresets {

	/** Canonical window titles/IDs for built-in panels in the ImGui workspace. */
	object PanelIds {
		const val CANVAS_PRIMARY = "Canvas##primary"
		const val CANVAS_PREVIEW = "Preview##secondary"
		const val HIERARCHY = "Hierarchy"
		const val SKELETON = "Skeleton"
		const val LAYERS = "Layers"
		const val PARAMETERS = "Parameters"
		const val TOOLS = "Tool Options"
		const val MESH = "Mesh"
		const val INSPECTOR = "Inspector"
		const val SETTINGS = "Settings"
		const val ANIMATION = "Motions"
		const val ANIMATION_EDITOR = "Timeline"
		const val PHYSICS = "Physics"
		const val SIMULATION = "Simulation"
		const val INTERIOR = "Interior"
		const val SHADOW = "Shadow"
		const val LOG = "Log"
		const val ATLAS = "Texture Atlas"
		const val TEXTURE = "Texture"
		const val MATERIALS = "Materials"
		const val HISTORY = "History"
	}

	private fun leaf(vararg panels: String) = DockPresetNode.Leaf(panels.toList())
	private fun hSplit(ratio: Float, left: DockPresetNode, right: DockPresetNode) =
		DockPresetNode.Split(horizontal = true, ratio = ratio, first = left, second = right)
	private fun vSplit(ratio: Float, top: DockPresetNode, bottom: DockPresetNode) =
		DockPresetNode.Split(horizontal = false, ratio = ratio, first = top, second = bottom)

	/** Returns the structured [DockPresetNode] tree for any [WorkspacePreset]. */
	fun treeFor(preset: WorkspacePreset): DockPresetNode = when (preset) {
		WorkspacePreset.EDIT, WorkspacePreset.BLANK -> hSplit(
			0.62f,
			hSplit(
				0.28f,
				leaf(PanelIds.HIERARCHY, PanelIds.SKELETON),
				vSplit(0.74f, leaf(PanelIds.CANVAS_PRIMARY), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
			),
			vSplit(
				0.34f,
				leaf(PanelIds.SETTINGS),
				leaf(
					PanelIds.PARAMETERS, PanelIds.INSPECTOR, PanelIds.LAYERS, PanelIds.TOOLS,
					PanelIds.MESH, PanelIds.ANIMATION, PanelIds.PHYSICS, PanelIds.SIMULATION,
					PanelIds.INTERIOR, PanelIds.SHADOW,
				),
			),
		)

		WorkspacePreset.MESH -> hSplit(
			0.22f,
			leaf(PanelIds.HIERARCHY, PanelIds.LAYERS, PanelIds.SKELETON),
			hSplit(
				0.72f,
				vSplit(0.78f, leaf(PanelIds.CANVAS_PRIMARY), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
				vSplit(0.55f, leaf(PanelIds.MESH, PanelIds.TOOLS), leaf(PanelIds.INSPECTOR, PanelIds.PARAMETERS)),
			),
		)

		WorkspacePreset.RIG -> hSplit(
			0.20f,
			leaf(PanelIds.HIERARCHY, PanelIds.SKELETON),
			hSplit(
				0.75f,
				vSplit(0.76f, hSplit(0.50f, leaf(PanelIds.CANVAS_PRIMARY), leaf(PanelIds.CANVAS_PREVIEW)), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
				vSplit(0.45f, leaf(PanelIds.PARAMETERS), leaf(PanelIds.INSPECTOR, PanelIds.TOOLS)),
			),
		)

		WorkspacePreset.ANIMATION -> hSplit(
			0.78f,
			vSplit(
				0.62f,
				hSplit(0.26f, leaf(PanelIds.ANIMATION, PanelIds.PHYSICS, PanelIds.HIERARCHY), leaf(PanelIds.CANVAS_PREVIEW)),
				leaf(PanelIds.ANIMATION_EDITOR, PanelIds.LOG),
			),
			leaf(PanelIds.PARAMETERS, PanelIds.INSPECTOR, PanelIds.TOOLS),
		)

		WorkspacePreset.PREVIEW -> hSplit(
			0.16f,
			leaf(PanelIds.HIERARCHY, PanelIds.SKELETON),
			hSplit(
				0.78f,
				vSplit(0.80f, leaf(PanelIds.CANVAS_PREVIEW), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
				vSplit(0.50f, leaf(PanelIds.ANIMATION, PanelIds.PHYSICS, PanelIds.INSPECTOR), leaf(PanelIds.PARAMETERS)),
			),
		)

		WorkspacePreset.PHYSICS -> hSplit(
			0.50f,
			vSplit(0.82f, leaf(PanelIds.CANVAS_PREVIEW), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
			hSplit(0.50f, leaf(PanelIds.PARAMETERS, PanelIds.HIERARCHY), leaf(PanelIds.PHYSICS, PanelIds.SIMULATION, PanelIds.INSPECTOR)),
		)

		WorkspacePreset.TEXTURE -> hSplit(
			0.40f,
			leaf(PanelIds.ATLAS, PanelIds.HIERARCHY, PanelIds.SKELETON),
			hSplit(
				0.64f,
				vSplit(0.80f, leaf(PanelIds.CANVAS_PRIMARY), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
				vSplit(0.60f, leaf(PanelIds.TEXTURE), leaf(PanelIds.LAYERS, PanelIds.INSPECTOR, PanelIds.PARAMETERS)),
			),
		)

		WorkspacePreset.LAYOUT -> hSplit(
			0.24f,
			leaf(PanelIds.MATERIALS),
			hSplit(
				0.70f,
				vSplit(0.82f, leaf(PanelIds.CANVAS_PRIMARY), leaf(PanelIds.LOG, PanelIds.ANIMATION_EDITOR)),
				vSplit(0.45f, leaf(PanelIds.HIERARCHY, PanelIds.SKELETON), leaf(PanelIds.LAYERS, PanelIds.INSPECTOR)),
			),
		)

		WorkspacePreset.HISTORY -> hSplit(
			0.45f,
			leaf(PanelIds.HISTORY),
			treeFor(WorkspacePreset.EDIT),
		)
	}

	/**
	 * Compiles [tree] into a deterministic sequence of split & dock operations using [splitFn].
	 * Used both by live ImGui `DockBuilder` execution and headless unit tests.
	 */
	fun compileOperations(
		rootNodeId: Int,
		tree: DockPresetNode,
		splitFn: (nodeId: Int, dir: Int, ratio: Float) -> Pair<Int, Int>,
	): List<DockBuilderOp> {
		val ops = ArrayList<DockBuilderOp>()
		fun visit(nodeId: Int, node: DockPresetNode) {
			when (node) {
				is DockPresetNode.Leaf -> {
					for (panelId in node.panelIds) {
						ops += DockBuilderOp.DockWindow(panelId, nodeId)
					}
				}
				is DockPresetNode.Split -> {
					val dir = if (node.horizontal) ImGuiDir.Left else ImGuiDir.Up
					val (firstId, secondId) = splitFn(nodeId, dir, node.ratio.coerceIn(0.05f, 0.95f))
					ops += DockBuilderOp.SplitNode(nodeId, dir, node.ratio, firstId, secondId)
					visit(firstId, node.first)
					visit(secondId, node.second)
				}
			}
		}
		visit(rootNodeId, tree)
		return ops
	}

	/**
	 * Applies [preset] to [dockspaceId] inside a live Dear ImGui context (`DockingEnable` must be set).
	 */
	fun applyPreset(
		dockspaceId: Int,
		preset: WorkspacePreset,
		sizeWidth: Float,
		sizeHeight: Float,
	) {
		imgui.internal.ImGui.dockBuilderRemoveNode(dockspaceId)
		imgui.internal.ImGui.dockBuilderAddNode(dockspaceId, imgui.internal.flag.ImGuiDockNodeFlags.DockSpace)
		imgui.internal.ImGui.dockBuilderSetNodeSize(dockspaceId, sizeWidth.coerceAtLeast(1f), sizeHeight.coerceAtLeast(1f))

		val ops = compileOperations(dockspaceId, treeFor(preset)) { nodeId, dir, ratio ->
			val outFirst = ImInt()
			val outSecond = ImInt()
			imgui.internal.ImGui.dockBuilderSplitNode(nodeId, dir, ratio, outFirst, outSecond)
			outFirst.get() to outSecond.get()
		}
		for (op in ops) {
			if (op is DockBuilderOp.DockWindow) {
				imgui.internal.ImGui.dockBuilderDockWindow(op.windowName, op.nodeId)
			}
		}
		imgui.internal.ImGui.dockBuilderFinish(dockspaceId)
	}

	/** Submits the full-viewport host `DockSpace` directly beneath the custom titlebar. */
	fun beginHostDockSpace(
		id: String,
		topOffsetPx: Float,
		tokens: ImStyleTokens,
	): Int {
		val viewport = ImGui.getMainViewport()
		ImGui.setNextWindowPos(viewport.posX, viewport.posY + topOffsetPx)
		ImGui.setNextWindowSize(viewport.sizeX, (viewport.sizeY - topOffsetPx).coerceAtLeast(1f))
		ImGui.setNextWindowViewport(viewport.id)

		ImGui.pushStyleVar(imgui.flag.ImGuiStyleVar.WindowRounding, 0f)
		ImGui.pushStyleVar(imgui.flag.ImGuiStyleVar.WindowBorderSize, 0f)
		ImGui.pushStyleVar(imgui.flag.ImGuiStyleVar.WindowPadding, 0f, 0f)
		ImGui.pushStyleColor(imgui.flag.ImGuiCol.WindowBg, tokens.windowBackground.abgr)

		val hostFlags = imgui.flag.ImGuiWindowFlags.NoTitleBar or
			imgui.flag.ImGuiWindowFlags.NoCollapse or
			imgui.flag.ImGuiWindowFlags.NoResize or
			imgui.flag.ImGuiWindowFlags.NoMove or
			imgui.flag.ImGuiWindowFlags.NoBringToFrontOnFocus or
			imgui.flag.ImGuiWindowFlags.NoNavFocus or
			imgui.flag.ImGuiWindowFlags.NoDocking

		ImGui.begin(id, hostFlags)
		ImGui.popStyleColor()
		ImGui.popStyleVar(3)

		val dockId = ImGui.getID(id)
		ImGui.dockSpace(dockId, 0f, 0f, ImGuiDockNodeFlags.PassthruCentralNode)
		ImGui.end()
		return dockId
	}
}
