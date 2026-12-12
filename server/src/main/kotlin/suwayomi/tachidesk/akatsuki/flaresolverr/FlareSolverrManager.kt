package suwayomi.tachidesk.akatsuki.flaresolverr

/*
 * Akatsuki fork additions: a self-managed, self-updating FlareSolverr.
 *
 * On start the server downloads the newest FlareSolverr release from GitHub (if it has none yet), runs it as a
 * child process bound to 127.0.0.1, restarts it if it dies and checks once a day for a newer release, switching
 * to it with a rollback when the new version fails its health check. The server's FlareSolverr settings are
 * pointed at the managed instance, so nothing has to be installed or updated by hand.
 *
 * Release binaries exist for x86-64 Linux and Windows. On other platforms it does nothing; point
 * `flareSolverrUrl` at a FlareSolverr container instead (see deploy/docker-compose.yml).
 */

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.akatsuki.AkatsukiSettings
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

object FlareSolverrManager {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val json = Json { ignoreUnknownKeys = true }

    private const val RELEASES_API = "https://api.github.com/repos/FlareSolverr/FlareSolverr/releases/latest"
    private const val KEEP_VERSIONS = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var supervisor: Job? = null

    @Volatile
    private var process: Process? = null

    @Volatile
    var status: String = "stopped"
        private set

    @Volatile
    var runningVersion: String? = null
        private set

    private const val EXTERNAL = "running (already on the port)"

    @Volatile
    private var lastFailure: String? = null

    private val baseDir by lazy { File(applicationDirs.dataRoot, "flaresolverr") }
    private val currentFile by lazy { File(baseDir, "current") }
    private val logFile by lazy { File(baseDir, "flaresolverr.log") }

    internal enum class Platform(
        val assetName: String,
        val executable: String,
    ) {
        LINUX_X64("flaresolverr_linux_x64.tar.gz", "flaresolverr/flaresolverr"),
        WINDOWS_X64("flaresolverr_windows_x64.zip", "flaresolverr/flaresolverr.exe"),
    }

    private val platform: Platform? by lazy { platformFor(System.getProperty("os.name"), System.getProperty("os.arch")) }

    /** The release binary that runs on this OS and architecture, or null when FlareSolverr ships none. */
    internal fun platformFor(
        osName: String,
        osArch: String,
    ): Platform? {
        val os = osName.lowercase()
        val arch = osArch.lowercase()
        val x64 = arch == "amd64" || arch == "x86_64"
        return when {
            x64 && os.contains("linux") -> Platform.LINUX_X64
            x64 && os.contains("windows") -> Platform.WINDOWS_X64
            else -> null
        }
    }

    /** Health checks go straight to 127.0.0.1: never through a proxy configured for sources. */
    private val localClient by lazy {
        okhttp3.OkHttpClient
            .Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    val localUrl: String
        get() = "http://127.0.0.1:${AkatsukiSettings.value.flareSolverrPort}"

    /** Called once at server start. */
    fun init() {
        Runtime.getRuntime().addShutdownHook(Thread { stopProcess() })
        if (!AkatsukiSettings.value.flareSolverrManaged) {
            logger.info { "Managed FlareSolverr is disabled" }
            return
        }
        start()
    }

    /** Starts (or restarts) supervision. Safe to call more than once. */
    fun start() {
        supervisor?.cancel()
        val platform = platform
        if (platform == null) {
            status = "unsupported platform"
            logger.warn {
                "Managed FlareSolverr has no release binary for ${System.getProperty("os.name")}/${System.getProperty("os.arch")}; " +
                    "run FlareSolverr in Docker and set flareSolverrUrl instead"
            }
            return
        }
        supervisor =
            scope.launch {
                supervise(platform)
            }
    }

    fun stop() {
        supervisor?.cancel()
        supervisor = null
        stopProcess()
        status = "stopped"
    }

    /** Checks GitHub now and switches to a newer release if there is one. */
    suspend fun checkForUpdate(): String? {
        val platform = platform ?: return null
        return mutex.withLock { updateIfNeeded(platform) }
    }

    private suspend fun supervise(platform: Platform) {
        var backoff = 5.seconds
        var lastUpdateCheck = 0L

        mutex.withLock {
            if (installedVersion() == null) {
                status = "downloading"
                try {
                    install(platform, fetchLatestRelease(platform))
                } catch (e: Exception) {
                    logger.error(e) { "Failed to download FlareSolverr" }
                }
            }
        }

        while (scope.isActive) {
            val version = installedVersion()
            if (version == null) {
                status = "not installed"
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30.minutes)
                mutex.withLock {
                    try {
                        install(platform, fetchLatestRelease(platform))
                    } catch (e: Exception) {
                        logger.error(e) { "Failed to download FlareSolverr" }
                    }
                }
                continue
            }

            if (process?.isAlive != true) {
                process?.let { exited ->
                    logger.warn { "FlareSolverr exited (code ${exited.exitValue()}): ${lastLogLines()}" }
                    process = null
                    runningVersion = null
                }
                // Something else already answers on the port, such as a FlareSolverr left over from an earlier start
                // or one in Docker. A copy started now cannot bind the port and exits, so use that one instead.
                if (isHealthy()) {
                    if (status != EXTERNAL) logger.info { "FlareSolverr is already running on $localUrl; using it" }
                    status = EXTERNAL
                    pointServerAtManagedInstance()
                    delay(30.seconds)
                    continue
                }
                if (status == EXTERNAL) logger.info { "The FlareSolverr on $localUrl stopped; starting our own" }
                mutex.withLock { launchProcess(platform, version) }
                if (awaitHealthy()) {
                    backoff = 5.seconds
                    pointServerAtManagedInstance()
                } else {
                    logger.warn { "FlareSolverr $version did not become healthy, restarting in $backoff" }
                    if (status == "unhealthy") {
                        lastFailure = "not answering after 2 minutes: ${lastLogLines(1)}".take(300)
                        status = lastFailure!!
                    }
                    stopProcess()
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(10.minutes)
                    continue
                }
            }

            val now = System.currentTimeMillis()
            if (AkatsukiSettings.value.flareSolverrAutoUpdate && now - lastUpdateCheck > 24.hours.inWholeMilliseconds) {
                lastUpdateCheck = now
                try {
                    mutex.withLock { updateIfNeeded(platform) }
                } catch (e: Exception) {
                    logger.warn(e) { "FlareSolverr update check failed" }
                }
            }

            delay(30.seconds)
        }
    }

    private suspend fun updateIfNeeded(platform: Platform): String? {
        val release = fetchLatestRelease(platform)
        val current = installedVersion()
        if (release.tagName == current) return null

        logger.info { "Updating FlareSolverr $current -> ${release.tagName}" }
        install(platform, release)
        stopProcess()
        launchProcess(platform, release.tagName)
        if (awaitHealthy()) {
            pointServerAtManagedInstance()
            cleanupOldVersions()
            return release.tagName
        }

        logger.error { "FlareSolverr ${release.tagName} failed its health check, rolling back to $current" }
        stopProcess()
        if (current != null) {
            currentFile.writeText(current)
            launchProcess(platform, current)
            awaitHealthy()
        }
        return null
    }

    @Serializable
    internal data class GithubAsset(
        val name: String,
        @SerialName("browser_download_url") val downloadUrl: String,
        val size: Long = 0,
        val digest: String? = null,
    )

    @Serializable
    internal data class GithubRelease(
        @SerialName("tag_name") val tagName: String,
        val assets: List<GithubAsset>,
    )

    internal data class Release(
        val tagName: String,
        val asset: GithubAsset,
    )

    private suspend fun fetchLatestRelease(platform: Platform): Release {
        val body =
            network.client
                .newCall(GET(RELEASES_API))
                .execute()
                .use { response ->
                    check(response.isSuccessful) { "GitHub returned HTTP ${response.code}" }
                    response.body.string()
                }
        return parseRelease(body, platform)
    }

    /** Picks this platform's asset out of a GitHub "latest release" response. */
    internal fun parseRelease(
        body: String,
        platform: Platform,
    ): Release {
        val release = json.decodeFromString(GithubRelease.serializer(), body)
        val asset =
            release.assets.firstOrNull { it.name == platform.assetName }
                ?: error("Release ${release.tagName} has no ${platform.assetName}")
        return Release(release.tagName, asset)
    }

    /** A release tag as a directory name: anything that could escape the FlareSolverr folder is replaced. */
    internal fun safeDirName(version: String): String =
        version.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.trim('.').isEmpty()) "_" else it }

    private fun versionDir(version: String) = File(baseDir, safeDirName(version))

    private fun installedVersion(): String? {
        val version =
            currentFile
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.ifBlank { null } ?: return null
        val executable = File(versionDir(version), platform?.executable ?: return null)
        return version.takeIf { executable.exists() }
    }

    private fun install(
        platform: Platform,
        release: Release,
    ) {
        val target = versionDir(release.tagName)
        if (File(target, platform.executable).exists()) {
            currentFile.writeText(release.tagName)
            return
        }

        baseDir.mkdirs()
        val archive = File(baseDir, "${release.tagName}-${platform.assetName}.part")
        logger.info { "Downloading FlareSolverr ${release.tagName}" }
        network.client
            .newBuilder()
            .readTimeout(5, TimeUnit.MINUTES)
            .build()
            .newCall(GET(release.asset.downloadUrl))
            .execute()
            .use { response ->
                check(response.isSuccessful) { "Download failed with HTTP ${response.code}" }
                archive.outputStream().use { out -> response.body.byteStream().copyTo(out) }
            }

        if (release.asset.size > 0) {
            check(archive.length() == release.asset.size) { "Downloaded size ${archive.length()} != ${release.asset.size}" }
        }
        release.asset.digest
            ?.takeIf { it.startsWith("sha256:") }
            ?.let { expected ->
                val actual = "sha256:" + sha256(archive)
                check(actual.equals(expected, ignoreCase = true)) { "Checksum mismatch for FlareSolverr download" }
            }

        val staging = File(baseDir, "${target.name}.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            when (platform) {
                Platform.LINUX_X64 -> {
                    val exit =
                        ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", staging.absolutePath)
                            .redirectErrorStream(true)
                            .start()
                            .also { it.inputStream.readAllBytes() }
                            .waitFor()
                    check(exit == 0) { "tar exited with $exit" }
                }

                Platform.WINDOWS_X64 -> {
                    unzip(archive, staging)
                }
            }
            val executable = File(staging, platform.executable)
            check(executable.exists()) { "Archive does not contain ${platform.executable}" }
            executable.setExecutable(true)

            target.deleteRecursively()
            check(staging.renameTo(target)) { "Could not move FlareSolverr into place" }
            currentFile.writeText(release.tagName)
            logger.info { "Installed FlareSolverr ${release.tagName}" }
        } finally {
            staging.deleteRecursively()
            archive.delete()
        }
    }

    internal fun unzip(
        archive: File,
        destination: File,
    ) {
        val root = destination.canonicalFile
        ZipInputStream(archive.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(root, entry.name).canonicalFile
                check(out.path.startsWith(root.path + File.separator)) { "Unsafe path in archive: ${entry.name}" }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
        }
    }

    internal fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun launchProcess(
        platform: Platform,
        version: String,
    ) {
        stopProcess()
        val dir = versionDir(version)
        val executable = File(dir, platform.executable)
        logger.info { "Starting FlareSolverr $version on $localUrl" }
        // A start that keeps failing shows why in the status, not a "starting" that never ends
        status = lastFailure?.let { "starting again; last try $it" } ?: "starting"
        process =
            ProcessBuilder(executable.absolutePath)
                .directory(executable.parentFile)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.also { trimLog(it) }))
                .apply {
                    // Akatsuki: shared, other machines and containers can use it too
                    environment()["HOST"] = if (AkatsukiSettings.value.flareSolverrShared) "0.0.0.0" else "127.0.0.1"
                    environment()["PORT"] = AkatsukiSettings.value.flareSolverrPort.toString()
                    environment()["LOG_LEVEL"] = "info"
                    environment()["HEADLESS"] = "true"
                    // Its Chrome driver keeps files in the home folder; a service user's may be missing or read-only
                    val home = File(baseDir, "home").apply { mkdirs() }.absolutePath
                    environment()["HOME"] = home
                    environment()["XDG_CONFIG_HOME"] = "$home/.config"
                    environment()["XDG_CACHE_HOME"] = "$home/.cache"
                    environment()["XDG_DATA_HOME"] = "$home/.local/share"
                }.start()
        runningVersion = version
    }

    /** The end of FlareSolverr's own log, to say why it stopped. */
    private fun lastLogLines(count: Int = 5): String =
        runCatching {
            logFile
                .readLines()
                .filter { it.isNotBlank() }
                .takeLast(count)
                .joinToString(" | ")
        }.getOrDefault("no log")

    private fun trimLog(file: File) {
        if (file.exists() && file.length() > 10L * 1024 * 1024) file.delete()
    }

    private fun stopProcess() {
        val running = process ?: return
        process = null
        runningVersion = null
        try {
            running.descendants().forEach { it.destroy() }
            running.destroy()
            if (!running.waitFor(10, TimeUnit.SECONDS)) {
                running.descendants().forEach { it.destroyForcibly() }
                running.destroyForcibly()
            }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to stop FlareSolverr" }
        }
    }

    private suspend fun awaitHealthy(): Boolean {
        repeat(60) {
            val starting = process
            if (starting?.isAlive != true) {
                // Say why: the restart that follows clears the process, so the exit would otherwise go unlogged
                val code = starting?.let { runCatching { it.exitValue() }.getOrNull() }
                logger.warn { "FlareSolverr exited while starting (code $code): ${lastLogLines()}" }
                lastFailure = "exited while starting (code $code): ${lastLogLines(1)}".take(300)
                status = lastFailure!!
                return false
            }
            if (isHealthy()) {
                lastFailure = null
                status = "running"
                return true
            }
            delay(2.seconds)
        }
        status = "unhealthy"
        return false
    }

    private fun isHealthy(): Boolean =
        try {
            localClient
                .newCall(GET("$localUrl/health"))
                .execute()
                .use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }

    private fun pointServerAtManagedInstance() {
        if (!AkatsukiSettings.value.flareSolverrManaged) return
        if (serverConfig.flareSolverrUrl.value != localUrl) serverConfig.flareSolverrUrl.value = localUrl
        if (!serverConfig.flareSolverrEnabled.value) serverConfig.flareSolverrEnabled.value = true
    }

    private fun cleanupOldVersions() {
        val keep = installedVersion()?.let { versionDir(it).name }
        baseDir
            .listFiles { file -> file.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            ?.filter { it.name != keep }
            ?.drop(KEEP_VERSIONS - 1)
            ?.forEach { it.deleteRecursively() }
    }
}
