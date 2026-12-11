package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Author
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffArchive
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffCodec
import io.github.psd2live.targets.cubism.cmo3.format.caff.CaffEntry
import io.github.psd2live.targets.cubism.cmo3.format.caff.CompressOption

internal object Cmo3FreshFile {
	internal class PngEntry(val path: String, val pngBytes: ByteArray)

	internal fun assemble(
		root: Any,
		pngEntries: List<PngEntry>,
		obfuscateKey: Int,
		fileFormatVersion: String = Cmo3Author.FRESH_FILE_FORMAT_VERSION,
	): ByteArray {
		val entries = ArrayList<CaffEntry>(pngEntries.size + 1)
		for (pngEntry in pngEntries) {
			entries.add(CaffEntry(pngEntry.path, "", pngEntry.pngBytes, CompressOption.RAW, obfuscated = true))
		}
		entries.add(
			CaffEntry(
				"main.xml",
				CaffArchive.TAG_MAIN_XML,
				Cmo3Author.writeFreshMainXml(root, fileFormatVersion),
				CompressOption.FAST,
				obfuscated = true,
			),
		)
		return CaffCodec.write(CaffArchive(obfuscateKey = obfuscateKey, entries = entries))
	}
}
