package com.example.run_or_walk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BusCandidateConcurrencyTest {
    private val point = MapPoint(127.0, 37.0)
    private val choice = KakaoTransitChoice(600, 0, "5100", "대학", point,
        firstTransitType = "BUS", alightingStopName = "시청")
    private val stops = (1..3).map { GyeonggiNearbyStop("20000000$it", "대학", point, 0.0) }
    private val route = GyeonggiStopRoute("200100001", "5100", "2", "시청")

    @Test fun candidateLookupsOverlapButOnlyTwoAtOnceAndKeepInputOrder() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<Int>()
        val bothStarted = CompletableDeferred<Unit>()
        val result = async {
            listOf(1, 2, 3).mapBusCandidates { index ->
                started += index
                if (started.size == 2) bothStarted.complete(Unit)
                release.await()
                index * 10
            }
        }
        withTimeout(2_000) { bothStarted.await() }
        assertEquals(setOf(1, 2), started.toSet())
        release.complete(Unit)
        assertEquals(listOf(10, 20, 30), result.await())
    }

    @Test fun failedCandidateCannotCreateAUniqueMatchOrStartTheThirdRequest() = runBlocking {
        val limited = GyeonggiApiException("limit", 429, "IP_RATE_LIMITED", 1_800_000_000_000L)
        val requested = mutableListOf<String>()
        val failure = runCatching {
            matchGyeonggiCandidates(choice, stops) { id ->
                requested += id
                if (id == stops[1].stationId) throw limited
                listOf(route)
            }
        }.exceptionOrNull()
        assertSame(limited, failure)
        assertEquals(stops.take(2).map { it.stationId }.toSet(), requested.toSet())
    }

    @Test fun gbisWaitsForBothSidesAndRefusesOversizedCandidateSets() = runBlocking {
        val secondStarted = CompletableDeferred<Unit>()
        val ambiguous = withTimeout(2_000) {
            matchGyeonggiCandidates(choice, stops.take(2)) { id ->
                if (id == stops.first().stationId) secondStarted.await() else secondStarted.complete(Unit)
                listOf(route)
            }
        }
        assertNull(ambiguous)
        assertNull(matchGyeonggiCandidates(choice, stops + stops.first().copy(stationId = "200000004")) {
            error("No lookup is allowed for more than three candidates")
        })
    }

    @Test fun changingSelectionsCancelsBothRequestsAndDoesNotStartAnother() = runBlocking {
        var started = 0
        var stopped = 0
        val bothStarted = CompletableDeferred<Unit>()
        val task = async {
            matchGyeonggiCandidates(choice, stops) {
                if (++started == 2) bothStarted.complete(Unit)
                try { awaitCancellation() } finally { stopped++ }
            }
        }
        withTimeout(2_000) { bothStarted.await() }
        task.cancelAndJoin()
        assertEquals(2, started)
        assertEquals(2, stopped)
    }

    @Test fun seoulDirectionRecoveryChecksBothStopsBeforeChoosingDownstreamOrder() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val bus = OfficialSeoulBusRoute("100900121", "100900008", "5100", "13", "시청", "2")
        val repository = SeoulBusRepository("https://example.test", "", transport = { url ->
            val header = """"provider":"seoul-bus","fetchedAt":"2026-10-29T01:00:00Z""""
            when {
                "/bus/route-stops?" in url -> throw SeoulBusApiException("unavailable",
                    SeoulBusFailure.ACCESS_DENIED, serverCode = "BUS_UPSTREAM_KEY_REJECTED")
                "/bus/stops?" in url -> """{$header,"stops":[
                    {"stopId":"100000777","arsId":"01077","name":"시청","x":127,"y":37},
                    {"stopId":"100000778","arsId":"01078","name":"시청","x":127,"y":37}]}"""
                else -> {
                    val id = url.substringAfter("stopId=").substringBefore('&')
                    val order = if (id == "100000777") {
                        first.complete(Unit); second.await(); 12
                    } else {
                        second.complete(Unit); first.await(); 14
                    }
                    """{$header,"stopId":"$id","routes":[{"routeId":"100900008","name":"5100","stopOrder":"$order","routeType":"2"}]}"""
                }
            }
        })
        assertTrue(withTimeout(2_000) { verifySeoulBusBoardingDirection(repository, bus, choice) })
    }
}
