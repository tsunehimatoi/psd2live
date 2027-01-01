/** Registration and `<file>` serializer for hand-written custom CMO3 model types. */
package io.github.psd2live.targets.cubism.cmo3.format.serialize

import org.jdom.Element
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CFloatColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLabelColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLayer
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CRotationDeformerForm
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CSize
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CWritableImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.FilterInstance
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.GEditableMesh2
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.RotationDeformerOriginalShape
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.WarpDeformerOriginalShape
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef

/**
 * Serializer for the `<file xs.n="…" path="…"/>` element. Mirrors the editor's writeFile: the path
 * names a de-duplicated CAFF entry; the bytes are managed by the container, not the XML.
 *
 * @see <a href="https://docs.umamo.org/format/CMO3.md">CMO3.md §1 Container / §3 Payload</a>
 */
internal object FileSerializer : XmlSerializer {
	override fun createElement(name: String?, value: Any, ctx: WriteContext): Element {
		val element = Element("file")
		element.setFieldName(name)
		val fileRef = value as FileRef
		if (fileRef.archivePath != null) {
			element.setAttribute("path", fileRef.archivePath)
		} else {
			element.text = fileRef.textPath ?: ""
		}
		return element
	}

	override fun createInstance(element: Element, ctx: ReadContext): Any {
		val path = element.getAttributeValue("path")
		return FileRef().apply {
			if (path != null) archivePath = path else textPath = element.text
		}
	}
}

/**
 * Registers the hand-written custom subsystem: the `<file>` element plus the attribute-serialized
 * leaf/value classes (modelled reflectively with @SerialAttribute), including the CModelSource root.
 *
 * @param SerializerRegistry registry The registry to populate.
 */
internal fun registerCustomSubsystem(registry: SerializerRegistry) {
	registry.registerCustomTag("file", FileRef::class, FileSerializer)
	registry.register(CFloatColor::class)
	registry.register(CLabelColor::class)
	registry.register(WarpDeformerOriginalShape::class)
	registry.register(RotationDeformerOriginalShape::class)
	registry.register(CSize::class)
	registry.register(CRotationDeformerForm::class)
	registry.register(CWritableImage::class)
	registry.register(CImageResource::class)
	registry.register(FilterInstance::class)
	registry.register(CModelImage::class)
	registry.register(GEditableMesh2::class)
	registry.register(CLayer::class)
	registry.register(CModelSource::class)
}