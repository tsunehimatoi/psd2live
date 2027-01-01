/** Verifies P2L environment variable fallback precedence and project file extension recognition. */
package io.github.psd2live.util

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class P2lEnvTest {
	@Test fun prefersPrimaryP2lEnvOverLegacyPsd2LiveEnv() {
		val both = mapOf("P2L_MCP_PORT" to "24000", "PSD2LIVE_MCP_PORT" to "23871")
		assertEquals("24000", P2lEnv.env("P2L_MCP_PORT", "PSD2LIVE_MCP_PORT", both))

		val legacyOnly = mapOf("PSD2LIVE_MCP_PORT" to " 23871 ")
		assertEquals("23871", P2lEnv.env("P2L_MCP_PORT", "PSD2LIVE_MCP_PORT", legacyOnly))

		val blankPrimary = mapOf("P2L_MCP_PORT" to "   ", "PSD2LIVE_MCP_PORT" to "23871")
		assertEquals("23871", P2lEnv.env("P2L_MCP_PORT", "PSD2LIVE_MCP_PORT", blankPrimary))

		assertNull(P2lEnv.env("P2L_MCP_PORT", "PSD2LIVE_MCP_PORT", emptyMap()))
	}

	@Test fun recognizesBothPsd2LiveAndP2lProjectExtensions() {
		assertTrue(P2lEnv.isProjectFileName("character.psd2live"))
		assertTrue(P2lEnv.isProjectFileName("character.p2l"))
		assertTrue(P2lEnv.isProjectFileName("CHARACTER.P2L"))
		assertTrue(P2lEnv.isProjectFile(Path.of("dir", "model.p2l")))
		assertTrue(P2lEnv.isProjectExtension("p2l"))
		assertTrue(P2lEnv.isProjectExtension("PSD2LIVE"))

		assertFalse(P2lEnv.isProjectFileName("character.psd"))
		assertFalse(P2lEnv.isProjectFileName("character.p2lrt"))
		assertFalse(P2lEnv.isProjectExtension("p2lrt"))
	}
}
