/** Weak-memoized SHA-256 digest helper for immutable RGBA raster byte arrays. */
package io.github.psd2live.document

import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap

/**
 * SHA-256 of a raster's pixels, once per array: rasters are immutable once built (every producer fills a new
 * array), so a raster that keeps its array across rebuilds is hashed once.
 */
object RasterDigest {
    private val digests = Collections.synchronizedMap(WeakHashMap<ByteArray, String>())

    fun of(rgba: ByteArray): String = digests[rgba] ?: compute(rgba).also { digests[rgba] = it }

    /** Non-computing lookup: returns the memoized SHA-256 of [rgba], or null if not yet hashed. */
    fun peek(rgba: ByteArray): String? = digests[rgba]

    /** Records [digest] as [rgba]'s SHA-256 when the caller has just verified it, so [of] does not hash it again. */
    fun seed(rgba: ByteArray, digest: String) {
        digests[rgba] = digest
    }

    /** The digest computed afresh, without the per-array memo. */
    fun compute(rgba: ByteArray): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rgba))
}
