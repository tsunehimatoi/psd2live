/** Pure coordinate transform between atlas/tile UVs and source canvas pixel coordinates. */
package io.github.psd2live.core.scene

import io.github.psd2live.core.LayerTexture
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.PuppetModel

/** Pure coordinate transform mapping between atlas/tile UVs and source canvas pixel coordinates. */
class TextureCoordinates(val model: PuppetModel, drawable: Drawable) {
	private val resolved = LayerTexture.of(model, drawable)
	val texture: LayerTexture get() = resolved.texture
	val sourceId = resolved.sourceId
	val layer = resolved.layer

	fun toCanvas(uvs: FloatArray): FloatArray = resolved.texture.toCanvas(uvs)

	fun toUvs(canvas: FloatArray): FloatArray = resolved.texture.toUvs(canvas)
}
