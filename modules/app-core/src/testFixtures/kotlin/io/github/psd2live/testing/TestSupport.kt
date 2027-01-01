/**
 * Common test synchronization helpers: synchronous AWT EDT execution ([onEdt]) and fail-fast state polling ([awaitState]).
 */
package io.github.psd2live.testing

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.InvocationTargetException
import javax.swing.SwingUtilities

/**
 * Runs [block] synchronously on the AWT Event Dispatch Thread so Compose Desktop
 * (`ImageComposeScene`, `Snapshot.sendApplyNotifications()`, `GlobalSnapshotManager`)
 * and Swing state mutations serialize on the same thread as production UI.
 */
fun <T> onEdt(block: () -> T): T {
	if (SwingUtilities.isEventDispatchThread()) return block()
	var result: Result<T>? = null
	try {
		SwingUtilities.invokeAndWait {
			result = runCatching(block)
		}
	} catch (ite: InvocationTargetException) {
		throw ite.targetException ?: ite
	}
	return result!!.getOrThrow()
}

/**
 * Polls [condition] up to [timeoutMs], failing immediately if [failureMessage] returns non-null
 * so asynchronous ViewModel/workspace errors never get masked as generic timeout failures.
 */
suspend fun awaitState(
	description: String,
	timeoutMs: Long = 15_000L,
	pollMs: Long = 10L,
	failureMessage: () -> String? = { null },
	diagnostics: () -> String = { "" },
	condition: () -> Boolean,
) {
	val completed = withTimeoutOrNull(timeoutMs) {
		while (true) {
			failureMessage()?.let { error ->
				throw AssertionError("Failed while waiting for $description: $error${diagnostics().let { if (it.isBlank()) "" else " ($it)" }}")
			}
			if (condition()) return@withTimeoutOrNull true
			delay(pollMs)
		}
		@Suppress("UNREACHABLE_CODE")
		false
	}
	if (completed != true) {
		val err = failureMessage()
		val diag = diagnostics()
		val extra = listOfNotNull(
			err?.let { "error=$it" },
			diag.takeIf { it.isNotBlank() },
		).joinToString(", ")
		throw AssertionError(
			"Timed out after ${timeoutMs}ms waiting for $description" +
				if (extra.isNotEmpty()) " ($extra)" else "",
		)
	}
}
