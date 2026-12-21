package com.example.run_or_walk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SubwayArrivalRefreshTest {
    private val now = 1_800_000_000_000L
    private val station = OfficialSubwayStation("1075075241", "1075", "망포", "수인분당선")
    private val place = JourneyPlace("boarding", station.name, "", MapPoint(127.0, 37.0), "SW8")
    private val identity = OfficialBoardingIdentity("seoul", station.stopId, station.routeId, "하행", "고색행")
    private val live = OfficialSubwayArrival(identity, "하행", "고색행", "K100",
        RealtimeArrivalSnapshot(identity, now + 120_000L, fetchedAtEpochMillis = now - 8_000L,
            validForMillis = 600_000L, receivedAtEpochMillis = now - 5_000L))
    private val screen = JourneyScreenState(FeatureMode.ROUTE).apply {
        selectedStation = station
        boarding = place
        boardingMatchedAutomatically = true
    }

    private suspend fun refresh(started: Long = 1_000L, force: Boolean = false,
        fetch: suspend (OfficialSubwayStation) -> List<OfficialSubwayArrival>) {
        screen.refreshStationArrivals(station, place, started, force, { now }, { true }, fetch)
    }

    @Test fun timetableSuggestionWhileWaitingDoesNotDiscardTheFirstStationResponse() = runBlocking {
        val reply = CompletableDeferred<List<OfficialSubwayArrival>>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            refresh { assertEquals(station, it); reply.await() }
        }
        assertTrue(screen.liveLoading)
        val suggested = identity.copy(serviceVariant = "schedule:weekday")
        screen.confirmedServiceIdentity = suggested
        screen.selectedArrival = live.copy(identity = suggested, trainId = "schedule",
            snapshot = live.snapshot.copy(identity = suggested, reliable = false))
        reply.complete(listOf(live))
        pending.await()

        assertEquals(listOf(live), screen.arrivalOptions)
        assertEquals(now - 5_000L, screen.arrivalResponseAtEpochMillis)
        assertEquals(1_000L, screen.lastArrivalPollElapsedMillis)
        assertFalse(screen.liveLoading)
    }

    @Test fun explicitTrainSelectionInvalidatesTheOldRequestEvenOnTheSamePlatform() = runBlocking {
        val second = live.copy(trainId = "K200", snapshot = live.snapshot.copy(firstArrivalAtEpochMillis = now + 300_000L))
        screen.arrivalOptions = listOf(live, second)
        refresh {
            screen.chooseSubwayArrival(second)
            listOf(live)
        }
        assertEquals(second, screen.selectedArrival)
        assertEquals(listOf(live, second), screen.arrivalOptions)
        assertNull(screen.lastArrivalPollElapsedMillis)
        assertFalse(screen.liveLoading)
    }

    @Test fun responseForAPreviousStationCannotStartTheNewStationsCooldown() = runBlocking {
        refresh {
            screen.selectedStation = station.copy(stopId = "another")
            listOf(live)
        }
        assertTrue(screen.arrivalOptions.isEmpty())
        assertNull(screen.arrivalResponseAtEpochMillis)
        assertNull(screen.lastArrivalPollElapsedMillis)
        assertFalse(screen.liveLoading)
    }

    @Test fun cancelledRequestCanBeRetriedImmediatelyWithoutForce() = runBlocking {
        val pending = async(start = CoroutineStart.UNDISPATCHED) { refresh { awaitCancellation() } }
        assertTrue(screen.liveLoading)
        pending.cancelAndJoin()
        assertFalse(screen.liveLoading)
        assertFalse(screen.arrivalRequestFailed)
        assertNull(screen.lastArrivalPollElapsedMillis)

        screen.confirmedServiceIdentity = identity
        refresh(started = 1_001L) { listOf(live) }
        assertEquals(live, screen.selectedArrival)
        assertEquals(1_001L, screen.lastArrivalPollElapsedMillis)
    }

    @Test fun successfulFetchSkipsFreshPollsWithoutMovingTheDeadline() = runBlocking {
        screen.confirmedServiceIdentity = identity
        refresh { listOf(live) }
        refresh(started = 30_999L) { throw AssertionError("Fresh station response should be reused") }
        assertEquals(live, screen.selectedArrival)
        assertEquals(1_000L, screen.lastArrivalPollElapsedMillis)
        refresh(started = 31_000L) { emptyList() }
        assertEquals(31_000L, screen.lastArrivalPollElapsedMillis)
        assertNull(screen.selectedArrival)
        assertTrue(screen.arrivalOptions.isEmpty())
    }

    @Test fun pollDelayAccountsForHttpTimeAndForRecentPollBeforeScreenReentry() {
        assertEquals(22_000L, arrivalPollDelay(10_000L, null, 18_000L))
        assertEquals(5_000L, arrivalPollDelay(34_000L, 10_000L, 35_000L))
        assertEquals(28_000L, arrivalPollDelay(40_000L, 10_000L, 42_000L))
        assertEquals(1_000L, arrivalPollDelay(40_000L, null, 74_000L))
    }
}
