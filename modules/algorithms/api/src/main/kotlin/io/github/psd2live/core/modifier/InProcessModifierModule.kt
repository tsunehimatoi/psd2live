/** Entrypoint interface for thin-JAR modifier plugins running in-process under JVM. */
package io.github.psd2live.core.modifier

/**
 * Entrypoint interface implemented by thin-JAR plugins running under `runtimeMode = "jvm-inprocess-v1"`.
 *
 * Implementations must expose either a public no-arg constructor or a Kotlin `object` `INSTANCE` field.
 * Resolves a declared `(algorithmType, version)` pair to its [ModifierAlgorithmPlugin] implementation
 * (which may also implement [ContextualModifierAlgorithmPlugin], [ChangingModifierAlgorithmPlugin],
 * or [ReadingModifierAlgorithmPlugin]).
 */
interface InProcessModifierModule {
    fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin?
}
