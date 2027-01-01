/** Tests UserData cleanup locking, active-instance protection, and complete ~/.psd2live removal. */
package io.github.psd2live

import io.github.psd2live.util.AppPreferences
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserDataTest {
	@TempDir lateinit var temp: Path

	@Test fun clearsSavedDataWhileKeepingTheInstanceLocked() {
		val store = Files.createDirectories(temp.resolve("store"))
		val saved = Files.writeString(store.resolve("saved.json"), "saved")
		val cache = Files.createDirectories(temp.resolve("cache"))
		val cached = Files.writeString(cache.resolve("cached.bin"), "cached")
		var preferencesCleared = false
		assertTrue(UserData(store, listOf(cache)) {
			assertTrue(Files.exists(store.resolve(".instance.lock")))
			val second = AppInstanceLock.acquire(store)
			second?.close()
			assertNull(second, "Cleanup must hold the instance lock through preference cleanup")
			preferencesCleared = true
		}.clear())
		assertTrue(preferencesCleared)
		assertFalse(Files.exists(saved))
		assertFalse(Files.exists(cached))
		assertFalse(Files.exists(cache))
	}

	@Test fun runningEditorPreventsAllCleanup() {
		val store = Files.createDirectories(temp.resolve("store"))
		val saved = Files.writeString(store.resolve("saved.json"), "saved")
		val cache = Files.createDirectories(temp.resolve("cache"))
		var preferencesCleared = false
		AppInstanceLock.acquire(store)!!.use {
			assertFalse(UserData(store, listOf(cache)) { preferencesCleared = true }.clear())
		}
		assertTrue(Files.exists(saved))
		assertTrue(Files.exists(cache))
		assertFalse(preferencesCleared)
	}

	@Test fun missingStoreStillClearsCachesAndPreferences() {
		val cache = Files.createDirectories(temp.resolve("cache"))
		var preferencesCleared = false
		assertTrue(UserData(temp.resolve("store"), listOf(cache)) { preferencesCleared = true }.clear())
		assertFalse(Files.exists(cache))
		assertTrue(preferencesCleared)
	}

	@Test fun clearsDotPsd2LiveCompletelyWithoutRecreatingDirectory() {
		val store = Files.createDirectories(temp.resolve("store"))
		val dotPsd2Live = Files.createDirectories(temp.resolve(".psd2live"))
		val prefsFile = dotPsd2Live.resolve("preferences.json")
		Files.writeString(prefsFile, """{"version":1,"nodes":{"/":{}}}""")
		Files.writeString(dotPsd2Live.resolve("preferences.json.lock"), "")
		val legacyRoot = AppPreferences.createMemoryRoot()
		legacyRoot.node("io.github.psd2live.settings").put("theme_id", "dark")

		val cleared = UserData(store, listOf(dotPsd2Live)) {
			AppPreferences.clearPsd2LiveNodes(
				defaultFile = prefsFile,
				activeBackend = null,
				legacyRootProvider = { legacyRoot },
			)
		}.clear()

		assertTrue(cleared)
		assertFalse(Files.exists(prefsFile))
		assertFalse(Files.exists(dotPsd2Live), "~/.psd2live must be removed completely, not recreated")
		assertFalse(legacyRoot.nodeExists("io.github.psd2live.settings"))
	}
}
