/** Ktor Streamable HTTP MCP server, runtime discovery file, auth, and resources. */
package io.github.psd2live.agent

import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.helpErrorsMarkdown
import io.github.psd2live.application.helpGlossaryMarkdown
import io.github.psd2live.application.helpIndexMarkdown
import io.github.psd2live.application.helpPageMarkdown
import io.github.psd2live.application.helpWorkflowsMarkdown
import io.github.psd2live.application.toJson
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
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
const val MCP_SHAPE_HEADER = "X-P2L-Shape"
const val MCP_SCOPE_HEADER = "X-P2L-Scope"
const val MCP_STRICT_SCOPE_HEADER = "X-P2L-Strict-Scope"
const val LEGACY_MCP_SHAPE_HEADER = "X-PSD2Live-Shape"
const val LEGACY_MCP_SCOPE_HEADER = "X-PSD2Live-Scope"
const val LEGACY_MCP_STRICT_SCOPE_HEADER = "X-PSD2Live-Strict-Scope"
// A 4096 x 4096 RGBA PNG can approach 64 MiB; Base64 adds another third, plus JSON overhead.
const val DEFAULT_MCP_MAX_REQUEST_BODY_BYTES = 96L * 1024 * 1024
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
    val shape: AgentToolShape = AgentToolShape.fromProfile(profile),
    val scope: AgentCapabilityScope = AgentCapabilityScope.ALL,
    val strictScope: Boolean = false,
    val captureDirectory: Path? = null,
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
	val shape: AgentToolShape = AgentToolShape.fromProfile(profile),
	val scope: AgentCapabilityScope = AgentCapabilityScope.ALL,
	val strictScope: Boolean = false,
) {
	val port: Int get() = java.net.URI(endpoint).port
}

/**
 * Serves one MCP endpoint over [operations]. The operations, their jobs and request results belong to the caller,
 * so restarting the endpoint with other settings keeps them.
 */
class AgentMcpService constructor(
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
		val catalog = AgentToolCatalog(
			registry = operations.registry,
			workspace = workspace,
			profile = config.shape.toLegacyProfile(),
			observer = observer,
			shape = config.shape,
			scope = config.scope,
			strictScope = config.strictScope,
			captureDirectory = config.captureDirectory,
		)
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
				configureAgentMcp(
					workspace = workspace,
					authToken = config.token,
					maxRequestBodyBytes = config.maxRequestBodyBytes,
					catalog = catalog,
					operations = operations,
					captureDirectory = config.captureDirectory,
					onRequestStart = { inFlightRequestsRef.incrementAndGet() },
					onRequestEnd = { inFlightRequestsRef.decrementAndGet() },
				) {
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
					profile = config.shape.toLegacyProfile(),
					preferredPort = preferred,
					portFallback = config.port > 0 && actualPort != config.port,
					shape = config.shape,
					scope = config.scope,
					strictScope = config.strictScope,
				).also { connectionInfo = it }
				config.runtimeFile?.let { file ->
					runCatching { writeRuntimeFile(file, currentPid, info) }.onSuccess {
						writtenRuntimeEndpoint = info.endpoint
						val hook = Thread({ removeRuntimeFile(file, currentPid, info.endpoint) }, "psd2live-mcp-runtime-cleanup")
						shutdownHook = hook
						runBestEffort("AgentMcpService.addShutdownHook") { Runtime.getRuntime().addShutdownHook(hook) }
					}
				}
				return info
			} catch (t: Throwable) {
				cleanupRuntimeFile()
				runQuietly { started.stop(gracePeriodMillis = 50, timeoutMillis = 200) }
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
		runQuietly {
			engine?.stop(SHUTDOWN_GRACE_MILLIS, SHUTDOWN_TIMEOUT_MILLIS)
		}
		engine = null
	}

	private fun cleanupRuntimeFile() {
		shutdownHook?.let { hook ->
			runQuietly { Runtime.getRuntime().removeShutdownHook(hook) }
			shutdownHook = null
		}
		val endpoint = writtenRuntimeEndpoint
		writtenRuntimeEndpoint = null
		if (endpoint != null) {
			config.runtimeFile?.let { removeRuntimeFile(it, currentPid, endpoint) }
		}
	}
}

fun writeRuntimeFile(path: Path, pid: Long, info: AgentMcpConnectionInfo) {
	val absolute = path.toAbsolutePath()
	val parent = absolute.parent
	if (parent != null) Files.createDirectories(parent)
	val payload = buildJsonObject {
		put("pid", pid)
		put("endpoint", info.endpoint)
		put("profile", info.profile.key)
		put("mcp_api_version", WorkspaceOperations.MCP_API_VERSION)
		put("p2lrt_abi_version", WorkspaceOperations.P2LRT_ABI_VERSION)
		put("shape", info.shape.key)
		put("scope", info.scope.key)
		put("strict_scope", info.strictScope)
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
		runQuietly { Files.deleteIfExists(temp) }
		throw t
	}
}

fun removeRuntimeFile(path: Path, pid: Long, endpoint: String) {
	runBestEffort("AgentMcpService.removeRuntimeFile") {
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
		runBestEffort("AgentMcpService.restrictPosixPermissions") { posix.setPermissions(PosixFilePermissions.fromString("rw-------")) }
		return
	}
	val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
	if (acl != null) {
		runBestEffort("AgentMcpService.restrictAclPermissions") {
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
fun bearerMatches(provided: String, expected: String): Boolean {
	val providedDigest = MessageDigest.getInstance("SHA-256").digest(provided.toByteArray(Charsets.UTF_8))
	val expectedDigest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8))
	return MessageDigest.isEqual(providedDigest, expectedDigest)
}

fun Application.configureAgentMcp(
	workspace: WorkspaceBackend,
	authToken: String,
	maxRequestBodyBytes: Long,
	catalog: AgentToolCatalog,
	operations: WorkspaceOperations? = null,
	captureDirectory: Path? = null,
	onRequestStart: (() -> Unit)? = null,
	onRequestEnd: (() -> Unit)? = null,
	onActivity: (() -> Unit)? = null,
) {
	require(AgentMcpCredentials.isValidToken(authToken)) { "Agent MCP bearer token is invalid" }
	val transports = ConcurrentMap<String, StreamableHttpServerTransport>()
	val sessionCatalogs = ConcurrentMap<String, AgentToolCatalog>()
	install(ContentNegotiation) { json(McpJson) }
	installExactToolPublication { sessionId -> sessionId?.let(sessionCatalogs::get) ?: catalog }
	install(SSE)
	install(Authentication) {
		bearer("agent-mcp-bearer") {
			authenticate { credential ->
				if (bearerMatches(credential.token, authToken)) UserIdPrincipal("agent-mcp-client") else null
			}
		}
	}

	val diagnostics = AgentSessionDiagnostics(catalog.observer)
	monitor.subscribe(ApplicationStopping) { diagnostics.serverStopping() }
	monitor.subscribe(ApplicationStopped) {
		diagnostics.serverStopped()
		transports.clear()
		sessionCatalogs.clear()
	}
	routing {
		authenticate("agent-mcp-bearer") {
			route("/mcp") {
				sse {
					onRequestStart?.invoke()
					onActivity?.invoke()
					try {
						val transport = findTransport(call.request.header(MCP_SESSION_ID_HEADER), transports)
						if (transport == null) {
							call.respond(HttpStatusCode.NotFound, "MCP session not found")
							return@sse
						}
						transport.handleRequest(this, call)
					} finally {
						onActivity?.invoke()
						onRequestEnd?.invoke()
					}
				}

				post {
					onRequestStart?.invoke()
					onActivity?.invoke()
					try {
						val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
						val transport = if (sessionId == null) {
							val sessionCatalog = try {
								resolveSessionCatalog(
									shapeRaw = call.request.header(MCP_SHAPE_HEADER)
										?: call.request.header(LEGACY_MCP_SHAPE_HEADER)
										?: call.request.queryParameters["shape"],
									scopeRaw = call.request.header(MCP_SCOPE_HEADER)
										?: call.request.header(LEGACY_MCP_SCOPE_HEADER)
										?: call.request.queryParameters["scope"],
									strictRaw = call.request.header(MCP_STRICT_SCOPE_HEADER)
										?: call.request.header(LEGACY_MCP_STRICT_SCOPE_HEADER)
										?: call.request.queryParameters["strict_scope"],
									defaultCatalog = catalog,
									operations = operations,
									workspace = workspace,
									captureDirectory = captureDirectory,
								)
							} catch (invalid: IllegalArgumentException) {
								call.respond(HttpStatusCode.BadRequest, invalid.message ?: "Invalid MCP session override")
								return@post
							}
							createTransport(workspace, transports, sessionCatalogs, maxRequestBodyBytes, sessionCatalog, diagnostics)
						} else {
							findTransport(sessionId, transports)
						}
						if (transport == null) {
							call.respond(HttpStatusCode.NotFound, "MCP session not found")
							return@post
						}
						transport.handleRequest(null, call)
					} finally {
						onActivity?.invoke()
						onRequestEnd?.invoke()
					}
				}

				delete {
					onRequestStart?.invoke()
					onActivity?.invoke()
					try {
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
						}
					} finally {
						onActivity?.invoke()
						onRequestEnd?.invoke()
					}
				}
			}
		}
	}
}

fun resolveSessionCatalog(
	shapeRaw: String?,
	scopeRaw: String?,
	strictRaw: String?,
	defaultCatalog: AgentToolCatalog,
	operations: WorkspaceOperations?,
	workspace: WorkspaceBackend,
	captureDirectory: Path? = null,
): AgentToolCatalog {
	val shape = shapeRaw?.takeIf { it.isNotBlank() }?.let { raw ->
		AgentToolShape.fromKey(raw) ?: throw IllegalArgumentException("Unknown MCP shape '$raw'; expected minimal, grouped (or core), or flat (or full)")
	} ?: defaultCatalog.shape
	val scope = scopeRaw?.takeIf { it.isNotBlank() }?.let { raw ->
		AgentCapabilityScope.fromKey(raw) ?: throw IllegalArgumentException("Unknown MCP scope '$raw'; expected cubism, p2lrt, or all")
	} ?: defaultCatalog.scope
	val strictScope = strictRaw?.takeIf { it.isNotBlank() }?.let { raw ->
		when (raw.trim().lowercase()) {
			"true", "1", "yes" -> true
			"false", "0", "no" -> false
			else -> throw IllegalArgumentException("Invalid MCP strict_scope '$raw'; expected true or false")
		}
	} ?: defaultCatalog.strictScope
	if (shape == defaultCatalog.shape && scope == defaultCatalog.scope && strictScope == defaultCatalog.strictScope) {
		return defaultCatalog
	}
	val registry = operations?.registry ?: return defaultCatalog
	return AgentToolCatalog(
		registry = registry,
		workspace = workspace,
		profile = shape.toLegacyProfile(),
		observer = defaultCatalog.observer,
		shape = shape,
		scope = scope,
		strictScope = strictScope,
		captureDirectory = captureDirectory,
	)
}

private fun findTransport(
	sessionId: String?,
	transports: ConcurrentMap<String, StreamableHttpServerTransport>,
): StreamableHttpServerTransport? = sessionId?.let(transports::get)

private suspend fun createTransport(
	workspace: WorkspaceBackend,
	transports: ConcurrentMap<String, StreamableHttpServerTransport>,
	sessionCatalogs: ConcurrentMap<String, AgentToolCatalog>,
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
		sessionCatalogs[sessionId] = catalog
	}
	transport.setOnSessionClosed { sessionId ->
		transports.remove(sessionId)
		sessionCatalogs.remove(sessionId)
	}
	val server = createAgentMcpServer(workspace, catalog)
	server.onClose {
		transport.sessionId?.let { id ->
			transports.remove(id)
			sessionCatalogs.remove(id)
		}
	}
	val session = server.createSession(transport)
	session.onInitialized {
		transport.sessionId?.let { id ->
			val client = session.clientVersion?.let { "${it.name} ${it.version}" } ?: "MCP client"
			diagnostics.initialized(id, client)
		}
	}
	session.onClose {
		transport.sessionId?.let { id ->
			sessionCatalogs.remove(id)
			diagnostics.closed(id)
		}
	}
	return transport
}

fun createAgentMcpServer(workspace: WorkspaceBackend, operations: WorkspaceOperations, profile: AgentToolProfile): Server =
    createAgentMcpServer(workspace, AgentToolCatalog(operations.registry, workspace, profile))

fun createAgentMcpServer(workspace: WorkspaceBackend, catalog: AgentToolCatalog): Server {
	val server = Server(
		serverInfo = Implementation("psd2live", io.github.psd2live.AppVersion.value),
		options = ServerOptions(
			ServerCapabilities(
				resources = ServerCapabilities.Resources(subscribe = false, listChanged = false),
				tools = ServerCapabilities.Tools(listChanged = false),
			),
		),
		instructions = agentInstructions(catalog.shape, catalog.scope, catalog.strictScope),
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
			contents = listOf(TextResourceContents(helpWorkflowsMarkdown(), request.uri, "text/markdown")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/glossary",
		name = "PSD2Live MCP glossary",
		description = "Definitions of state tokens, history_node_id, kind:id targets, modifier stacks, Layout projects, candidate/adopted artifacts, and plan_token.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(helpGlossaryMarkdown(), request.uri, "text/markdown")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/errors",
		name = "PSD2Live MCP error codes and recovery",
		description = "Machine-readable WorkspaceFailure error codes (state_conflict, not_generated, unsaved_changes, etc.) and exact recovery actions.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(helpErrorsMarkdown(), request.uri, "text/markdown")),
		)
	}
	server.addResource(
		uri = "psd2live://docs/index",
		name = "PSD2Live manual and tutorial index",
		description = "Table of contents for all built-in PSD2Live manual and tutorial pages.",
		mimeType = "text/markdown",
	) { request ->
		ReadResourceResult(
			contents = listOf(TextResourceContents(helpIndexMarkdown(), request.uri, "text/markdown")),
		)
	}
	server.addResourceTemplate(
		uriTemplate = "psd2live://docs/page/{page_id}",
		name = "PSD2Live manual or tutorial page",
		description = "Read any built-in PSD2Live manual or tutorial page as Markdown by page_id.",
		mimeType = "text/markdown",
	) { request, params ->
		val pageId = params["page_id"]?.takeIf { it.isNotBlank() }
			?: request.uri.removePrefix("psd2live://docs/page/").substringBefore('?')
		val markdown = helpPageMarkdown(pageId)
			?: throw IllegalArgumentException("Unknown or unavailable help page: $pageId")
		ReadResourceResult(
			contents = listOf(TextResourceContents(markdown, request.uri, "text/markdown")),
		)
	}

    installOperationTools(server, catalog)
    return server
}

fun agentInstructions(
	shape: AgentToolShape,
	scope: AgentCapabilityScope = AgentCapabilityScope.ALL,
	strictScope: Boolean = false,
): String {
    val scopeNote = "Active capability scope: `${scope.key}`" +
        if (strictScope) " (strict_scope enabled: out-of-scope operations are rejected)." else "."
    val discovery = when (shape) {
        AgentToolShape.MINIMAL -> """
            ## Startup & Discovery (`minimal` shape)
            - $scopeNote Inspect server capabilities via `workspace_capabilities`.
            - Start with `workspace_overview` and `workspace_inspect` to read `project_id`, `state`, hierarchy, and motion ownership.
            - Use `view` and `history` directly; discover all other operations via `workspace_list_operations` + `workspace_get_operation` and invoke them through `workspace_call`.
            - Wrap tool arguments in a `request` object. Writes require the latest opaque `state`; `request_id` and `project_id` may be omitted. Background `[job]` ops wait up to `wait_ms` and return a `job_id` for `job_wait` if still running.
        """
        AgentToolShape.GROUPED -> """
            ## Startup & Discovery (`grouped` / `core` shape)
            - $scopeNote Inspect server capabilities via `workspace_capabilities`.
            - Start with `workspace_overview` and `workspace_inspect` to read `project_id`, `state`, hierarchy, and motion ownership.
            - High-level builders: `author_axis` (parameter + keyforms) and `author_physics` (physics group + fit) compile multi-step edits into one history step.
            - Family tools (`view`, `parameter`, `motion`, `history`, `project`, `job`, etc.) run `<family>_<op>` via `op`; their descriptions list each op's required fields and summary.
            - Other operations run through `workspace_call`. Use `workspace_list_operations` (returns `domains` counts on unfiltered first page) and `workspace_get_operation` for exact schemas.
            - Wrap tool arguments in a `request` object. Writes require the latest opaque `state`; `request_id` and `project_id` may be omitted in `grouped` mode. Background `[job]` ops wait up to `wait_ms` and return a `job_id` for `job(op=wait)` if still running.
        """
        AgentToolShape.FLAT -> """
            ## Startup & Discovery (`flat` / `full` shape)
            - $scopeNote Inspect server capabilities via `workspace_capabilities`.
            - Start with `workspace_overview` / `workspace_inspect` and discover operations via `workspace_list_operations` (returns `domains` counts on unfiltered first page) + `workspace_get_operation`.
            - Wrap all tool arguments in a `request` object matching the published exact schema.
            - All mutations require `request_id`; workspace-bound mutations also require `project_id` and the latest opaque `state`. Use `project_id: null` only when creating/importing into an unloaded workspace.
            - Retry identical arguments and `request_id` to recover a disconnected call; use a new `request_id` for changed arguments. Background `[job]` ops return job handles by default, or accept optional `wait_ms` (0..30000) to wait synchronously before returning.
        """
    }.trimIndent()
    return discovery + "\n\n" + """
        ## State, History & Authoring Rules
        - Chain the returned `project_id` and `state` after every write. Never pass `history_node_id` as `state`.
        - Group related edits into one undoable history node via `workspace_apply_edits` (preview safely with `workspace_preview_edits`).
        - Prefer existing deformer/parameter owners; add a fitted Warp only for independent motion. Deform broad fields, not isolated vertices.
        - Compare actual `view(op=render_model)` frames to verify visual results; structural validity and visual appearance are distinct.

        ## Help Resources (Read On Demand)
        - `psd2live://project/current/manifest` — live open project manifest (JSON).
        - `psd2live://docs/index` — table of contents for all built-in manual and tutorial pages.
        - `psd2live://docs/page/{page_id}` — read any built-in manual or tutorial page as Markdown.
        - `psd2live://docs/workflows` — step-by-step recipes (PSD refine, Layout -> `rig_generate`, simulation bake, export, plugin hot-reload loop `plugin_dev(build) -> modifier(code_plan) -> modifier(code_apply)`).
        - `psd2live://docs/glossary` — canonical terms (`state`, `kind:id`, modifier stack, `plan_token`, `CANDIDATE`/`ADOPTED`).
        - `psd2live://docs/errors` — `WorkspaceFailure` error codes and exact recovery actions.
    """.trimIndent()
}
