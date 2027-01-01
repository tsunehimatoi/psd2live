/** Collects ordered advisory export notices and builds the final MOC3 ExportReport. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportFormat
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.ExportReport

/** The advisory findings a lowering accumulates, in the order a rigger will read them. */
internal class Moc3ExportNotices {
	private val collected = ArrayList<ExportNotice>()

	val notices: List<ExportNotice> get() = collected

	fun report(): ExportReport = ExportReport(ExportFormat.Moc3, collected.toList())

	fun addStripNotices(stripNotices: List<ExportNotice>) {
		collected.addAll(stripNotices)
	}

	fun unsupported(category: ExportEntityCategory, subject: String, reason: ExportNoticeReason) {
		collected.add(ExportNotice.UnsupportedChange(category, subject, reason))
	}

	fun reportDemotions(
		category: ExportEntityCategory,
		subject: String,
		keyforms: Moc3ObjectKeyforms?,
	) {
		for (channel in keyforms?.demotedChannels.orEmpty()) {
			unsupported(category, subject, ExportNoticeReason.ChannelDemotedToStatic(channel))
		}
	}

	fun reportDroppedDrawables(droppedDrawables: Map<String, ExportNoticeReason>) {
		for ((drawableId, reason) in droppedDrawables) {
			unsupported(ExportEntityCategory.Drawable, drawableId, reason)
		}
	}
}
