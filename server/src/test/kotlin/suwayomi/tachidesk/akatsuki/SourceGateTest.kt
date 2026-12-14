package suwayomi.tachidesk.akatsuki

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class SourceGateTest {
    private val background = RequestLane.element(Lane.BACKGROUND)
    private val interactive = RequestLane.element(Lane.INTERACTIVE)

    @Test
    fun theLaneTravelsWithTheCoroutine() =
        runBlocking {
            assertEquals(Lane.INTERACTIVE, RequestLane.get())
            withContext(Dispatchers.IO + background) {
                assertEquals(Lane.BACKGROUND, RequestLane.get())
                // and into work started from it, like JavalinSetup.future does
                val inner = async(Dispatchers.Default + RequestLane.element()) { RequestLane.get() }
                assertEquals(Lane.BACKGROUND, inner.await())
            }
            assertEquals(Lane.BACKGROUND, RequestLane.fromHeader("Background"))
            assertEquals(Lane.INTERACTIVE, RequestLane.fromHeader(null))
            assertEquals(Lane.INTERACTIVE, RequestLane.fromHeader("anything"))
        }

    @Test
    fun backgroundWorkWaitsWhileTheUserIsWaitingOnTheSource() =
        runBlocking {
            val source = 1001L
            val order = Collections.synchronizedList(mutableListOf<String>())
            val userInside = CompletableDeferred<Unit>()
            val releaseUser = CompletableDeferred<Unit>()
            val user =
                launch(Dispatchers.IO + interactive) {
                    SourceGate.enter(source, "test") {
                        userInside.complete(Unit)
                        releaseUser.await()
                        order += "user"
                    }
                }
            userInside.await()
            val work =
                launch(Dispatchers.IO + background) {
                    SourceGate.enter(source, "test") { order += "background" }
                }
            delay(300)
            assertTrue(order.isEmpty(), "background work ran while the user was waiting: $order")
            releaseUser.complete(Unit)
            withTimeout(5_000) { listOf(user, work).forEach { it.join() } }
            assertEquals(listOf("user", "background"), order)
        }

    @Test
    fun userRequestsNeverWaitForBackgroundWork() =
        runBlocking {
            val source = 1002L
            val release = CompletableDeferred<Unit>()
            val started = AtomicInteger()
            val jobs =
                (1..2).map {
                    launch(Dispatchers.IO + background) {
                        SourceGate.enter(source, "test") {
                            started.incrementAndGet()
                            release.await()
                        }
                    }
                }
            withTimeout(5_000) { while (started.get() < 2) delay(10) }
            // both background slots are busy, and the user still gets straight through
            val ran =
                withTimeout(2_000) {
                    withContext(Dispatchers.IO + interactive) { SourceGate.enter(source, "test") { true } }
                }
            assertTrue(ran)
            release.complete(Unit)
            jobs.forEach { it.join() }
        }

    @Test
    fun backgroundRequestsToASourceHaveNoFixedCap() =
        runBlocking {
            val source = 1003L
            val running = AtomicInteger()
            val most = AtomicInteger()
            (1..8)
                .map {
                    async(Dispatchers.IO + background) {
                        SourceGate.enter(source, "test") {
                            val now = running.incrementAndGet()
                            most.updateAndGet { maxOf(it, now) }
                            delay(200)
                            running.decrementAndGet()
                        }
                    }
                }.awaitAll()
            assertEquals(8, most.get())
            // a block that answers null runs once
            val runs = AtomicInteger()
            val answer: String? =
                withContext(Dispatchers.IO + background) {
                    SourceGate.enter(1004L, "test") {
                        runs.incrementAndGet()
                        null
                    }
                }
            assertEquals(null, answer)
            assertEquals(1, runs.get())
        }

    @Test
    fun aNestedCallToTheSameSourceDoesNotQueueAgain() =
        runBlocking {
            val source = 1005L
            val result =
                withTimeout(3_000) {
                    withContext(Dispatchers.IO + background) {
                        // with every slot taken by this coroutine, a nested wait would never end
                        SourceGate.enter(source, "outer") {
                            SourceGate.enter(source, "inner") {
                                SourceGate.enter(source, "innermost") { "done" }
                            }
                        }
                    }
                }
            assertEquals("done", result)
        }

    @Test
    fun aCancelledRequestFreesItsSlot() =
        runBlocking {
            val source = 1006L
            val inside = AtomicInteger()
            val stuck =
                (1..2).map {
                    launch(Dispatchers.IO + background) {
                        SourceGate.enter(source, "test") {
                            inside.incrementAndGet()
                            delay(60_000)
                        }
                    }
                }
            withTimeout(5_000) { while (inside.get() < 2) delay(10) }
            stuck.forEach { it.cancel() }
            val ran =
                withTimeout(3_000) {
                    withContext(Dispatchers.IO + background) { SourceGate.enter(source, "test") { true } }
                }
            assertTrue(ran)
        }

    @Test
    fun withoutPressureTheLimitIsTheServersFullCapacity() {
        ServerLoad.reset()
        assertEquals(ServerLoad.capacity(), RequestAdmission.currentLimit())
        assertEquals(250, ServerLoad.capacity())
    }

    @Test
    fun backgroundRequestsAreAdmittedUpToTheLimit() {
        ServerLoad.reset()
        // under pressure with 4 in flight, the limit drops below that
        ServerLoad.update(listOf("worker threads busy"), inFlight = 4)
        val limit = RequestAdmission.currentLimit()
        assertEquals(3, limit)
        repeat(limit) { assertTrue(RequestAdmission.tryEnterBackground()) }
        assertFalse(RequestAdmission.tryEnterBackground())
        RequestAdmission.leaveBackground()
        assertTrue(RequestAdmission.tryEnterBackground())
        repeat(limit) { RequestAdmission.leaveBackground() }
        assertEquals(0, RequestAdmission.backgroundInFlight())
        assertEquals(listOf("worker threads busy"), ServerLoad.pressure)
        ServerLoad.reset()
    }

    @Test
    fun theLimitFallsUnderPressureAndClimbsBackWhenClear() {
        // cut below what is in flight, never below 1
        assertEquals(30, ServerLoad.next(limit = 250, capacity = 250, inFlight = 40, underPressure = true))
        assertEquals(1, ServerLoad.next(limit = 1, capacity = 250, inFlight = 1, underPressure = true))
        assertEquals(1, ServerLoad.next(limit = 250, capacity = 250, inFlight = 0, underPressure = true))
        // back to full capacity within seconds of the pressure clearing
        var limit = 1
        var seconds = 0
        while (limit < 250) {
            limit = ServerLoad.next(limit, capacity = 250, inFlight = 0, underPressure = false)
            seconds++
        }
        assertEquals(250, limit)
        assertTrue(seconds <= 30, "took $seconds s")
    }
}
