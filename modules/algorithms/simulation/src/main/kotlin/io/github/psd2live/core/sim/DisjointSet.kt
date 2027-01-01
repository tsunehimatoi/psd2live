/** Union-Find disjoint-set structure for connected components and welded seams in simulation meshes. */
package io.github.psd2live.core.sim

internal class DisjointSet private constructor(private val parent: IntArray) {
    constructor(count: Int) : this(IntArray(count) { it })

    fun copy(): DisjointSet = DisjointSet(parent.copyOf())

    fun root(index: Int): Int {
        var canonical = index
        while (parent[canonical] != canonical) canonical = parent[canonical]
        var p = index
        while (p != canonical) {
            val next = parent[p]
            parent[p] = canonical
            p = next
        }
        return canonical
    }

    fun join(a: Int, b: Int) {
        val first = root(a)
        val second = root(b)
        if (first != second) {
            parent[maxOf(first, second)] = minOf(first, second)
        }
    }
}
