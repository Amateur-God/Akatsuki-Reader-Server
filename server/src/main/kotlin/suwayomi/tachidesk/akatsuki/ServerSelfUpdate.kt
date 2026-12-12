package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions: update the server from the WebUI.
 *
 * The server runs as an unprivileged user and can't replace its own jar. The install script adds a systemd path unit
 * (akatsuki-server-update.path) that starts the root updater when a request file appears in the data folder; the
 * server only writes that file. The updater removes it, installs the newest release and restarts the service.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.time.Instant

object ServerSelfUpdate {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()

    const val REQUEST_FILE = "akatsuki-update-requested"

    private val pathUnit = File("/etc/systemd/system/akatsuki-server-update.path")
    private val updateService = File("/etc/systemd/system/akatsuki-server-update.service")
    private val requestFile by lazy { File(applicationDirs.dataRoot, REQUEST_FILE) }

    data class State(
        val canUpdate: Boolean,
        /** Why the WebUI can't update this server, and what to do instead. Null when it can. */
        val reason: String?,
        /** An update was asked for and the updater hasn't picked it up yet. */
        val requested: Boolean,
    )

    fun state(): State {
        val reason =
            when {
                pathUnit.exists() -> {
                    null
                }

                File("/.dockerenv").exists() -> {
                    "This server runs in Docker: pull the new image and recreate the container."
                }

                updateService.exists() -> {
                    "Run the install command once more to allow updates from here; until then the daily timer updates it."
                }

                else -> {
                    "This server wasn't installed with the Akatsuki install script; update it the way it was installed."
                }
            }
        return State(canUpdate = reason == null, reason = reason, requested = requestFile.exists())
    }

    /** Asks the updater to install the newest release. Returns the state afterwards. */
    fun request(): State {
        val state = state()
        if (!state.canUpdate) return state
        requestFile.writeText(Instant.now().toString() + "\n")
        logger.info { "Server update requested; the updater installs the newest release and restarts the server" }
        return state()
    }
}
