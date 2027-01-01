/** Assembles fresh CMO3 CAFF archives and Cmo3Model instances from serialized XML and PNG entries. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Author
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffArchive
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffCodec
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffEntry
import io.github.psd2live.targets.cubism.cmo3.format.caff.CompressOption
import io.github.psd2live.targets.cubism.cmo3.format.serialize.cubismEngine
import io.github.psd2live.targets.cubism.cmo3.format.xml.XmlCodec

internal object Cmo3FreshFile {
	internal class PngEntry(val path: String, val pngBytes: ByteArray)

	internal fun assemble(
		root: Any,
		pngEntries: List<PngEntry>,
		obfuscateKey: Int,
		fileFormatVersion: String = Cmo3Author.FRESH_FILE_FORMAT_VERSION,
	): ByteArray = CaffCodec.write(buildArchive(root, pngEntries, obfuscateKey, fileFormatVersion).first)

	/**
	 * Builds a [Cmo3Model] directly from the fresh archive and serialized `main.xml`, skipping the
	 * redundant `CaffCodec.write` + `CaffCodec.read` obfuscation/compression round-trip over every
	 * embedded atlas and patch PNG.
	 */
	internal fun buildModel(
		root: Any,
		pngEntries: List<PngEntry>,
		obfuscateKey: Int,
		fileFormatVersion: String = Cmo3Author.FRESH_FILE_FORMAT_VERSION,
	): Cmo3Model {
		val (archive, mainXml) = buildArchive(root, pngEntries, obfuscateKey, fileFormatVersion)
		val graph = cubismEngine().readModel(XmlCodec.parse(mainXml))
		return Cmo3Model(archive, graph)
	}

	private fun buildArchive(
		root: Any,
		pngEntries: List<PngEntry>,
		obfuscateKey: Int,
		fileFormatVersion: String,
	): Pair<CaffArchive, ByteArray> {
		val entries = ArrayList<CaffEntry>(pngEntries.size + 1)
		for (pngEntry in pngEntries) {
			entries.add(CaffEntry(pngEntry.path, "", pngEntry.pngBytes, CompressOption.RAW, obfuscated = true))
		}
		val mainXml = Cmo3Author.writeFreshMainXml(root, fileFormatVersion)
		entries.add(
			CaffEntry(
				"main.xml",
				CaffArchive.TAG_MAIN_XML,
				mainXml,
				CompressOption.FAST,
				obfuscated = true,
			),
		)
		return CaffArchive(obfuscateKey = obfuscateKey, entries = entries) to mainXml
	}
}
