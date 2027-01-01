/**
 * Lock-free-read live hover channel for layer and deformer highlights without Compose snapshot churn.
 */
package io.github.psd2live.ui.state

/**
 * Lock-free-read live hover channel for hierarchy and canvas hover highlights.
 *
 * When a GPU compositor is active, hover transitions write only volatile fields and bump [version]
 * instead of mutating global Compose `_uiState`, preventing full-window recomposition on hover.
 */
internal class LiveHoverChannel {
	private val writeLock = Any()

	@Volatile var hoveredLayerId: String? = null
		private set

	@Volatile var hoveredDeformerId: String? = null
		private set

	@Volatile var version: Long = 0L
		private set

	/** Updates the hovered layer/deformer pair and returns true if either changed. */
	fun update(layerId: String?, deformerId: String?): Boolean {
		synchronized(writeLock) {
			if (hoveredLayerId == layerId && hoveredDeformerId == deformerId) return false
			hoveredLayerId = layerId
			hoveredDeformerId = deformerId
			version++
			return true
		}
	}

	fun clear(): Boolean = update(null, null)
}
