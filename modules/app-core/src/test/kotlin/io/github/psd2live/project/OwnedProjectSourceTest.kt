/**
 * Verifies OwnedProjectSource captures, streams, and adopts source files into
 * absolute owned store paths without losing bytes or leaving duplicates.
 */
package io.github.psd2live.project

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class OwnedProjectSourceTest {
    @Test fun aRelativeStoreRootStillProducesAnAbsoluteOwnedImportAndKeepsItsOriginalBytes() {
        val working = Path.of("").toAbsolutePath()
        val temporary = Files.createTempDirectory(Files.createDirectories(working.resolve("build/tmp")), "owned-source-")
        try {
            val input = temporary.resolve("input.psd")
            val bytes = byteArrayOf(1, 2, 3)
            Files.write(input, bytes)
            val owned = OwnedProjectSource.capture(working.relativize(temporary.resolve("store")), input)
            assertTrue(owned.path.isAbsolute)
            Files.write(input, byteArrayOf(4))
            Files.delete(input)
            assertContentEquals(bytes, Files.readAllBytes(owned.path))
            assertEquals(owned.path, OwnedProjectSource.resolve(temporary.resolve("store"), owned.auxiliary))
        } finally { temporary.toFile().deleteRecursively() }
    }

    @Test fun captureStreamAndAdoptMoveTempSourceWithoutDuplicateFile() {
        val working = Path.of("").toAbsolutePath()
        val temporary = Files.createTempDirectory(Files.createDirectories(working.resolve("build/tmp")), "owned-adopt-")
        try {
            val storeRoot = temporary.resolve("store")
            val bytes = byteArrayOf(10, 20, 30, 40)

            val streamed = OwnedProjectSource.captureStream(storeRoot, "psd", ByteArrayInputStream(bytes))
            assertTrue(Files.isRegularFile(streamed.path))
            assertContentEquals(bytes, Files.readAllBytes(streamed.path))

            val tempExtracted = temporary.resolve("extracted.cmo3")
            val cmo3Bytes = byteArrayOf(5, 6, 7, 8)
            Files.write(tempExtracted, cmo3Bytes)
            val adopted = OwnedProjectSource.adopt(storeRoot, tempExtracted)
            assertFalse(Files.exists(tempExtracted), "Adopted temp source must be moved, not duplicated")
            assertTrue(Files.isRegularFile(adopted.path))
            assertContentEquals(cmo3Bytes, Files.readAllBytes(adopted.path))
            assertEquals(adopted.path, OwnedProjectSource.resolve(storeRoot, adopted.auxiliary))
        } finally { temporary.toFile().deleteRecursively() }
    }
}
