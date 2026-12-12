package suwayomi.tachidesk.akatsuki.vpn

/*
 * Akatsuki fork additions: the server's source traffic through a WireGuard VPN, switching VPN server when a site
 * blocks or rate-limits the one in use.
 *
 * wireproxy runs as a child process with its SOCKS5 proxy on 127.0.0.1:<vpnPort>, and the server's SOCKS proxy
 * setting points there (the previous setting is kept and put back when the VPN is turned off). The address never
 * changes: switching server restarts wireproxy behind the same port with another config, so sources, FlareSolverr and
 * the server's browser all follow without being reconfigured. A switch is a new IP for every site, so Cloudflare
 * clearances and block back-offs are dropped with it.
 *
 * When no VPN server works, requests fail rather than go out on the home connection, unless vpnFailClosed is off.
 */

import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import suwayomi.tachidesk.akatsuki.AkatsukiSettings
import suwayomi.tachidesk.akatsuki.AkatsukiSettingsData
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

object VpnManager {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val network: NetworkHelper by injectLazy()
    private val json = Json { ignoreUnknownKeys = true }

    private val baseDir by lazy { File(applicationDirs.dataRoot, "akatsuki-vpn") }
    val servers by lazy { VpnServers(File(baseDir, "servers")) }
    private val binDir by lazy { File(baseDir, "bin") }
    private val wrapperFile by lazy { File(baseDir, "wireproxy.conf") }
    private val logFile by lazy { File(baseDir, "wireproxy.log") }
    private val currentFile by lazy { File(baseDir, "current") }
    private val previousProxyFile by lazy { File(baseDir, "previous-socks-proxy.json") }

    /** Fetched through the tunnel to check it works; Cloudflare's trace also names the exit IP. */
    internal var healthUrl: String = System.getProperty("akatsuki.vpn.healthUrl") ?: "https://www.cloudflare.com/cdn-cgi/trace"

    private val rotation = VpnRotation()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var supervisor: Job? = null

    @Volatile
    private var process: Process? = null

    data class Switch(
        val at: Long,
        val from: String?,
        val to: String,
        val reason: String,
    )

    @Volatile
    var status: String = "off"
        private set

    @Volatile
    var current: String? = null
        private set

    @Volatile
    var exitIp: String? = null
        private set

    @Volatile
    var lastSwitch: Switch? = null
        private set

    /** The server's browser started before the VPN took over the proxy, so it does not use the VPN until a restart. */
    @Volatile
    var restartNeeded: Boolean = false
        private set

    private val settings get() = AkatsukiSettings.value
    val active get() = settings.vpnEnabled

    private fun now() = Instant.now().epochSecond

    // ------------------------------------------------------------------ lifecycle

    /** Called at server start, before the server's browser starts, so it starts on the VPN too. */
    fun init() {
        Runtime.getRuntime().addShutdownHook(Thread { stopProcess() })
        if (!active) return
        takeOverProxy()
        start()
        // give the tunnel a head start, so resumed downloads don't fail (and pause their sources) while it comes up
        val first = firstAttempt
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(45.seconds) { first.await() } }
        logger.info { "VPN at startup: $status" }
    }

    /** Completed when a started VPN first connected or gave up for now. */
    @Volatile
    private var firstAttempt = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Applies a change of the VPN settings. */
    fun settingsChanged(
        before: AkatsukiSettingsData,
        after: AkatsukiSettingsData,
    ) {
        when {
            !after.vpnEnabled && before.vpnEnabled -> {
                stop()
                releaseProxy()
                logger.info { "VPN turned off" }
            }

            after.vpnEnabled && (!before.vpnEnabled || before.vpnPort != after.vpnPort) -> {
                stop()
                takeOverProxy()
                start()
            }

            // while no VPN server works, apply the choice now instead of at the next retry
            after.vpnEnabled && before.vpnFailClosed != after.vpnFailClosed && down -> {
                if (after.vpnFailClosed) {
                    takeOverProxy()
                    status = status.removeSuffix(" - going out without the VPN")
                } else {
                    failOpenIfAllowed()
                }
            }
        }
    }

    fun start() {
        supervisor?.cancel()
        firstAttempt = kotlinx.coroutines.CompletableDeferred()
        status = "starting"
        supervisor = scope.launch { supervise() }
    }

    fun stop() {
        supervisor?.cancel()
        supervisor = null
        stopProcess()
        status = "off"
        exitIp = null
    }

    private suspend fun supervise() {
        val exe =
            try {
                WireproxyBinary.ensureInstalled(binDir)
            } catch (e: Exception) {
                status = "could not install wireproxy: ${e.message}"
                logger.error(e) { "Could not install wireproxy" }
                failOpenIfAllowed()
                firstAttempt.complete(Unit)
                return
            }
        var failedChecks = 0
        while (true) {
            if (process?.isAlive != true || current == null) {
                val connected = lock.withLock { connectAny(exe, preferred = currentFile.readTextOrNull()) }
                firstAttempt.complete(Unit)
                if (!connected) {
                    failOpenIfAllowed()
                    delay(1.minutes)
                    continue
                }
                failedChecks = 0
            }
            delay(1.minutes)
            // wireproxy logs every DNS lookup
            runCatching { trimLog() }
            if (process?.isAlive == true && checkHealth() == null) {
                failedChecks++
                if (failedChecks >= 2) {
                    failedChecks = 0
                    lock.withLock {
                        current?.let { rotation.recordFailure(it, now()) }
                        logger.warn { "VPN server $current stopped answering; switching" }
                        switchLocked(exe, host = null, reason = "the VPN server stopped answering", urgent = true)
                    }
                }
            } else {
                failedChecks = 0
            }
        }
    }

    // ------------------------------------------------------------------ switching

    /** Asks for a switch away from the current server (manual: [to] names the server, or null for the next one). */
    fun switchNow(
        to: String?,
        reason: String = "switched by hand",
    ): Job? {
        if (!active) return null
        return scope.launch {
            val exe = WireproxyBinary.executable(binDir) ?: return@launch
            lock.withLock {
                if (to != null) {
                    val from = current
                    if (to == from) return@withLock
                    if (runServer(exe, to)) {
                        recordSwitch(from, to, reason)
                    } else if (from != null) {
                        runServer(exe, from)
                    }
                } else {
                    switchLocked(exe, host = null, reason = reason, urgent = true)
                }
            }
        }
    }

    /** A site blocked the server (Cloudflare's block page). */
    fun onBlocked(host: String) = onRefused(host, "$host blocked this server")

    /** A site keeps answering "too many requests". */
    fun onRateLimited(host: String) = onRefused(host, "$host rate-limited this server")

    private fun onRefused(
        host: String,
        reason: String,
    ) {
        // settings need the server's data folder; without it (unit tests) there is no VPN either
        if (!runCatching { active && settings.vpnAutoSwitch }.getOrDefault(false)) return
        val server = current ?: return
        rotation.recordBlock(server, host, now())
        scope.launch {
            val exe = WireproxyBinary.executable(binDir) ?: return@launch
            lock.withLock {
                // another request may have switched already
                if (current != server) return@withLock
                switchLocked(exe, host = host, reason = reason, urgent = false)
            }
        }
    }

    /** Must hold [lock]. Tries servers in the rotation's order until one works; falls back to the one in use. */
    private suspend fun switchLocked(
        exe: File,
        host: String?,
        reason: String,
        urgent: Boolean,
    ) {
        val original = current
        var from = original
        var urgentNow = urgent
        repeat(servers.list().size) {
            val decision = rotation.next(from, servers.list().map { s -> s.name }, host, now(), urgentNow)
            if (decision is VpnRotation.Decision.Stay) {
                logger.info { "Not switching VPN server ($reason): ${decision.reason}" }
                if (process?.isAlive != true && original != null) runServer(exe, original)
                return
            }
            val to = (decision as VpnRotation.Decision.Switch).to
            if (runServer(exe, to)) {
                recordSwitch(original, to, reason)
                return
            }
            from = to
            urgentNow = true
        }
        if (process?.isAlive != true && original != null) runServer(exe, original)
    }

    /** Must hold [lock]. Starts on [preferred] when it works, else on any server that does. */
    private suspend fun connectAny(
        exe: File,
        preferred: String?,
    ): Boolean {
        val names = servers.list().map { it.name }
        if (names.isEmpty()) {
            status = "no VPN servers: add a WireGuard config"
            return false
        }
        // servers that failed lately go last instead of being skipped: when all of them failed, one may be back
        val others = names.filter { it != preferred }.sortedBy { rotation.isFailing(it, now()) }
        val order = listOfNotNull(preferred?.takeIf { it in names }) + others
        for (name in order) {
            if (runServer(exe, name)) return true
        }
        status = "no VPN server works (tried ${order.size})"
        return false
    }

    private fun recordSwitch(
        from: String?,
        to: String,
        reason: String,
    ) {
        rotation.recordSwitch(now())
        lastSwitch = Switch(now(), from, to, reason)
        logger.info { "Switched VPN server ${from ?: "-"} -> $to: $reason" }
    }

    /** Must hold [lock]. Runs wireproxy on server [name] and waits until the tunnel answers. */
    private suspend fun runServer(
        exe: File,
        name: String,
    ): Boolean {
        val server = servers.get(name) ?: return false
        stopProcess()
        status = "connecting to $name"
        writeWrapper(server)
        val proc =
            try {
                trimLog()
                ProcessBuilder(exe.absolutePath, "-c", wrapperFile.absolutePath)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                    .start()
            } catch (e: Exception) {
                status = "could not start wireproxy: ${e.message}"
                return false
            }
        process = proc
        val deadline = System.currentTimeMillis() + 30_000
        var ip: String? = null
        try {
            while (System.currentTimeMillis() < deadline && proc.isAlive) {
                ip = checkHealth()
                if (ip != null) break
                delay(1.seconds)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // the VPN was restarted or turned off meanwhile: don't leave a half-started tunnel behind
            stopProcess()
            throw e
        }
        if (ip == null) {
            rotation.recordFailure(name, now())
            logger.warn { "VPN server $name did not answer${if (!proc.isAlive) " (wireproxy exited: ${lastLogLine()})" else ""}" }
            stopProcess()
            status = "VPN server $name did not answer"
            return false
        }
        val changed = current != name
        current = name
        exitIp = ip.ifEmpty { null }
        currentFile.writeText(name)
        rotation.clearFailure(name)
        status = "connected"
        down = false
        takeOverProxy()
        if (changed) afterIpChange()
        logger.info { "VPN connected through $name${exitIp?.let { " (exit IP $it)" } ?: ""}" }
        return true
    }

    private fun writeWrapper(server: VpnServers.Server) {
        baseDir.mkdirs()
        VpnServers.restrict(baseDir, directory = true)
        // wireproxy tries only one address per name, and prefers IPv6 when the config has an IPv6 Address: sites
        // whose IPv6 doesn't work through the VPN would then fail with "Host unreachable" on every VPN server.
        wrapperFile.writeText(wrapperText(server.file, settings.vpnPort))
        VpnServers.restrict(wrapperFile, directory = false)
    }

    internal fun wrapperText(
        config: File,
        port: Int,
    ): String = "WGConfig = ${config.absolutePath}\n\n[Socks5]\nBindAddress = 127.0.0.1:$port\n\n[Resolve]\nResolveStrategy = ipv4\n"

    private fun stopProcess() {
        val proc = process ?: return
        process = null
        proc.destroy()
        if (!proc.waitFor(5, TimeUnit.SECONDS)) proc.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
    }

    /** The exit IP ("" when the answer does not name it) when a request through the tunnel works, else null. */
    private fun checkHealth(): String? =
        try {
            healthClient().newCall(Request.Builder().url(healthUrl).build()).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body
                    .string()
                    .lineSequence()
                    .firstOrNull { it.startsWith("ip=") }
                    ?.removePrefix("ip=")
                    ?.trim() ?: ""
            }
        } catch (_: Exception) {
            null
        }

    private fun healthClient(): OkHttpClient =
        OkHttpClient
            .Builder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", settings.vpnPort)))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    /** A new exit IP: connections, Cloudflare clearances and block back-offs of the old one are useless now. */
    private fun afterIpChange() {
        runCatching { network.client.connectionPool.evictAll() }
        CloudflareChallenges.resetAfterIpChange()
        runCatching { network.cookieStore.removeNamed("cf_clearance") }
    }

    // ------------------------------------------------------------------ the server's SOCKS proxy setting

    @Serializable
    private data class SavedProxy(
        val enabled: Boolean,
        val version: Int,
        val host: String,
        val port: String,
        val username: String,
        val password: String,
    )

    private fun currentProxy() =
        SavedProxy(
            serverConfig.socksProxyEnabled.value,
            serverConfig.socksProxyVersion.value,
            serverConfig.socksProxyHost.value,
            serverConfig.socksProxyPort.value,
            serverConfig.socksProxyUsername.value,
            serverConfig.socksProxyPassword.value,
        )

    private fun ours() = SavedProxy(true, 5, "127.0.0.1", settings.vpnPort.toString(), "", "")

    private fun apply(proxy: SavedProxy) {
        if (currentProxy() == proxy) return
        serverConfig.socksProxyVersion.value = proxy.version
        serverConfig.socksProxyHost.value = proxy.host
        serverConfig.socksProxyPort.value = proxy.port
        serverConfig.socksProxyUsername.value = proxy.username
        serverConfig.socksProxyPassword.value = proxy.password
        serverConfig.socksProxyEnabled.value = proxy.enabled
    }

    /** Points the server's SOCKS proxy at wireproxy, keeping the previous setting to put back later. */
    private fun takeOverProxy() {
        val now = currentProxy()
        val ours = ours()
        if (now == ours) return
        if (!previousProxyFile.exists()) {
            baseDir.mkdirs()
            previousProxyFile.writeText(json.encodeToString(SavedProxy.serializer(), now))
            VpnServers.restrict(previousProxyFile, directory = false)
        }
        apply(ours)
        // the server's browser reads the proxy once, when it starts
        if (xyz.nulldev.androidcompat.webkit.CefHelper.cefApp.value
                .getOrNull() != null
        ) {
            restartNeeded = true
        }
    }

    /** Puts back the SOCKS proxy setting from before the VPN. */
    private fun releaseProxy() {
        val previous =
            previousProxyFile.readTextOrNull()?.let { runCatching { json.decodeFromString(SavedProxy.serializer(), it) }.getOrNull() }
                ?: SavedProxy(false, 5, "", "", "", "")
        apply(previous)
        previousProxyFile.delete()
        if (xyz.nulldev.androidcompat.webkit.CefHelper.cefApp.value
                .getOrNull() != null
        ) {
            restartNeeded = true
        }
    }

    /** No VPN server works right now. */
    @Volatile
    private var down = false

    private fun failOpenIfAllowed() {
        down = true
        if (settings.vpnFailClosed) return
        val previous =
            previousProxyFile.readTextOrNull()?.let { runCatching { json.decodeFromString(SavedProxy.serializer(), it) }.getOrNull() }
                ?: SavedProxy(false, 5, "", "", "", "")
        apply(previous)
        status += " - going out without the VPN"
    }

    // ------------------------------------------------------------------ status

    data class ServerStatus(
        val name: String,
        val endpoint: String,
        val failing: Boolean,
        val refusedBy: List<String>,
    )

    fun serverStatuses(): List<ServerStatus> {
        val now = now()
        return servers.list().map { ServerStatus(it.name, it.endpoint, rotation.isFailing(it.name, now), rotation.blockedBy(it.name, now)) }
    }

    /** Checks a config with wireproxy itself when it is installed. Returns why it is rejected, or null. */
    fun configTest(server: VpnServers.Server): String? {
        val exe = WireproxyBinary.executable(binDir) ?: return null
        val wrapper = File.createTempFile("wireproxy-check", ".conf", baseDir)
        return try {
            VpnServers.restrict(wrapper, directory = false)
            wrapper.writeText("WGConfig = ${server.file.absolutePath}\n\n[Socks5]\nBindAddress = 127.0.0.1:1\n")
            val proc =
                ProcessBuilder(exe.absolutePath, "-n", "-c", wrapper.absolutePath)
                    .redirectErrorStream(true)
                    .start()
            val output = proc.inputStream.bufferedReader().readText()
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return "wireproxy did not finish checking the config"
            }
            if (proc.exitValue() ==
                0
            ) {
                null
            } else {
                "wireproxy rejected the config: ${redact(output.lines().lastOrNull { it.isNotBlank() }.orEmpty())}"
            }
        } finally {
            wrapper.delete()
        }
    }

    /** Keys (44-character base64) never reach an answer or the log. */
    internal fun redact(text: String): String = text.replace(Regex("""[A-Za-z0-9+/]{42,43}="""), "[key]").take(300)

    private fun lastLogLine(): String =
        logFile
            .readTextOrNull()
            ?.lines()
            ?.lastOrNull { it.isNotBlank() }
            ?.let { redact(it) }
            .orEmpty()

    private fun trimLog() {
        // wireproxy appends (O_APPEND), so rewriting the file under it is safe
        if (logFile.length() > 1_000_000) logFile.writeText(logFile.readText().takeLast(200_000))
    }

    private fun File.readTextOrNull(): String? = takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }

    // ------------------------------------------------------------------ rate limits

    /** Counts events per site: true once a site reached [threshold] within [windowSeconds] (and its count starts over). */
    internal class HitCounter(
        private val windowSeconds: Long = 120,
        private val threshold: Int = 3,
    ) {
        private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()

        fun record(
            host: String,
            now: Long,
        ): Boolean {
            val list = hits.getOrPut(host) { ArrayDeque() }
            synchronized(list) {
                list.addLast(now)
                while (list.isNotEmpty() && now - list.first() > windowSeconds) list.removeFirst()
                if (list.size < threshold) return false
                list.clear()
                return true
            }
        }
    }

    private fun isRemote(host: String) = host != "127.0.0.1" && host != "localhost" && host != "::1"

    /** Network interceptor: a site answering 429 Too Many Requests 3 times within 2 minutes. */
    object RateLimitWatch : Interceptor {
        private val counter = HitCounter()

        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            if (response.code == 429 && VpnManager.active) {
                val host = chain.request().url.host
                if (isRemote(host) && record(host, Instant.now().epochSecond)) VpnManager.onRateLimited(host)
            }
            return response
        }

        internal fun record(
            host: String,
            now: Long,
        ) = counter.record(host, now)
    }
}
