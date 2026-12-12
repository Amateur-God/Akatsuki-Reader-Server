package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions.
 *
 * Settings live in their own file (<dataRoot>/akatsuki.json) instead of ServerConfig, so upstream
 * changes to ServerConfig never conflict with the fork's patch stack.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File

@Serializable
data class AkatsukiSettingsData(
    /** Queue every chapter for download when a manga is added to the library. */
    val downloadAllChaptersOnLibraryAdd: Boolean = true,
    /** Download, run and supervise FlareSolverr as a child process of the server. */
    val flareSolverrManaged: Boolean = true,
    /** Check GitHub daily for a newer FlareSolverr release and switch to it. */
    val flareSolverrAutoUpdate: Boolean = true,
    /** Local port the managed FlareSolverr listens on. */
    val flareSolverrPort: Int = 8191,
    /**
     * Let other machines and containers use the managed FlareSolverr (it listens on 0.0.0.0, not only 127.0.0.1).
     * FlareSolverr has no login, so only turn this on for a private network.
     */
    val flareSolverrShared: Boolean = false,
    /** Send source traffic through a WireGuard VPN (wireproxy), see VpnManager. */
    val vpnEnabled: Boolean = false,
    /** Switch VPN server when a site blocks or rate-limits the one in use. */
    val vpnAutoSwitch: Boolean = true,
    /** When no VPN server works, let requests fail instead of going out on the home connection. */
    val vpnFailClosed: Boolean = true,
    /** Local port of wireproxy's SOCKS5 proxy. */
    val vpnPort: Int = 40180,
)

object AkatsukiSettings {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

    private val file by lazy { File(applicationDirs.dataRoot, "akatsuki.json") }

    @Volatile
    private var cached: AkatsukiSettingsData? = null

    val value: AkatsukiSettingsData
        get() = cached ?: load().withEnvironmentOverrides().also { cached = it }

    /**
     * AKATSUKI_FLARESOLVERR_MANAGED=false switches the managed FlareSolverr off (Docker runs its own).
     * AKATSUKI_FLARESOLVERR_SHARED=true lets other machines use it.
     */
    private fun AkatsukiSettingsData.withEnvironmentOverrides(): AkatsukiSettingsData {
        fun env(name: String) = System.getenv(name)?.lowercase()?.toBooleanStrictOrNull()
        val managed = env("AKATSUKI_FLARESOLVERR_MANAGED")
        val shared = env("AKATSUKI_FLARESOLVERR_SHARED")
        return copy(
            flareSolverrManaged = managed ?: flareSolverrManaged,
            flareSolverrShared = shared ?: flareSolverrShared,
        )
    }

    @Synchronized
    fun update(transform: (AkatsukiSettingsData) -> AkatsukiSettingsData): AkatsukiSettingsData {
        val updated = transform(value)
        cached = updated
        try {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(AkatsukiSettingsData.serializer(), updated))
        } catch (e: Exception) {
            logger.error(e) { "Failed to save Akatsuki settings" }
        }
        return updated
    }

    private fun load(): AkatsukiSettingsData =
        try {
            if (file.exists()) {
                json.decodeFromString(AkatsukiSettingsData.serializer(), file.readText())
            } else {
                AkatsukiSettingsData().also { defaults ->
                    file.parentFile?.mkdirs()
                    file.writeText(json.encodeToString(AkatsukiSettingsData.serializer(), defaults))
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Failed to read Akatsuki settings, using defaults" }
            AkatsukiSettingsData()
        }
}
