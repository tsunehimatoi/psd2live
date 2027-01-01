/** Verifies ffmpeg executable name validation and constant-time bearer token comparison against prefix matches. */
package io.github.psd2live.core

import io.github.psd2live.agent.bearerMatches
import io.github.psd2live.targets.raster.requireFfmpegExecutable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewFixTest {
	@Test
	fun executablesMustUseTheirOwnNames() {
		assertEquals("ffmpeg", requireFfmpegExecutable("ffmpeg"))
		assertEquals("/usr/bin/ffmpeg", requireFfmpegExecutable("/usr/bin/ffmpeg"))
		assertFailsWith<IllegalArgumentException> { requireFfmpegExecutable("/tmp/not-ffmpeg") }
	}

	@Test
	fun bearerCompareIgnoresAPrefixMatch() {
		assertTrue(bearerMatches("same-token", "same-token"))
		assertFalse(bearerMatches("same-token", "same-token-longer"))
		assertFalse(bearerMatches("aaaa", "aaab"))
	}
}
