/**
 * Builds cached mesh wireframe edges, boundary chains, and hover silhouette overlay batches.
 */
package io.github.psd2live.render

import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.RigDeformedGeometry
import java.util.WeakHashMap

/** One mesh of the wireframe guide: selected meshes draw bright, hovered crisp, dimmed ones faint. */
internal class WireItem(
	val drawable: Drawable,
	val layerId: String,
	val selected: Boolean,
	val dimmed: Boolean,
	val hovered: Boolean = false,
)

/** The mesh wireframe guide as GPU line and point batches, in the style the Java2D guide pass drew it. */
internal object MeshWireframe {
	private val HALO = argb(140, 12, 13, 16)
	private val SILHOUETTE_HALO = argb(76, 12, 13, 16)

	/** Each index array's unique edges as vertex pairs, kept while the array is alive. */
	private val edgeCache = WeakHashMap<IntArray, IntArray>()

	/** Each index array's boundary (silhouette) edges appearing in exactly one triangle. */
	private val boundaryCache = WeakHashMap<IntArray, IntArray>()

	/** Continuous ordered boundary polylines/loops chained from [boundaryEdges]. */
	internal class BoundaryChain(val vertices: IntArray, val closed: Boolean)

	private val boundaryChainCache = WeakHashMap<IntArray, List<BoundaryChain>>()

	fun strokeWidth(item: WireItem): Float = when {
		item.selected -> 1.6f
		item.hovered -> 1.2f
		item.dimmed -> 0.65f
		else -> 1f
	}

	fun wireColor(item: WireItem): java.awt.Color {
		val strong = ComponentPalette.strong(item.layerId)
		return when {
			item.selected -> strong.brighter()
			item.hovered -> java.awt.Color(strong.red, strong.green, strong.blue, 210)
			item.dimmed -> java.awt.Color(strong.red, strong.green, strong.blue, 65)
			else -> strong
		}
	}

	/**
	 * [items] in order, each mesh its own halo and wire batch so a later mesh's wire lies over an earlier one's.
	 * The channel is passive: it draws wires alone, in each part's own colour. Points are drawn only where they can be
	 * picked, by the editor overlay in the shared look (MeshLook), so the two never stack different dots on one mesh.
	 */
	fun overlay(geometry: RigDeformedGeometry, items: List<WireItem>, showTexture: Boolean): OverlayScene {
		if (items.isEmpty()) return OverlayScene.EMPTY
		val lines = ArrayList<OverlayItem>(items.size * 2)
		for (item in items) {
			val mesh = item.drawable.mesh ?: continue
			val world = geometry.worldPositions[item.drawable.id] ?: continue
			val edges = uniqueEdges(mesh.indices)
			val drawn = edgeSegments(world, edges)
			if (drawn.isEmpty()) continue
			val width = strokeWidth(item)
			// Opaque artwork needs a dark halo under every wire so the mesh stays readable.
			if (showTexture && !item.dimmed) lines += LineBatch(HALO, width + 1.6f, drawn)
			lines += LineBatch(wireColor(item).rgb, width, drawn)
		}
		return OverlayScene(lines)
	}

	/** Smooth outer-contour silhouette for hovered meshes using chained [PolylineBatch] loops with round joins. */
	fun hoverSilhouette(geometry: RigDeformedGeometry, drawables: List<Drawable>, colorArgb: Int): List<OverlayItem> {
		if (drawables.isEmpty() || colorArgb == 0) return emptyList()
		val items = ArrayList<OverlayItem>(drawables.size * 4)
		for (drawable in drawables) {
			val mesh = drawable.mesh ?: continue
			val world = geometry.worldPositions[drawable.id] ?: continue
			val vertexCount = world.size / 2
			val chains = boundaryChains(mesh.indices)
			for (chain in chains) {
				val pts = chainPoints(world, vertexCount, chain.vertices)
				if (pts.size < 4) continue
				items += PolylineBatch(SILHOUETTE_HALO, 2.3f, pts, chain.closed)
				items += PolylineBatch(colorArgb, 1.3f, pts, chain.closed)
			}
		}
		return items
	}

	private fun chainPoints(world: FloatArray, vertexCount: Int, vertices: IntArray): FloatArray {
		val out = FloatArray(vertices.size * 2)
		var n = 0
		for (v in vertices) {
			if (v !in 0 until vertexCount) continue
			out[n++] = world[v * 2]
			out[n++] = world[v * 2 + 1]
		}
		return if (n == out.size) out else out.copyOf(n)
	}

	private fun edgeSegments(world: FloatArray, edges: IntArray): FloatArray {
		val vertexCount = world.size / 2
		val segments = FloatArray(edges.size * 2)
		var n = 0
		for (e in edges.indices step 2) {
			val a = edges[e]
			val b = edges[e + 1]
			if (a >= vertexCount || b >= vertexCount) continue
			segments[n++] = world[a * 2]; segments[n++] = world[a * 2 + 1]
			segments[n++] = world[b * 2]; segments[n++] = world[b * 2 + 1]
		}
		return if (n == segments.size) segments else segments.copyOf(n)
	}

	fun uniqueEdges(indices: IntArray): IntArray = synchronized(edgeCache) {
		edgeCache.getOrPut(indices) {
			val seen = HashSet<Long>(indices.size * 2)
			val out = ArrayList<Int>(indices.size * 2)
			for (t in 0 until indices.size / 3 * 3 step 3) {
				for (k in 0..2) {
					val a = indices[t + k]
					val b = indices[t + (k + 1) % 3]
					val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
					if (seen.add(key)) { out += a; out += b }
				}
			}
			out.toIntArray()
		}
	}

	fun boundaryEdges(indices: IntArray): IntArray = synchronized(boundaryCache) {
		boundaryCache.getOrPut(indices) {
			val counts = HashMap<Long, Int>(indices.size * 2)
			val order = ArrayList<Long>(indices.size)
			for (t in 0 until indices.size / 3 * 3 step 3) {
				for (k in 0..2) {
					val a = indices[t + k]
					val b = indices[t + (k + 1) % 3]
					val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
					val prev = counts[key]
					if (prev == null) {
						counts[key] = 1
						order += key
					} else {
						counts[key] = prev + 1
					}
				}
			}
			val out = ArrayList<Int>(order.size)
			for (key in order) {
				if (counts[key] == 1) {
					out += (key ushr 32).toInt()
					out += (key and 0xFFFFFFFFL).toInt()
				}
			}
			out.toIntArray()
		}
	}

	/**
	 * Chains [boundaryEdges] into continuous ordered polylines/loops so GPU ([PolylineBatch]) and Compose ([Path])
	 * can stroke smooth anti-aliased contours with round joins instead of choppy disconnected segments.
	 */
	fun boundaryChains(indices: IntArray): List<BoundaryChain> = synchronized(boundaryChainCache) {
		boundaryChainCache.getOrPut(indices) {
			val edges = boundaryEdges(indices)
			val edgeCount = edges.size / 2
			if (edgeCount == 0) return@getOrPut emptyList()
			val adj = HashMap<Int, ArrayList<Int>>(edgeCount * 2)
			for (e in 0 until edgeCount) {
				val a = edges[e * 2]
				val b = edges[e * 2 + 1]
				adj.getOrPut(a) { ArrayList(2) }.add(e)
				adj.getOrPut(b) { ArrayList(2) }.add(e)
			}
			val used = BooleanArray(edgeCount)
			val chains = ArrayList<BoundaryChain>()

			fun otherEnd(edgeIdx: Int, v: Int): Int {
				val a = edges[edgeIdx * 2]
				val b = edges[edgeIdx * 2 + 1]
				return if (a == v) b else a
			}

			fun traceFrom(startEdge: Int, startVertex: Int) {
				used[startEdge] = true
				val verts = ArrayList<Int>(16)
				verts.add(startVertex)
				var curr = otherEnd(startEdge, startVertex)
				verts.add(curr)
				while (curr != startVertex) {
					val incident = adj[curr] ?: break
					var nextEdge = -1
					for (e in incident) {
						if (!used[e]) { nextEdge = e; break }
					}
					if (nextEdge < 0) break
					used[nextEdge] = true
					curr = otherEnd(nextEdge, curr)
					if (curr == startVertex) {
						chains.add(BoundaryChain(verts.toIntArray(), closed = true))
						return
					}
					verts.add(curr)
				}
				val closed = verts.size >= 3 && curr == startVertex
				chains.add(BoundaryChain(verts.toIntArray(), closed = closed))
			}

			// First trace open chains starting from odd/degree-1 vertices so open paths stay intact.
			for ((v, incident) in adj) {
				if (incident.size == 1) {
					val e = incident[0]
					if (!used[e]) traceFrom(e, v)
				}
			}
			// Then trace all remaining closed loops (and any branched components).
			for (e in 0 until edgeCount) {
				if (!used[e]) traceFrom(e, edges[e * 2])
			}
			chains
		}
	}

	private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
}
