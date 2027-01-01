/** Checks the GitHub Releases API for newer PSD2Live versions and sanitizes release links. */
package io.github.psd2live.ui.state

import io.github.psd2live.AppVersion
import io.github.psd2live.ui.utils.DesktopUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Result state of checking GitHub Releases for a newer PSD2Live version. */
sealed interface UpdateCheckState {
	data object Idle : UpdateCheckState
	data object Checking : UpdateCheckState
	data class UpToDate(
		val currentVersion: String,
		val latestVersion: String,
		val releaseUrl: String,
		val publishedAt: String?,
	) : UpdateCheckState

	data class UpdateAvailable(
		val currentVersion: String,
		val latestVersion: String,
		val releaseName: String,
		val releaseUrl: String,
		val publishedAt: String?,
		val notes: String,
	) : UpdateCheckState

	data class Failed(val message: String) : UpdateCheckState
}

/**
 * Checks the GitHub Releases API for the latest published PSD2Live version.
 */
internal object GitHubReleaseChecker {
	private const val LATEST_RELEASE_API = "https://api.github.com/repos/tsunehimatoi/psd2live/releases/latest"
	private val json = Json { ignoreUnknownKeys = true }

	private val client: HttpClient by lazy {
		HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NORMAL)
			.connectTimeout(Duration.ofSeconds(10))
			.build()
	}

	suspend fun checkLatest(currentVersion: String = AppVersion.value): UpdateCheckState = withContext(Dispatchers.IO) {
		runCatching {
			val request = HttpRequest.newBuilder()
				.uri(URI.create(LATEST_RELEASE_API))
				.timeout(Duration.ofSeconds(12))
				.header("Accept", "application/vnd.github+json")
				.header("User-Agent", "PSD2Live/$currentVersion")
				.GET()
				.build()
			val response = client.send(request, HttpResponse.BodyHandlers.ofString())
			if (response.statusCode() !in 200..299) {
				return@withContext UpdateCheckState.Failed("HTTP ${response.statusCode()}")
			}
			parseReleasePayload(response.body(), currentVersion)
		}.getOrElse { failure ->
			UpdateCheckState.Failed(failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName)
		}
	}

	internal fun parseReleasePayload(payload: String, currentVersion: String): UpdateCheckState {
		val obj = json.parseToJsonElement(payload).jsonObject
		val tagName = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
		if (tagName.isEmpty()) {
			return UpdateCheckState.Failed("Missing tag_name in release response")
		}
		val latestNormalized = normalizeVersion(tagName)
		val currentNormalized = normalizeVersion(currentVersion)
		val releaseName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().takeUnless { it.isNullOrEmpty() } ?: tagName
		val rawReleaseUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
		val releaseUrl = sanitizeReleaseUrl(rawReleaseUrl) ?: DesktopUtils.GITHUB_RELEASES_URL
		val publishedAt = obj["published_at"]?.jsonPrimitive?.contentOrNull?.trim()?.take(10)?.takeIf { it.isNotEmpty() }
		val notes = obj["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
		return if (compareVersions(latestNormalized, currentNormalized) > 0) {
			UpdateCheckState.UpdateAvailable(
				currentVersion = currentNormalized,
				latestVersion = latestNormalized,
				releaseName = releaseName,
				releaseUrl = releaseUrl,
				publishedAt = publishedAt,
				notes = notes,
			)
		} else {
			UpdateCheckState.UpToDate(
				currentVersion = currentNormalized,
				latestVersion = latestNormalized,
				releaseUrl = releaseUrl,
				publishedAt = publishedAt,
			)
		}
	}

	internal fun sanitizeReleaseUrl(raw: String): String? {
		val trimmed = raw.trim()
		if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
		val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
		if (!uri.scheme.equals("https", ignoreCase = true)) return null
		val host = uri.host?.lowercase() ?: return null
		if (host != "github.com") return null
		return uri.toASCIIString()
	}

	internal fun normalizeVersion(raw: String): String =
		raw.trim().removePrefix("v").removePrefix("V")

	/**
	 * Compares two semantic version strings (e.g. "3.13.0" vs "3.12.1", "3.13.0" vs "3.13.0-beta.1").
	 * Returns > 0 if [a] is newer than [b], < 0 if older, 0 if equivalent.
	 */
	internal fun compareVersions(a: String, b: String): Int {
		val (coreA, preA) = splitPreRelease(normalizeVersion(a))
		val (coreB, preB) = splitPreRelease(normalizeVersion(b))
		val partsA = coreA.split('.').map { it.toIntOrNull() ?: 0 }
		val partsB = coreB.split('.').map { it.toIntOrNull() ?: 0 }
		val len = maxOf(partsA.size, partsB.size)
		for (i in 0 until len) {
			val cmp = (partsA.getOrElse(i) { 0 }).compareTo(partsB.getOrElse(i) { 0 })
			if (cmp != 0) return cmp
		}
		if (preA == null && preB == null) return 0
		if (preA == null) return 1
		if (preB == null) return -1
		return preA.compareTo(preB, ignoreCase = true)
	}

	private fun splitPreRelease(version: String): Pair<String, String?> {
		val dash = version.indexOf('-')
		return if (dash < 0) version to null else version.substring(0, dash) to version.substring(dash + 1)
	}
}
