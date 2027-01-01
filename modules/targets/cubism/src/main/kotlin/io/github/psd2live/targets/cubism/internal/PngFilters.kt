/** Thin delegate re-exporting PNG scanline unfiltering helpers from the shared MIT codec module. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.compile.codec.FILTER_AVERAGE as SHARED_FILTER_AVERAGE
import io.github.psd2live.format.compile.codec.FILTER_NONE as SHARED_FILTER_NONE
import io.github.psd2live.format.compile.codec.FILTER_PAETH as SHARED_FILTER_PAETH
import io.github.psd2live.format.compile.codec.FILTER_SUB as SHARED_FILTER_SUB
import io.github.psd2live.format.compile.codec.FILTER_UP as SHARED_FILTER_UP
import io.github.psd2live.format.compile.codec.paethPredictor as sharedPaethPredictor
import io.github.psd2live.format.compile.codec.unfilterScanline as sharedUnfilterScanline

internal const val FILTER_NONE = SHARED_FILTER_NONE
internal const val FILTER_SUB = SHARED_FILTER_SUB
internal const val FILTER_UP = SHARED_FILTER_UP
internal const val FILTER_AVERAGE = SHARED_FILTER_AVERAGE
internal const val FILTER_PAETH = SHARED_FILTER_PAETH

internal fun unfilterScanline(filterType: Int, current: ByteArray, previous: ByteArray, bytesPerPixel: Int) =
	sharedUnfilterScanline(filterType, current, previous, bytesPerPixel)

internal fun paethPredictor(left: Int, above: Int, aboveLeft: Int): Int =
	sharedPaethPredictor(left, above, aboveLeft)
