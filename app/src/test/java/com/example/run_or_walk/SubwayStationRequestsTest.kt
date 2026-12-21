package com.example.run_or_walk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SubwayStationRequestsTest {
    private val start = 1_800_000_000_000L
    private var elapsed = 0L
    private val requests = SubwayStationRequests({ start + elapsed }, { elapsed * 1_000_000L })
    private val first = OfficialSubwayStation("A", "1001", "환승역", "1호선")
    private val transfer = OfficialSubwayStation("B", "1002", first.name, "2호선")
    private val other = first.copy(stopId = "C", name = "다른역")
    private val response = """{"fetchedAt":"${Instant.ofEpochMilli(start)}","arrivals":[
        {"statnId":"A","subwayId":"1001","updnLine":"상행","trainLineNm":"서울행","barvlDt":15},
        {"statnId":"B","subwayId":"1002","updnLine":"내선","trainLineNm":"시청행","barvlDt":60}
    ]}"""

    @Test fun otherStationsProceedWhileTransferLinesShareOneResponse() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val slow = async(start = CoroutineStart.UNDISPATCHED) {
            requests.arrivals(first) { release.await(); response }
        }
        val sameName = async(start = CoroutineStart.UNDISPATCHED) {
            requests.arrivals(transfer) { error("Transfer line made a duplicate request") }
        }
        val independent = async(start = CoroutineStart.UNDISPATCHED) {
            requests.arrivals(other) { response }
        }
        try {
            assertFalse(sameName.isCompleted)
            assertTrue(independent.isCompleted)
            assertTrue(independent.await().isEmpty())
        } finally {
            release.complete(Unit)
        }
        assertEquals("A", slow.await().single().identity.stopId)
        assertEquals("B", sameName.await().single().identity.stopId)
        elapsed = 16_000L
        val cached = requests.arrivals(first) { error("Cache expired too soon") }.single().snapshot
        assertEquals(start, cached.receivedAtEpochMillis)
        assertEquals(start + 15_000L, cached.firstArrivalAtEpochMillis)
        assertEquals(ArrivalTrustState.STALE, cached.trustState)
        elapsed = 30_000L
        var refreshed = false
        requests.arrivals(first) { refreshed = true; response }
        assertTrue(refreshed)
    }

    @Test fun cancellationDoesNotMakeTheNextSelectionWaitForThePollInterval() = runBlocking {
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            requests.arrivals(first) { awaitCancellation() }
        }
        cancelled.cancelAndJoin()
        assertEquals("B", requests.arrivals(transfer) { response }.single().identity.stopId)
    }

    @Test fun queuedStationsObserveTheLongestConcurrentRetryDeadline() = runBlocking {
        val long = CompletableDeferred<Unit>()
        val short = CompletableDeferred<Unit>()
        suspend fun limited(station: OfficialSubwayStation, gate: CompletableDeferred<Unit>, seconds: String) {
            try {
                requests.arrivals(station) {
                    gate.await()
                    throw parseWorkerHttpFailure(429, null, seconds, start)
                }
                fail("Rate limit was lost")
            } catch (_: SeoulSubwayApiException) {
                // Both in-flight requests can deliver a server deadline.
            }
        }
        val a = async(start = CoroutineStart.UNDISPATCHED) { limited(first, long, "90") }
        val b = async(start = CoroutineStart.UNDISPATCHED) { limited(other, short, "40") }
        val third = other.copy(name = "세번째역")
        suspend fun blocked(): Long? = try {
            requests.arrivals(third) { error("Request ran during backoff") }
            null
        } catch (e: SeoulSubwayApiException) {
            e.retryAfterEpochMillis
        }
        val queued = async(start = CoroutineStart.UNDISPATCHED) { blocked() }
        assertFalse(queued.isCompleted)
        long.complete(Unit)
        a.await()
        assertEquals(start + 90_000L, queued.await())
        short.complete(Unit)
        b.await()
        elapsed = 89_999L
        assertEquals(start + 90_000L, blocked())
        elapsed = 90_000L
        assertTrue(requests.arrivals(third) { response }.isEmpty())
    }
}
