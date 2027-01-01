/**
 * Verifies `GitHubReleaseChecker` semantic version comparison and release JSON payload parsing
 * for available updates, up-to-date responses, and missing tags.
 */
package io.github.psd2live.ui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GitHubReleaseCheckerTest {
	@Test fun comparesSemanticVersions() {
		assertTrue(GitHubReleaseChecker.compareVersions("v3.13.0", "3.12.0") > 0)
		assertTrue(GitHubReleaseChecker.compareVersions("3.12.1", "3.12.0") > 0)
		assertEquals(0, GitHubReleaseChecker.compareVersions("v3.12.0", "3.12.0"))
		assertTrue(GitHubReleaseChecker.compareVersions("3.12.0", "3.12.0-beta.1") > 0)
		assertTrue(GitHubReleaseChecker.compareVersions("3.11.9", "3.12.0") < 0)
	}

	@Test fun parsesNewerReleaseAsUpdateAvailable() {
		val payload = """
			{
			  "tag_name": "v3.13.0",
			  "name": "PSD2Live v3.13.0",
			  "html_url": "https://github.com/tsunehimatoi/psd2live/releases/tag/v3.13.0",
			  "published_at": "2026-12-14T00:00:00Z",
			  "body": "- Feature A\n- Fix B"
			}
		""".trimIndent()
		val state = GitHubReleaseChecker.parseReleasePayload(payload, currentVersion = "3.12.0")
		val available = assertIs<UpdateCheckState.UpdateAvailable>(state)
		assertEquals("3.13.0", available.latestVersion)
		assertEquals("2026-12-14", available.publishedAt)
		assertEquals("https://github.com/tsunehimatoi/psd2live/releases/tag/v3.13.0", available.releaseUrl)
		assertTrue(available.notes.contains("Feature A"))
	}

	@Test fun parsesSameOrOlderReleaseAsUpToDate() {
		val payload = """
			{
			  "tag_name": "v3.12.0",
			  "html_url": "https://github.com/tsunehimatoi/psd2live/releases/tag/v3.12.0",
			  "published_at": "2026-12-01T00:00:00Z"
			}
		""".trimIndent()
		val state = GitHubReleaseChecker.parseReleasePayload(payload, currentVersion = "3.12.0")
		val upToDate = assertIs<UpdateCheckState.UpToDate>(state)
		assertEquals("3.12.0", upToDate.latestVersion)
	}

	@Test fun reportsMissingTagNameAsFailure() {
		val state = GitHubReleaseChecker.parseReleasePayload("{}", currentVersion = "3.12.0")
		assertIs<UpdateCheckState.Failed>(state)
	}
}
