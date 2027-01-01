/** Thin delegate re-exporting PNG scanline unfiltering helpers from the shared MIT codec module. */
package io.github.psd2live.codec.image

import io.github.psd2live.format.compile.codec.FILTER_AVERAGE as SHARED_FILTER_AVERAGE
import io.github.psd2live.format.compile.codec.FILTER_NONE as SHARED_FILTER_NONE
import io.github.psd2live.format.compile.codec.FILTER_PAETH as SHARED_FILTER_PAETH
import io.github.psd2live.format.compile.codec.FILTER_SUB as SHARED_FILTER_SUB
import io.github.psd2live.format.compile.codec.FILTER_UP as SHARED_FILTER_UP
import io.github.psd2live.format.compile.codec.paethPredictor as sharedPaethPredictor
import io.github.psd2live.format.compile.codec.unfilterScanline as sharedUnfilterScanline

const val FILTER_NONE = SHARED_FILTER_NONE
const val FILTER_SUB = SHARED_FILTER_SUB
const val FILTER_UP = SHARED_FILTER_UP
const val FILTER_AVERAGE = SHARED_FILTER_AVERAGE
const val FILTER_PAETH = SHARED_FILTER_PAETH

fun unfilterScanline(filterType: Int, current: ByteArray, previous: ByteArray, bytesPerPixel: Int) =
	sharedUnfilterScanline(filterType, current, previous, bytesPerPixel)

fun paethPredictor(left: Int, above: Int, aboveLeft: Int): Int =
	sharedPaethPredictor(left, above, aboveLeft)
