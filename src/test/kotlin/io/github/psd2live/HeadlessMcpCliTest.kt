package io.github.psd2live

import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HeadlessMcpCliTest {
	@Test
	fun `mcp help returns cleanly with exit code zero`() {
		assertNull(HeadlessMcp.parseOptions(listOf("mcp", "--help")))
		assertNull(HeadlessMcp.parseOptions(listOf("mcp", "-h")))
		assertEquals(0, HeadlessMcp.run(listOf("mcp", "--help")))
	}

	@Test
	fun `mcp defaults omit shared runtime file to avoid clobbering GUI discovery`() {
		val defaults = requireNotNull(HeadlessMcp.parseOptions(listOf("mcp")))
		assertEquals(DEFAULT_MCP_PORT, defaults.port)
		assertEquals(AgentToolProfile.CORE, defaults.profile)
		assertNull(defaults.token)
		assertNull(defaults.store)
		assertNull(defaults.runtimeFile)
	}

	@Test
	fun `mcp parses explicit port profile store token and runtime file`() {
		val parsed = requireNotNull(
			HeadlessMcp.parseOptions(
				listOf(
					"mcp",
					"--port", "0",
					"--token", "a".repeat(32),
					"--store", "custom-store",
					"--profile", "full",
					"--runtime-file", "custom-runtime.json",
				),
			),
		)
		assertEquals(0, parsed.port)
		assertEquals("a".repeat(32), parsed.token)
		assertEquals(Path.of("custom-store").toAbsolutePath(), parsed.store)
		assertEquals(AgentToolProfile.FULL, parsed.profile)
		assertEquals(Path.of("custom-runtime.json").toAbsolutePath(), parsed.runtimeFile)
	}

	@Test
	fun `mcp rejects invalid port and unknown options`() {
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--port", "99999"))
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--unknown", "value"))
		}
	}

	@Test
	fun `export cli help and targets succeed without GUI`() {
		assertEquals(0, ExportCli.run(listOf("export", "--help")))
		assertEquals(0, ExportCli.run(listOf("targets")))
	}
}
