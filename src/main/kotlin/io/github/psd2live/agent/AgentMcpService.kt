package io.github.psd2live.agent

import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.toJson
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.cio.CIO
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.util.collections.ConcurrentMap
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val MCP_SESSION_ID_HEADER = "mcp-session-id"
// A 4096 x 4096 RGBA PNG can approach 64 MiB; Base64 adds another third, plus JSON overhead.
internal const val DEFAULT_MCP_MAX_REQUEST_BODY_BYTES = 96L * 1024 * 1024
private const val SHUTDOWN_GRACE_MILLIS = 100L
private const val SHUTDOWN_TIMEOUT_MILLIS = 500L

const val DEFAULT_MCP_PORT = 23871

fun defaultMcpRuntimeFile(): Path = Path.of(System.getProperty("user.home"), ".psd2live", "mcp-runtime.json")

data class AgentMcpConfig(
	val host: String = "127.0.0.1",
	val port: Int = DEFAULT_MCP_PORT,
	val token: String,
	val profile: AgentToolProfile = AgentToolProfile.CORE,
    val maxRequestBodyBytes: Long = DEFAULT_MCP_MAX_REQUEST_BODY_BYTES,
    val runtimeFile: Path? = defaultMcpRuntimeFile(),
    /** When true and [port] > 0 is already in use, probe consecutive ports up to [maxPortProbeCount]. */
    val autoPortFallback: Boolean = true,
    val maxPortProbeCount: Int = DEFAULT_MAX_PORT_PROBE_COUNT,
) {
    init {
        require(maxRequestBodyBytes > 0) { "MCP request body limit must be positive" }
        require(port in 0..65535) { "MCP port must be 0..65535" }
        require(maxPortProbeCount >= 0) { "MCP port probe count must be non-negative" }
    }

    companion object {
        const val DEFAULT_MAX_PORT_PROBE_COUNT = 64
    }
}

data class AgentMcpConnectionInfo(
	val endpoint: String,
	val token: String,
	val profile: AgentToolProfile = AgentToolProfile.CORE,
	val preferredPort: Int = java.net.URI(endpoint).port,
	val portFallback: Boolean = false,
) {
	val port: Int get() = java.net.URI(endpoint).port
}

/**
 * Serves one MCP endpoint over [operations]. The operations, their jobs and request results belong to the caller,
 * so restarting the endpoint with other settings keeps them.
 */
class AgentMcpService internal constructor(
	private val workspace: WorkspaceBackend,
	private val config: AgentMcpConfig,
	private val operations: WorkspaceOperations,
	private val observer: AgentCallObserver? = null,
) : AutoCloseable {
	private var engine: EmbeddedServer<*, *>? = null
	private val isClosed = AtomicBoolean(false)
	private val currentPid = ProcessHandle.current().pid()
	private val lastActivityNanosRef = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
	private val inFlightRequestsRef = java.util.concurrent.atomic.AtomicInteger(0)
	private var shutdownHook: Thread? = null
	private var writtenRuntimeEndpoint: String? = null

	val lastActivityNanos: Long get() = lastActivityNanosRef.get()
	fun hasInFlightRequests(): Boolean = inFlightRequestsRef.get() > 0

	lateinit var connectionInfo: AgentMcpConnectionInfo
		private set

	fun start(): AgentMcpConnectionInfo {
		check(engine == null) { "Agent MCP service is already running" }
		val catalog = AgentToolCatalog(operations.registry, workspace, config.profile, observer)
		val candidates = candidatePorts(config.port, config.autoPortFallback, config.maxPortProbeCount)
		var lastBindFailure: Throwable? = null
		for (candidatePort in candidates) {
			val started = embeddedServer(CIO, configure = {
				connector {
					host = config.host
					port = candidatePort
				}
				// Ktor stops itself from a JVM shutdown hook too; connected MCP clients hold streams open,
				// so its 1 s grace and 5 s timeout defaults would stall every exit.
				shutdownGracePeriod = SHUTDOWN_GRACE_MILLIS
				shutdownTimeout = SHUTDOWN_TIMEOUT_MILLIS
			}) {
				configureAgentMcp(workspace, config.token, config.maxRequestBodyBytes, catalog) {
					lastActivityNanosRef.set(System.nanoTime())
				}
			}
			try {
				started.start(wait = false)
				engine = started
				val actualPort = runBlocking {
					withTimeout(2_000L) {
						val connectors = started.engine.resolvedConnectors()
						connectors.firstOrNull()?.port ?: error("No connectors resolved for MCP server")
					}
				}
				val preferred = if (config.port > 0) config.port else actualPort
				val info = AgentMcpConnectionInfo(
					endpoint = "http://${config.host}:$actualPort/mcp",
					token = config.token,
					profile = config.profile,
					preferredPort = preferred,
					portFallback = config.port > 0 && actualPort != config.port,
				).also { connectionInfo = it }
				config.runtimeFile?.let { file ->
					runCatching { writeRuntimeFile(file, currentPid, info) }.onSuccess {
						writtenRuntimeEndpoint = info.endpoint
						val hook = Thread({ removeRuntimeFile(file, currentPid, info.endpoint) }, "psd2live-mcp-runtime-cleanup")
						shutdownHook = hook
						runCatching { Runtime.getRuntime().addShutdownHook(hook) }
					}
				}
				return info
			} catch (t: Throwable) {
				cleanupRuntimeFile()
				runCatching { started.stop(gracePeriodMillis = 50, timeoutMillis = 200) }
				engine = null
				if (isAddressInUse(t) && candidatePort != candidates.last()) {
					lastBindFailure = t
					continue
				}
				throw t
			}
		}
		throw lastBindFailure ?: IllegalStateException("No available port starting from ${config.port}")
	}

	private fun candidatePorts(preferred: Int, fallback: Boolean, maxProbe: Int): List<Int> {
		if (preferred == 0 || !fallback || maxProbe <= 0) return listOf(preferred)
		val end = (preferred + maxProbe).coerceAtMost(65535)
		return (preferred..end).toList()
	}

	private fun isAddressInUse(failure: Throwable): Boolean {
		var current: Throwable? = failure
		while (current != null) {
			if (current is java.net.BindException) return true
			current = current.cause
		}
		return false
	}

	override fun close() {
		if (!isClosed.compareAndSet(false, true)) return
		cleanupRuntimeFile()
		runCatching {
			engine?.stop(SHUTDOWN_GRACE_MILLIS, SHUTDOWN_TIMEOUT_MILLIS)
		}
		engine = null
	}

	private fun cleanupRuntimeFile() {
		shutdownHook?.let { hook ->
			runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
			shutdownHook = null
		}
		val endpoint = writtenRuntimeEndpoint
		writtenRuntimeEndpoint = null
		if (endpoint != null) {
			config.runtimeFile?.let { removeRuntimeFile(it, currentPid, endpoint) }
		}
	}
}

internal fun writeRuntimeFile(path: Path, pid: Long, info: AgentMcpConnectionInfo) {
	val absolute = path.toAbsolutePath()
	val parent = absolute.parent
	if (parent != null) Files.createDirectories(parent)
	val payload = buildJsonObject {
		put("pid", pid)
		put("endpoint", info.endpoint)
		put("profile", info.profile.key)
	}.toString()
	val temp = if (parent != null && Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null) {
		Files.createTempFile(parent, ".mcp-runtime-", ".tmp",
			PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
	} else {
		Files.createTempFile(parent ?: Path.of("."), ".mcp-runtime-", ".tmp")
	}
	try {
		restrictRuntimeFilePermissions(temp)
		Files.writeString(temp, payload, Charsets.UTF_8)
		Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING)
		restrictRuntimeFilePermissions(absolute)
	} catch (t: Throwable) {
		runCatching { Files.deleteIfExists(temp) }
		throw t
	}
}

internal fun removeRuntimeFile(path: Path, pid: Long, endpoint: String) {
	runCatching {
		if (!Files.exists(path)) return
		val parsed = Json.parseToJsonElement(Files.readString(path, Charsets.UTF_8)).jsonObject
		val filePid = parsed["pid"]?.jsonPrimitive?.longOrNull
		val fileEndpoint = parsed["endpoint"]?.jsonPrimitive?.content
		if (filePid == pid && fileEndpoint == endpoint) {
			Files.deleteIfExists(path)
		}
	}
}

private fun restrictRuntimeFilePermissions(path: Path) {
	val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
	if (posix != null) {
		runCatching { posix.setPermissions(PosixFilePermissions.fromString("rw-------")) }
		return
	}
	val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
	if (acl != null) {
		runCatching {
			val entry = AclEntry.newBuilder()
				.setType(AclEntryType.ALLOW)
				.setPrincipal(acl.owner)
				.setPermissions(AclEntryPermission.values().toSet())
				.build()
			acl.acl = listOf(entry)
		}
	}
}

object AgentMcpCredentials {
	/** Header-safe and long enough not to be guessed: the URL-safe Base64 alphabet, 32..256 characters. */
	fun isValidToken(token: String): Boolean = token.length in 32..256 && token.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }

	fun generateToken(): String {
		val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
	}
}

/** Compares bearer tokens without leaking the match through a short-circuiting string compare. */
internal fun bearerMatches(provided: String, expected: String): Boolean {
	val providedDigest = MessageDigest.getInstance("SHA-256").digest(provided.toByteArray(Charsets.UTF_8))
	val expectedDigest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8))
	return MessageDigest.isEqual(providedDigest, expectedDigest)
}

internal fun Application.configureAgentMcp(
	workspace: WorkspaceBackend,
	authToken: String,
	maxRequestBodyBytes: Long,
	catalog: AgentToolCatalog,
	onActivity: (() -> Unit)? = null,
) {
	require(AgentMcpCredentials.isValidToken(authToken)) { "Agent MCP bearer token is invalid" }
	install(ContentNegotiation) { json(McpJson) }
    installExactToolPublication(catalog)
	install(SSE)
	install(Authentication) {
		bearer("agent-mcp-bearer") {
			authenticate { credential ->
				if (bearerMatches(credential.token, authToken)) UserIdPrincipal("agent-mcp-client") else null
			}
		}
	}

	val transports = ConcurrentMap<String, StreamableHttpServerTransport>()
	val diagnostics = AgentSessionDiagnostics(catalog.observer)
	monitor.subscribe(ApplicationStopping) { diagnostics.serverStopping() }
	monitor.subscribe(ApplicationStopped) {
		diagnostics.serverStopped()
		transports.clear()
	}
	routing {
		authenticate("agent-mcp-bearer") {
			route("/mcp") {
				sse {
					onActivity?.invoke()
					val transport = findTransport(call.request.header(MCP_SESSION_ID_HEADER), transports)
					if (transport == null) {
						call.respond(HttpStatusCode.NotFound, "MCP session not found")
						return@sse
					}
					transport.handleRequest(this, call)
					onActivity?.invoke()
				}

				post {
					onActivity?.invoke()
					val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
					val transport = if (sessionId == null) {
						createTransport(workspace, transports, maxRequestBodyBytes, catalog, diagnostics)
					} else {
						findTransport(sessionId, transports)
					}
					if (transport == null) {
						call.respond(HttpStatusCode.NotFound, "MCP session not found")
						return@post
					}
					transport.handleRequest(null, call)
					onActivity?.invoke()
				}

				delete {
					onActivity?.invoke()
					val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
					val transport = findTransport(sessionId, transports)
					if (transport == null) {
						call.respond(HttpStatusCode.NotFound, "MCP session not found")
						return@delete
					}
					diagnostics.deleteRequested(requireNotNull(sessionId))
					try {
						transport.handleRequest(null, call)
					} finally {
						diagnostics.deleteFinished(sessionId)
						onActivity?.invoke()
					}
				}
			}
		}
	}
}

private fun findTransport(
	sessionId: String?,
	transports: ConcurrentMap<String, StreamableHttpServerTransport>,
): StreamableHttpServerTransport? = sessionId?.let(transports::get)

private suspend fun createTransport(
	workspace: WorkspaceBackend,
	transports: ConcurrentMap<String, StreamableHttpServerTransport>,
    maxRequestBodyBytes: Long,
    catalog: AgentToolCatalog,
    diagnostics: AgentSessionDiagnostics,
): StreamableHttpServerTransport {
	val transport = StreamableHttpServerTransport(
		StreamableHttpServerTransport.Configuration(enableJsonResponse = true, maxRequestBodySize = maxRequestBodyBytes),
	)
	transport.setOnSessionInitialized { sessionId ->
		diagnostics.opened(sessionId)
		transports[sessionId] = transport
	}
	transport.setOnSessionClosed { sessionId -> transports.remove(sessionId) }
	val server = createAgentMcpServer(workspace, catalog)
	server.onClose { transport.sessionId?.let(transports::remove) }
	val session = server.createSession(transport)
	session.onInitialized {
		transport.sessionId?.let { id ->
			val client = session.clientVersion?.let { "${it.name} ${it.version}" } ?: "MCP client"
			diagnostics.initialized(id, client)
		}
	}
	session.onClose { transport.sessionId?.let(diagnostics::closed) }
	return transport
}

internal fun createAgentMcpServer(workspace: WorkspaceBackend, operations: WorkspaceOperations, profile: AgentToolProfile): Server =
    createAgentMcpServer(workspace, AgentToolCatalog(operations.registry, workspace, profile))

internal fun createAgentMcpServer(workspace: WorkspaceBackend, catalog: AgentToolCatalog): Server {
	val server = Server(
		serverInfo = Implementation("psd2live", io.github.psd2live.AppVersion.value),
		options = ServerOptions(
			ServerCapabilities(
				resources = ServerCapabilities.Resources(subscribe = false, listChanged = false),
				tools = ServerCapabilities.Tools(listChanged = false),
			),
		),
		instructions = agentInstructions(catalog.profile),
	)

	server.addResource(
		uri = "psd2live://project/current/manifest",
		name = "Current psd2live project manifest",
		description = "Live structured manifest for the project currently open in psd2live.",
		mimeType = "application/json",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(workspace.snapshot().toJson(true).toString(), request.uri, "application/json")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/workflows",
		name = "PSD2Live MCP workflow recipes",
		description = "Step-by-step MCP operation chains for PSD import, Layout -> rig_generate, axis authoring, simulation bake, export, and plugin hot reload.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(MCP_WORKFLOWS_DOC, request.uri, "text/markdown")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/glossary",
		name = "PSD2Live MCP glossary",
		description = "Definitions of state tokens, history_node_id, kind:id targets, modifier stacks, Layout projects, candidate/adopted artifacts, and plan_token.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(MCP_GLOSSARY_DOC, request.uri, "text/markdown")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/errors",
		name = "PSD2Live MCP error codes and recovery",
		description = "Machine-readable WorkspaceFailure error codes (state_conflict, not_generated, unsaved_changes, etc.) and exact recovery actions.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(MCP_ERRORS_DOC, request.uri, "text/markdown")),
		)
	}

    installOperationTools(server, catalog)
    return server
}

private val MCP_WORKFLOWS_DOC = """
# PSD2Live MCP Workflow Recipes

## 1. Inspect & Refine an Open Model
1. Call `workspace_overview` or `workspace_inspect` to read `project_id`, `state`, hierarchy, and parameters.
2. Render before editing with `view(op=render)` to establish a visual baseline.
3. Author multi-step edits cleanly with `author_axis`, `author_physics`, or batch atomic edits with `workspace_apply_edits` (test risky edits with `workspace_preview_edits` / `dry_run` first).
4. Re-render with `view(op=render)` and compare; roll back with `history(op=checkout)` if needed.

## 2. Blank Layout Project -> Full Rig
1. `project(op=create)` creates a blank Layout project.
2. Import and place layers via `asset_import_png` + `layer_place` (via `workspace_call` in `core` profile).
3. Convert to a full editable rig with `rig_generate` (preserves existing base meshes and three-way merges bindings).

## 3. Physics & 2D Cloth Simulation -> Bake
1. Configure via `modifier(op=add/update)` or `simulation(op=put)`.
2. Bake into parameters and pendulums with `simulation(op=bake)` (async `[job]`; wait via `job(op=wait)`).

## 4. Export to Targets
1. Run `project(op=export_target)` (or `project(op=export_model)` for Cubism) with the latest `state`.
2. Wait for `[job]` completion and inspect the returned files and loss/degradation report.

## 5. Algorithm Plugin Development & Hot-Reload Loop
1. Inspect host contract & SDK: `plugin_dev(op=contract)`.
2. Scaffold (`plugin_dev(op=scaffold)`) or register existing source (`plugin_dev(op=register)` with `mode=managed_build` or `built_package`).
3. Edit source on disk -> `plugin_dev(op=build)` -> seals immutable `CANDIDATE` `artifact_id`.
4. `modifier(op=code_plan, artifact_id=...)` -> validates capabilities/deps/configSchema and issues a 5-min `plan_token`.
5. `modifier(op=code_apply, state=..., plan_token=..., request_id=...)` -> atomic single-history-node swap (promotes artifact to permanent `ADOPTED`; undoable via `history(op=checkout)`).
6. Export shareable ZIP with `plugin_dev(op=export)`.
""".trimIndent()

private val MCP_GLOSSARY_DOC = """
# PSD2Live MCP Glossary

- `state`: Opaque optimistic-concurrency (CAS) token representing the current revision. Required for writes; chain the new `state` returned by each write.
- `history_node_id`: Node identifier in the branching history tree. Never pass `history_node_id` as `state`.
- `kind:id` targets: Object addresses prefixed with `mesh:`, `warp:`, `rotation:`, `part:`, or `glue:`. Always address deformers by their locale-independent `target` ID or `role` from `workspace_overview` rather than localized display `name` (in headless mode, `--locale` / `PSD2LIVE_LOCALE` also pins display names).
- `Layout project`: A pre-rig draft project where layers can be arranged/painted before calling `rig_generate`.
- `Modifier stack`: Ordered explicit algorithmic stack (`modifier` family). Legacy rigs can be migrated via `modifier(op=convert)`.
- `CANDIDATE` / `ADOPTED` dev artifacts: `plugin_dev(op=build)` seals a `CANDIDATE` (24h TTL); `modifier(op=code_apply)` promotes it to permanent `ADOPTED` so undo/redo and reopen always replay cleanly.
- `plan_token`: Short-lived (5 min) HMAC-SHA256 signed token issued by `modifier(op=code_plan)` and consumed by `modifier(op=code_apply)`.
- `DOCUMENT` vs `PIXELS`: Mesh spacing unit modes (`DOCUMENT` normalizes to a 2048 px document; `PIXELS` uses raw source pixels).
""".trimIndent()

private val MCP_ERRORS_DOC = """
# PSD2Live MCP Error Codes & Recovery

| Error Code | Cause | Recovery Action |
| --- | --- | --- |
| `state_conflict` | Passed stale `state` (another edit occurred). Response includes `actual_state`. | Refresh via `workspace_inspect` / `workspace_overview` (or read `actual_state`), reconcile changes, and retry with a new `request_id`. |
| `project_conflict` | `project_id` does not match the currently open project. | Call `workspace_overview` to confirm active `project_id`. |
| `request_id_reused` | Same `request_id` sent with different arguments. | Reuse the exact original arguments to recover a lost response, or generate a new `request_id` for a new edit. |
| `unsaved_changes` | Switching/closing a project with unsaved edits. | Save via `project(op=save)` first, or pass `discard_unsaved: true` if intentional. |
| `not_generated` | Rig-only operation called on a Layout project before `rig_generate`. | Call `rig_generate` first, or use Layout/layer operations. |
| `generated_copy` | Attempted to mutate a generator-owned copy directly in a disallowed way. | Edit via the owning modifier/generator or supported override channel. |
| `geometry_unsafe` | Deformation/mesh edit produced invalid or inverted geometry. | Reduce deformation amplitude, inspect cage/mesh bounds, or test with `workspace_preview_edits`. |
| `modifier_conversion_mismatch` | `modifier(op=convert)` candidate did not match the legacy rig output. | Inspect reported diff details before retrying or editing modifiers manually. |
| `invalid_request` / `invalid_edit` | Schema violation or domain constraint failure. | Inspect exact schema with `workspace_get_operation` and fix offending fields. |
""".trimIndent()

private fun agentInstructions(profile: AgentToolProfile): String {
    val discovery = when (profile) {
        AgentToolProfile.CORE -> """
            ## Startup & Discovery (`core` profile)
            - Start with `workspace_overview` and `workspace_inspect` to read `project_id`, `state`, hierarchy, and motion ownership.
            - High-level builders: `author_axis` (parameter + keyforms) and `author_physics` (physics group + fit) compile multi-step edits into one history step.
            - Family tools (`view`, `parameter`, `motion`, `modifier`, `plugin`, `plugin_dev`, `project`, `job`, etc.) run `<family>_<op>` via `op`; their descriptions list each op's required fields and summary.
            - Other operations run through `workspace_call`. Use `workspace_list_operations` (returns `domains` counts on unfiltered first page) and `workspace_get_operation` for exact schemas.
            - Wrap tool arguments in a `request` object. Writes require the latest opaque `state`; `request_id` and `project_id` may be omitted in `core` mode. Background `[job]` ops wait up to `wait_ms` and return a `job_id` for `job(op=wait)` if still running.
        """
        AgentToolProfile.FULL -> """
            ## Startup & Discovery (`full` profile)
            - Start with `workspace_overview` / `workspace_inspect` and discover operations via `workspace_list_operations` (returns `domains` counts on unfiltered first page) + `workspace_get_operation`.
            - Wrap all tool arguments in a `request` object matching the published exact schema.
            - All mutations require `request_id`; workspace-bound mutations also require `project_id` and the latest opaque `state`. Use `project_id: null` only when creating/importing into an unloaded workspace.
            - Retry identical arguments and `request_id` to recover a disconnected call; use a new `request_id` for changed arguments. Background `[job]` ops return job handles for `job_wait`/`job_get`/`job_cancel`.
        """
    }.trimIndent()
    return discovery + "\n\n" + """
        ## State, History & Authoring Rules
        - Chain the returned `project_id` and `state` after every write. Never pass `history_node_id` as `state`.
        - Group related edits into one undoable history node via `workspace_apply_edits` (preview safely with `workspace_preview_edits`).
        - Prefer existing deformer/parameter owners; add a fitted Warp only for independent motion. Deform broad fields, not isolated vertices.
        - Compare actual `view(op=render)` frames to verify visual results; structural validity and visual appearance are distinct.

        ## Help Resources (Read On Demand)
        - `psd2live://project/current/manifest` — live open project manifest (JSON).
        - `psd2live://docs/workflows` — step-by-step recipes (PSD refine, Layout -> `rig_generate`, simulation bake, export, plugin hot-reload loop `plugin_dev(build) -> modifier(code_plan) -> modifier(code_apply)`).
        - `psd2live://docs/glossary` — canonical terms (`state`, `kind:id`, modifier stack, `plan_token`, `CANDIDATE`/`ADOPTED`).
        - `psd2live://docs/errors` — `WorkspaceFailure` error codes and exact recovery actions.
    """.trimIndent()
}
