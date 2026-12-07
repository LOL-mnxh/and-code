package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.feature.terminal.AnsiTerminalEmulator
import com.yugahashimoto.andcode.feature.terminal.TerminalSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Serializable
data class FreebuffSessionRecord(
    val appSessionId: String,
    val workspace: String,
    val title: String? = null,
    val archived: Boolean = false,
    val archivedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

/**
 * Drives the Freebuff CLI, one interactive PTY process per chat.
 *
 * Freebuff exposes no server, JSON mode or one-shot flag, so the only way to use it as a chat agent
 * is to run its terminal UI and read the rendered screen. The screen is reconstructed with
 * [AnsiTerminalEmulator]; everything the TUI prints after the user's own prompt is treated as the
 * assistant's answer. A turn ends when the screen has been quiet for [IDLE_COMPLETION_MS], which is
 * also when the TUI's spinner stops animating.
 */
class FreebuffRuntime(
    internal val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val githubToken: () -> String? = { null },
) {
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 256)
    private val recordsFile = File(runtimeDirectory, "freebuff-sessions.json")
    private val records = Collections.synchronizedMap(linkedMapOf<String, FreebuffSessionRecord>())
    private val messageStore = ClaudeMessageStore(File(runtimeDirectory, "freebuff-messages.json"), json)
    private val processes = ConcurrentHashMap<String, Process>()
    private val emulators = ConcurrentHashMap<String, AnsiTerminalEmulator>()
    private val turns = ConcurrentHashMap<String, Turn>()
    private val sessionLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timers = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "freebuff-idle").apply { isDaemon = true } }

    private class Turn(
        val sessionId: String,
        val messageId: String,
        val partId: String,
        val startedAt: Long,
        val promptMarker: String,
    ) {
        val done = CompletableDeferred<Unit>()
        val emitted = mutableListOf<String>()
        val text = StringBuilder()
        @Volatile var idle: ScheduledFuture<*>? = null
        @Volatile var sawOutput = false
    }

    init {
        runCatching {
            recordsFile.takeIf { it.isFile }?.readText()?.let { text ->
                json.decodeFromString<List<FreebuffSessionRecord>>(text).forEach { records[it.appSessionId] = it }
            }
        }
    }

    fun events(): Flow<OpenCodeEvent> = events

    fun isInstalled(): Boolean =
        installedRuntimeProvider()?.let { runtime ->
            val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
            FreebuffInstaller(runtimeDirectory, runtime.commandSuite).isInstalled(rootfs)
        } == true

    fun currentRootfs(): File? = installedRuntimeProvider()?.let { it.antigravityRootfs ?: it.rootfs }

    fun version(): String? =
        currentRootfs()?.takeIf { isInstalled() }?.let { rootfs ->
            val marker = File(rootfs, FreebuffManifest.VERSION_MARKER)
            runCatching { marker.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: FreebuffManifest.VERSION
        }

    fun findSession(sessionId: String): FreebuffSessionRecord? = records[sessionId]

    fun listSessions(directory: String?): List<FreebuffSessionRecord> =
        synchronized(records) {
            records.values
                .filter { !it.archived }
                .filter { directory == null || it.workspace == directory }
                .sortedByDescending { it.updatedAt }
        }

    fun listArchivedSessions(directory: String?): List<FreebuffSessionRecord> =
        synchronized(records) {
            records.values
                .filter { it.archived }
                .filter { directory == null || it.workspace == directory }
                .sortedByDescending { it.archivedAt ?: it.updatedAt }
        }

    fun create(
        id: String,
        workspace: String,
        title: String?,
    ) {
        records[id] = FreebuffSessionRecord(id, workspace, title)
        persistRecords()
    }

    fun setSessionTitle(
        id: String,
        title: String,
    ) {
        val record = records[id] ?: return
        records[id] = record.copy(title = title, updatedAt = System.currentTimeMillis())
        persistRecords()
    }

    fun archive(id: String): FreebuffSessionRecord? {
        val record = records[id] ?: return null
        val now = System.currentTimeMillis()
        val updated = record.copy(archived = true, archivedAt = now, updatedAt = now)
        records[id] = updated
        persistRecords()
        return updated
    }

    fun unarchive(id: String): FreebuffSessionRecord? {
        val record = records[id] ?: return null
        val updated = record.copy(archived = false, archivedAt = null, updatedAt = System.currentTimeMillis())
        records[id] = updated
        persistRecords()
        return updated
    }

    fun remove(id: String): Boolean {
        abort(id)
        messageStore.remove(id)
        val existed = records.remove(id) != null
        persistRecords()
        return existed
    }

    fun listMessages(sessionId: String): List<OpenCodeMessage> = messageStore.list(sessionId)

    fun workspacePaths(): List<String> =
        (synchronized(records) { records.values.map { it.workspace } } + "/workspace").distinct()

    fun abort(sessionId: String) {
        turns.remove(sessionId)?.done?.complete(Unit)
        val process = processes.remove(sessionId) ?: return
        runCatching { process.outputStream.write("\u0003".toByteArray()); process.outputStream.flush() }
        runCatching { if (!process.waitFor(2, TimeUnit.SECONDS)) killProcessTree(process) }
    }

    fun abortAll() {
        processes.keys.toList().forEach(::abort)
    }

    suspend fun send(
        sessionId: String,
        workspace: String,
        prompt: String,
        attachments: List<PromptAttachment> = emptyList(),
    ): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val runtime = installedRuntimeProvider() ?: error("Linux environment is not installed")
                require(isInstalled()) { "Freebuff is not installed" }
                val workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() }
                val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
                val workingDirectory =
                    AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, workspace)
                withSessionLock(sessionId) {
                    val process = ensureProcess(sessionId, runtime, workspaceHostDir, workingDirectory)
                    val now = System.currentTimeMillis()
                    val record = records[sessionId] ?: FreebuffSessionRecord(sessionId, workspace)
                    records[sessionId] = record.copy(updatedAt = now)
                    persistRecords()
                    val userId = "$sessionId-user-$now"
                    messageStore.upsert(
                        sessionId,
                        OpenCodeMessage(
                            OpenCodeMessageInfo(userId, sessionId, "user", OpenCodeTime(now, now, now)),
                            buildList {
                                add(OpenCodePart(id = "$userId-text", type = "text", text = prompt))
                                attachments.forEachIndexed { index, attachment ->
                                    add(
                                        OpenCodePart(
                                            id = "$userId-file-$index",
                                            sessionId = sessionId,
                                            messageId = userId,
                                            type = "file",
                                            filename = attachment.filename,
                                            mime = attachment.mime,
                                            url = attachment.url,
                                        ),
                                    )
                                }
                            },
                        ),
                    )
                    messageStore.flush()
                    val assistantId = "$sessionId-assistant-$now"
                    val turn =
                        Turn(
                            sessionId = sessionId,
                            messageId = assistantId,
                            partId = "$assistantId-text",
                            startedAt = now,
                            promptMarker = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)?.take(MARKER_LENGTH).orEmpty(),
                        )
                    turns[sessionId] = turn
                    process.outputStream.write((prompt.trimEnd() + "\r").toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                    val finished = withTimeoutOrNull(MAX_TURN_MS) { turn.done.await(); true } ?: false
                    if (!finished) {
                        abort(sessionId)
                        error("Freebuff did not finish the turn")
                    }
                    val text = turn.text.toString().trim()
                    if (text.isNotEmpty()) {
                        messageStore.upsert(
                            sessionId,
                            OpenCodeMessage(
                                OpenCodeMessageInfo(turn.messageId, sessionId, "assistant", OpenCodeTime(turn.startedAt, System.currentTimeMillis(), System.currentTimeMillis())),
                                listOf(OpenCodePart(id = turn.partId, sessionId = sessionId, messageId = turn.messageId, type = "text", text = text)),
                            ),
                        )
                        messageStore.flush()
                    }
                    events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
                    text.ifEmpty { "Freebuff finished the turn with no visible output" }
                }
            }.onFailure { error ->
                events.tryEmit(OpenCodeEvent.SessionError(sessionId, error.message, error::class.simpleName))
                events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
            }
        }

    private fun ensureProcess(
        sessionId: String,
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: File,
        workingDirectory: String,
    ): Process {
        processes[sessionId]?.takeIf { it.isAlive }?.let { return it }
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val process =
            ProcessBuilder(
                FreebuffSandboxLauncher.command(runtime, workspaceHostDir.absolutePath, workingDirectory),
            )
                .directory(runtimeDirectory)
                .redirectErrorStream(true)
                .apply {
                    environment().putAll(FreebuffSandboxLauncher.environment(runtime, prootTmp, githubToken()))
                }
                .start()
        processes[sessionId] = process
        emulators[sessionId] = AnsiTerminalEmulator(columns = FreebuffSandboxLauncher.PTY_COLUMNS, rows = FreebuffSandboxLauncher.PTY_ROWS)
        backgroundScope.launch { readOutput(sessionId, process) }
        return process
    }

    private fun readOutput(
        sessionId: String,
        process: Process,
    ) {
        val emulator = emulators[sessionId] ?: return
        try {
            process.inputStream.reader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(8192)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    emulator.feed(String(buffer, 0, read))
                    onScreen(sessionId, emulator.snapshot())
                }
            }
        } catch (_: Exception) {
            // The process was killed or the PTY closed: the turn is settled below.
        } finally {
            processes.remove(sessionId, process)
            emulators.remove(sessionId)
            turns[sessionId]?.let { turn ->
                turn.done.complete(Unit)
            }
        }
    }

    private fun onScreen(
        sessionId: String,
        snapshot: TerminalSnapshot,
    ) {
        val turn = turns[sessionId] ?: return
        val transcript = extractTranscript(snapshot, turn.promptMarker)
        if (transcript == turn.emitted) {
            scheduleIdle(turn)
            return
        }
        val prefix = commonPrefix(turn.emitted, transcript)
        while (turn.emitted.size > prefix) turn.emitted.removeAt(turn.emitted.size - 1)
        for (index in prefix until transcript.size) turn.emitted.add(transcript[index])
        turn.sawOutput = true
        turn.text.setLength(0)
        turn.text.append(turn.emitted.joinToString("\n").trim())
        if (turn.text.isNotEmpty()) {
            val part =
                OpenCodePart(
                    id = turn.partId,
                    sessionId = sessionId,
                    messageId = turn.messageId,
                    type = "text",
                    text = turn.text.toString(),
                )
            messageStore.upsert(
                sessionId,
                OpenCodeMessage(
                    OpenCodeMessageInfo(turn.messageId, sessionId, "assistant", OpenCodeTime(turn.startedAt, System.currentTimeMillis())),
                    listOf(part),
                ),
            )
            events.tryEmit(OpenCodeEvent.MessagePartUpdated(part))
        }
        scheduleIdle(turn)
    }

    private fun scheduleIdle(turn: Turn) {
        turn.idle?.cancel(false)
        turn.idle =
            timers.schedule(
                {
                    if (turns[turn.sessionId] === turn && (turn.sawOutput || turn.text.isNotEmpty())) {
                        turn.done.complete(Unit)
                    }
                },
                IDLE_COMPLETION_MS,
                TimeUnit.MILLISECONDS,
            )
    }

    /**
     * The part of the screen that belongs to the answer: everything below the last echo of the
     * user's prompt. The TUI redraws headers, ads and the input box around it, and none of that is
     * transcript. When the prompt was not echoed (yet), the region above the input box is used.
     */
    private fun extractTranscript(
        snapshot: TerminalSnapshot,
        promptMarker: String,
    ): List<String> {
        val lines = snapshot.lines.map { it.text.trimEnd() }
        val marker = promptMarker.trim()
        if (marker.isNotEmpty()) {
            val index = lines.indexOfLast { it.contains(marker.take(MARKER_MATCH_LENGTH), ignoreCase = false) }
            if (index >= 0) return clean(lines.drop(index + 1))
        }
        val inputIndex = lines.indexOfLast { line -> isInputBox(line) }
        return clean(if (inputIndex > 0) lines.take(inputIndex) else lines.dropLast(3))
    }

    private fun isInputBox(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith(">") ||
            trimmed.startsWith("❯") ||
            trimmed.contains("Ask Freebuff", ignoreCase = true) ||
            trimmed.contains("Type a message", ignoreCase = true) ||
            trimmed.contains("Send a message", ignoreCase = true)
    }

    private fun clean(lines: List<String>): List<String> {
        val out = lines.map { it.trimEnd() }.toMutableList()
        while (out.isNotEmpty() && out.first().isBlank()) out.removeAt(0)
        while (out.isNotEmpty() && out.last().isBlank()) out.removeAt(out.size - 1)
        return out.filterNot { line ->
            val trimmed = line.trim()
            trimmed.isEmpty() ||
                trimmed.all { it in "─━═█▀▄▌▐░▒▓ " } ||
                trimmed.startsWith("╭") ||
                trimmed.startsWith("╰") ||
                trimmed.matches(Regex("^[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏✻✽✶·]+.*(Thinking|Working|Running|esc to interrupt).*$", RegexOption.IGNORE_CASE))
        }
    }

    private fun commonPrefix(
        a: List<String>,
        b: List<String>,
    ): Int {
        val limit = minOf(a.size, b.size)
        var index = 0
        while (index < limit && a[index] == b[index]) index++
        return index
    }

    private suspend fun withSessionLock(
        sessionId: String,
        block: suspend () -> String,
    ): String {
        val lock = sessionLocks.getOrPut(sessionId) { ReentrantLock() }
        // withLock is inline, so the suspend lambda may run inside it from a coroutine.
        return lock.withLock { block() }
    }

    private fun persistRecords() {
        runCatching {
            recordsFile.parentFile?.mkdirs()
            recordsFile.writeText(json.encodeToString(synchronized(records) { records.values.toList() }))
        }
    }

    private companion object {
        const val IDLE_COMPLETION_MS = 5_000L
        const val MAX_TURN_MS = 30 * 60 * 1000L
        const val MARKER_LENGTH = 24
        const val MARKER_MATCH_LENGTH = 16
    }
}
