package io.github.psd2live.application

import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonObject

/**
 * Carries an editor's field draft over a commit it did not make. [base] is what the draft's untouched fields equal,
 * [draft] what the editor shows, [next] the committed document. A field the draft left alone follows [next]; a field
 * only the draft changed keeps the draft; maps, sets, keyed entity lists, and independent [RigEditOverlay] sub-fields
 * merge cleanly, and two journals that both only appended to [base] replay the draft's new commands after the
 * committed ones. Where both changed the same item incompatibly, the commit wins and the field is named in
 * [Result.conflicts].
 */
internal object WorkspaceDraftRebase {
    data class Result(val document: WorkspaceDocument, val conflicts: List<String>) {
        val clean: Boolean get() = conflicts.isEmpty()
    }

    fun rebase(base: WorkspaceDocument, draft: WorkspaceDocument, next: WorkspaceDocument): Result {
        if (draft == base || draft == next) return Result(next, emptyList())
        if (next == base) return Result(draft, emptyList())
        val conflicts = mutableListOf<String>()

        fun <T> docField(name: String, of: (WorkspaceDocument) -> T): T =
            mergeField(name, of(base), of(draft), of(next), conflicts)

        fun <K, T> docMap(name: String, of: (WorkspaceDocument) -> Map<K, T>): Map<K, T> =
            mergeMap(name, of(base), of(draft), of(next), conflicts)

        val document = next.copy(
            source = docField("source") { it.source },
            layerVisibility = docMap("layerVisibility") { it.layerVisibility },
            deletedLayerIds = mergeSet(base.deletedLayerIds, draft.deletedLayerIds, next.deletedLayerIds),
            layerOverrides = docMap("layerOverrides") { it.layerOverrides },
            parentOverrides = docMap("parentOverrides") { it.parentOverrides },
            rigEdits = mergeRigEdits(base.rigEdits, draft.rigEdits, next.rigEdits, conflicts),
            settings = JsonObject(docMap("settings") { it.settings }),
            meshOverrides = docMap("meshOverrides") { it.meshOverrides },
            generationSource = docField("generationSource") { it.generationSource },
            meshSource = docField("meshSource") { it.meshSource },
            textureOverrides = docMap("textureOverrides") { it.textureOverrides },
            layout = docField("layout") { it.layout },
        )
        return Result(document, conflicts)
    }

    private fun <T> mergeField(name: String, b: T, d: T, n: T, conflicts: MutableList<String>): T = when {
        d == b || d == n -> n
        n == b -> d
        else -> {
            conflicts += name
            n
        }
    }

    private fun <T> mergeSet(b: Set<T>, d: Set<T>, n: Set<T>): Set<T> {
        if (d == b || d == n) return n
        if (n == b) return d
        val merged = LinkedHashSet(n)
        for (added in d) {
            if (added !in b) merged.add(added)
        }
        for (removed in b) {
            if (removed !in d && removed in n) merged.remove(removed)
        }
        return merged
    }

    @Suppress("UNCHECKED_CAST")
    private fun <K, T> mergeMap(
        name: String,
        b: Map<K, T>,
        d: Map<K, T>,
        n: Map<K, T>,
        conflicts: MutableList<String>,
    ): Map<K, T> {
        if (d == b || d == n) return n
        if (n == b) return d
        val merged = LinkedHashMap(n)
        for (key in b.keys + d.keys) {
            val (bv, dv, nv) = Triple(b[key], d[key], n[key])
            val present = Triple(key in b, key in d, key in n)
            if (present.second == present.first && dv == bv) continue
            if (present.second == present.third && dv == nv) continue
            if (present.third == present.first && nv == bv) {
                if (present.second) merged[key] = dv as T else merged.remove(key)
            } else {
                conflicts += "$name.$key"
            }
        }
        return merged
    }

    private fun <T> mergeAppendList(
        conflictName: String,
        b: List<T>,
        d: List<T>,
        n: List<T>,
        conflicts: MutableList<String>,
    ): List<T> {
        if (d == b || d == n) return n
        if (n == b) return d
        val draftAppended = d.size > b.size && d.subList(0, b.size) == b
        val nextAppended = n.size > b.size && n.subList(0, b.size) == b
        return if (draftAppended && nextAppended) {
            n + d.subList(b.size, d.size)
        } else {
            conflicts += conflictName
            n
        }
    }

    private fun <T> mergeKeyedList(
        name: String,
        b: List<T>,
        d: List<T>,
        n: List<T>,
        conflicts: MutableList<String>,
        keyOf: (T) -> String,
    ): List<T> {
        if (d == b || d == n) return n
        if (n == b) return d
        val bMap = b.associateBy(keyOf)
        val dMap = d.associateBy(keyOf)
        val nMap = n.associateBy(keyOf)
        val resultMap = LinkedHashMap(nMap)
        for (key in bMap.keys + dMap.keys) {
            val bv = bMap[key]
            val dv = dMap[key]
            val nv = nMap[key]
            val inB = key in bMap
            val inD = key in dMap
            val inN = key in nMap
            if (inD == inB && dv == bv) continue
            if (inD == inN && dv == nv) continue
            if (inN == inB && nv == bv) {
                if (inD && dv != null) resultMap[key] = dv else resultMap.remove(key)
            } else {
                conflicts += "$name.$key"
            }
        }
        return resultMap.values.toList()
    }

    private fun mergeRigEdits(
        base: RigEditOverlay,
        draft: RigEditOverlay,
        next: RigEditOverlay,
        conflicts: MutableList<String>,
    ): RigEditOverlay {
        if (draft == base || draft == next) return next
        if (next == base) return draft

        val beforeConflictCount = conflicts.size

        val mergedDeletedParams = mergeSet(base.deletedParameterIds, draft.deletedParameterIds, next.deletedParameterIds).toMutableSet()
        var mergedParamEdits = mergeKeyedList(
            "rigEdits.parameterEdits",
            base.parameterEdits,
            draft.parameterEdits,
            next.parameterEdits,
            conflicts,
        ) { it.id }
        if (mergedParamEdits.any { it.id in mergedDeletedParams }) {
            val nextDeleted = next.deletedParameterIds
            val filtered = mutableListOf<io.github.psd2live.document.RigParameterEdit>()
            for (edit in mergedParamEdits) {
                if (edit.id !in mergedDeletedParams) {
                    filtered += edit
                } else if (edit.id in nextDeleted) {
                    conflicts += "rigEdits.parameterEdits.${edit.id}"
                } else {
                    // Draft deleted a parameter that commit edited: commit wins.
                    mergedDeletedParams.remove(edit.id)
                    conflicts += "rigEdits.deletedParameterIds.${edit.id}"
                    filtered += edit
                }
            }
            mergedParamEdits = filtered
        }

        var mergedMotionClips = mergeKeyedList(
            "rigEdits.motionClips",
            base.motionClips,
            draft.motionClips,
            next.motionClips,
            conflicts,
        ) { it.id }
        run {
            val nextBuiltins = next.motionClips.mapNotNull { clip -> clip.builtin?.lowercase()?.let { it to clip.id } }.toMap()
            val seenBuiltins = HashSet<String>()
            val deduped = mutableListOf<io.github.psd2live.algorithms.motion.MotionClip>()
            for (clip in mergedMotionClips) {
                val bKey = clip.builtin?.lowercase()
                if (bKey == null) {
                    deduped += clip
                    continue
                }
                val committedId = nextBuiltins[bKey]
                if ((committedId != null && committedId != clip.id) || !seenBuiltins.add(bKey)) {
                    conflicts += "rigEdits.motionClips.${clip.id}"
                } else {
                    deduped += clip
                }
            }
            mergedMotionClips = deduped
        }

        var mergedSwings = mergeKeyedList(
            "rigEdits.swingEdits",
            base.swingEdits,
            draft.swingEdits,
            next.swingEdits,
            conflicts,
        ) { it.id }
        run {
            val nextIds = next.swingEdits.map { it.id }.toSet()
            val claimedParams = next.swingEdits.filter { sw -> mergedSwings.any { it.id == sw.id } }
                .flatMapTo(HashSet()) { it.parameterIds }
            val deduped = mutableListOf<io.github.psd2live.algorithms.swing.RigSwingEdit>()
            for (sw in mergedSwings) {
                if (sw.id in nextIds) {
                    deduped += sw
                } else if (sw.parameterIds.any { it in claimedParams }) {
                    conflicts += "rigEdits.swingEdits.${sw.id}"
                } else {
                    claimedParams.addAll(sw.parameterIds)
                    deduped += sw
                }
            }
            mergedSwings = deduped
        }

        var mergedSims = mergeKeyedList(
            "rigEdits.simEdits",
            base.simEdits,
            draft.simEdits,
            next.simEdits,
            conflicts,
        ) { it.id }
        run {
            val nextIds = next.simEdits.map { it.id }.toSet()
            val claimedOutputs = next.simEdits.filter { sim -> mergedSims.any { it.id == sim.id } }
                .flatMapTo(HashSet()) { it.outputParameters }
            val deduped = mutableListOf<io.github.psd2live.algorithms.simulation.RigSimEdit>()
            for (sim in mergedSims) {
                if (sim.id in nextIds) {
                    deduped += sim
                } else if (sim.outputParameters.any { it in claimedOutputs }) {
                    conflicts += "rigEdits.simEdits.${sim.id}"
                } else {
                    claimedOutputs.addAll(sim.outputParameters)
                    deduped += sim
                }
            }
            mergedSims = deduped
        }

        val mergedJournal = mergeAppendList(
            "rigEdits",
            base.authoringJournal,
            draft.authoringJournal,
            next.authoringJournal,
            conflicts,
        )

        return try {
            RigEditOverlay(
                importedCmo3 = mergeField("rigEdits.importedCmo3", base.importedCmo3, draft.importedCmo3, next.importedCmo3, conflicts),
                importedLayerIds = mergeMap("rigEdits.importedLayerIds", base.importedLayerIds, draft.importedLayerIds, next.importedLayerIds, conflicts),
                skeleton = mergeField("rigEdits.skeleton", base.skeleton, draft.skeleton, next.skeleton, conflicts),
                parameterEdits = mergedParamEdits,
                deletedParameterIds = mergedDeletedParams,
                keyformSetEdits = mergeAppendList("rigEdits.keyformSetEdits", base.keyformSetEdits, draft.keyformSetEdits, next.keyformSetEdits, conflicts),
                keyformDeleteEdits = mergeAppendList("rigEdits.keyformDeleteEdits", base.keyformDeleteEdits, draft.keyformDeleteEdits, next.keyformDeleteEdits, conflicts),
                keyformCopyEdits = mergeAppendList("rigEdits.keyformCopyEdits", base.keyformCopyEdits, draft.keyformCopyEdits, next.keyformCopyEdits, conflicts),
                warpEdits = mergeKeyedList("rigEdits.warpEdits", base.warpEdits, draft.warpEdits, next.warpEdits, conflicts) { it.id },
                physicsEdits = mergeKeyedList("rigEdits.physicsEdits", base.physicsEdits, draft.physicsEdits, next.physicsEdits, conflicts) { it.id },
                disabledPhysicsIds = mergeSet(base.disabledPhysicsIds, draft.disabledPhysicsIds, next.disabledPhysicsIds),
                physicsOrder = mergeField("rigEdits.physicsOrder", base.physicsOrder, draft.physicsOrder, next.physicsOrder, conflicts),
                physicsFps = mergeField("rigEdits.physicsFps", base.physicsFps, draft.physicsFps, next.physicsFps, conflicts),
                swingEdits = mergedSwings,
                assetLayers = mergeMap("rigEdits.assetLayers", base.assetLayers, draft.assetLayers, next.assetLayers, conflicts),
                calibrationLayerIds = mergeSet(base.calibrationLayerIds, draft.calibrationLayerIds, next.calibrationLayerIds),
                splitBaselineLayerIds = mergeSet(base.splitBaselineLayerIds, draft.splitBaselineLayerIds, next.splitBaselineLayerIds),
                splitDrawableIds = mergeMap("rigEdits.splitDrawableIds", base.splitDrawableIds, draft.splitDrawableIds, next.splitDrawableIds, conflicts),
                structureEdits = mergeAppendList("rigEdits.structureEdits", base.structureEdits, draft.structureEdits, next.structureEdits, conflicts),
                authoringJournal = mergedJournal,
                motionClips = mergedMotionClips,
                motionSources = mergeMap("rigEdits.motionSources", base.motionSources, draft.motionSources, next.motionSources, conflicts),
                motionPresets = mergeMap("rigEdits.motionPresets", base.motionPresets, draft.motionPresets, next.motionPresets, conflicts),
                simEdits = mergedSims,
                interiorEffects = mergeKeyedList("rigEdits.interiorEffects", base.interiorEffects, draft.interiorEffects, next.interiorEffects, conflicts) { it.id },
                hitAreas = mergeKeyedList("rigEdits.hitAreas", base.hitAreas, draft.hitAreas, next.hitAreas, conflicts) { it.id },
                expressions = mergeField("rigEdits.expressions", base.expressions, draft.expressions, next.expressions, conflicts),
                pose = mergeField("rigEdits.pose", base.pose, draft.pose, next.pose, conflicts),
                modifierStack = mergeField("rigEdits.modifierStack", base.modifierStack, draft.modifierStack, next.modifierStack, conflicts),
                touchPolicies = mergeMap("rigEdits.touchPolicies", base.touchPolicies, draft.touchPolicies, next.touchPolicies, conflicts),
                meshColliders = mergeKeyedList("rigEdits.meshColliders", base.meshColliders, draft.meshColliders, next.meshColliders, conflicts) { it.meshId },
                dynamicSurfaces = mergeKeyedList("rigEdits.dynamicSurfaces", base.dynamicSurfaces, draft.dynamicSurfaces, next.dynamicSurfaces, conflicts) { it.id },
                logicGraph = mergeField("rigEdits.logicGraph", base.logicGraph, draft.logicGraph, next.logicGraph, conflicts),
                colliders = mergeKeyedList("rigEdits.colliders", base.colliders, draft.colliders, next.colliders, conflicts) { it.id },
                meshSeeds = mergeMap("rigEdits.meshSeeds", base.meshSeeds, draft.meshSeeds, next.meshSeeds, conflicts),
                landmarks = mergeLandmarks(base.landmarks, draft.landmarks, next.landmarks, conflicts),
            )
        } catch (_: IllegalArgumentException) {
            while (conflicts.size > beforeConflictCount) conflicts.removeAt(conflicts.lastIndex)
            conflicts += "rigEdits"
            next
        }
    }

    private fun mergeLandmarks(
        base: io.github.psd2live.format.model.MetaRigLandmarks?,
        draft: io.github.psd2live.format.model.MetaRigLandmarks?,
        next: io.github.psd2live.format.model.MetaRigLandmarks?,
        conflicts: MutableList<String>,
    ): io.github.psd2live.format.model.MetaRigLandmarks? {
        if (draft == base) return next
        if (next == base || draft == next) return draft
        if (draft == null || next == null) {
            conflicts += "rigEdits.landmarks"
            return next
        }
        val b = base ?: next
        return io.github.psd2live.format.model.MetaRigLandmarks(
            faceCenterX = mergeField("rigEdits.landmarks.faceCenterX", b.faceCenterX, draft.faceCenterX, next.faceCenterX, conflicts),
            faceCenterY = mergeField("rigEdits.landmarks.faceCenterY", b.faceCenterY, draft.faceCenterY, next.faceCenterY, conflicts),
            headBounds = mergeField("rigEdits.landmarks.headBounds", b.headBounds, draft.headBounds, next.headBounds, conflicts),
            headAlignment = mergeField("rigEdits.landmarks.headAlignment", b.headAlignment, draft.headAlignment, next.headAlignment, conflicts),
            torsoBounds = mergeField("rigEdits.landmarks.torsoBounds", b.torsoBounds, draft.torsoBounds, next.torsoBounds, conflicts),
            legsBounds = mergeField("rigEdits.landmarks.legsBounds", b.legsBounds, draft.legsBounds, next.legsBounds, conflicts),
            standingY = mergeField("rigEdits.landmarks.standingY", b.standingY, draft.standingY, next.standingY, conflicts),
            eyes = mergeKeyedList("rigEdits.landmarks.eyes", b.eyes, draft.eyes, next.eyes, conflicts) { it.side },
            mouth = mergeField("rigEdits.landmarks.mouth", b.mouth, draft.mouth, next.mouth, conflicts),
            meshes = mergeKeyedList("rigEdits.landmarks.meshes", b.meshes, draft.meshes, next.meshes, conflicts) { it.mesh },
        )
    }
}
