/** Extracts atlas page PNG bytes and drawable-to-page mappings from a CMO3 model. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.AtlasPageSet
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D

/** Extracts the atlas page(s) a CMO3 model's art meshes sample. */
public fun cmo3AtlasPages(modelSource: CModelSource, readPng: (CImageResource) -> ByteArray?): AtlasPageSet {
	val sources = (modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources
	val artMeshes = Cmo3Import.elementsOf(sources).filterIsInstance<CArtMeshSource>()

	val resolvedPageIndexByResource = HashMap<CImageResource, Int?>()
	val pageBytes = ArrayList<ByteArray>()
	val atlasIndexByDrawableId = HashMap<String, Int>()
	var premultiplied = false

	for (mesh in artMeshes) {
		val drawableId = Cmo3Import.idStrOf(mesh.id) ?: continue
		val texture = mesh.texture as? GTexture2D ?: continue
		premultiplied = premultiplied || texture.isPremultiplied
		val resource = texture.srcImageResource as? CImageResource ?: continue
		val pageIndex =
			if (resolvedPageIndexByResource.containsKey(resource)) {
				resolvedPageIndexByResource[resource]
			} else {
				val resolved =
					readPng(resource)?.let { png ->
						pageBytes.add(png)
						pageBytes.size - 1
					}
				resolvedPageIndexByResource[resource] = resolved
				resolved
			}
		if (pageIndex != null) {
			atlasIndexByDrawableId[drawableId] = pageIndex
		}
	}
	return AtlasPageSet(pageBytes, atlasIndexByDrawableId, premultiplied)
}
