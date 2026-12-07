package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import java.io.File

/**
 * Starts the Freebuff TUI inside the Debian rootfs.
 *
 * Freebuff has no headless or JSON mode - its CLI is an interactive terminal UI - so the app runs
 * it under a real PTY (`script`) and reads the rendered screen. The window is deliberately large
 * so the TUI lays its transcript and input box out the same way it does on a desktop terminal.
 */
object FreebuffSandboxLauncher {
    const val PTY_ROWS = 45
    const val PTY_COLUMNS = 160

    fun command(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: String,
        workingDirectory: String = WorkspaceFolders.WORKSPACE_ROOT,
    ): List<String> =
        buildList {
            addAll(mounts(runtime, workspaceHostDir, workingDirectory))
            add("/usr/bin/script")
            add("-qefc")
            add(ptyShellCommand(workingDirectory))
            add("/dev/null")
        }

    private fun mounts(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: String,
        workingDirectory: String,
    ): List<String> =
        buildList {
            val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
            add(runtime.commandSuite.proot.absolutePath)
            add("--kill-on-exit")
            add("--link2symlink")
            add("-0")
            add("-r")
            add(rootfs.absolutePath)
            add("-b")
            add("/dev")
            add("-b")
            add("/proc")
            add("-b")
            add("/sys")
            add("-b")
            add("/system")
            add("-b")
            add("$workspaceHostDir:/workspace")
            addAll(DeviceStorage.bindArguments())
            add("-w")
            add(workingDirectory.ifBlank { WorkspaceFolders.WORKSPACE_ROOT })
        }

    internal fun ptyShellCommand(workingDirectory: String): String =
        "stty rows $PTY_ROWS cols $PTY_COLUMNS 2>/dev/null; " +
            "export FREEBUFF_CONFIG_DIR=${FreebuffManifest.CONFIG_DIR}; " +
            "exec /usr/local/bin/freebuff --cwd ${shellQuote(workingDirectory)}"

    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun environment(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        tmp: File,
        githubToken: String? = null,
    ): Map<String, String> =
        localRuntimeEnvironment(runtime.commandSuite.environment(), tmp) +
            mapOf(
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin",
                "HOME" to "/root",
                "TERM" to "xterm-256color",
                "COLORTERM" to "truecolor",
                "LANG" to "C.UTF-8",
                "FREEBUFF_CONFIG_DIR" to FreebuffManifest.CONFIG_DIR,
                "SSL_CERT_FILE" to "/etc/ssl/certs/ca-certificates.crt",
                "SSL_CERT_DIR" to "/etc/ssl/certs",
                "CI" to "1",
            ) + githubToken.orEmpty().takeIf { it.isNotBlank() }?.let { mapOf("GH_TOKEN" to it) }.orEmpty()
}
