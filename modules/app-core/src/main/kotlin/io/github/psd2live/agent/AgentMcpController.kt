/** Manages MCP endpoint settings, persistence, and restartable server lifecycle. */
package io.github.psd2live.agent

import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.prefs.Preferences

/** The user's MCP endpoint settings; the token doubles as the stdio proxy's credential. */
data class AgentMcpSettings(
    val enabled: Boolean = true,
    val port: Int = DEFAULT_MCP_PORT,
    val token: String,
    val profile: AgentToolProfile = AgentToolProfile.CORE,
    val shape: AgentToolShape = AgentToolShape.fromProfile(profile),
    val scope: AgentCapabilityScope = AgentCapabilityScope.ALL,
    val strictScope: Boolean = false,
) {
    /** The reason these settings cannot start an endpoint, or null when they can. */
    fun problem(): AgentMcpSettingsProblem? = when {
        port !in 1024..65535 -> AgentMcpSettingsProblem.PORT
        !AgentMcpCredentials.isValidToken(token) -> AgentMcpSettingsProblem.TOKEN
        else -> null
    }
}

enum class AgentMcpSettingsProblem { PORT, TOKEN }

interface AgentMcpSettingsStore {
    fun load(): AgentMcpSettings
    fun save(settings: AgentMcpSettings)
}

/** Per-user preferences. The stdio proxy reads the token and port keys from the same node. */
class PreferencesAgentMcpSettingsStore(
    private val preferences: Preferences = AppPreferences.userNodeForPackage(AgentMcpCredentials::class.java),
) : AgentMcpSettingsStore {
    @Volatile private var fallbackToken: String? = null

    override fun load(): AgentMcpSettings {
        val token = runCatching { preferences.get(TOKEN_KEY, null) }.getOrNull()?.takeIf(AgentMcpCredentials::isValidToken)
            ?: fallbackToken?.takeIf(AgentMcpCredentials::isValidToken)
            ?: AgentMcpCredentials.generateToken().also { generated ->
                fallbackToken = generated
                runBestEffort("AgentMcpSettingsStore.persistToken") { preferences.put(TOKEN_KEY, generated) }
            }
        val profile = AgentToolProfile.fromKey(runCatching { preferences.get(PROFILE_KEY, null) }.getOrNull()) ?: AgentToolProfile.CORE
        val shape = AgentToolShape.fromKey(runCatching { preferences.get(SHAPE_KEY, null) }.getOrNull()) ?: AgentToolShape.fromProfile(profile)
        val scope = AgentCapabilityScope.fromKey(runCatching { preferences.get(SCOPE_KEY, null) }.getOrNull()) ?: AgentCapabilityScope.ALL
        return AgentMcpSettings(
            enabled = runCatching { preferences.getBoolean(ENABLED_KEY, true) }.getOrDefault(true),
            port = runCatching { preferences.getInt(PORT_KEY, DEFAULT_MCP_PORT) }.getOrDefault(DEFAULT_MCP_PORT)
                .takeIf { it in 1024..65535 } ?: DEFAULT_MCP_PORT,
            token = token,
            profile = shape.toLegacyProfile(),
            shape = shape,
            scope = scope,
            strictScope = runCatching { preferences.getBoolean(STRICT_SCOPE_KEY, false) }.getOrDefault(false),
        )
    }

    override fun save(settings: AgentMcpSettings) {
        fallbackToken = settings.token
        runBestEffort("AgentMcpSettingsStore.save") {
            preferences.putBoolean(ENABLED_KEY, settings.enabled)
            preferences.putInt(PORT_KEY, settings.port)
            preferences.put(TOKEN_KEY, settings.token)
            preferences.put(PROFILE_KEY, settings.shape.toLegacyProfile().key)
            preferences.put(SHAPE_KEY, settings.shape.key)
            preferences.put(SCOPE_KEY, settings.scope.key)
            preferences.putBoolean(STRICT_SCOPE_KEY, settings.strictScope)
            preferences.flush()
        }
    }

    private companion object {
        const val TOKEN_KEY = "agent_mcp_bearer_token"
        const val PORT_KEY = "agent_mcp_port"
        const val PROFILE_KEY = "agent_mcp_profile"
        const val SHAPE_KEY = "agent_mcp_shape"
        const val SCOPE_KEY = "agent_mcp_scope"
        const val STRICT_SCOPE_KEY = "agent_mcp_strict_scope"
        const val ENABLED_KEY = "agent_mcp_enabled"
    }
}

sealed interface AgentMcpStatus {
    data object Stopped : AgentMcpStatus
    data class Running(val connection: AgentMcpConnectionInfo) : AgentMcpStatus
    data class Failed(val message: String) : AgentMcpStatus
}

/**
 * Owns the process's MCP operations for the whole session and restarts the endpoint when its settings change.
 * Jobs and request results outlive a restart; connected clients reconnect to the new endpoint.
 */
class AgentMcpController(
    private val workspace: WorkspaceBackend,
    private val store: AgentMcpSettingsStore = PreferencesAgentMcpSettingsStore(),
    private val host: String = "127.0.0.1",
    /** Told of every tool call any endpoint this controller starts serves. */
    private val observer: AgentCallObserver? = null,
    private val instanceRegistry: io.github.psd2live.application.AppInstanceRegistry? = null,
    private val stageController: io.github.psd2live.application.WorkspaceStageController? = null,
) : AutoCloseable {
    private val operations = WorkspaceOperations(workspace, instanceRegistry = instanceRegistry, stageController = stageController)
    private var service: AgentMcpService? = null
    private var closed = false
    private val _settings = MutableStateFlow(store.load())
    private val _status = MutableStateFlow<AgentMcpStatus>(AgentMcpStatus.Stopped)

    val settings: StateFlow<AgentMcpSettings> = _settings.asStateFlow()
    val status: StateFlow<AgentMcpStatus> = _status.asStateFlow()
    val runningInstances: StateFlow<List<io.github.psd2live.application.RunningInstanceInfo>>?
        get() = instanceRegistry?.instances

    /** Every operation as the help page describes it: its calls in both tool profiles and its request fields. */
    fun operationDocs(): List<AgentOperationDoc> = agentOperationDocs(operations.registry.definitions())

    /** Starts the saved settings. */
    fun start(): AgentMcpStatus = apply(_settings.value, save = false)

    /** Saves [settings] and restarts the endpoint with them. Blocks while the old endpoint stops and the new one binds. */
    @Synchronized
    fun apply(settings: AgentMcpSettings, save: Boolean = true): AgentMcpStatus {
        check(!closed) { "Agent MCP controller is closed" }
        settings.problem()?.let { throw IllegalArgumentException("Invalid MCP settings: $it") }
        if (save) store.save(settings)
        _settings.value = settings
        service?.close()
        service = null
        val status = if (!settings.enabled) AgentMcpStatus.Stopped else {
            val next = AgentMcpService(
                workspace = workspace,
                config = AgentMcpConfig(
                    host = host,
                    port = settings.port,
                    token = settings.token,
                    profile = settings.shape.toLegacyProfile(),
                    shape = settings.shape,
                    scope = settings.scope,
                    strictScope = settings.strictScope,
                ),
                operations = operations,
                observer = observer,
            )
            try {
                AgentMcpStatus.Running(next.start()).also { service = next }
            } catch (failure: Exception) {
                next.closeQuietly()
                AgentMcpStatus.Failed(failure.message ?: failure.javaClass.simpleName)
            }
        }
        _status.value = status
        return status
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        service.closeQuietly()
        service = null
        _status.value = AgentMcpStatus.Stopped
        operations.close()
        (workspace as? AutoCloseable).closeQuietly()
    }
}
