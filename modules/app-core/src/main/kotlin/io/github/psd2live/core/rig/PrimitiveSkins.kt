/**
 * Container for split-part drawables, deform paths, glues, and ownership metadata
 * skinned alongside the base rig for deferred journal replay.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId

/**
 * Split parts the skeleton skinned with the base rig. An `art_primitive` record creates its parts only where it
 * replays in the journal, after the skeleton baked the base, so a bake of the base alone never sees limbs split
 * per side and leaves their bones without meshes. The bake decodes the parts its bones bind from their records,
 * skins them with the rest and hands them here; each record then places these in place of decoding its own (see
 * Skin carriers for split parts. Texture coordinates are canvas units. [glues] are the
 * welds the bake added between them and other skinned meshes.
 *
 * Split parts hold their built drawables here: [drawables] then
 * holds each v2 primitive whole (mesh from the record, generated keyforms, channels, skin), [paths] the deform
 * paths generated on them, [generatedAxes] the generator parameters of each part's keyform grids (what replay
 * composes with the record's authored layer) and [stubs] the superseded drawables the base keeps in their slots
 * only so journal entries before the record can address them. v2 replay requires every primitive of the record
 * to be present in [drawables]; a missing one is an error, never a fallback to decoding the record. All three
 * are empty for documents without v2 records, as today.
 *
 * Compared by identity: replay checkpoints key on it alongside the base rig it was baked with.
 */
class PrimitiveSkins constructor(
	val drawables: Map<DrawableId, Drawable>,
	val glues: List<Glue>,
	/** Deform paths the base generated on held-back v2 parts; their records place them with the part. */
	val paths: List<DeformPath> = emptyList(),
	/** Per held-back v2 part, the generator parameters its generated keyform grids span. */
	val generatedAxes: Map<DrawableId, Set<ParameterId>> = emptyMap(),
	/** Superseded drawables the base built as stubs for later v2 records; excluded from [BuiltRig.resolvedPuppet]. */
	val stubs: Set<DrawableId> = emptySet(),
	/**
	 * Base drawables whose generated masks name v2 parts: the list as generated. The base names, in place of
	 * each part, the drawable it replaces (its passenger), so the journal before the record sees a consistent rig;
	 * a record restores these lists for the masks naming its parts.
	 */
	val generatedMasks: Map<DrawableId, List<DrawableId>> = emptyMap(),
	/** Per v2 part, the part-tree slot generation gives it (its passenger may sit in another). */
	val partSlots: Map<DrawableId, PartId> = emptyMap(),
	/**
	 * Per v2 part, the generator node owning each axis of its generated grids, in part and axis order:
	 * `mesh:<layer>` ([DocumentGenerators.meshId]) for its mesh stage's feature axes, [DocumentGenerators.SKELETON]
	 * for the bone axes the bake added.
	 */
	val ownership: Map<DrawableId, Map<ParameterId, String>> = emptyMap(),
	/**
	 * v2 parts whose record names a parent (a journal edit made it): generated without keyforms or skin, their
	 * positions canvas units - the replay places them into that parent's space once it exists.
	 */
	val deferredParents: Set<DrawableId> = emptySet(),
	/** Per v2 part, its source layer. */
	val partLayers: Map<DrawableId, String> = emptyMap(),
	/** Per v2 part, its generated neutral bounds (canvas units). */
	val neutralBounds: Map<DrawableId, Bounds> = emptyMap(),
	/** Per v2 part, the drawable its record's `replace` says it takes the place of. */
	val replaces: Map<DrawableId, DrawableId> = emptyMap(),
	/** The layer set the base was built from. */
	val resolved: ResolvedLayers = ResolvedLayers.Empty,
) {
	/** The held-back v2 parts, in record order. */
	val parts: List<Drawable> get() = partLayers.keys.mapNotNull { drawables[it] }

	/** The generator node owning [part]'s keyforms along [parameter], or null when no generator claims them. */
	fun owner(part: DrawableId, parameter: ParameterId): String? =
		ownership[part]?.get(parameter) ?: generatedAxes[part]?.takeIf { parameter in it }?.let { DocumentGenerators.RIG_MESHES }

	/** Whether [part] is held back here. */
	fun holds(part: DrawableId): Boolean = part in drawables

	companion object {
		val None = PrimitiveSkins(emptyMap(), emptyList())
	}
}
