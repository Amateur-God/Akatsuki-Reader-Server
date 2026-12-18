package suwayomi.tachidesk.akatsuki.cloudflare

/*
 * Akatsuki fork additions: Cloudflare challenges that need a human.
 *
 * When FlareSolverr is unavailable or fails, the interceptor throws [CloudflareChallengeRequiredException]
 * and records the host here. Clients (the Akatsuki Reader app) read the pending list, let the user solve the
 * challenge in the server's own browser (KCEF, streamed over the webview websocket), then report it solved.
 * Because the browser runs on the server, the clearance cookie matches the server's IP and User-Agent.
 */

import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.download.model.DownloadState
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.time.Instant

/** Marker that clients can match on in an error message, even after wrapping. */
const val CLOUDFLARE_CHALLENGE_MARKER = "AKATSUKI_CF_CHALLENGE"

class CloudflareChallengeRequiredException(
    val url: String,
    val host: String,
    cause: Throwable? = null,
) : IOException("$CLOUDFLARE_CHALLENGE_MARKER url=$url", cause)

/**
 * Cloudflare refused the server outright ("Sorry, you have been blocked", error 1020 and the like). Unlike a challenge
 * there is nothing for FlareSolverr or a human to solve, so the message has no [CLOUDFLARE_CHALLENGE_MARKER].
 */
class CloudflareBlockedException(
    val host: String,
) : IOException(
        "$host has blocked this server (Cloudflare \"Sorry, you have been blocked\"). Nothing to solve; try again later or use another network.",
    )

data class PendingCloudflareChallenge(
    val host: String,
    val url: String,
    /** Epoch seconds of the first failure. */
    val since: Long,
    /** Epoch seconds of the most recent failure. */
    val lastSeen: Long,
    val failures: Int,
)

object CloudflareChallenges {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()

    private val pendingFlow = MutableStateFlow<Map<String, PendingCloudflareChallenge>>(emptyMap())
    val pending: StateFlow<Map<String, PendingCloudflareChallenge>> = pendingFlow.asStateFlow()

    /** Hosts FlareSolverr is getting past right now, with how many requests wait on each. */
    private val bypassing = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Runs [block] (a FlareSolverr bypass for [host]) while the app and web UI can see it in [activeBypasses]. */
    fun <T> bypassing(
        host: String,
        block: () -> T,
    ): T {
        bypassing.merge(host, 1, Int::plus)
        try {
            return block()
        } finally {
            bypassing.computeIfPresent(host) { _, count -> if (count <= 1) null else count - 1 }
        }
    }

    fun activeBypasses(): List<String> = bypassing.keys.sorted()

    /** Records the failure and builds the exception the interceptor throws. */
    fun challengeRequired(
        request: Request,
        cause: Throwable?,
    ): CloudflareChallengeRequiredException {
        val host = request.url.host
        // Use the site root: it is the page a human solves, and it avoids leaking API paths and tokens.
        val url = "${request.url.scheme}://$host/"
        val now = Instant.now().epochSecond
        val isNew = host !in pendingFlow.value
        // whether this request went out with a clearance at all: tells a cookie that never arrives from one refused
        val sent = clearancesFor(request.url)
        pendingFlow.update { current ->
            val existing = current[host]
            current +
                (
                    host to
                        PendingCloudflareChallenge(
                            host = host,
                            url = url,
                            since = existing?.since ?: now,
                            lastSeen = now,
                            failures = (existing?.failures ?: 0) + 1,
                        )
                )
        }
        // Once per host until solved: every queued chapter and browse request would otherwise repeat it.
        if (isNew) {
            logger.info {
                "Cloudflare challenge needs a human for $host" +
                    if (sent.isEmpty()) {
                        " (the request had no clearance cookie)"
                    } else {
                        " (its clearance cookie was refused; sent with user agent ${ClearanceAgents.forHost(host) ?: "the default"})"
                    }
            }
        }
        return CloudflareChallengeRequiredException(url, host, cause)
    }

    /**
     * True while [host] failed with a challenge less than [SOLVER_BACKOFF_SECONDS] ago. FlareSolverr already gave up
     * on it, so asking again for every request only floods it and the log; after the back-off it gets another try.
     */
    fun recentlyNeedsHuman(
        host: String,
        now: Long = Instant.now().epochSecond,
    ): Boolean {
        val pending = pendingFlow.value[host] ?: return false
        return now - pending.lastSeen < SOLVER_BACKOFF_SECONDS
    }

    /** The challenge somewhere in [error]'s cause chain (extensions wrap it in their own exceptions). */
    fun challengeIn(error: Throwable): CloudflareChallengeRequiredException? =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
            .take(16)
            .filterIsInstance<CloudflareChallengeRequiredException>()
            .firstOrNull()

    private const val SOLVER_BACKOFF_SECONDS = 10 * 60L

    /** Hosts that blocked the server, with the epoch second they did. */
    private val blockedHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** True for Cloudflare's block page, as opposed to its "Just a moment..." challenge. */
    fun isBlockPage(body: String): Boolean =
        BLOCK_MARKERS.any { body.contains(it, ignoreCase = true) } &&
            CHALLENGE_MARKERS.none { body.contains(it, ignoreCase = true) }

    private val BLOCK_MARKERS =
        listOf("Sorry, you have been blocked", "data-translate=\"block_headline\"", "cf-error-details")
    private val CHALLENGE_MARKERS = listOf("challenge-platform", "cf-chl", "Just a moment...")

    /** Records that [host] blocked the server and builds the exception to throw. Logs once per block. */
    fun blocked(host: String): CloudflareBlockedException {
        // Called only for a real block page, so the hour runs from the latest one; logs once an hour at most.
        blockedHosts.put(host, Instant.now().epochSecond)
        logger.warn { "$host has blocked this server (Cloudflare block page); not retrying it for an hour" }
        // With the VPN on, another VPN server gets a new IP straight away (which clears this back-off).
        suwayomi.tachidesk.akatsuki.vpn.VpnManager
            .onBlocked(host)
        // A block is not a challenge: keep it off the app's "solve this" list.
        dismiss(host)
        return CloudflareBlockedException(host)
    }

    /** True while [host] blocked the server less than [BLOCK_BACKOFF_SECONDS] ago: skip the request entirely. */
    fun isBlocked(
        host: String,
        now: Long = Instant.now().epochSecond,
    ): Boolean {
        val since = blockedHosts[host] ?: return false
        return now - since < BLOCK_BACKOFF_SECONDS
    }

    fun blockedIn(error: Throwable): CloudflareBlockedException? =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
            .take(16)
            .filterIsInstance<CloudflareBlockedException>()
            .firstOrNull()

    private const val BLOCK_BACKOFF_SECONDS = 60 * 60L

    /** The server's IP changed (VPN switch): blocks, checks and the solver back-off belonged to the old one. */
    fun resetAfterIpChange() {
        // clearances belong to the old IP; the server's browser still holds copies and would hand them back
        rejectClearances(
            runCatching {
                network.cookieStore
                    .getStoredCookies()
                    .filter { it.name == CLEARANCE }
                    .map { it.value }
            }.getOrDefault(emptyList()),
        )
        blockedHosts.clear()
        pendingFlow.value = emptyMap()
    }

    /** Called when a request to [host] gets through without a challenge. Cheap when nothing is pending. */
    fun passed(host: String) {
        if (blockedHosts.remove(host) != null) logger.info { "$host no longer blocks this server" }
        if (host !in pendingFlow.value) return
        markSolved(host)
    }

    /**
     * True when the server's cookie store holds a clearance cookie for [url]'s host, other than one from before the
     * VPN's last IP change: the server's browser still holds those and copies them back, and they belong to the old IP.
     */
    fun hasClearance(url: String): Boolean {
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        return clearancesFor(httpUrl).any { !isRefusedClearance(it) }
    }

    /** True when a request to [url] goes out with a clearance cookie earned on the server's current IP. */
    fun hasUsableClearance(url: okhttp3.HttpUrl): Boolean = clearancesFor(url).any { !isRefusedClearance(it) }

    private const val CLEARANCE = "cf_clearance"

    /** Clearance values earned on an earlier IP, newest last; bounded, as the values are one-off tokens. */
    private val refusedClearances = LinkedHashSet<String>()

    private fun clearancesFor(url: okhttp3.HttpUrl): List<String> =
        runCatching {
            network.cookieStore
                .get(url)
                .filter { it.name == CLEARANCE }
                .map { it.value }
        }.getOrDefault(emptyList())

    private fun rejectClearances(values: Collection<String>) {
        if (values.isEmpty()) return
        synchronized(refusedClearances) {
            refusedClearances.addAll(values)
            while (refusedClearances.size > MAX_REFUSED) refusedClearances.remove(refusedClearances.first())
        }
    }

    /** True for a clearance cookie from an earlier IP (the server's browser copying it back is ignored). */
    fun isRefusedClearance(value: String): Boolean = synchronized(refusedClearances) { value in refusedClearances }

    private const val MAX_REFUSED = 500

    /** Removes [host] from the pending list and retries downloads that failed in the meantime. */
    fun markSolved(host: String) {
        val removed = pendingFlow.value.containsKey(host)
        pendingFlow.update { it - host }
        if (removed) {
            logger.info { "Cloudflare challenge for $host solved" }
            retryFailedDownloads()
        }
    }

    fun dismiss(host: String) {
        pendingFlow.update { it - host }
    }

    private fun retryFailedDownloads() {
        try {
            val failed =
                DownloadManager
                    .getStatus()
                    .queue
                    .filter { it.state == DownloadState.Error }
                    .map { it.chapterId }
            if (failed.isNotEmpty()) {
                DownloadManager.enqueue(failed)
                DownloadManager.start()
            }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to retry downloads after a solved challenge" }
        }
    }
}
