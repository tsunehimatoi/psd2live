/** Verifies archives written by ZipWriter read back via java.util.zip, including beyond the classic entry-count limit. */
package io.github.psd2live.project

import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class ZipWriterTest {
	@TempDir lateinit var temp: Path

	private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

	@Test fun readyAndStreamedEntriesReadBack() {
		val file = temp.resolve("a.zip")
		val text = "héllo ".repeat(5000).encodeToByteArray()
		val raw = ByteArray(70_000) { (it * 31).toByte() }
		FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
			val zip = ZipWriter(channel)
			val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
			deflater.setInput(text); deflater.finish()
			val packed = java.io.ByteArrayOutputStream().also { out -> val buffer = ByteArray(4096); while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer)) }.toByteArray()
			deflater.end()
			zip.add("dir/ready.txt", ZipWriter.DEFLATED, crc(text), text.size.toLong(), ByteBuffer.wrap(packed))
			zip.stream("stored.bin", ZipWriter.STORED, raw.size.toLong()) { out -> Channels.newOutputStream(out).write(raw); crc(raw) }
			zip.stream("名前/streamed.txt", ZipWriter.DEFLATED, text.size.toLong()) { out ->
				val stream = DeflaterOutputStream(Channels.newOutputStream(out), Deflater(Deflater.BEST_SPEED, true))
				stream.write(text); stream.finish(); crc(text)
			}
			zip.finish()
		}
		ZipFile(file.toFile()).use { zip ->
			assertEquals(listOf("dir/ready.txt", "stored.bin", "名前/streamed.txt"), zip.entries().toList().map { it.name })
			assertContentEquals(text, zip.getInputStream(zip.getEntry("dir/ready.txt")).readBytes())
			assertContentEquals(raw, zip.getInputStream(zip.getEntry("stored.bin")).readBytes())
			assertContentEquals(text, zip.getInputStream(zip.getEntry("名前/streamed.txt")).readBytes())
		}
	}

	@Test fun moreEntriesThanTheClassicLimitReadBack() {
		val file = temp.resolve("many.zip")
		val count = 65_540
		val filler = byteArrayOf('x'.code.toByte())
		val fillerCrc = crc(filler)
		val lastBytes = "${count - 1}".encodeToByteArray()
		val lastCrc = crc(lastBytes)
		FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
			val zip = ZipWriter(channel)
			for (i in 0 until count - 1) {
				zip.add("e/$i", ZipWriter.STORED, fillerCrc, 1L, ByteBuffer.wrap(filler))
			}
			zip.add("e/${count - 1}", ZipWriter.STORED, lastCrc, lastBytes.size.toLong(), ByteBuffer.wrap(lastBytes))
			zip.finish()
		}
		ZipFile(file.toFile()).use { zip ->
			assertEquals(count, zip.size())
			assertEquals("${count - 1}", zip.getInputStream(zip.getEntry("e/${count - 1}")).readBytes().decodeToString())
		}
	}
}
