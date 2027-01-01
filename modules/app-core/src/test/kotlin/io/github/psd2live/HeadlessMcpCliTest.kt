/** Tests headless MCP CLI option parsing, env fallbacks, export/targets CLI, and instance token file cleanup. */
package io.github.psd2live

import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.RunningInstanceInfo
import io.github.psd2live.util.runQuietly
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadlessMcpCliTest {
	@Test
	fun `mcp help returns cleanly with exit code zero`() {
		assertNull(HeadlessMcp.parseOptions(listOf("mcp", "--help"), emptyMap()))
		assertNull(HeadlessMcp.parseOptions(listOf("mcp", "-h"), emptyMap()))
		assertEquals(0, HeadlessMcp.run(listOf("mcp", "--help")))
	}

	@Test
	fun `mcp defaults omit shared runtime file to avoid clobbering GUI discovery`() {
		val defaults = requireNotNull(HeadlessMcp.parseOptions(listOf("mcp"), emptyMap()))
		assertEquals(DEFAULT_MCP_PORT, defaults.port)
		assertEquals(AgentToolProfile.CORE, defaults.profile)
		assertNull(defaults.token)
		assertNull(defaults.store)
		assertNull(defaults.runtimeFile)
		assertNull(defaults.pidFile)
		assertNull(defaults.instancesDir)
		assertEquals(true, defaults.registerInstance)
		assertNull(defaults.locale)
		assertNull(defaults.parentPid)
		assertNull(defaults.idleTimeoutSeconds)
	}

	@Test
	fun `mcp parses explicit port profile store token runtime pid locale parent and idle`() {
		val parsed = requireNotNull(
			HeadlessMcp.parseOptions(
				listOf(
					"mcp",
					"--port", "0",
					"--token", "a".repeat(32),
					"--store", "custom-store",
					"--profile", "full",
					"--runtime-file", "custom-runtime.json",
					"--pid-file", "custom.pid",
					"--instances-dir", "custom-instances",
					"--no-register-instance",
					"--locale", "ja-JP",
					"--parent-pid", "12345",
					"--idle-timeout", "300",
				),
				emptyMap(),
			),
		)
		assertEquals(0, parsed.port)
		assertEquals("a".repeat(32), parsed.token)
		assertEquals(Path.of("custom-store").toAbsolutePath(), parsed.store)
		assertEquals(AgentToolProfile.FULL, parsed.profile)
		assertEquals(Path.of("custom-runtime.json").toAbsolutePath(), parsed.runtimeFile)
		assertEquals(Path.of("custom.pid").toAbsolutePath(), parsed.pidFile)
		assertEquals(Path.of("custom-instances").toAbsolutePath(), parsed.instancesDir)
		assertEquals(false, parsed.registerInstance)
		assertEquals(Locale.forLanguageTag("ja-JP"), parsed.locale)
		assertEquals(12345L, parsed.parentPid)
		assertEquals(300L, parsed.idleTimeoutSeconds)
	}

	@Test
	fun `mcp reads all options from environment and lets CLI flags override`() {
		val env = mapOf(
			HeadlessMcp.ENV_PORT to "24000",
			HeadlessMcp.ENV_TOKEN to "b".repeat(32),
			HeadlessMcp.ENV_STORE to "env-store",
			HeadlessMcp.ENV_PROFILE to "full",
			HeadlessMcp.ENV_RUNTIME_FILE to "env-runtime.json",
			HeadlessMcp.ENV_PID_FILE to "env.pid",
			HeadlessMcp.ENV_INSTANCES_DIR to "env-instances",
			HeadlessMcp.ENV_LOCALE to "zh_CN",
			HeadlessMcp.ENV_PARENT_PID to "9876",
			HeadlessMcp.ENV_IDLE_TIMEOUT to "120",
		)
		val fromEnv = requireNotNull(HeadlessMcp.parseOptions(listOf("mcp"), env))
		assertEquals(24000, fromEnv.port)
		assertEquals("b".repeat(32), fromEnv.token)
		assertEquals(Path.of("env-store").toAbsolutePath(), fromEnv.store)
		assertEquals(AgentToolProfile.FULL, fromEnv.profile)
		assertEquals(Path.of("env-runtime.json").toAbsolutePath(), fromEnv.runtimeFile)
		assertEquals(Path.of("env.pid").toAbsolutePath(), fromEnv.pidFile)
		assertEquals(Path.of("env-instances").toAbsolutePath(), fromEnv.instancesDir)
		assertEquals(true, fromEnv.registerInstance)
		assertEquals(Locale.forLanguageTag("zh-CN"), fromEnv.locale)
		assertEquals(9876L, fromEnv.parentPid)
		assertEquals(120L, fromEnv.idleTimeoutSeconds)

		val overridden = requireNotNull(
			HeadlessMcp.parseOptions(listOf("mcp", "--port", "0", "--profile", "core", "--locale", "en"), env),
		)
		assertEquals(0, overridden.port)
		assertEquals(AgentToolProfile.CORE, overridden.profile)
		assertEquals(Locale.forLanguageTag("en"), overridden.locale)
		assertEquals("b".repeat(32), overridden.token)
	}

	@Test
	fun `mcp rejects invalid port locale parent pid idle timeout and unknown options`() {
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--port", "99999"), emptyMap())
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--unknown", "value"), emptyMap())
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--locale", "!!!"), emptyMap())
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--parent-pid", "0"), emptyMap())
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--idle-timeout", "-5"), emptyMap())
		}
	}

	@Test
	fun `export cli help and targets succeed without GUI`() {
		assertEquals(0, ExportCli.run(listOf("export", "--help")))
		assertEquals(0, ExportCli.run(listOf("targets")))
	}

	@Test
	fun `mcp parses shape scope strict-scope and capture-dir flags and env fallbacks`() {
		val parsed = requireNotNull(
			HeadlessMcp.parseOptions(
				listOf(
					"mcp",
					"--shape", "flat",
					"--scope", "cubism",
					"--strict-scope",
					"--capture-dir", "custom-captures",
				),
				emptyMap(),
			),
		)
		assertEquals("flat", parsed.shape)
		assertEquals(AgentToolProfile.FULL, parsed.profile)
		assertEquals("cubism", parsed.scope)
		assertTrue(parsed.strictScope)
		assertEquals(Path.of("custom-captures").toAbsolutePath(), parsed.captureDir)

		val minimal = requireNotNull(HeadlessMcp.parseOptions(listOf("mcp", "--shape", "minimal"), emptyMap()))
		assertEquals("minimal", minimal.shape)
		assertEquals(AgentToolProfile.CORE, minimal.profile)

		val fromEnv = requireNotNull(
			HeadlessMcp.parseOptions(
				listOf("mcp"),
				mapOf(
					HeadlessMcp.ENV_SHAPE to "grouped",
					HeadlessMcp.ENV_SCOPE to "p2lrt",
					HeadlessMcp.ENV_STRICT_SCOPE to "true",
					HeadlessMcp.ENV_CAPTURE_DIR to "env-captures",
				),
			),
		)
		assertEquals("grouped", fromEnv.shape)
		assertEquals(AgentToolProfile.CORE, fromEnv.profile)
		assertEquals("p2lrt", fromEnv.scope)
		assertTrue(fromEnv.strictScope)
		assertEquals(Path.of("env-captures").toAbsolutePath(), fromEnv.captureDir)

		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--shape", "unknown"), emptyMap())
		}
		assertFailsWith<IllegalArgumentException> {
			HeadlessMcp.parseOptions(listOf("mcp", "--scope", "invalid"), emptyMap())
		}
	}

	@Test
	fun `instance registry writes owner-only token file and cleans up on close and prune`() {
		val dir = Files.createTempDirectory("psd2live-token-test-")
		try {
			val registry = AppInstanceRegistry(
				directory = dir,
				currentInstanceId = "headless-test-1",
				kind = RunningInstanceInfo.KIND_HEADLESS,
			)
			val secret = "t".repeat(48)
			val tokenPath = registry.writeToken(secret)
			assertTrue(Files.isRegularFile(tokenPath))
			assertEquals(secret, AppInstanceRegistry.readTokenFile(dir, "headless-test-1"))

			val posix = Files.getFileAttributeView(tokenPath, PosixFileAttributeView::class.java)
			if (posix != null) {
				assertEquals("rw-------", PosixFilePermissions.toString(posix.readAttributes().permissions()))
			} else {
				val acl = Files.getFileAttributeView(tokenPath, AclFileAttributeView::class.java)
				if (acl != null) {
					assertEquals(1, acl.acl.size)
					assertEquals(acl.owner, acl.acl.single().principal())
				}
			}

			registry.close()
			assertFalse(Files.exists(tokenPath))
			assertNull(AppInstanceRegistry.readTokenFile(dir, "headless-test-1"))

			// Dead instance entry + stale token file are pruned by listLiveInstances.
			val deadId = "headless-dead-999"
			Files.writeString(
				dir.resolve("$deadId.json"),
				AppInstanceRegistry.encodeRecord(
					RunningInstanceInfo(instanceId = deadId, pid = 999999L, startInstant = "2020-01-01T00:00:00Z", kind = RunningInstanceInfo.KIND_HEADLESS),
				).toString(),
			)
			val deadToken = AppInstanceRegistry.writeTokenFile(dir, deadId, "stale-token")
			assertTrue(Files.exists(deadToken))

			val live = AppInstanceRegistry.listLiveInstances(dir) { _, _ -> false }
			assertTrue(live.isEmpty())
			assertFalse(Files.exists(deadToken))
			assertFalse(Files.exists(dir.resolve("$deadId.json")))
		} finally {
			Files.walk(dir).use { stream ->
				stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
			}
		}
	}
}
