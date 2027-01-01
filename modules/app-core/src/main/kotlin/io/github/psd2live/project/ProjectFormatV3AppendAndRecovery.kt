/**
 * Project Format v3 append-only incremental ZIP writer, verification, and crash-safe tail recovery.
 */
package io.github.psd2live.project

import io.github.psd2live.AppVersion
import io.github.psd2live.project.ProjectFormatV3.ArchiveSourceEntry
import io.github.psd2live.project.ProjectFormatV3.appendJournalPath
import io.github.psd2live.project.ProjectFormatV3.measureBytes
import io.github.psd2live.project.ProjectFormatV3.measureStream
import io.github.psd2live.project.ProjectFormatV3.withArchiveReadLock
import io.github.psd2live.project.ProjectFormatV3.withArchiveWriteLock
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal fun canAppendV3InPlace(
	existingSession: V3ArchiveSession,
	entries: List<ArchiveSourceEntry>,
	maxDeadRatio: Double = ProjectFormatV3.AUTO_COMPACT_MAX_DEAD_RATIO,
	minDeadBytes: Long = ProjectFormatV3.AUTO_COMPACT_MIN_DEAD_BYTES,
): Boolean {
	if (existingSession.isClosed || !Files.isRegularFile(existingSession.archivePath)) return false
	val prevSize = runCatching { Files.size(existingSession.archivePath) }.getOrDefault(0L)
	if (prevSize < 22L) return false

	var liveBytes = 0L
	var newAppendBytes = 0L
	for (entry in entries) {
		if (entry.name == ProjectArchive.MANIFEST) continue
		when (entry) {
			is ArchiveSourceEntry.ZipCopy -> {
				if (entry.sourceSession !== existingSession || entry.entryName != entry.name) return false
				val meta = existingSession.storedIndex.meta(entry.entryName) ?: return false
				if (existingSession.manifest.files[entry.entryName] == null) return false
				liveBytes += meta.size + 30L + entry.name.encodeToByteArray().size
			}
			is ArchiveSourceEntry.Bytes -> {
				val entrySize = entry.data.size.toLong()
				val headerSize = 30L + entry.name.encodeToByteArray().size
				liveBytes += entrySize + headerSize
				val meta = existingSession.storedIndex.meta(entry.name)
				val existingSha = existingSession.manifest.files[entry.name]
				val canReuse = meta != null && existingSha != null && meta.size == entrySize &&
					measureBytes(entry.data).let { it.sha256 == existingSha && it.crc == meta.crc }
				if (!canReuse) {
					newAppendBytes += entrySize + headerSize
				}
			}
			is ArchiveSourceEntry.FilePath -> {
				val entrySize = runCatching { Files.size(entry.path) }.getOrDefault(0L)
				val headerSize = 30L + entry.name.encodeToByteArray().size
				liveBytes += entrySize + headerSize
				newAppendBytes += entrySize + headerSize
			}
		}
	}
	// Account for manifest.json + Central Directory + EOCD overhead
	val estimatedMetaOverhead = (entries.size + 1) * 160L + 4096L
	liveBytes += estimatedMetaOverhead
	val projectedSize = prevSize + newAppendBytes + estimatedMetaOverhead
	val deadBytes = (projectedSize - liveBytes).coerceAtLeast(0L)
	if (deadBytes < minDeadBytes) return true
	val deadRatio = if (projectedSize > 0L) deadBytes.toDouble() / projectedSize.toDouble() else 0.0
	return deadRatio <= maxDeadRatio
}

internal fun appendV3StoredArchive(
	target: Path,
	projectId: String,
	existingSession: V3ArchiveSession,
	entries: List<ArchiveSourceEntry>,
	requiredCapabilities: Set<String>,
	optionalCapabilities: Set<String>,
	schemaRegistry: Map<String, Int>,
	pluginReferences: Collection<JsonObject> = emptyList(),
	verify: Boolean = true,
	progress: (Double) -> Unit = {},
	beforeAppend: () -> Unit = {},
) {
	val destination = target.toAbsolutePath().normalize()
	require(destination == existingSession.archivePath) {
		"Append-only save target must match open session archive"
	}
	val sorted = entries.filter { it.name != ProjectArchive.MANIFEST }.sortedBy { it.name }
	val seenNames = HashSet<String>(sorted.size)
	for (e in sorted) require(seenNames.add(e.name)) { "Duplicate v3 archive entry: ${e.name}" }

	// Snapshot existing entry metadata in memory before beforeAppend() closes existingSession.
	val existingMeta = HashMap<String, StoredZipEntryMeta>(existingSession.storedIndex.entryNames.size)
	for (name in existingSession.storedIndex.entryNames) {
		existingSession.storedIndex.meta(name)?.let { existingMeta[name] = it }
	}
	val existingShas = HashMap<String, String>(existingSession.manifest.files)

	// Pre-measure Bytes entries so unchanged ones can be reused in-place.
	val premeasuredBytes = HashMap<String, ProjectArchive.Digest>()
	for (entry in sorted) {
		if (entry is ArchiveSourceEntry.Bytes) {
			premeasuredBytes[entry.name] = measureBytes(entry.data)
		}
	}

	withArchiveWriteLock(destination) {
		beforeAppend()

		val prevSize = Files.size(destination)
		require(prevSize >= 22L) { "Cannot append to truncated archive: $destination" }
		val tailLen = minOf(prevSize, 64L).toInt()
		val prevTail = ByteArray(tailLen)
		FileChannel.open(destination, StandardOpenOption.READ).use { ch ->
			ZipStoredEntryLocator.readFully(ch, prevSize - tailLen, prevTail)
		}
		val prevTailCrc = CRC32().apply { update(prevTail) }.value
		val journalPath = appendJournalPath(destination)
		val journalBytes = buildJsonObject {
			put("version", 1)
			put("prevSize", prevSize)
			put("tailLen", tailLen)
			put("prevTailCrc", prevTailCrc)
		}.toString().encodeToByteArray()
		FileChannel.open(
			journalPath,
			StandardOpenOption.CREATE,
			StandardOpenOption.TRUNCATE_EXISTING,
			StandardOpenOption.WRITE,
		).use { jch ->
			val buf = ByteBuffer.wrap(journalBytes)
			while (buf.hasRemaining()) jch.write(buf)
			jch.force(true)
		}

		val totalEntries = sorted.size.coerceAtLeast(1).toDouble()
		val streamScratch = ByteArray(1 shl 18)
		try {
			val digests = LinkedHashMap<String, ProjectArchive.Digest>(sorted.size)
			val appendedDigests = LinkedHashMap<String, ProjectArchive.Digest>()
			val reusedMeta = HashMap<String, StoredZipEntryMeta>()
			lateinit var manifestBytes: ByteArray
			lateinit var manifestDigest: ProjectArchive.Digest

			FileChannel.open(destination, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
				channel.position(prevSize)
				val zip = ZipWriter(channel)
				for ((idx, entry) in sorted.withIndex()) {
					val digest = when (entry) {
						is ArchiveSourceEntry.ZipCopy -> {
							val meta = requireNotNull(existingMeta[entry.entryName]) {
								"Missing stored metadata for reused entry: ${entry.entryName}"
							}
							val knownSha = requireNotNull(existingShas[entry.entryName]) {
								"Missing manifest digest for reused entry: ${entry.entryName}"
							}
							zip.addExisting(entry.name, ZipWriter.STORED, meta.crc, meta.size, meta.size, meta.localOffset)
							reusedMeta[entry.name] = meta
							ProjectArchive.Digest(knownSha, meta.crc, meta.size)
						}
						is ArchiveSourceEntry.Bytes -> {
							val d = premeasuredBytes.getValue(entry.name)
							val meta = existingMeta[entry.name]
							val knownSha = existingShas[entry.name]
							if (meta != null && knownSha == d.sha256 && meta.size == d.size && meta.crc == d.crc) {
								zip.addExisting(entry.name, ZipWriter.STORED, meta.crc, meta.size, meta.size, meta.localOffset)
								reusedMeta[entry.name] = meta
							} else {
								zip.add(entry.name, ZipWriter.STORED, d.crc, d.size, ByteBuffer.wrap(entry.data))
								appendedDigests[entry.name] = d
							}
							d
						}
						is ArchiveSourceEntry.FilePath -> {
							val size = Files.size(entry.path)
							lateinit var d: ProjectArchive.Digest
							zip.stream(entry.name, ZipWriter.STORED, size) { out ->
								d = Files.newInputStream(entry.path).use { input ->
									measureStream(input, Channels.newOutputStream(out), streamScratch)
								}
								d.crc
							}
							appendedDigests[entry.name] = d
							d
						}
					}
					digests[entry.name] = digest
					progress(0.8 * (idx + 1) / totalEntries)
				}

				val manifest = ProjectManifestV3(
					projectId = projectId,
					writerAppVersion = AppVersion.value,
					requiredCapabilities = requiredCapabilities,
					optionalCapabilities = optionalCapabilities,
					schemaRegistry = schemaRegistry,
					pluginReferences = pluginReferences.toList(),
					files = digests.mapValues { it.value.sha256 },
				)
				manifestBytes = v3PrettyJson.encodeToString(JsonElement.serializer(), manifest.toJson()).encodeToByteArray()
				manifestDigest = measureBytes(manifestBytes)
				zip.add(ProjectArchive.MANIFEST, ZipWriter.STORED, manifestDigest.crc, manifestDigest.size, ByteBuffer.wrap(manifestBytes))
				appendedDigests[ProjectArchive.MANIFEST] = manifestDigest
				zip.finish()
				channel.force(true)

				if (verify) {
					verifyAppendedArchive(channel, prevSize, digests, reusedMeta, appendedDigests, manifestBytes)
					progress(0.95)
				}
			}
			Files.deleteIfExists(journalPath)
			progress(1.0)
		} catch (failure: Throwable) {
			val rolledBack = runCatching {
				FileChannel.open(destination, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
					if (ch.size() > prevSize) {
						ch.truncate(prevSize)
						ch.force(true)
					}
				}
			}.isSuccess
			if (rolledBack) {
				runQuietly { Files.deleteIfExists(journalPath) }
			}
			throw failure
		}
	}
}

private fun verifyAppendedArchive(
	channel: FileChannel,
	prevSize: Long,
	allDigests: Map<String, ProjectArchive.Digest>,
	reusedMeta: Map<String, StoredZipEntryMeta>,
	appendedDigests: Map<String, ProjectArchive.Digest>,
	expectedManifestBytes: ByteArray,
) {
	val index = ZipStoredEntryLocator.buildIndex(channel)
	val expectedNames = HashSet<String>(allDigests.size + 1).apply {
		addAll(allDigests.keys)
		add(ProjectArchive.MANIFEST)
	}
	require(index.entryNames == expectedNames) {
		"Appended v3 archive inventory mismatch: expected ${expectedNames.size} entries, got ${index.entryNames.size}"
	}
	for ((name, expectedMeta) in reusedMeta) {
		val actualMeta = requireNotNull(index.meta(name)) { "Missing reused entry in CD: $name" }
		require(
			actualMeta.localOffset == expectedMeta.localOffset &&
				actualMeta.size == expectedMeta.size &&
				actualMeta.crc == expectedMeta.crc
		) {
			"Reused entry CD metadata mismatch for $name"
		}
	}
	val buf = ByteArray(1 shl 16)
	for ((name, expectedDigest) in appendedDigests) {
		val actualMeta = requireNotNull(index.meta(name)) { "Missing appended entry in CD: $name" }
		require(actualMeta.localOffset >= prevSize) { "Appended entry $name has unexpected offset ${actualMeta.localOffset} < $prevSize" }
		require(actualMeta.size == expectedDigest.size && actualMeta.crc == expectedDigest.crc) {
			"Appended entry CD metadata mismatch for $name"
		}
		val (dataOffset, size) = requireNotNull(index.locate(name)) { "Cannot locate appended entry: $name" }
		require(size == expectedDigest.size) { "Appended entry size mismatch for $name" }
		val md = MessageDigest.getInstance("SHA-256")
		val crc = CRC32()
		var remaining = size
		var pos = dataOffset
		while (remaining > 0L) {
			val chunk = minOf(remaining, buf.size.toLong()).toInt()
			val bb = ByteBuffer.wrap(buf, 0, chunk)
			while (bb.hasRemaining()) {
				val n = channel.read(bb, pos)
				if (n <= 0) throw IllegalStateException("Unexpected EOF verifying appended entry $name")
				pos += n
			}
			md.update(buf, 0, chunk)
			crc.update(buf, 0, chunk)
			remaining -= chunk
		}
		val actualSha = HexFormat.of().formatHex(md.digest())
		require(actualSha == expectedDigest.sha256 && crc.value == expectedDigest.crc) {
			"Appended entry checksum mismatch for $name"
		}
	}
	val actualManifest = requireNotNull(index.readBytes(ProjectArchive.MANIFEST)) { "Missing manifest.json after append" }
	require(actualManifest.contentEquals(expectedManifestBytes)) { "Manifest bytes mismatch after append" }
}

private fun parseAppendJournal(journalPath: Path): Triple<Long, Int, Long>? = runCatching {
	val obj = v3Json.parseToJsonElement(Files.readString(journalPath)).jsonObject
	val prevSize = obj.getValue("prevSize").jsonPrimitive.content.toLong()
	val tailLen = obj.getValue("tailLen").jsonPrimitive.int
	val prevTailCrc = obj.getValue("prevTailCrc").jsonPrimitive.content.toLong()
	Triple(prevSize, tailLen, prevTailCrc)
}.getOrNull()

private fun matchesJournalTailCrc(archivePath: Path, prevSize: Long, tailLen: Int, expectedCrc: Long): Boolean {
	val tail = ByteArray(tailLen)
	FileChannel.open(archivePath, StandardOpenOption.READ).use { ch ->
		ZipStoredEntryLocator.readFully(ch, prevSize - tailLen, tail)
	}
	return CRC32().apply { update(tail) }.value == expectedCrc
}

internal fun findCommittedV3ArchiveEndReadOnly(path: Path): Long? = withArchiveReadLock(path) {
	val normalized = path.toAbsolutePath().normalize()
	if (!Files.isRegularFile(normalized)) return@withArchiveReadLock null
	val currentSize = Files.size(normalized)
	val journalPath = appendJournalPath(normalized)
	if (Files.isRegularFile(journalPath)) {
		val parsed = parseAppendJournal(journalPath)
		if (parsed != null) {
			val (prevSize, tailLen, prevTailCrc) = parsed
			if (currentSize > prevSize && prevSize >= 22L && tailLen in 1..64 && prevSize >= tailLen &&
				matchesJournalTailCrc(normalized, prevSize, tailLen, prevTailCrc)
			) {
				return@withArchiveReadLock prevSize
			}
		}
	}
	if (runCatching { ZipFile(normalized.toFile()).use { true } }.getOrDefault(false)) {
		return@withArchiveReadLock null
	}
	findLastValidArchiveEnd(normalized)?.takeIf { it < currentSize }
}

internal fun readV3ManifestBytesReadOnly(path: Path): ByteArray? = withArchiveReadLock(path) {
	val normalized = path.toAbsolutePath().normalize()
	if (!Files.isRegularFile(normalized)) return@withArchiveReadLock null
	val committedEnd = findCommittedV3ArchiveEndReadOnly(normalized)
	if (committedEnd == null) {
		return@withArchiveReadLock runCatching {
			ZipFile(normalized.toFile()).use { zip ->
				val entry = zip.getEntry(ProjectArchive.MANIFEST) ?: return@use null
				zip.getInputStream(entry).use { it.readBytes() }
			}
		}.getOrNull()
	}
	readZipEntryAtEndReadOnly(normalized, committedEnd, ProjectArchive.MANIFEST)
}

internal fun copyV3CommittedPrefixToTempFile(path: Path, committedEnd: Long): Path = withArchiveReadLock(path) {
	val normalized = path.toAbsolutePath().normalize()
	val tempFile = Files.createTempFile("psd2live-ro-prefix-", ".psd2live")
	try {
		FileChannel.open(normalized, StandardOpenOption.READ).use { src ->
			FileChannel.open(
				tempFile,
				StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING,
			).use { dst ->
				var pos = 0L
				var remaining = minOf(committedEnd, src.size())
				val buf = ByteBuffer.allocate(1 shl 18)
				while (remaining > 0L) {
					buf.clear()
					buf.limit(minOf(remaining, buf.capacity().toLong()).toInt())
					val read = src.read(buf, pos)
					if (read <= 0) break
					buf.flip()
					while (buf.hasRemaining()) dst.write(buf)
					pos += read
					remaining -= read
				}
			}
		}
		tempFile
	} catch (failure: Throwable) {
		runQuietly { Files.deleteIfExists(tempFile) }
		throw failure
	}
}

private fun readZipEntryAtEndReadOnly(path: Path, logicalEnd: Long, entryName: String): ByteArray? = runCatching {
	if (logicalEnd < 22L) return@runCatching null
	FileChannel.open(path, StandardOpenOption.READ).use { ch ->
		val end = minOf(logicalEnd, ch.size())
		if (end < 22L) return@use null
		val searchLen = minOf(end, 65535L + 22L).toInt()
		val tailBuf = ByteArray(searchLen)
		ZipStoredEntryLocator.readFully(ch, end - searchLen, tailBuf)
		var eocdRel = -1
		for (i in searchLen - 22 downTo 0) {
			if (tailBuf[i] == 0x50.toByte() && tailBuf[i + 1] == 0x4b.toByte() &&
				tailBuf[i + 2] == 0x05.toByte() && tailBuf[i + 3] == 0x06.toByte()
			) {
				val commentLen = ByteBuffer.wrap(tailBuf, i + 20, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
				if (i + 22 + commentLen == searchLen) {
					eocdRel = i
					break
				}
			}
		}
		if (eocdRel < 0) return@use null
		val eocdPos = end - searchLen + eocdRel
		val eocd = ByteBuffer.wrap(tailBuf, eocdRel, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
		var entryCount = eocd.getShort(10).toLong() and 0xFFFFL
		var cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
		var cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
		if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFFL) {
			if (eocdPos < 20L) return@use null
			val loc = ByteArray(20)
			ZipStoredEntryLocator.readFully(ch, eocdPos - 20L, loc)
			val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
			if (locBuf.int != 0x07064b50) return@use null
			locBuf.int
			val z64Offset = locBuf.long
			if (z64Offset < 0L || z64Offset + 56L > eocdPos - 20L) return@use null
			val z64 = ByteArray(56)
			ZipStoredEntryLocator.readFully(ch, z64Offset, z64)
			val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
			if (z64Buf.int != 0x06064b50) return@use null
			z64Buf.position(32)
			entryCount = z64Buf.long
			cdSize = z64Buf.long
			cdOffset = z64Buf.long
		}
		if (entryCount <= 0L || cdSize <= 0L || cdSize > 128L * 1024 * 1024 || cdOffset < 0L || cdOffset + cdSize > eocdPos) {
			return@use null
		}
		val cdBytes = ByteArray(cdSize.toInt())
		ZipStoredEntryLocator.readFully(ch, cdOffset, cdBytes)
		val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
		while (cd.remaining() >= 46) {
			if (cd.int != 0x02014b50) return@use null
			cd.position(cd.position() + 6)
			val method = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 8)
			val compSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val uncompSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val nameLen = cd.short.toInt() and 0xFFFF
			val extraLen = cd.short.toInt() and 0xFFFF
			val commentLen = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 8)
			val localOffset32 = cd.int.toLong() and 0xFFFFFFFFL
			if (cd.remaining() < nameLen + extraLen + commentLen) return@use null
			val nameBytes = ByteArray(nameLen).also(cd::get)
			val extraBytes = ByteArray(extraLen).also(cd::get)
			cd.position(cd.position() + commentLen)
			if (nameBytes.decodeToString() != entryName) continue
			var uncompSize = uncompSize32
			var compSize = compSize32
			var localOffset = localOffset32
			if (uncompSize32 == 0xFFFFFFFFL || compSize32 == 0xFFFFFFFFL || localOffset32 == 0xFFFFFFFFL) {
				val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
				while (eb.remaining() >= 4) {
					val tag = eb.short.toInt() and 0xFFFF
					val esz = eb.short.toInt() and 0xFFFF
					if (tag == 1 && eb.remaining() >= esz) {
						val limitEnd = eb.position() + esz
						if (uncompSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) uncompSize = eb.long
						if (compSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) compSize = eb.long
						if (localOffset32 == 0xFFFFFFFFL && eb.remaining() >= 8) localOffset = eb.long
						eb.position(limitEnd)
					} else {
						eb.position((eb.position() + esz).coerceAtMost(eb.limit()))
					}
				}
			}
			if (localOffset < 0L || compSize < 0L || compSize > 64L * 1024 * 1024 || uncompSize < 0L || uncompSize > 64L * 1024 * 1024) {
				return@use null
			}
			val localHdr = ByteArray(30)
			ZipStoredEntryLocator.readFully(ch, localOffset, localHdr)
			val lh = ByteBuffer.wrap(localHdr).order(ByteOrder.LITTLE_ENDIAN)
			if (lh.int != 0x04034b50) return@use null
			lh.position(26)
			val lNameLen = lh.short.toInt() and 0xFFFF
			val lExtraLen = lh.short.toInt() and 0xFFFF
			val dataOffset = localOffset + 30L + lNameLen + lExtraLen
			if (dataOffset + compSize > cdOffset) return@use null
			val payload = ByteArray(compSize.toInt())
			ZipStoredEntryLocator.readFully(ch, dataOffset, payload)
			return@use when (method) {
				ZipEntry.STORED -> payload
				ZipEntry.DEFLATED -> {
					val inflater = Inflater(true)
					try {
						InflaterInputStream(ByteArrayInputStream(payload), inflater).use { it.readBytes() }
					} finally {
						inflater.end()
					}
				}
				else -> null
			}
		}
		null
	}
}.getOrNull()

internal fun recoverInterruptedV3AppendIfNeeded(path: Path): Boolean = withArchiveWriteLock(path) {
	val normalized = path.toAbsolutePath().normalize()
	if (!Files.isRegularFile(normalized)) return@withArchiveWriteLock false
	val journalPath = appendJournalPath(normalized)
	if (Files.isRegularFile(journalPath)) {
		val parsed = parseAppendJournal(journalPath)
		if (parsed != null) {
			val (prevSize, tailLen, prevTailCrc) = parsed
			val currentSize = Files.size(normalized)
			if (currentSize > prevSize && prevSize >= 22L && tailLen in 1..64 && prevSize >= tailLen) {
				if (matchesJournalTailCrc(normalized, prevSize, tailLen, prevTailCrc)) {
					FileChannel.open(normalized, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
						ch.truncate(prevSize)
						ch.force(true)
					}
					Files.deleteIfExists(journalPath)
					return@withArchiveWriteLock true
				}
			} else if (currentSize == prevSize) {
				Files.deleteIfExists(journalPath)
				return@withArchiveWriteLock false
			}
		}
		// Clean up stale/unparseable journal only if archive already opens cleanly as a ZIP.
		if (runCatching { ZipFile(normalized.toFile()).use { it.getEntry(ProjectArchive.MANIFEST) != null } }.getOrDefault(false)) {
			Files.deleteIfExists(journalPath)
			return@withArchiveWriteLock false
		}
	}

	// Fast path: archive already opens cleanly as a ZIP.
	if (runCatching { ZipFile(normalized.toFile()).use { true } }.getOrDefault(false)) {
		return@withArchiveWriteLock false
	}

	// Self-contained fallback: scan backwards from EOF (up to 64 MiB) for the last valid PSD2Live EOCD.
	val validEnd = findLastValidArchiveEnd(normalized) ?: return@withArchiveWriteLock false
	if (validEnd >= Files.size(normalized)) return@withArchiveWriteLock false
	FileChannel.open(normalized, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
		ch.truncate(validEnd)
		ch.force(true)
	}
	Files.deleteIfExists(journalPath)
	true
}

private fun findLastValidArchiveEnd(path: Path, maxScanBytes: Long = 64L * 1024 * 1024): Long? {
	FileChannel.open(path, StandardOpenOption.READ).use { ch ->
		val fileSize = ch.size()
		if (fileSize < 22L) return null
		val minScanPos = (fileSize - maxScanBytes).coerceAtLeast(0L)
		val chunkSize = 256 * 1024
		var windowEnd = fileSize
		while (windowEnd > minScanPos) {
			val windowStart = (windowEnd - chunkSize).coerceAtLeast(minScanPos)
			val len = (windowEnd - windowStart).toInt()
			val buf = ByteArray(len)
			ZipStoredEntryLocator.readFully(ch, windowStart, buf)
			for (i in len - 22 downTo 0) {
				if (buf[i] == 0x50.toByte() && buf[i + 1] == 0x4b.toByte() &&
					buf[i + 2] == 0x05.toByte() && buf[i + 3] == 0x06.toByte()
				) {
					val eocd = ByteBuffer.wrap(buf, i, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
					val commentLen = eocd.getShort(20).toInt() and 0xFFFF
					if (commentLen != 0) continue
					val eocdPos = windowStart + i
					val candidateEnd = eocdPos + 22L
					if (candidateEnd >= fileSize) continue
					if (isValidPsd2LiveEocd(ch, eocdPos, eocd)) {
						return candidateEnd
					}
				}
			}
			if (windowStart == minScanPos) break
			windowEnd = (windowStart + 21L).coerceAtMost(windowEnd - 1L)
		}
		return null
	}
}

private fun isValidPsd2LiveEocd(ch: FileChannel, eocdPos: Long, eocd: ByteBuffer): Boolean {
	var entryCount = eocd.getShort(10).toLong() and 0xFFFFL
	var cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
	var cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
	if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFFL) {
		if (eocdPos < 20L) return false
		val loc = ByteArray(20)
		ZipStoredEntryLocator.readFully(ch, eocdPos - 20L, loc)
		val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
		if (locBuf.int != 0x07064b50) return false
		locBuf.int
		val z64Offset = locBuf.long
		if (z64Offset < 0L || z64Offset + 56L > eocdPos - 20L) return false
		val z64 = ByteArray(56)
		ZipStoredEntryLocator.readFully(ch, z64Offset, z64)
		val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
		if (z64Buf.int != 0x06064b50) return false
		z64Buf.position(32)
		entryCount = z64Buf.long
		cdSize = z64Buf.long
		cdOffset = z64Buf.long
	}
	if (entryCount <= 0L || cdSize <= 0L || cdSize > 128L * 1024 * 1024 || cdOffset < 0L || cdOffset + cdSize > eocdPos) {
		return false
	}
	val cdBytes = ByteArray(cdSize.toInt())
	ZipStoredEntryLocator.readFully(ch, cdOffset, cdBytes)
	val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
	var parsedEntries = 0L
	var manifestLocalOffset = -1L
	var manifestSize = -1L
	while (cd.remaining() >= 46) {
		if (cd.int != 0x02014b50) return false
		cd.position(cd.position() + 6)
		val method = cd.short.toInt() and 0xFFFF
		cd.position(cd.position() + 8)
		val compSize32 = cd.int.toLong() and 0xFFFFFFFFL
		val uncompSize32 = cd.int.toLong() and 0xFFFFFFFFL
		val nameLen = cd.short.toInt() and 0xFFFF
		val extraLen = cd.short.toInt() and 0xFFFF
		val commentLen = cd.short.toInt() and 0xFFFF
		cd.position(cd.position() + 8)
		val localOffset32 = cd.int.toLong() and 0xFFFFFFFFL
		if (cd.remaining() < nameLen + extraLen + commentLen) return false
		val nameBytes = ByteArray(nameLen).also(cd::get)
		val extraBytes = ByteArray(extraLen).also(cd::get)
		cd.position(cd.position() + commentLen)
		parsedEntries++
		if (method == ZipEntry.STORED && nameBytes.decodeToString() == ProjectArchive.MANIFEST) {
			var sz = uncompSize32
			var off = localOffset32
			if (uncompSize32 == 0xFFFFFFFFL || compSize32 == 0xFFFFFFFFL || localOffset32 == 0xFFFFFFFFL) {
				val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
				while (eb.remaining() >= 4) {
					val tag = eb.short.toInt() and 0xFFFF
					val esz = eb.short.toInt() and 0xFFFF
					if (tag == 1 && eb.remaining() >= esz) {
						val end = eb.position() + esz
						if (uncompSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) sz = eb.long
						if (compSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) eb.long
						if (localOffset32 == 0xFFFFFFFFL && eb.remaining() >= 8) off = eb.long
						eb.position(end)
					} else {
						eb.position((eb.position() + esz).coerceAtMost(eb.limit()))
					}
				}
			}
			manifestLocalOffset = off
			manifestSize = sz
		}
	}
	if (parsedEntries != entryCount || manifestLocalOffset < 0L || manifestSize <= 0L || manifestSize > 16L * 1024 * 1024) {
		return false
	}
	val localHdr = ByteArray(30)
	ZipStoredEntryLocator.readFully(ch, manifestLocalOffset, localHdr)
	val lh = ByteBuffer.wrap(localHdr).order(ByteOrder.LITTLE_ENDIAN)
	if (lh.int != 0x04034b50) return false
	lh.position(26)
	val lNameLen = lh.short.toInt() and 0xFFFF
	val lExtraLen = lh.short.toInt() and 0xFFFF
	val dataOffset = manifestLocalOffset + 30L + lNameLen + lExtraLen
	if (dataOffset + manifestSize > cdOffset) return false
	val manifestBytes = ByteArray(manifestSize.toInt())
	ZipStoredEntryLocator.readFully(ch, dataOffset, manifestBytes)
	return runCatching {
		val obj = v3Json.parseToJsonElement(manifestBytes.decodeToString()).jsonObject
		obj["format"]?.jsonPrimitive?.contentOrNull == ProjectManifestV3.FORMAT_NAME
	}.getOrDefault(false)
}
