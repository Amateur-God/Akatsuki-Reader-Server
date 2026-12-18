package suwayomi.tachidesk.akatsuki.cloudflare

/*
 * Akatsuki fork additions: send each site the user agent its Cloudflare clearance was earned with.
 *
 * Cloudflare ties a cf_clearance cookie to the user agent that solved the check. The server browser and FlareSolverr
 * are different browsers with different user agents, and the server has one default user agent for everything else,
 * so a clearance earned in one is rejected when the server presents it with another. Each site with a clearance is
 * pinned to the user agent that earned it, and every request to that site is sent with it.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.Interceptor
import okhttp3.Response
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object ClearanceAgents {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()

    private val file by lazy { File(applicationDirs.dataRoot, "akatsuki-clearance-agents.tsv") }

    private val agents: ConcurrentHashMap<String, String> by lazy {
        ConcurrentHashMap<String, String>().also { map ->
            try {
                if (file.exists()) {
                    file.readLines().forEach { line ->
                        val tab = line.indexOf('\t')
                        if (tab > 0) map[line.substring(0, tab)] = line.substring(tab + 1)
                    }
                }
            } catch (e: Exception) {
                logger.warn(e) { "Could not read the saved clearance user agents" }
            }
        }
    }

    /** The server browser's own user agent, read from the browser once it starts. */
    @Volatile
    var browserUserAgent: String? = null

    /** Pins [domain] (and its subdomains) to [userAgent]. */
    fun pin(
        domain: String,
        userAgent: String,
    ) {
        val key = normalize(domain)
        if (key.isEmpty() || userAgent.isBlank()) return
        if (agents.put(key, userAgent) == userAgent) return
        logger.info { "Requests to $key now use the user agent that solved its Cloudflare check: $userAgent" }
        save()
    }

    /** Pins [domain] to the server browser's user agent, when it is known. */
    fun pinToBrowser(domain: String) {
        browserUserAgent?.let { pin(domain, it) }
    }

    /** The user agent pinned for [host] or the nearest parent domain, or null. */
    fun forHost(host: String): String? = lookup(agents, host)

    internal fun normalize(domain: String) = domain.trim().removePrefix(".").lowercase()

    internal fun lookup(
        pins: Map<String, String>,
        host: String,
    ): String? {
        var candidate = normalize(host)
        while (candidate.isNotEmpty()) {
            pins[candidate]?.let { return it }
            val dot = candidate.indexOf('.')
            if (dot < 0) return null
            candidate = candidate.substring(dot + 1)
        }
        return null
    }

    @Synchronized
    private fun save() {
        try {
            file.parentFile?.mkdirs()
            file.writeText(agents.entries.joinToString("") { "${it.key}\t${it.value}\n" })
        } catch (e: Exception) {
            logger.warn(e) { "Could not save the clearance user agents" }
        }
    }

    /**
     * The client hint headers (sec-ch-ua and friends) the server browser sends next to [userAgent]. Chrome sends them
     * with every request, so a request claiming to be that Chrome without them does not look like it.
     */
    data class BrowserHints(
        val userAgent: String,
        val brands: String,
        val mobile: String,
        val platform: String,
    ) {
        fun headers(): List<Pair<String, String>> =
            listOf("sec-ch-ua" to brands, "sec-ch-ua-mobile" to mobile, "sec-ch-ua-platform" to platform)
    }

    private val hintsFile by lazy { File(applicationDirs.dataRoot, "akatsuki-browser-hints.tsv") }

    @Volatile
    private var hintsLoaded = false

    @Volatile
    private var hints: BrowserHints? = null

    /** The browser's client hints, read from the browser and kept across restarts. */
    fun browserHints(): BrowserHints? {
        if (!hintsLoaded) {
            synchronized(this) {
                if (!hintsLoaded) {
                    hints = hints ?: runCatching { parseHints(hintsFile.takeIf { it.exists() }?.readText()) }.getOrNull()
                    hintsLoaded = true
                }
            }
        }
        return hints
    }

    /** Records the browser's client hints, as read from `navigator.userAgentData` on a secure page. */
    fun rememberBrowserHints(value: BrowserHints) {
        if (value.brands.isBlank() || value.userAgent.isBlank()) return
        if (browserHints() == value) return
        hints = value
        logger.info { "Requests to sites solved in the server browser now carry its client hints: ${value.brands}" }
        try {
            hintsFile.parentFile?.mkdirs()
            hintsFile.writeText(formatHints(value))
        } catch (e: Exception) {
            logger.warn(e) { "Could not save the browser's client hints" }
        }
    }

    internal fun formatHints(value: BrowserHints) =
        listOf(value.userAgent, value.brands, value.mobile, value.platform).joinToString("\t") + "\n"

    internal fun parseHints(text: String?): BrowserHints? {
        val parts = text?.trimEnd('\n')?.split('\t') ?: return null
        if (parts.size != 4 || parts.any { it.isBlank() }) return null
        return BrowserHints(parts[0], parts[1], parts[2], parts[3])
    }

    /**
     * [request]'s headers for a site pinned to [agent]: the user agent, and when that is the server browser's own, the
     * browser's client hints (unless the extension set its own).
     */
    internal fun pinnedRequest(
        request: okhttp3.Request,
        agent: String,
        hints: BrowserHints?,
    ): okhttp3.Request {
        val missingHints =
            hints
                ?.takeIf { it.userAgent == agent }
                ?.headers()
                ?.filter { (name, _) -> request.header(name) == null }
                .orEmpty()
        if (request.header("User-Agent") == agent && missingHints.isEmpty()) return request
        return request
            .newBuilder()
            .header("User-Agent", agent)
            .apply { missingHints.forEach { (name, value) -> header(name, value) } }
            .build()
    }

    /** Network interceptor: replaces the User-Agent of requests to pinned sites, and adds the browser's client hints. */
    object PinnedUserAgentInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val agent = forHost(request.url.host) ?: return chain.proceed(request)
            return chain.proceed(pinnedRequest(request, agent, browserHints()))
        }
    }
}
