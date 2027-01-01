/**
 * Local credential and provider profile store with owner-only file permissions and secret redaction.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists

/** One saved local provider configuration profile (credentials stay strictly outside `.psd2live` projects). */
@Serializable
data class AssetBridgeProfile(
    val id: String,
    val name: String,
    val providerId: String,
    val config: JsonObject = JsonObject(emptyMap()),
    val isDefault: Boolean = false,
)

/** Top-level local profile store serialized to `~/.psd2live/asset-bridge-profiles.json`. */
@Serializable
data class AssetBridgeProfilesState(
    val version: Int = 1,
    val activeProfileId: String? = DEFAULT_BUILTIN_PROFILE_ID,
    val httpProxy: String? = null,
    val customMirrorPrefix: String? = null,
    val profiles: List<AssetBridgeProfile> = defaultProfiles(),
) {
    companion object {
        const val DEFAULT_BUILTIN_PROFILE_ID = "builtin-ncnn-default"

        fun defaultProfiles(): List<AssetBridgeProfile> = listOf(
            defaultProfileForProvider(BuiltInNcnnProvider.ID),
        )

        /** Builds a clean default [AssetBridgeProfile] for any supported [providerId]. */
        fun defaultProfileForProvider(providerId: String): AssetBridgeProfile {
            val defaultModel = ModelCatalog.defaultForProvider(providerId)
            return when (providerId) {
                BuiltInNcnnProvider.ID -> AssetBridgeProfile(
                    id = DEFAULT_BUILTIN_PROFILE_ID,
                    name = "Built-in NCNN (Local)",
                    providerId = BuiltInNcnnProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "runtimeId" to JsonPrimitive(defaultModel?.runtimeId ?: BuiltInNcnnProvider.DEFAULT_RUNTIME_ID),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "realesrgan-x4plus-anime"),
                            "tileSize" to JsonPrimitive(0),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.ALPHA_SPLIT_BLEED.id),
                        ),
                    ),
                    isDefault = true,
                )

                ComfyUiProvider.ID -> AssetBridgeProfile(
                    id = "provider-comfyui",
                    name = "ComfyUI (Local / LAN)",
                    providerId = ComfyUiProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "baseUrl" to JsonPrimitive(ComfyUiProvider.DEFAULT_BASE_URL),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "seedvr2"),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.ALPHA_SPLIT_BLEED.id),
                        ),
                    ),
                )

                GeminiNanoBananaProvider.ID -> AssetBridgeProfile(
                    id = "provider-gemini",
                    name = "Gemini / Nano Banana",
                    providerId = GeminiNanoBananaProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "baseUrl" to JsonPrimitive(GeminiNanoBananaProvider.DEFAULT_BASE_URL),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: GeminiNanoBananaProvider.DEFAULT_MODEL_ID),
                            "endpointMode" to JsonPrimitive(GeminiNanoBananaProvider.MODE_INTERACTIONS),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.NATIVE_RGBA.id),
                        ),
                    ),
                )

                OpenAiCompatProvider.ID -> AssetBridgeProfile(
                    id = "provider-openai-compat",
                    name = "OpenAI / Compatible Relay",
                    providerId = OpenAiCompatProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "baseUrl" to JsonPrimitive(OpenAiCompatProvider.DEFAULT_BASE_URL),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: OpenAiCompatProvider.DEFAULT_MODEL_ID),
                            "protocolFlavor" to JsonPrimitive(OpenAiCompatProvider.FLAVOR_IMAGES_EDITS),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.NATIVE_RGBA.id),
                        ),
                    ),
                )

                DashScopeProvider.ID -> AssetBridgeProfile(
                    id = "provider-alibaba-dashscope",
                    name = "Alibaba DashScope",
                    providerId = DashScopeProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "region" to JsonPrimitive(DashScopeProvider.REGION_CN),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "wanx2.1-imageedit"),
                            "modelMode" to JsonPrimitive(DashScopeProvider.MODE_WANX_SR),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.ALPHA_SPLIT_BLEED.id),
                        ),
                    ),
                )

                VolcengineArkProvider.ID -> AssetBridgeProfile(
                    id = "provider-volcengine-ark",
                    name = "Volcengine Ark / BytePlus",
                    providerId = VolcengineArkProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "seedream-5-5-261028"),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.NATIVE_RGBA.id),
                        ),
                    ),
                )

                ServerlessQueueProvider.ID -> AssetBridgeProfile(
                    id = "provider-serverless-queue",
                    name = "Serverless GPU Queue",
                    providerId = ServerlessQueueProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "seedvr2-cloud"),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.ALPHA_SPLIT_BLEED.id),
                        ),
                    ),
                )

                GenericCliProvider.ID -> AssetBridgeProfile(
                    id = "provider-generic-cli",
                    name = "Generic Local CLI",
                    providerId = GenericCliProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "custom_cli"),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.ALPHA_SPLIT_BLEED.id),
                        ),
                    ),
                )

                ExternalHttpBridgeProvider.ID -> AssetBridgeProfile(
                    id = "provider-external-http",
                    name = "External HTTP Bridge",
                    providerId = ExternalHttpBridgeProvider.ID,
                    config = JsonObject(
                        mapOf(
                            "baseUrl" to JsonPrimitive(ExternalHttpBridgeProvider.DEFAULT_BASE_URL),
                            "modelId" to JsonPrimitive(defaultModel?.modelId ?: "default_bridge"),
                            "mattingMethod" to JsonPrimitive(defaultModel?.defaultMattingId ?: MattingMethod.NATIVE_RGBA.id),
                        ),
                    ),
                )

                else -> AssetBridgeProfile(
                    id = "provider-${providerId.lowercase().replace(Regex("[^a-z0-9_-]"), "-")}",
                    name = providerId,
                    providerId = providerId,
                    config = JsonObject(
                        buildMap {
                            defaultModel?.let {
                                put("modelId", JsonPrimitive(it.modelId))
                                put("mattingMethod", JsonPrimitive(it.defaultMattingId))
                            }
                        },
                    ),
                )
            }
        }
    }
}

/**
 * Local credential & provider profile store isolated in `~/.psd2live/asset-bridge-profiles.json`
 * with owner-only file permissions (`0600` on POSIX, owner-only ACL on Windows).
 *
 * Credentials stored here are NEVER serialized into `.psd2live` archives, history nodes, or logs.
 */
class AssetBridgeConfigStore(
    val filePath: Path = AssetBridgeConstants.defaultProfilesPath(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun load(): AssetBridgeProfilesState {
        if (!filePath.exists()) return AssetBridgeProfilesState()
        return try {
            val raw = Files.readString(filePath, Charsets.UTF_8)
            val parsed = json.decodeFromString<AssetBridgeProfilesState>(raw)
            if (parsed.profiles.isEmpty()) parsed.copy(profiles = AssetBridgeProfilesState.defaultProfiles()) else parsed
        } catch (_: Exception) {
            AssetBridgeProfilesState()
        }
    }

    @Synchronized
    fun save(state: AssetBridgeProfilesState) {
        val parent = filePath.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".profiles-", ".tmp")
        try {
            val text = json.encodeToString(AssetBridgeProfilesState.serializer(), state)
            Files.writeString(tmp, text, Charsets.UTF_8)
            applyUserOnlyPermissions(tmp)
            try {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING)
            }
            applyUserOnlyPermissions(filePath)
        } finally {
            runQuietly { Files.deleteIfExists(tmp) }
        }
    }

    fun listProfiles(): List<AssetBridgeProfile> = load().profiles

    fun getProfile(id: String): AssetBridgeProfile? = load().profiles.firstOrNull { it.id == id }

    fun activeProfile(): AssetBridgeProfile {
        val state = load()
        return state.profiles.firstOrNull { it.id == state.activeProfileId }
            ?: state.profiles.firstOrNull { it.isDefault }
            ?: state.profiles.first()
    }

    /**
     * Returns an existing profile for [providerId] or auto-creates and persists a ready-to-configure
     * default profile so selecting ANY provider in the unified dropdown works immediately without
     * forcing the user to manually "Create a profile" first.
     */
    @Synchronized
    fun ensureProfileForProvider(
        providerId: String,
        setActive: Boolean = true,
    ): AssetBridgeProfile {
        val current = load()
        val existing = current.profiles.firstOrNull { it.id == current.activeProfileId && it.providerId == providerId }
            ?: current.profiles.firstOrNull { it.providerId == providerId }
        if (existing != null) {
            if (setActive && current.activeProfileId != existing.id) {
                save(current.copy(activeProfileId = existing.id))
            }
            return existing
        }
        val base = AssetBridgeProfilesState.defaultProfileForProvider(providerId)
        val uniqueId = if (current.profiles.none { it.id == base.id }) base.id else "${base.id}-${current.profiles.size + 1}"
        val created = base.copy(id = uniqueId)
        val next = current.copy(
            activeProfileId = if (setActive) created.id else current.activeProfileId,
            profiles = current.profiles + created,
        )
        save(next)
        return created
    }

    @Synchronized
    fun upsertProfile(profile: AssetBridgeProfile): AssetBridgeProfilesState {
        val current = load()
        val updated = if (current.profiles.any { it.id == profile.id }) {
            current.profiles.map { if (it.id == profile.id) profile else it }
        } else {
            current.profiles + profile
        }
        val next = current.copy(profiles = updated)
        save(next)
        return next
    }

    @Synchronized
    fun deleteProfile(id: String): AssetBridgeProfilesState {
        val current = load()
        val remaining = current.profiles.filterNot { it.id == id }.ifEmpty { AssetBridgeProfilesState.defaultProfiles() }
        val active = if (current.activeProfileId == id) remaining.first().id else current.activeProfileId
        val next = current.copy(activeProfileId = active, profiles = remaining)
        save(next)
        return next
    }

    @Synchronized
    fun setActiveProfile(id: String): AssetBridgeProfilesState {
        val current = load()
        require(current.profiles.any { it.id == id }) { "Profile not found: $id" }
        val next = current.copy(activeProfileId = id)
        save(next)
        return next
    }

    companion object {
        /** Returns a copy of [config] with API keys, tokens, and auth headers masked for safe logging/UI display. */
        fun redactConfig(config: JsonObject): JsonObject = redactObject(config)

        private fun redactObject(obj: JsonObject): JsonObject {
            val out = LinkedHashMap<String, JsonElement>(obj.size)
            for ((k, v) in obj) {
                out[k] = when {
                    AssetBridgeSecrets.isSecretKey(k) -> JsonPrimitive("<redacted>")
                    v is JsonObject -> redactObject(v)
                    else -> v
                }
            }
            return JsonObject(out)
        }

        /** Restricts [path] to owner-only read/write permissions (POSIX `0600` or Windows owner-only ACL). */
        fun applyUserOnlyPermissions(path: Path) {
            val posixApplied = runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
                true
            }.getOrDefault(false)
            if (posixApplied) return

            runBestEffort("AssetBridgeConfigStore.applyAclPermissions") {
                val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
                if (aclView != null) {
                    val owner = aclView.owner
                    val entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(
                            AclEntryPermission.READ_DATA,
                            AclEntryPermission.WRITE_DATA,
                            AclEntryPermission.APPEND_DATA,
                            AclEntryPermission.READ_NAMED_ATTRS,
                            AclEntryPermission.WRITE_NAMED_ATTRS,
                            AclEntryPermission.READ_ATTRIBUTES,
                            AclEntryPermission.WRITE_ATTRIBUTES,
                            AclEntryPermission.DELETE,
                            AclEntryPermission.READ_ACL,
                            AclEntryPermission.WRITE_ACL,
                            AclEntryPermission.SYNCHRONIZE,
                        )
                        .build()
                    aclView.acl = listOf(entry)
                }
            }
        }
    }
}
