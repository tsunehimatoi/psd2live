/** Clears user-level workspace store, `~/.psd2live` folders, and preference nodes safely across live locks. */
package io.github.psd2live

import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runQuietly
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the app keeps for the user outside projects: the workspace store, downloaded runtimes and caches under
 * `~/.psd2live`, and the preference nodes (settings, layout, language, MCP credentials, physics presets).
 * `--clear-user-data` deletes it, which the Windows uninstaller runs when asked to remove user data too.
 */
class UserData(
	private val store: Path = WorkspaceStore.defaultRoot(),
	private val folders: List<Path> = listOf(Path.of(System.getProperty("user.home"), ".psd2live")),
	private val clearPreferences: () -> Unit = ::clearPreferenceNodes,
) {
	/** Deletes it all, or nothing while any editor holds the store or an instance lock: returns false then. */
	fun clear(): Boolean {
		// Refuse cleanup if any multi-instance editor holds a live lock in store or user data folders.
		if (AppInstanceLock.hasAnyLiveInstance(store) || folders.any(AppInstanceLock::hasAnyLiveInstance)) {
			return false
		}
		// Hold the exclusive cleanup lock until the store is gone. Releasing it first lets a second editor
		// start against a directory this cleanup is still deleting.
		val held = if (Files.isDirectory(store)) AppInstanceLock.acquire(store) ?: return false else null
		val lockFile = store.resolve(".instance.lock")
		return try {
			// Clear preferences before deleting user-data folders so file-backed stores cannot recreate ~/.psd2live.
			clearPreferences()
			folders.forEach(::deleteTree)
			if (held == null) deleteTree(store) else deleteTree(store) { it == lockFile }
			true
		} finally {
			held?.close()
			if (held != null) {
				runQuietly { Files.deleteIfExists(lockFile) }
				runQuietly { Files.deleteIfExists(store) }
			}
			// The store's parent is the app's own folder (LOCALAPPDATA\PSD2Live); it goes once nothing else is in it.
			store.parent?.let { parent -> runQuietly { Files.deleteIfExists(parent) } }
		}
	}

	private fun deleteTree(root: Path, keep: (Path) -> Boolean = { false }) {
		if (!Files.exists(root)) return
		Files.walk(root).use { paths ->
			paths.sorted(Comparator.reverseOrder()).forEach { path ->
				if (!keep(path)) runQuietly { Files.deleteIfExists(path) }
			}
		}
	}

	companion object {
		/** Clears active preferences (`preferences.json` / nodes) and best-effort removes legacy Java Preferences nodes. */
		fun clearPreferenceNodes() {
			AppPreferences.clearPsd2LiveNodes()
		}
	}
}
