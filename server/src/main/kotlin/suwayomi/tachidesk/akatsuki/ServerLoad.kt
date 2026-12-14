package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork addition: how many background requests from the app this server takes at once, worked out from its
 * own load rather than a fixed number.
 *
 * While nothing is under pressure the limit is the server's full capacity: its web thread pool (Javalin's, 250 by
 * default). Once a second the server checks what runs short first when it is overwhelmed:
 * - worker threads: how long a task waits before it starts on the threads that run extensions and database work
 *   (a healthy server starts it at once);
 * - web threads: Jetty out of idle threads, or requests queued for one;
 * - database: requests waiting for a connection from the pool;
 * - memory: the heap still nearly full right after a garbage collection.
 * Under pressure the limit drops below what is in flight (a quarter less), so the app's background work backs off at
 * once; while it is clear, the limit climbs back (a quarter more a second) to full capacity. The user's requests are
 * never limited. Each cut is logged with what caused it.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.eclipse.jetty.util.thread.ThreadPool
import suwayomi.tachidesk.server.database.DBManager
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

object ServerLoad {
    private val logger = KotlinLogging.logger {}

    /** Javalin's web thread pool when none is attached (tests): its default size. */
    private const val DEFAULT_CAPACITY = 250

    /** A task that waits longer than this to start means the worker threads are all busy (a healthy start: < 1 ms). */
    private val QUEUED = 25.milliseconds

    /** The heap counts as short when, right after a collection, more than this share of it is still in use. */
    private const val HEAP_FULL = 0.9

    /** The server's web thread pool, attached at startup. */
    @Volatile
    var webThreads: ThreadPool? = null

    /** The most background requests the server takes at once: one per web thread. */
    fun capacity(): Int = ((webThreads as? ThreadPool.SizedThreadPool)?.maxThreads ?: DEFAULT_CAPACITY).coerceAtLeast(1)

    @Volatile
    var limit: Int = capacity()
        private set

    /** What was short at the last check; empty while the server is keeping up. */
    @Volatile
    var pressure: List<String> = emptyList()
        private set

    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        limit = capacity()
        job =
            scope.launch(Dispatchers.Default) {
                var lastCut = TimeSource.Monotonic.markNow() - 1.seconds * 60
                var lastReasons = emptyList<String>()
                while (isActive) {
                    delay(1.seconds)
                    val reasons = runCatching { measure() }.getOrElse { emptyList() }
                    val before = limit
                    update(reasons, RequestAdmission.backgroundInFlight())
                    if (limit < before && (reasons != lastReasons || lastCut.elapsedNow() > 10.seconds)) {
                        logger.info { "Background limit $before -> $limit: ${reasons.joinToString("; ")}" }
                        lastCut = TimeSource.Monotonic.markNow()
                        lastReasons = reasons
                    }
                    if (limit == capacity() && before < limit) {
                        logger.info { "Background limit back to full capacity ($limit)" }
                        lastReasons = emptyList()
                    }
                }
            }
    }

    /** Applies one check's findings. */
    internal fun update(
        reasons: List<String>,
        inFlight: Int,
    ) {
        pressure = reasons
        limit = next(limit, capacity(), inFlight, reasons.isNotEmpty())
    }

    /** The next limit: below what is in flight under pressure, climbing back to [capacity] while clear. */
    internal fun next(
        limit: Int,
        capacity: Int,
        inFlight: Int,
        underPressure: Boolean,
    ): Int =
        if (underPressure) {
            (minOf(limit, inFlight.coerceAtLeast(1)) * 3 / 4).coerceAtLeast(1)
        } else {
            (limit + (limit / 4).coerceAtLeast(1)).coerceAtMost(capacity)
        }

    internal fun reset() {
        limit = capacity()
        pressure = emptyList()
    }

    private suspend fun measure(): List<String> {
        val reasons = mutableListOf<String>()

        val start = TimeSource.Monotonic.markNow()
        withContext(Dispatchers.IO) { }
        val wait = start.elapsedNow()
        if (wait > QUEUED) reasons += "worker threads busy (a task waited ${wait.inWholeMilliseconds} ms to start)"

        (webThreads as? QueuedThreadPool)?.let { pool ->
            if (pool.isLowOnThreads || pool.queueSize > 0) {
                reasons += "web threads busy (${pool.busyThreads} of ${pool.maxThreads}, ${pool.queueSize} queued)"
            }
        }

        val waitingForDb = DBManager.threadsAwaitingConnection()
        if (waitingForDb > 0) reasons += "database busy ($waitingForDb waiting for a connection)"

        val heapAfterGc =
            ManagementFactory
                .getMemoryPoolMXBeans()
                .filter { it.type == MemoryType.HEAP }
                .mapNotNull { pool -> pool.collectionUsage?.takeIf { it.max > 0 }?.let { it.used.toDouble() / it.max } }
                .maxOrNull()
        if (heapAfterGc != null && heapAfterGc > HEAP_FULL) {
            reasons += "memory short (${(heapAfterGc * 100).toInt()}% of the heap in use after a collection)"
        }
        return reasons
    }
}
