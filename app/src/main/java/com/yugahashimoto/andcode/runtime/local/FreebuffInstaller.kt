package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Installs the Freebuff CLI into the Debian rootfs.
 *
 * Freebuff is distributed as an npm package whose launcher downloads a glibc-linked native binary
 * on first run, so it cannot live in the musl Alpine rootfs the other agents share. The rootfs is
 * provisioned with Node.js by [DebianRootfsInstaller]; this class only installs the package and
 * records which version is present.
 */
class FreebuffInstaller(
    private val runtimeDirectory: File,
    private val commandSuite: EmbeddedCommandSuite.Paths,
) {
    suspend fun installInto(
        rootfs: File,
        onProgress: (Float) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val node = File(rootfs, "usr/bin/node")
        require(node.isFile) { "Node.js is missing from the Debian environment" }
        onProgress(0.2f)
        runGuest(rootfs, "npm install -g --no-fund --no-audit ${FreebuffManifest.PACKAGE}@latest")
        onProgress(0.6f)
        // The npm package is only a launcher: the first run downloads the platform binary into
        // the CLI's config directory. Doing it here keeps the first chat from streaming a download
        // progress bar into the transcript. A failure is not fatal - the CLI retries on launch.
        runCatching {
            runGuest(
                rootfs,
                "export FREEBUFF_CONFIG_DIR=${FreebuffManifest.CONFIG_DIR}; timeout 300 freebuff --version",
            )
        }
        onProgress(0.9f)
        val version = installedVersion(rootfs) ?: FreebuffManifest.VERSION
        File(rootfs, FreebuffManifest.VERSION_MARKER).apply {
            parentFile?.mkdirs()
            writeText(version)
        }
        onProgress(1f)
    }

    /**
     * The npm-installed version, read from the package metadata rather than from `freebuff
     * --version`: the latter starts the downloaded binary, which is slow and needs glibc.
     */
    fun installedVersion(rootfs: File): String? {
        val packageJson = File(rootfs, "usr/local/lib/node_modules/${FreebuffManifest.PACKAGE}/package.json")
        if (!packageJson.isFile) return null
        return runCatching {
            Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(packageJson.readText())?.groupValues?.get(1)
        }.getOrNull()
    }

    fun isInstalled(rootfs: File): Boolean =
        File(rootfs, "usr/local/bin/freebuff").isFile || File(rootfs, "usr/bin/freebuff").isFile

    private fun runGuest(
        rootfs: File,
        script: String,
    ) {
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val log = File(runtimeDirectory, "logs/freebuff-install.log").apply { parentFile?.mkdirs() }
        val process =
            ProcessBuilder(
                commandSuite.proot.absolutePath,
                "--kill-on-exit",
                "--link2symlink",
                "-0",
                "-r",
                rootfs.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-w",
                "/root",
                "/usr/bin/sh",
                "-c",
                "${DebianRootfsInstaller.GUEST_ENV}$script",
            )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .apply {
                    environment().putAll(commandSuite.environment())
                    environment()["PROOT_TMP_DIR"] = prootTmp.absolutePath
                }
                .start()
        val completed = process.waitFor(20, java.util.concurrent.TimeUnit.MINUTES)
        if (!completed) {
            process.destroyForcibly()
            error("Freebuff installation timed out. $PACKAGE_INSTALL_RETRY_HINT")
        }
        require(process.exitValue() == 0) {
            "Unable to install Freebuff. $PACKAGE_INSTALL_RETRY_HINT\n\n" +
                "Last log lines:\n${log.takeIf { it.isFile }?.readText()?.takeLast(4000).orEmpty()}"
        }
    }
}
