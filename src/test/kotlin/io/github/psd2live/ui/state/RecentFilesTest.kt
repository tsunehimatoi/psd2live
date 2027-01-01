/** Verifies recent file path classification and retention for project and PSD files. */
package io.github.psd2live.ui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecentFilesTest {
	@Test fun classifyRecentPathRecognizesPsd2LiveP2lAndPsdFiles() {
		assertEquals(RecentFileKind.PROJECT, classifyRecentPath("C:/projects/model.psd2live"))
		assertEquals(RecentFileKind.PROJECT, classifyRecentPath("C:/projects/MODEL.PSD2LIVE"))
		assertEquals(RecentFileKind.PROJECT, classifyRecentPath("/Users/demo/character.p2l"))
		assertEquals(RecentFileKind.PROJECT, classifyRecentPath("/Users/demo/CHARACTER.P2L"))
		assertEquals(RecentFileKind.PSD, classifyRecentPath("art.psd"))
		assertEquals(RecentFileKind.PSD, classifyRecentPath("large.PSB"))
		assertNull(classifyRecentPath("notes.txt"))
		assertNull(classifyRecentPath("README"))
	}

	@Test fun rememberRecentPathsRetainsP2lAndPsd2LiveProjects() {
		val afterP2l = rememberRecentPaths(emptyList(), "/tmp/character.p2l")
		assertEquals(listOf("/tmp/character.p2l"), afterP2l)
		val afterPsd2Live = rememberRecentPaths(afterP2l, "/tmp/model.psd2live")
		assertEquals(listOf("/tmp/model.psd2live", "/tmp/character.p2l"), afterPsd2Live)
		val afterUnsupported = rememberRecentPaths(afterPsd2Live, "/tmp/notes.txt")
		assertEquals(afterPsd2Live, afterUnsupported)
	}
}
