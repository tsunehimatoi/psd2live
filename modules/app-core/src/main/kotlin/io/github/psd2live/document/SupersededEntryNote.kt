/** Diagnostic note for an authored operation skipped or dropped during rig evaluation. */
package io.github.psd2live.document

/**
 * Diagnostic note describing an authored operation that was skipped or dropped during rig evaluation.
 */
data class SupersededEntryNote(
	val index: Int,
	val op: String,
	val targets: List<String>,
	val detail: String,
	val dataLost: Boolean = false,
) {
	fun describe(): String = if (dataLost) {
		"Dropped $op on ${targets.joinToString()} ($detail)"
	} else {
		"Skipped $op: addresses only superseded targets ${targets.joinToString()} ($detail)"
	}
}
