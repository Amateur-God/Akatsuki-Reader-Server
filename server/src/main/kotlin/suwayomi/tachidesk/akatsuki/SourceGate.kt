package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions: what the user is waiting for goes first.
 *
 * Every request the app makes goes to this server, and most of them make the server fetch from a source, through
 * the VPN and the extension's own rate limit. Downloads, library updates and the app's background work used to queue
 * at the same sources as opening a manga or reading a page, so a busy server answered the user slowly. Now:
 * - a request is INTERACTIVE unless it says otherwise: the WebUI, readers and app screens send nothing, and the
 *   app marks its background work with the X-Akatsuki-Priority: background header (RequestLane);
 * - the server's own downloader, library updater and library-add downloads are BACKGROUND;
 * - per source, background work waits while the user is waiting on that source (SourceGate);
 * - background requests from the app are admitted up to a limit the server works out from its own load: its full
 *   capacity while nothing is under pressure, cut back when its threads, database or memory start to run short, and
 *   raised again as they recover (ServerLoad). The limit goes out with every API response
 *   (X-Akatsuki-Background-Limit); past it the server answers 503 with Retry-After before doing any work
 *   (RequestAdmission).
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

enum class Lane { INTERACTIVE, BACKGROUND }

/** The lane of the work running on this thread or in this coroutine. */
object RequestLane {
    const val HEADER = "X-Akatsuki-Priority"

    private val current = ThreadLocal.withInitial { Lane.INTERACTIVE }

    fun get(): Lane = current.get()

    /** Sets the lane of the request this (server) thread is about to handle. */
    fun set(lane: Lane) = current.set(lane)

    fun fromHeader(value: String?): Lane = if (value.equals("background", ignoreCase = true)) Lane.BACKGROUND else Lane.INTERACTIVE

    /** Carries [lane] into a coroutine: it is the lane wherever that coroutine runs. */
    fun element(lane: Lane = get()): ThreadContextElement<Lane> = current.asContextElement(lane)
}

object SourceGate {
    private val logger = KotlinLogging.logger {}

    /** Background requests running against one source at a time; 0 (the default): no limit of its own. */
    private val backgroundPerSource = Integer.getInteger("akatsuki.gate.backgroundPerSource", 0).coerceAtLeast(0)

    /** The longest background work waits for the user's requests to a source to finish before it goes anyway. */
    private val maxYield: Duration = Integer.getInteger("akatsuki.gate.maxYieldSeconds", 20).seconds

    /** Requests slower than this are logged with where the time went. */
    private val slow: Duration = Integer.getInteger("akatsuki.gate.slowLogMillis", 1000).milliseconds

    private class SourceState(
        backgroundLimit: Int,
    ) {
        val interactive = MutableStateFlow(0)
        val background = if (backgroundLimit > 0) Semaphore(backgroundLimit) else null
    }

    private val states = ConcurrentHashMap<Long, SourceState>()

    /** The sources the current coroutine is already inside the gate for: a nested call doesn't queue again. */
    private class Held(
        val sources: Set<Long>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Held>
    }

    /** User requests to [sourceId] in flight. */
    fun interactiveInFlight(sourceId: Long): Int = states[sourceId]?.interactive?.value ?: 0

    /** Runs [block], which calls into the extension of [sourceId], in its lane's turn. */
    suspend fun <T> enter(
        sourceId: Long,
        label: String,
        block: suspend () -> T,
    ): T {
        val held = currentCoroutineContext()[Held]?.sources.orEmpty()
        if (sourceId in held) return block()
        val lane = RequestLane.get()
        val state = states.computeIfAbsent(sourceId) { SourceState(backgroundPerSource) }
        val inside = Held(held + sourceId)
        val start = TimeSource.Monotonic.markNow()
        var waited = Duration.ZERO
        try {
            return when (lane) {
                Lane.INTERACTIVE -> {
                    state.interactive.update { it + 1 }
                    RequestAdmission.interactiveStarted()
                    try {
                        withContext(inside) { block() }
                    } finally {
                        state.interactive.update { it - 1 }
                        RequestAdmission.interactiveFinished()
                    }
                }

                Lane.BACKGROUND -> {
                    // the user's requests to this source first, but never wait behind them forever
                    withTimeoutOrNull(maxYield) { state.interactive.first { it == 0 } }
                    val run: suspend () -> T = {
                        waited = start.elapsedNow()
                        withContext(inside) { block() }
                    }
                    val permits = state.background
                    if (permits == null) run() else permits.withPermit { run() }
                }
            }
        } finally {
            val total = start.elapsedNow()
            if (total >= slow) {
                logger.info {
                    "Source $sourceId: $label ($lane) took ${total.inWholeMilliseconds} ms" +
                        if (waited >= 100.milliseconds) ", ${waited.inWholeMilliseconds} ms of it waiting its turn" else ""
                }
            }
        }
    }
}

/** Admission of the app's background requests, server-wide, up to the limit [ServerLoad] sets. */
object RequestAdmission {
    const val LIMIT_HEADER = "X-Akatsuki-Background-Limit"

    /** Seconds the app is asked to wait when the server turns a background request away. */
    const val RETRY_AFTER_SECONDS = 2

    private val background = AtomicInteger()
    private val interactive = AtomicInteger()

    /** Background requests the app may have in flight now. */
    fun currentLimit(): Int = ServerLoad.limit

    fun backgroundInFlight(): Int = background.get()

    fun interactiveInFlight(): Int = interactive.get()

    /** Admits a background request, or returns false when the server can't take more right now. */
    fun tryEnterBackground(): Boolean {
        while (true) {
            val now = background.get()
            if (now >= currentLimit()) return false
            if (background.compareAndSet(now, now + 1)) return true
        }
    }

    fun leaveBackground() {
        background.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    internal fun interactiveStarted() {
        interactive.incrementAndGet()
    }

    internal fun interactiveFinished() {
        interactive.updateAndGet { (it - 1).coerceAtLeast(0) }
    }
}
