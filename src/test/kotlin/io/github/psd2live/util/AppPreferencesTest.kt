package io.github.psd2live.util

import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpSettings
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import io.github.psd2live.agent.PreferencesAgentMcpSettingsStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.prefs.AbstractPreferences
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppPreferencesTest {
	@TempDir lateinit var temp: Path

	@Test fun fileStorePersistsAndReloadsNestedNodesAndRemovals() {
		val file = temp.resolve("prefs").resolve("preferences.json")
		val root = AppPreferences.createFileRoot(file)
		val settings = root.node("io.github.psd2live.settings")
		settings.put("theme_id", "dark")
		settings.putFloat("window_width", 1440f)
		settings.putBoolean("preview_advanced", true)
		val preset = settings.node("model-presets/custom-1")
		preset.putInt("parts", 1)
		preset.put("part0", "{\"id\":\"custom-1\"}")
		val agent = root.node("io/github/psd2live/agent")
		agent.put("agent_mcp_bearer_token", "tok_test_12345678901234567890123456789012")
		agent.putInt("agent_mcp_port", 24000)
		root.flush()

		assertTrue(Files.isRegularFile(file))

		val reloaded = AppPreferences.createFileRoot(file)
		assertTrue(reloaded.nodeExists("io.github.psd2live.settings"))
		assertTrue(reloaded.nodeExists("io.github.psd2live.settings/model-presets/custom-1"))
		assertEquals("dark", reloaded.node("io.github.psd2live.settings").get("theme_id", null))
		assertEquals(1440f, reloaded.node("io.github.psd2live.settings").getFloat("window_width", 0f))
		assertTrue(reloaded.node("io.github.psd2live.settings").getBoolean("preview_advanced", false))
		assertEquals("{\"id\":\"custom-1\"}", reloaded.node("io.github.psd2live.settings/model-presets/custom-1").get("part0", null))
		assertEquals(24000, reloaded.node("io/github/psd2live/agent").getInt("agent_mcp_port", 0))

		// Node removal persists across reload.
		reloaded.node("io.github.psd2live.settings/model-presets/custom-1").removeNode()
		reloaded.node("io.github.psd2live.settings").remove("theme_id")
		reloaded.flush()

		val afterDelete = AppPreferences.createFileRoot(file)
		assertFalse(afterDelete.nodeExists("io.github.psd2live.settings/model-presets/custom-1"))
		assertNull(afterDelete.node("io.github.psd2live.settings").get("theme_id", null))
		assertEquals(1440f, afterDelete.node("io.github.psd2live.settings").getFloat("window_width", 0f))
	}

	@Test fun concurrentFileStoresMergeDistinctKeyMutationsWithoutClobbering() {
		val file = temp.resolve("concurrent.json")
		val seed = FilePreferencesStore(file)
		seed.root.node("io.github.psd2live.settings").put("shared", "v1")
		seed.flush()

		// Two independent stores opened against the same file (simulating two running PSD2Live instances).
		val processA = FilePreferencesStore(file)
		val processB = FilePreferencesStore(file)

		processA.root.node("io.github.psd2live.settings").put("recent_files", "/a.psd")
		processA.root.node("io/github/psd2live/i18n").put("language", "ja")
		processB.root.node("io.github.psd2live.settings").putFloat("window_width", 1600f)
		processB.root.node("io/github/psd2live/agent").putInt("agent_mcp_port", 24500)

		processA.flush()
		processB.flush()

		val verify = FilePreferencesStore(file)
		val settings = verify.root.node("io.github.psd2live.settings")
		assertEquals("v1", settings.get("shared", null))
		assertEquals("/a.psd", settings.get("recent_files", null))
		assertEquals(1600f, settings.getFloat("window_width", 0f))
		assertEquals("ja", verify.root.node("io/github/psd2live/i18n").get("language", null))
		assertEquals(24500, verify.root.node("io/github/psd2live/agent").getInt("agent_mcp_port", 0))
	}

	@Test fun migratesLegacyJavaPreferencesOnceAndNeverReReadsOnNextLaunch() {
		val file = temp.resolve("home/.psd2live/preferences.json")
		val legacyRoot = AppPreferences.createMemoryRoot()
		legacyRoot.node("io.github.psd2live.settings").put("theme_id", "light")
		legacyRoot.node("io.github.psd2live.settings/physics-presets").put("0", "{\"name\":\"hair\"}")
		legacyRoot.node("io/github/psd2live/i18n").put("language", "zh")
		legacyRoot.node("io/github/psd2live/agent").putInt("agent_mcp_port", 25000)
		// Unrelated node from another Java app must not be imported.
		legacyRoot.node("com/example/other").put("secret", "ignore-me")

		var legacyCalls = 0
		val first = AppPreferences.resolveBackend(
			defaultFile = file,
			legacyRootProvider = {
				legacyCalls++
				legacyRoot
			},
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, first.info.kind)
		assertEquals(file.toAbsolutePath().normalize(), first.info.file)
		assertTrue(first.info.migratedFromLegacy)
		assertEquals(1, legacyCalls)
		assertTrue(Files.isRegularFile(file))

		assertEquals("light", first.root.node("io.github.psd2live.settings").get("theme_id", null))
		assertEquals("{\"name\":\"hair\"}", first.root.node("io.github.psd2live.settings/physics-presets").get("0", null))
		assertEquals("zh", first.root.node("io/github/psd2live/i18n").get("language", null))
		assertEquals(25000, first.root.node("io/github/psd2live/agent").getInt("agent_mcp_port", 0))
		assertFalse(first.root.nodeExists("com/example/other"))
		// Legacy store itself is preserved untouched for safe downgrade.
		assertEquals("light", legacyRoot.node("io.github.psd2live.settings").get("theme_id", null))

		// Second startup must NOT touch legacy Java Preferences at all.
		val second = AppPreferences.resolveBackend(
			defaultFile = file,
			legacyRootProvider = {
				throw AssertionError("Legacy Java Preferences should not be queried once preferences.json exists")
			},
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, second.info.kind)
		assertFalse(second.info.migratedFromLegacy)
		assertEquals("light", second.root.node("io.github.psd2live.settings").get("theme_id", null))
	}

	@Test fun handlesSecurityExceptionFromWindowsRegistryCleanlyDuringFirstLaunch() {
		val file = temp.resolve("restricted-home/.psd2live/preferences.json")
		val logs = mutableListOf<String>()

		val resolved = AppPreferences.resolveBackend(
			defaultFile = file,
			legacyRootProvider = {
				throw SecurityException("Could not open windows registry node Software\\JavaSoft\\Prefs at root 0x80000001. Windows RegOpenKey(...) returned error code 5.")
			},
			logger = logs::add,
		)

		assertEquals(AppPreferences.BackendKind.FILE, resolved.info.kind)
		assertFalse(resolved.info.migratedFromLegacy)
		assertTrue(Files.isRegularFile(file))

		// Settings can still be read and written normally afterwards.
		val settings = resolved.root.node("io.github.psd2live.settings")
		settings.put("canvas_bg_kind", "solid")
		settings.flush()
		assertEquals("solid", AppPreferences.createFileRoot(file).node("io.github.psd2live.settings").get("canvas_bg_kind", null))
	}

	@Test fun handlesSecurityExceptionThrownInsideLegacyNodeAccess() {
		val file = temp.resolve("node-denied/.psd2live/preferences.json")
		val resolved = AppPreferences.resolveBackend(
			defaultFile = file,
			legacyRootProvider = { ThrowingPreferencesNode() },
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, resolved.info.kind)
		assertFalse(resolved.info.migratedFromLegacy)
		assertTrue(Files.isRegularFile(file))
	}

	@Test fun explicitFileAndDirOverridesNeverTouchLegacyPreferences() {
		val dirOverride = temp.resolve("portable-data")
		val fromDir = AppPreferences.resolveBackend(
			prefsDirOverride = dirOverride.toString(),
			defaultFile = temp.resolve("ignored/preferences.json"),
			legacyRootProvider = { throw AssertionError("Must not touch legacy prefs when overridden") },
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, fromDir.info.kind)
		assertEquals(dirOverride.resolve("preferences.json").toAbsolutePath().normalize(), fromDir.info.file)

		val customFile = temp.resolve("custom/my-prefs.json")
		val fromFile = AppPreferences.resolveBackend(
			prefsFileOverride = customFile.toString(),
			prefsDirOverride = dirOverride.toString(),
			defaultFile = temp.resolve("ignored/preferences.json"),
			legacyRootProvider = { throw AssertionError("Must not touch legacy prefs when overridden") },
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, fromFile.info.kind)
		assertEquals(customFile.toAbsolutePath().normalize(), fromFile.info.file)
	}

	@Test fun portableSidecarIsUsedAutomaticallyWhenPresentBesideLauncher() {
		val installDir = Files.createDirectories(temp.resolve("portable-app"))
		val launcher = installDir.resolve("PSD2Live.exe")
		val sidecar = installDir.resolve("preferences.json")
		Files.writeString(sidecar, "{}")

		val resolved = AppPreferences.resolveBackend(
			jpackageAppPath = launcher.toString(),
			defaultFile = temp.resolve("home/.psd2live/preferences.json"),
			legacyRootProvider = { throw AssertionError("Portable sidecar must not read host legacy prefs") },
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.FILE, resolved.info.kind)
		assertEquals(sidecar.toAbsolutePath().normalize(), resolved.info.file)
	}

	@Test fun fallsBackToMemoryWhenTargetPathIsUnwritable() {
		// Pointing preferences file at an existing directory guarantees write failure across all OSes.
		val blockingDir = Files.createDirectories(temp.resolve("cannot-write-file-here"))
		val logs = mutableListOf<String>()

		val resolved = AppPreferences.resolveBackend(
			defaultFile = blockingDir,
			legacyRootProvider = { AppPreferences.createMemoryRoot() },
			logger = logs::add,
		)
		assertEquals(AppPreferences.BackendKind.MEMORY, resolved.info.kind)
		assertNull(resolved.info.file)
		assertNotNull(resolved.info.fallbackReason)
		assertTrue(logs.isNotEmpty())

		// In-memory store still functions during the session.
		val node = resolved.root.node("io.github.psd2live.settings")
		node.put("theme_id", "dark")
		node.flush()
		assertEquals("dark", node.get("theme_id", null))
	}

	@Test fun customPreferencesFactoryKeepsTestJvmsIsolated() {
		val memoryRoot = AppPreferences.createMemoryRoot()
		val resolved = AppPreferences.resolveBackend(
			customPreferencesFactory = "io.github.psd2live.testing.MemoryPreferencesFactory",
			defaultFile = temp.resolve("should-not-be-created/preferences.json"),
			legacyRootProvider = { memoryRoot },
			logger = {},
		)
		assertEquals(AppPreferences.BackendKind.PLATFORM, resolved.info.kind)
		assertFalse(Files.exists(temp.resolve("should-not-be-created/preferences.json")))
	}

	@Test fun corruptedPreferencesFileRecoversGracefully() {
		val file = temp.resolve("corrupted.json")
		Files.writeString(file, "{not valid json!!!")
		val store = FilePreferencesStore(file)
		store.root.node("io.github.psd2live.settings").put("recovered", "yes")
		store.flush()
		assertEquals("yes", FilePreferencesStore(file).root.node("io.github.psd2live.settings").get("recovered", null))
	}

	@Test fun preferencesAgentMcpSettingsStoreSurvivesSecurityException() {
		val store = PreferencesAgentMcpSettingsStore(ThrowingPreferencesNode())
		val loaded1 = store.load()
		val loaded2 = store.load()
		assertTrue(loaded1.enabled)
		assertEquals(DEFAULT_MCP_PORT, loaded1.port)
		assertTrue(AgentMcpCredentials.isValidToken(loaded1.token))
		assertEquals(loaded1.token, loaded2.token)

		// Saving must also not throw.
		store.save(AgentMcpSettings(enabled = false, port = 24123, token = loaded1.token))
	}

	@Test fun clearNodesRemovesPsd2LiveSubtreesAndDeletesBackingFile() {
		val file = temp.resolve("cleanup/preferences.json")
		val store = FilePreferencesStore(file)
		store.root.node("io.github.psd2live.settings").put("k", "v")
		store.root.node("io/github/psd2live/agent").put("agent_mcp_port", "23871")
		store.flush()
		assertTrue(Files.isRegularFile(file))

		AppPreferences.clearNodesOn(store.root)
		assertFalse(store.root.nodeExists("io.github.psd2live.settings"))
		assertFalse(store.root.nodeExists("io/github/psd2live"))

		store.deleteBackingFile()
		assertFalse(Files.exists(file))
	}
}

private class ThrowingPreferencesNode(
	parent: AbstractPreferences? = null,
	name: String = "",
) : AbstractPreferences(parent, name) {
	private fun denied(): Nothing = throw SecurityException("Access is denied (simulated HKCU\\Software\\JavaSoft\\Prefs error code 5)")
	override fun putSpi(key: String, value: String) = denied()
	override fun getSpi(key: String): String? = denied()
	override fun removeSpi(key: String) = denied()
	override fun removeNodeSpi() = denied()
	override fun keysSpi(): Array<String> = denied()
	override fun childrenNamesSpi(): Array<String> = denied()
	override fun childSpi(name: String): AbstractPreferences = denied()
	override fun syncSpi() = denied()
	override fun flushSpi() = denied()
}
