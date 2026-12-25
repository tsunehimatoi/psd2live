package io.github.psd2live.core.legacy

import io.github.psd2live.core.*
import kotlinx.serialization.json.*

/**
 * A journal entry before a version 2 split that failed only on drawables the split supersedes, so replay skipped it
 * ([StubTolerance]): its [index] in the journal, its [op], the superseded [targets] it names and the failure [detail].
 */
data class SupersededEntryNote(
	val index: Int,
	val op: String,
	val targets: List<String>,
	val detail: String,
	val dataLost: Boolean = false,
) {
	fun describe(): String = if (dataLost) {
		"Dropped drifted uncheckpointed $op on ${targets.joinToString()} ($detail)"
	} else {
		"Skipped $op: it addresses only ${targets.joinToString()}, superseded by a later split ($detail)"
	}
}


/**
 * Journal entries before a version 2 split that address only drawables the split supersedes. The base builds those
 * as stubs - meshed from frozen pixels, outside every aggregate stage - so such an entry may no longer apply as it
 * did. Replay then treats it as a no-op and notes it ([GeneratedOverrides.Outcome.notes]); any entry that touches
 * a non-stub, or fails anywhere else, still fails the replay. Only journals from builds before splits checkpointed
 * their merge have entries before a version 2 record that replay.
 */
internal object StubTolerance {
	internal val EMPTY = java.util.IdentityHashMap<JsonObject, Set<String>>(0)

	/**
	 * Fast-path zero-allocation check: returns true only when the active replay suffix of [journal]
	 * contains at least one entry before a legacy v2 `art_primitive` split with non-empty `supersedes`.
	 */
	fun hasLegacyStubCandidates(journal: List<JsonObject>, checkpointIndex: Int = -1): Boolean {
		val start = if (checkpointIndex >= 0) checkpointIndex + 1 else 0
		if (journal.size - start < 2) return false
		for (index in (start + 1) until journal.size) {
			val entry = journal[index]
			if (ArtPrimitiveV2.isV2(entry) && (entry[ArtPrimitiveV2.SUPERSEDES] as? JsonArray)?.isNotEmpty() == true) {
				return true
			}
		}
		return false
	}

	/**
	 * Isolates [StubTolerance] off the modern solidified hot path:
	 * - Modern solidified modifier-stack documents (`modifierStack != null && meshSeeds.isNotEmpty() && checkpointIndex < 0`)
	 *   never run legacy stub tolerance and never silently drop edits.
	 * - Any document whose active journal suffix has no legacy v2 superseded stub candidates skips
	 *   all stub-tolerance allocation and cache work.
	 */
	fun isEnabledFor(overlay: io.github.psd2live.document.RigEditOverlay): Boolean {
		if (overlay.modifierStack != null && overlay.meshSeeds.isNotEmpty() && overlay.checkpointIndex < 0) {
			return false
		}
		return hasLegacyStubCandidates(overlay.authoringJournal, overlay.checkpointIndex)
	}

	/** Per entry (by identity) before at least one v2 record: every drawable those later records supersede. */
	fun of(journal: List<JsonObject>, checkpointIndex: Int = -1): java.util.IdentityHashMap<JsonObject, Set<String>> {
		if (!hasLegacyStubCandidates(journal, checkpointIndex)) return EMPTY
		val start = if (checkpointIndex >= 0) checkpointIndex + 1 else 0
		val result = java.util.IdentityHashMap<JsonObject, Set<String>>()
		var later = emptySet<String>()
		for (index in (journal.size - 1) downTo start) {
			val entry = journal[index]
			if (later.isNotEmpty()) result[entry] = later
			if (ArtPrimitiveV2.isV2(entry)) later = later + ((entry[ArtPrimitiveV2.SUPERSEDES] as? JsonArray)
				?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty())
		}
		return result
	}

	/**
	 * Attempts to recover a failing legacy pre-split journal entry that touches only superseded stubs.
	 * Always returns a clear diagnostic [SupersededEntryNote] when recovering, or null when recovery
	 * is inapplicable (including all modern solidified documents).
	 */
	fun tryRecoverSupersededEntry(
		overlay: io.github.psd2live.document.RigEditOverlay,
		model: io.github.psd2live.rig.model.PuppetModel,
		command: JsonObject,
		index: Int,
		failure: RuntimeException,
		lookup: () -> java.util.IdentityHashMap<JsonObject, Set<String>>,
	): SupersededEntryNote? {
		if (!isEnabledFor(overlay)) return null
		val stubs = lookup()[command] ?: return null
		if (!onlyStubs(model, command, stubs)) return null
		val op = command["op"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "unknown"
		val addressed = targets(model, command, stubs).sorted()
		val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
		return SupersededEntryNote(index, op, addressed, detail, dataLost = false)
	}

	/** The drawables and deformers of [model] and the [stubs] that [entry] names, alone or as `kind:id` (a Glue as `glue:a:b`). */
	fun targets(model: io.github.psd2live.rig.model.PuppetModel, entry: JsonObject, stubs: Set<String>): Set<String> {
		val known = HashSet<String>(stubs)
		model.drawables.forEach { known += it.id.raw }; model.deformers.forEach { known += it.id.raw }
		val found = LinkedHashSet<String>()
		fun visit(value: JsonElement) {
			when (value) {
				is JsonObject -> value.values.forEach(::visit)
				is JsonArray -> value.forEach(::visit)
				is JsonPrimitive -> if (value.isString) {
					val text = value.content
					for (candidate in listOf(text) + text.split(':').drop(1)) if (candidate in known) found += candidate
				}
				else -> Unit
			}
		}
		visit(entry)
		return found
	}

	/** Whether every drawable or deformer [entry] names is one of [stubs] (and it names at least one). */
	fun onlyStubs(model: io.github.psd2live.rig.model.PuppetModel, entry: JsonObject, stubs: Set<String>): Boolean {
		val targets = targets(model, entry, stubs)
		return targets.isNotEmpty() && targets.all { it in stubs }
	}
}

