package io.github.psd2live.ui.imgui.platform

/** Host OS classification used across the GLFW/ImGui platform layer. */
enum class HostPlatform {
	WINDOWS,
	MACOS,
	LINUX;

	companion object {
		val current: HostPlatform by lazy {
			val os = System.getProperty("os.name").orEmpty().lowercase()
			when {
				os.contains("mac") || os.contains("darwin") -> MACOS
				os.contains("win") -> WINDOWS
				else -> LINUX
			}
		}
	}
}
