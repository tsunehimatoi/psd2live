/** Serialized skeleton bake DTO and memo hooks shared between project cache and SkeletonRig. */
package io.github.psd2live.document

import io.github.psd2live.format.model.RigIR

/**
 * Serialized skeleton bake DTO and neutral memo shared between `ProjectHeadCache` (`project`) and `SkeletonRig` (`core`).
 */
class SkeletonStoredBake(
    val key: String,
    val spec: String,
    val output: RigIR,
    val drawables: List<String>,
    val deformers: List<String>,
    val unread: List<String>,
    val reparentedDrawables: Map<String, String?>,
    val reparentedDeformers: Map<String, String?>,
    val exact: String?,
)

object SkeletonBakeMemo {
    /** Version of the bake and its key; raise it whenever the bake or what the key covers changes. */
    const val BAKE_VERSION = "skeleton-8"

    private const val PENDING_CAPACITY = 8
    private val pending = object : LinkedHashMap<String, SkeletonStoredBake>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SkeletonStoredBake>?): Boolean =
            size > PENDING_CAPACITY
    }

    @Volatile var exporter: ((specJson: String) -> SkeletonStoredBake?)? = null
    @Volatile var seeder: ((SkeletonStoredBake) -> Unit)? = null

    fun storedBake(specJson: String): SkeletonStoredBake? = exporter?.invoke(specJson)

    fun seed(stored: SkeletonStoredBake) {
        val active = seeder
        if (active != null) {
            active(stored)
        } else {
            synchronized(pending) { pending.putIfAbsent(stored.key, stored) }
        }
    }

    fun drainPending(): List<SkeletonStoredBake> = synchronized(pending) {
        if (pending.isEmpty()) emptyList() else pending.values.toList().also { pending.clear() }
    }
}
