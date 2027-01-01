/** Bounded per-view latest-value queue that replaces stale work without starving other views. */
package io.github.psd2live.core

/** Bounded by view count: replace stale work within a view without starving other views. */
class CanvasLatestQueue<T> {
    private val pending = linkedMapOf<String, T>()

    @Synchronized fun put(viewId: String, value: T) { pending[viewId] = value }
    /** Queues [value] unless newer work for [viewId] is already waiting. */
    @Synchronized fun putIfAbsent(viewId: String, value: T) { pending.putIfAbsent(viewId, value) }
    @Synchronized fun poll(): T? {
        val key = pending.keys.firstOrNull() ?: return null
        return pending.remove(key)
    }
    @Synchronized fun remove(viewId: String) { pending.remove(viewId) }
    @Synchronized fun clear() { pending.clear() }
    @Synchronized fun isEmpty(): Boolean = pending.isEmpty()
}
