/**
 * Validates generated preview moc3 bundles against the official Cubism Core consistency check.
 */
package io.github.psd2live.tools

import io.github.psd2live.core.PSD2LivePipeline
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Hands the preview bundle's moc3 of each bundled sample (tml, ds) to the official Cubism Core's consistency check
 * (csmHasMocConsistency). MocDefaultColorsTest checks small fresh models the same way.
 *
 * PSD2LIVE_TOOLS=1 PSD2LIVE_TEST_CUBISM_CORE=<path to the Core library> ./gradlew test --tests '*CubismCoreCheckTool'
 * Skipped without PSD2LIVE_TEST_CUBISM_CORE. Writes nothing; a sample the Core rejects fails the run.
 */
class CubismCoreCheckTool {
	@Test fun previewBundles() {
		requireTools()
		val corePath = System.getenv("PSD2LIVE_TEST_CUBISM_CORE")
		assumeTrue(!corePath.isNullOrBlank(), "Set PSD2LIVE_TEST_CUBISM_CORE to the official Core library")
		val lookup = SymbolLookup.libraryLookup(Path.of(corePath!!), Arena.global())
		val consistency = Linker.nativeLinker().downcallHandle(
			lookup.find("csmHasMocConsistency").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
		)
		for (sample in listOf("tml", "ds")) {
			val preview = PSD2LivePipeline().buildPreview(Path.of("examples/$sample/psd-input/$sample.psd"))
			val bytes = preview.runtimeBundle.assets.single { it.path.endsWith(".moc3") }.bytes
			// The Core reads a moc aligned to 64 bytes.
			Arena.ofConfined().use { arena ->
				val aligned = arena.allocate(bytes.size.toLong(), 64L)
				MemorySegment.copy(bytes, 0, aligned, ValueLayout.JAVA_BYTE, 0, bytes.size)
				assertEquals(1, consistency.invokeExact(aligned, bytes.size) as Int, "$sample preview rejected by Core")
			}
			println("$sample: the Core accepts the preview moc3 (${bytes.size} bytes)")
		}
	}
}
