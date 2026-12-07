package com.yugahashimoto.andcode.runtime.local

/**
 * What the app knows about the Freebuff CLI without asking the guest.
 *
 * Freebuff updates itself through npm, so this pin is only the version assumed when no marker was
 * written (a sandbox provisioned by an older build) and the fallback shown by the agent card.
 */
object FreebuffManifest {
    const val PACKAGE = "freebuff"
    const val VERSION = "0.2.38"

    /** Written by [FreebuffInstaller] after npm installed the package. */
    const val VERSION_MARKER = "usr/local/share/and-code/freebuff-version"

    /** Where the CLI keeps its login, history and downloaded binary inside the guest. */
    const val CONFIG_DIR = "/root/.config/manicode"
}
