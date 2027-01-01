/** UI-thread dispatch router shared between AWT/Swing EDT and custom hosts such as GLFW. */
package io.github.psd2live.util

import javax.swing.SwingUtilities

/**
 * UI-thread dispatch router shared between the default AWT/Swing EDT host and the LWJGL/GLFW headless Compose host.
 *
 * When no custom host is installed (default AWT mode), delegates directly to [SwingUtilities.isEventDispatchThread]
 * and [SwingUtilities.invokeLater]. When [install] attaches a GLFW host, GPU callbacks and frame deliveries run on
 * the GLFW main thread so Compose `SnapshotState` is never mutated across threads.
 */
object UiThreadDispatch {
	interface Host {
		fun isUiThread(): Boolean
		fun post(action: () -> Unit)
	}

	@Volatile private var activeHost: Host? = null

	fun install(host: Host?) {
		activeHost = host
	}

	fun active(): Host? = activeHost

	fun isUiThread(): Boolean = activeHost?.isUiThread() ?: SwingUtilities.isEventDispatchThread()

	fun post(action: () -> Unit) {
		val host = activeHost
		if (host != null) host.post(action) else SwingUtilities.invokeLater(action)
	}
}
