/** Generates concise, order-independent output aliases for newly created built-in modifiers and swings. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierChains
import io.github.psd2live.core.modifier.RigModifierStack
import java.security.MessageDigest

/**
 * Generates concise, Cubism-friendly, order-independent `outputAliases` for newly created built-in modifiers.
 * Existing projects without aliases continue replaying their legacy `modifier:<id>:<hex>` IDs untouched.
 */
object SemanticOutputAliases {
    private const val HASH_LEN = 6
    private const val MAX_SWING_ID_LEN = 20

    fun forPresetStack(model: RigPreviewModel, config: PipelineConfig, stack: RigModifierStack): RigModifierStack {
        val hasChains = stack.instances.any { RigModifierChains.kinds(it.type).isNotEmpty() }
        val chains = if (!hasChains) emptyList() else {
            val meshCache = model.modifierBuildOwner?.takeUnless { it.isClosed }?.meshCache()
            val context = RigBuilder.rigContext(model.analysis, config, meshCache)
            RigBuilder.hairChains(context.analysis, context.faceRig, config).map(RigModifierChains::Binding)
        }
        val claimed = stack.instances.flatMapTo(HashSet()) { it.outputAliases.values }
        return stack.copy(instances = stack.instances.map { instance ->
            val added = LinkedHashMap<String, String>()
            fun assign(local: String, preferred: String) {
                if (local in instance.outputAliases || local in added) return
                added[local] = claimUnique(preferred, claimed)
            }
            val kinds = RigModifierChains.kinds(instance.type)
            if (kinds.isNotEmpty()) {
                for (chain in chains.filter { it.native.kind in kinds }) {
                    val hash = shortHash(chain.native.layerId)
                    val word = sanitizeToken(chain.native.kind.word).ifEmpty { "Chain" }
                    assign("shared/deformer:${chain.warp.raw}", "Deform${word}_$hash")
                    for ((native, normalized) in chain.parameters) {
                        val suffix = sanitizeToken(chain.suffix(native))
                        val base = if (suffix.isEmpty()) "Param${word}_$hash" else "Param${word}_${hash}_$suffix"
                        assign("chain-parameter:${normalized.raw.removePrefix("SourceChain:")}", base)
                    }
                }
            }
            val spec = RigLegacyBindings.find(instance.type)
            if (spec?.mouthOutline == true) {
                for (target in instance.targets) {
                    val hash = shortHash(target.id)
                    for (side in 0..1) {
                        assign("mouth-lip:${target.id}:$side", "ArtMouthLip_${hash}_$side")
                        assign("mouth-art:${target.id}:$side", "ArtMouthSrc_${hash}_$side")
                    }
                }
            }
            if (spec?.seeThrough == true) {
                for (target in instance.targets) {
                    val hash = shortHash(target.id)
                    assign("see-through:${target.id}", "ArtSeeThrough_$hash")
                }
            }
            if (added.isEmpty()) instance else instance.copy(outputAliases = instance.outputAliases + added)
        })
    }

    fun forSwing(
        instanceId: String,
        swing: RigSwingEdit,
        existingAliases: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val cleanId = shortSafeToken(instanceId, MAX_SWING_ID_LEN)
        val claimed = existingAliases.values.toHashSet()
        val added = LinkedHashMap<String, String>()
        for (motion in swing.motions) {
            val kindTag = when (motion.kind) {
                SwingKind.LATERAL -> "Lat"
                SwingKind.VERTICAL -> "Vert"
            }
            for (index in motion.parameterIds.indices) {
                val local = "swing:${motion.kind.name.lowercase()}:$index"
                if (local in existingAliases || local in added) continue
                added[local] = claimUnique("ParamSwing_${cleanId}_${kindTag}$index", claimed)
            }
        }
        return if (added.isEmpty()) existingAliases else existingAliases + added
    }

    private fun claimUnique(preferred: String, claimed: MutableSet<String>): String {
        if (claimed.add(preferred)) return preferred
        var n = 2
        while (true) {
            val candidate = "${preferred}_$n"
            if (claimed.add(candidate)) return candidate
            n++
        }
    }

    private fun shortSafeToken(raw: String, maxLen: Int): String {
        val clean = sanitizeToken(raw).ifEmpty { "sw" }
        if (clean.length <= maxLen) return clean
        val hash = shortHash(raw)
        val keep = (maxLen - hash.length - 1).coerceAtLeast(1)
        return "${clean.take(keep).trimEnd('_')}_$hash"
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

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
        val sb = StringBuilder(HASH_LEN)
        for (i in 0 until HASH_LEN / 2) {
            val b = digest[i].toInt() and 0xFF
            sb.append("0123456789abcdef"[b ushr 4])
            sb.append("0123456789abcdef"[b and 0x0F])
        }
        return sb.toString()
    }
}
