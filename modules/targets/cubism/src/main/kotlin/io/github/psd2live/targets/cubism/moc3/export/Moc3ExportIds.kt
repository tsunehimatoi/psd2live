/** Allocates deterministic, stride-fitted MOC3 identifiers per object namespace with truncation notices. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.format.moc.Sections
import java.security.MessageDigest

/** The id each object is written under, one namespace per moc id space. */
internal class Moc3ExportIds(
	plan: Moc3IndexPlan,
	seams: List<CubismSeamRecord>,
	noticeSink: Moc3ExportNotices,
) {
	private val parameterSpace = Moc3IdSpace(ExportEntityCategory.Parameter, plan.parameters.map { parameter -> parameter.id }, noticeSink)
	private val partSpace = Moc3IdSpace(ExportEntityCategory.Part, plan.parts.map { part -> part.id }, noticeSink)
	private val deformerSpace = Moc3IdSpace(ExportEntityCategory.Deformer, plan.deformers.map { deformer -> deformer.id }, noticeSink)
	private val drawableSpace = Moc3IdSpace(ExportEntityCategory.Drawable, plan.drawables.map { drawable -> drawable.id }, noticeSink)
	private val glueSpace = Moc3IdSpace(ExportEntityCategory.Glue, seams.mapNotNull { seam -> seam.id }, noticeSink)

	fun parameterId(id: String): String = parameterSpace.writtenId(id)

	fun partId(id: String): String = partSpace.writtenId(id)

	fun deformerId(id: String): String = deformerSpace.writtenId(id)

	fun drawableId(id: String): String = drawableSpace.writtenId(id)

	fun glueId(id: String): String = glueSpace.writtenId(id)

	fun writtenIds(): Moc3WrittenIds =
		Moc3WrittenIds(
			parameters = parameterSpace.writtenIds(),
			parts = partSpace.writtenIds(),
			deformers = deformerSpace.writtenIds(),
			drawables = drawableSpace.writtenIds(),
		)
}

/** What an export actually wrote each object's id as. */
public class Moc3WrittenIds internal constructor(
	private val parameters: Map<String, String>,
	private val parts: Map<String, String>,
	private val deformers: Map<String, String>,
	private val drawables: Map<String, String>,
) {
	public fun wrotePart(id: String): Boolean = id in parts

	public fun wroteDrawable(id: String): Boolean = id in drawables

	public fun parameterId(id: String): String = parameters[id] ?: id

	public fun partId(id: String): String = parts[id] ?: id

	public fun deformerId(id: String): String = deformers[id] ?: id

	public fun drawableId(id: String): String = drawables[id] ?: id
}

private class Moc3IdSpace(
	private val category: ExportEntityCategory,
	modelIds: List<String>,
	private val noticeSink: Moc3ExportNotices,
) {
	private val claimedIds: MutableSet<String> = modelIds.filterTo(HashSet()) { modelId -> fitsIdRecord(modelId) }
	private val writtenIdByModelId = HashMap<String, String>()

	fun writtenId(modelId: String): String = writtenIdByModelId.getOrPut(modelId) { claim(modelId) }

	fun writtenIds(): Map<String, String> = writtenIdByModelId.toMap()

	private fun claim(modelId: String): String {
		if (fitsIdRecord(modelId)) {
			claimedIds.add(modelId)
			return modelId
		}
		val prefix = readablePrefix(modelId)
		val hashSuffix = "_${shortHash(modelId)}"
		val truncated = fittedToIdRecord(prefix, hashSuffix)
		var written = truncated
		var disambiguator = 2
		while (!claimedIds.add(written)) {
			written = fittedToIdRecord(prefix, "$hashSuffix-$disambiguator")
			disambiguator++
		}
		noticeSink.unsupported(
			category,
			modelId,
			if (written == truncated) {
				ExportNoticeReason.IdTruncated(Sections.ID_STRIDE, written)
			} else {
				ExportNoticeReason.IdTruncatedAndDisambiguated(Sections.ID_STRIDE, written)
			},
		)
		return written
	}
}

private const val SHORT_HASH_HEX_LEN = 10

private fun fitsIdRecord(id: String): Boolean = id.encodeToByteArray().size < Sections.ID_STRIDE

private fun shortHash(id: String): String {
	val digest = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
	val sb = StringBuilder(SHORT_HASH_HEX_LEN)
	for (i in 0 until SHORT_HASH_HEX_LEN / 2) {
		val b = digest[i].toInt() and 0xFF
		sb.append("0123456789abcdef"[b ushr 4])
		sb.append("0123456789abcdef"[b and 0x0F])
	}
	return sb.toString()
}

private fun readablePrefix(modelId: String): String {
	if (!modelId.startsWith("modifier:")) return modelId
	val rest = modelId.removePrefix("modifier:")
	val colon = rest.indexOf(':')
	if (colon <= 0 || colon == rest.lastIndex) return modelId
	val instanceId = rest.substring(0, colon)
	val hex = rest.substring(colon + 1)
	if (hex.length % 2 != 0) return modelId
	val decoded = runCatching {
		val bytes = ByteArray(hex.length / 2) { i ->
			hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
		}
		bytes.decodeToString(throwOnInvalidSequence = true)
	}.getOrNull() ?: return modelId
	val cleanInstance = sanitizeToken(instanceId)
	val cleanLocal = sanitizeToken(decoded)
	return listOf(cleanInstance, cleanLocal).filter { it.isNotEmpty() }.joinToString("_").ifEmpty { "mod" }
}

private fun sanitizeToken(raw: String): String =
	buildString(raw.length) {
		var prevUnderscore = false
		for (ch in raw) {
			if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9') {
				append(ch)
				prevUnderscore = false
			} else if (!prevUnderscore && isNotEmpty()) {
				append('_')
				prevUnderscore = true
			}
		}
	}.trim('_')

private fun fittedToIdRecord(
	id: String,
	suffix: String = "",
): String {
	val suffixBytes = suffix.encodeToByteArray().size
	var fitted = id
	while (fitted.isNotEmpty() && fitted.encodeToByteArray().size + suffixBytes >= Sections.ID_STRIDE) {
		fitted = fitted.dropLast(1)
	}
	if (fitted.isNotEmpty() && fitted.last().isHighSurrogate()) {
		fitted = fitted.dropLast(1)
	}
	fitted = fitted.trimEnd('_')
	return if (fitted.isEmpty()) suffix.trimStart('_') else fitted + suffix
}
