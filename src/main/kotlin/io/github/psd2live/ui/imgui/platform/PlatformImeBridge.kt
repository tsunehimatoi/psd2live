package io.github.psd2live.ui.imgui.platform

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import imgui.ImGui
import imgui.ImGuiViewport
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWNativeCocoa
import org.lwjgl.glfw.GLFWNativeWin32
import kotlin.math.roundToInt

/**
 * Snapshot of ImGui text-input IME positioning data (`PlatformSetImeDataFn` contract).
 * Coordinates are window-relative pixels on the target viewport.
 */
data class ImeDataSnapshot(
	val wantVisible: Boolean = false,
	val inputPosX: Float = 0f,
	val inputPosY: Float = 0f,
	val inputLineHeight: Float = 16f,
	val viewportHandle: Long = 0L,
)

/**
 * Bridges Dear ImGui active text input caret coordinates to OS IME candidate windows (Win32 IMM32,
 * macOS raw handle sync, and secondary viewport `PlatformHandleRaw` population for `ViewportsEnable`).
 *
 * Note: `imgui-java` 1.92.7.1 configures Dear ImGui's native C++ Win32 IME handler on the main viewport
 * via `PlatformHandleRaw`. This bridge complements it by also syncing secondary multi-viewport HWNDs
 * and allowing explicit caret updates from custom/inline text controls via [updateActiveCaret].
 */
class PlatformImeBridge {

	private var lastSnapshot = ImeDataSnapshot()
	private var explicitCaret: ImeDataSnapshot? = null

	/**
	 * Records the caret position of the currently active text input control for the current frame.
	 * Call immediately while the input widget is active (using ImGui screen coordinates).
	 */
	fun updateActiveCaret(
		screenPosX: Float,
		screenPosY: Float,
		lineHeight: Float,
		viewport: ImGuiViewport? = ImGui.getWindowViewport(),
	) {
		val vp = viewport ?: ImGui.getMainViewport()
		val vpPosX = vp.posX
		val vpPosY = vp.posY
		explicitCaret = ImeDataSnapshot(
			wantVisible = true,
			inputPosX = (screenPosX - vpPosX).coerceAtLeast(0f),
			inputPosY = (screenPosY - vpPosY).coerceAtLeast(0f),
			inputLineHeight = lineHeight.coerceAtLeast(1f),
			viewportHandle = vp.platformHandle,
		)
	}

	/**
	 * Synchronizes native viewport raw handles (needed for secondary OS windows created under
	 * `ImGuiConfigFlags.ViewportsEnable`) and updates the OS IME composition/candidate position.
	 */
	fun syncFrame(mainGlfwWindow: Long) {
		ensureViewportRawHandles(mainGlfwWindow)

		val wantInput = ImGui.getIO().wantTextInput
		val explicit = explicitCaret
		explicitCaret = null

		val next = when {
			!wantInput -> ImeDataSnapshot(wantVisible = false, viewportHandle = mainGlfwWindow)
			explicit != null -> explicit
			else -> {
				val vp = ImGui.getMainViewport()
				val cursorX = ImGui.getCursorScreenPosX() - vp.posX
				val cursorY = ImGui.getCursorScreenPosY() - vp.posY
				ImeDataSnapshot(
					wantVisible = true,
					inputPosX = cursorX.coerceAtLeast(0f),
					inputPosY = cursorY.coerceAtLeast(0f),
					inputLineHeight = ImGui.getTextLineHeight().coerceAtLeast(12f),
					viewportHandle = vp.platformHandle.takeIf { it != 0L } ?: mainGlfwWindow,
				)
			}
		}

		if (next != lastSnapshot) {
			lastSnapshot = next
			applyNativeImePosition(next)
		}
	}

	private fun ensureViewportRawHandles(mainGlfwWindow: Long) {
		val platformIo = ImGui.getPlatformIO()
		val count = platformIo.viewportsSize
		for (i in 0 until count) {
			val vp = platformIo.getViewports(i)
			val glfwWin = vp.platformHandle.takeIf { it != 0L } ?: if (i == 0) mainGlfwWindow else 0L
			if (glfwWin == 0L) continue
			if (vp.platformHandleRaw == 0L) {
				val raw = resolveRawWindowHandle(glfwWin)
				if (raw != 0L) vp.setPlatformHandleRaw(raw)
			}
		}
	}

	internal fun applyNativeImePosition(data: ImeDataSnapshot) {
		if (!data.wantVisible || data.viewportHandle == 0L) return
		if (HostPlatform.current != HostPlatform.WINDOWS) return
		val hwnd = runCatching { GLFWNativeWin32.glfwGetWin32Window(data.viewportHandle) }.getOrDefault(0L)
		if (hwnd == 0L) return
		val scaleX = FloatArray(1)
		val scaleY = FloatArray(1)
		GLFW.glfwGetWindowContentScale(data.viewportHandle, scaleX, scaleY)
		val xPx = (data.inputPosX * scaleX[0].coerceAtLeast(1f)).roundToInt()
		val yPx = ((data.inputPosY + data.inputLineHeight) * scaleY[0].coerceAtLeast(1f)).roundToInt()
		Win32Imm.setCandidatePos(hwnd, xPx, yPx)
	}

	companion object {
		fun resolveRawWindowHandle(glfwWindow: Long): Long = when (HostPlatform.current) {
			HostPlatform.WINDOWS -> runCatching { GLFWNativeWin32.glfwGetWin32Window(glfwWindow) }.getOrDefault(0L)
			HostPlatform.MACOS -> runCatching { GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow) }.getOrDefault(0L)
			HostPlatform.LINUX -> 0L
		}
	}
}

private object Win32Imm {
	private const val CFS_CANDIDATEPOS = 0x0040
	private const val CFS_POINT = 0x0002

	@Structure.FieldOrder("x", "y")
	class PointStruct : Structure() {
		@JvmField var x: Int = 0
		@JvmField var y: Int = 0
	}

	@Structure.FieldOrder("dwIndex", "dwStyle", "ptCurrentPos", "rcArea")
	class CandidateForm : Structure() {
		@JvmField var dwIndex: Int = 0
		@JvmField var dwStyle: Int = CFS_CANDIDATEPOS
		@JvmField var ptCurrentPos: PointStruct = PointStruct()
		@JvmField var rcArea: RectStruct = RectStruct()
	}

	@Structure.FieldOrder("dwStyle", "ptCurrentPos", "rcArea")
	class CompositionForm : Structure() {
		@JvmField var dwStyle: Int = CFS_POINT
		@JvmField var ptCurrentPos: PointStruct = PointStruct()
		@JvmField var rcArea: RectStruct = RectStruct()
	}

	@Structure.FieldOrder("left", "top", "right", "bottom")
	class RectStruct : Structure() {
		@JvmField var left: Int = 0
		@JvmField var top: Int = 0
		@JvmField var right: Int = 0
		@JvmField var bottom: Int = 0
	}

	@Suppress("FunctionName")
	private interface Imm32 : Library {
		fun ImmGetContext(hwnd: Pointer): Pointer?
		fun ImmReleaseContext(hwnd: Pointer, himc: Pointer): Int
		fun ImmSetCandidateWindow(himc: Pointer, candidate: CandidateForm): Int
		fun ImmSetCompositionWindow(himc: Pointer, comp: CompositionForm): Int
	}

	private val imm32: Imm32? by lazy {
		if (HostPlatform.current != HostPlatform.WINDOWS) null
		else runCatching { Native.load("imm32", Imm32::class.java) }.getOrNull()
	}

	fun setCandidatePos(hwndValue: Long, x: Int, y: Int) {
		val api = imm32 ?: return
		val hwnd = Pointer.createConstant(hwndValue)
		val himc = api.ImmGetContext(hwnd) ?: return
		try {
			val comp = CompositionForm().apply {
				dwStyle = CFS_POINT
				ptCurrentPos.x = x
				ptCurrentPos.y = y
			}
			api.ImmSetCompositionWindow(himc, comp)

			val cand = CandidateForm().apply {
				dwIndex = 0
				dwStyle = CFS_CANDIDATEPOS
				ptCurrentPos.x = x
				ptCurrentPos.y = y
			}
			api.ImmSetCandidateWindow(himc, cand)
		} finally {
			api.ImmReleaseContext(hwnd, himc)
		}
	}
}
