package io.github.psd2live.project

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.*

/** Saves link the revisions the working store has split before; the archives they write are the same. */
class ArchiveMirrorTest {
	@TempDir lateinit var temp: Path

	private fun manifest(archive: Path): Map<String, String> = ZipFile(archive.toFile()).use { zip ->
		Json.parseToJsonElement(zip.getInputStream(zip.getEntry(ProjectArchive.MANIFEST)).readBytes().decodeToString())
			.jsonObject.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content }
	}

	private fun records(store: Path): Long = store.resolve("${ArchiveMirror.FOLDER}/revisions").let { folder ->
		if (Files.isDirectory(folder)) Files.list(folder).use { it.count() } else 0
	}

	@Test fun repeatedAndReopenedSavesLinkEveryRevisionAndWriteTheSameArchive() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("p"), layers = 3, size = 8, revisions = 5)
		val repository = ProjectRepository(writeHeadCache = false, targetFormatVersion = ProjectFormatV2.VERSION)
		val expectedRecords = project.tree.selections().map { it.node.snapshotHash }.distinct().size.toLong()
		val first = temp.resolve("first.psd2live")
		repository.save(project.capture(), first)
		val live = project.store.projectRoot(SyntheticProject.PROJECT)
		assertEquals(expectedRecords, records(live))
		// A revision whose mirrored node went missing is split again.
		Files.walk(live.resolve("${ArchiveMirror.FOLDER}/document/nodes/layers")).use { paths -> paths.filter(Files::isRegularFile).findFirst().get() }.let(Files::delete)
		val second = temp.resolve("second.psd2live")
		repository.save(project.capture(), second)
		assertEquals(manifest(first), manifest(second))

		// Opening and saving again links the opened revisions and matches the original archive entries.
		ProjectRepository().open(first).use { opened ->
			assertEquals(expectedRecords, records(opened.store.projectRoot(opened.projectId)))
			val again = temp.resolve("again.psd2live")
			repository.save(ProjectSaveCapture(opened.projectId, opened.history.state(), JsonObject(emptyMap()),
				opened.source, opened.store), again)
			val before = manifest(first).filterKeys { it.startsWith("document/") || it.startsWith("history/") || it.startsWith("assets/") }
			assertEquals(before, manifest(again).filterKeys { it.startsWith("document/") || it.startsWith("history/") || it.startsWith("assets/") })
		}
	}
}
