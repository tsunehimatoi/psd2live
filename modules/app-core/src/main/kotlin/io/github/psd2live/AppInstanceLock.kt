/** OS-backed file locks for concurrent GUI instance tracking and exclusive cleanup. */
package io.github.psd2live

import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runQuietly
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * OS-backed file locks for running GUI instances and exclusive cleanup.
 * The OS drops any held lock however the process ends, so a crash never leaves it stale.
 */
class AppInstanceLock private constructor(
	private val channel: FileChannel,
	private val lock: FileLock,
	private val lockFile: Path? = null,
	private val deleteOnClose: Boolean = false,
) : AutoCloseable {
	override fun close() {
		runQuietly { lock.release() }
		channel.closeQuietly()
		if (deleteOnClose && lockFile != null) {
			runQuietly { Files.deleteIfExists(lockFile) }
		}
	}

	companion object {
		/** Exclusive lock on [directory] (used by `--clear-user-data` cleanup), or null while held. */
		fun acquire(directory: Path): AppInstanceLock? = acquireFile(directory.resolve(".instance.lock"), deleteOnClose = false)

		/** Per-instance lock under `[directory]/instances/<instanceId>.lock` so multiple GUIs can run concurrently. */
		fun acquireInstance(directory: Path, instanceId: String): AppInstanceLock? {
			require(instanceId.isNotBlank() && instanceId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
				"Invalid instanceId: $instanceId"
			}
			val instancesDir = directory.resolve("instances")
			return acquireFile(instancesDir.resolve("$instanceId.lock"), deleteOnClose = true)
		}

		/** Returns true if any per-instance lock file under `[directory]/instances/` is currently held by a live process. */
		fun hasAnyLiveInstance(directory: Path): Boolean {
			val instancesDir = directory.resolve("instances")
			if (!Files.isDirectory(instancesDir)) return false
			return runCatching {
				Files.list(instancesDir).use { stream ->
					stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".lock") }.anyMatch { file ->
						isLockedByAnotherProcess(file)
					}
				}
			}.getOrDefault(false)
		}

		/** True if [file] is currently locked by another process; stale unlocked files are removed opportunistically. */
		fun isLockedByAnotherProcess(file: Path): Boolean {
			if (!Files.isRegularFile(file)) return false
			val channel = try {
				FileChannel.open(file, StandardOpenOption.WRITE)
			} catch (_: IOException) {
				return Files.exists(file)
			}
			val lock = try {
				channel.tryLock()
			} catch (_: OverlappingFileLockException) {
				channel.close()
				return true
			} catch (_: IOException) {
				channel.close()
				return true
			}
			if (lock == null) {
				channel.close()
				return true
			}
			runQuietly { lock.release() }
			channel.closeQuietly()
			runQuietly { Files.deleteIfExists(file) }
			return false
		}

		private fun acquireFile(file: Path, deleteOnClose: Boolean): AppInstanceLock? {
			file.parent?.let { Files.createDirectories(it) }
			val channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
			val lock = try {
				channel.tryLock()
			} catch (_: OverlappingFileLockException) {
				null
			} catch (failure: IOException) {
				channel.close()
				throw failure
			}
			if (lock == null) {
				channel.close()
				return null
			}
			return AppInstanceLock(channel, lock, file, deleteOnClose)
		}
	}
}
