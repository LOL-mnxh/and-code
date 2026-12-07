package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Exposes the Freebuff PTY runtime through the same [RuntimeTarget] interface the other on-device
 * agents use.
 *
 * Freebuff's terminal UI has no structured tool events and no permission protocol the app can
 * answer, so [RuntimeCapabilities] advertises only the plain text surface. Approval prompts the TUI
 * prints are part of the transcript; the user answers them by sending the next chat message, which
 * is written straight into the PTY.
 */
class FreebuffTarget(
    internal val runtime: FreebuffRuntime,
) : RuntimeTarget {
    override val id = LocalAgent.FREEBUFF.targetId
    override val displayName = "Freebuff"
    override val agent = LocalAgent.FREEBUFF
    override val kind = BackendKind.LOCAL
    override val type = RuntimeType.LOCAL
    override val capabilities = RuntimeCapabilities(forcesQueue = true, fileEditing = true)

    private val mutableState = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)
    override val state: StateFlow<RuntimeState> = mutableState.asStateFlow()

    private val files =
        ClaudeWorkspaceFiles(
            workspaceHostDir = File(runtime.runtimeDirectory, "workspace"),
            rootfsHostDir = File(runtime.runtimeDirectory, "environment/rootfs"),
            deviceStorage = DeviceStorage::mounts,
        )
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun connect(): Result<OpenCodeHealth> =
        withContext(Dispatchers.IO) {
            runCatching {
                val version = runtime.version() ?: error("Freebuff is not installed")
                mutableState.value = RuntimeState.Connected(version)
                OpenCodeHealth(true, version)
            }.onFailure { mutableState.value = RuntimeState.Unavailable(it.message ?: "Freebuff unavailable") }
        }

    override fun disconnect() {
        runtime.abortAll()
        mutableState.value = RuntimeState.Disconnected
    }

    override suspend fun health(): OpenCodeHealth = connect().getOrElse { OpenCodeHealth(false, "") }

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> =
        runtime.listSessions(directory).map { it.toSession() }

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> =
        runtime.listArchivedSessions(directory).map { it.toSession() }

    override suspend fun session(sessionId: String): OpenCodeSession =
        runtime.findSession(sessionId)?.toSession() ?: error("Session not found: $sessionId")

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        val id = UUID.randomUUID().toString()
        val workspace = directory ?: "/workspace"
        withContext(Dispatchers.IO) { runtime.create(id, workspace, title) }
        return OpenCodeSession(
            id,
            directory = workspace,
            title = title ?: DEFAULT_TITLE,
            time = OpenCodeTime(System.currentTimeMillis(), System.currentTimeMillis()),
        )
    }

    override suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession {
        withContext(Dispatchers.IO) { runtime.setSessionTitle(sessionId, title) }
        return runtime.findSession(sessionId)?.toSession() ?: error("Freebuff session not found")
    }

    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> =
        withContext(Dispatchers.IO) { runtime.listMessages(sessionId) }

    override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

    override suspend fun listAgents(): List<OpenCodeAgent> = listOf(OpenCodeAgent("freebuff", "Freebuff", "primary", true))

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        val record = runtime.findSession(sessionId) ?: error("Freebuff session not found")
        val needsTitle = record.title == null
        if (needsTitle) {
            titleFromPrompt(request.text)?.let { title ->
                withContext(Dispatchers.IO) { runtime.setSessionTitle(sessionId, title) }
            }
        }
        runtime.send(sessionId, record.workspace, request.text, request.attachments).getOrThrow()
    }

    private fun titleFromPrompt(prompt: String): String? {
        val firstLine = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
        return if (firstLine.length <= TITLE_LENGTH) firstLine else firstLine.take(TITLE_LENGTH).trimEnd() + "…"
    }

    override suspend fun abortSession(sessionId: String): Boolean {
        runtime.abort(sessionId)
        return true
    }

    override suspend fun deleteSession(sessionId: String): Boolean = withContext(Dispatchers.IO) { runtime.remove(sessionId) }

    override suspend fun archiveSession(sessionId: String): OpenCodeSession {
        val record = withContext(Dispatchers.IO) { runtime.archive(sessionId) } ?: error("Freebuff session not found")
        return record.toSession()
    }

    override suspend fun unarchiveSession(sessionId: String): OpenCodeSession {
        val record = withContext(Dispatchers.IO) { runtime.unarchive(sessionId) } ?: error("Freebuff session not found")
        return record.toSession()
    }

    override suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = false

    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = false

    override fun events(): Flow<OpenCodeEvent> = runtime.events()

    override suspend fun listFiles(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> = withContext(Dispatchers.IO) { files.list(directory, path) }

    override suspend fun readFile(
        directory: String,
        path: String,
    ): OpenCodeFileContent = withContext(Dispatchers.IO) { files.read(directory, path) }

    override suspend fun readFileForEditing(
        directory: String,
        path: String,
    ): String = withContext(Dispatchers.IO) { files.readForEditing(directory, path) }

    override suspend fun writeFile(
        directory: String,
        path: String,
        content: String,
        expectedContent: String?,
    ) = withContext(Dispatchers.IO) { files.write(directory, path, content, expectedContent) }

    override suspend fun findFiles(
        directory: String,
        query: String,
        includeDirectories: Boolean?,
        type: String?,
        limit: Int?,
    ): List<String> = withContext(Dispatchers.IO) { files.find(directory, query, includeDirectories, limit) }

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> = withContext(Dispatchers.IO) { files.search(directory, pattern) }

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> =
        withContext(Dispatchers.IO) { emptyList() }

    override suspend fun listWorkspaces(): List<WorkspaceRef> =
        runtime.workspacePaths().map {
            WorkspaceRef(it, it.substringAfterLast('/').ifBlank { it }, it)
        }.distinctBy { it.id }

    private fun FreebuffSessionRecord.toSession(): OpenCodeSession =
        OpenCodeSession(
            appSessionId,
            directory = workspace,
            title = title ?: DEFAULT_TITLE,
            time = OpenCodeTime(createdAt, updatedAt, archived = archivedAt),
        )

    private companion object {
        const val DEFAULT_TITLE = "Freebuff"
        const val TITLE_LENGTH = 40
    }
}
