package com.example.run_or_walk

import org.junit.Assert.*
import org.junit.Test

class MonitoredSubwayGuidanceTest {
    private val now = 1_800_000_000_000L
    private val origin = MapPoint(127.05, 37.24)
    private val end = origin.copy(y = origin.y + 220 / 111195.0)
    private val station = OfficialSubwayStation("1075075241", "1075", "망포", "수인분당선")
    private val platform = OfficialBoardingIdentity("seoul", station.stopId, station.routeId, "하행", "schedule:local")
    private val settings = JourneySettings(useProviderWalkingTime = true, bufferSeconds = 30)
    private val request = JourneyMonitoringRequest(station.name, end, platform, station, settings = settings)
    private val walk = GuidanceWalkingRoute(origin, end, platform, 120, now, 120_000, 248)
    private val fix = GuidanceLocation(origin, 3.0, now, 1.22, 0.2)
    private fun eta(id: OfficialBoardingIdentity, seconds: Long) =
        RealtimeArrivalSnapshot(id, now + seconds * 1000, fetchedAtEpochMillis = now, validForMillis = 60_000)

    @Test fun samePlatformPollAndGpsUpdatesKeepScreenAndNotificationInSync() {
        val path = KakaoWalkingRoute(248, 120, listOf(origin, end), origin, end)
        val tracker = WalkingRouteTracker(origin, path, now)
        tracker.update(fix, now)
        var live = LiveWalkingEvidence(fix, walk, 248, 120, path.points, now)
        for ((seconds, destination, arrival) in listOf(
            Triple(4L, "인천행", 120L), Triple(8L, "고색행", 320L), Triple(12L, "인천행", 45L)
        )) {
            val time = now + seconds * 1000
            val sample = fix.copy(point = origin.copy(y = origin.y + seconds * 1.22 / 111195.0),
                observedAtEpochMillis = time)
            live = updateLiveWalkingEvidence(live, tracker, sample, request.identity, end, settings, null, time, false)
            val train = platform.copy(serviceVariant = destination)
            val snapshot = eta(train, arrival)
            val state = monitoringStateWithSettings(JourneyMonitoringState(true, request,
                location = live.location, walkingRoute = live.walking, arrivals = snapshot,
                walkingDistanceMeters = live.distanceMeters, providerWalkingSeconds = live.providerSeconds),
                request, time, true)
            val route = requireNotNull(state.walkingRoute)
            assertEquals(WalkRoute(248, 120), route.displayMetrics(state.location, end, time))
            assertEquals(now, route.fetchedAtEpochMillis)
            assertEquals(platform, route.boardingIdentity)
            val screen = calculateMovementGuidance(AutoGuidanceInput(state.location,
                GuidanceBoarding(train, end, true), route, snapshot, true), time, settings)
            val expected = when (arrival) {
                120L -> AutoGuidanceStatus.FAST_WALK
                320L -> AutoGuidanceStatus.WALK
                else -> AutoGuidanceStatus.NEXT_VEHICLE
            }
            assertEquals(screen.unknownReason.toString(), expected, screen.status)
            assertEquals(screen, state.assessment)
            assertEquals(movementGuidanceTitle(screen, time), monitoringGuidanceHeadline(state, time))
        }
    }

    @Test fun serviceNeverRelabelsWalkingEvidenceForAnotherPlatform() {
        for (other in listOf(platform.copy(stopId = "other"), platform.copy(routeId = "other"),
            platform.copy(directionId = "상행"), platform.copy(authority = "GBIS"))) {
            val state = JourneyMonitoringState(true, request, location = fix,
                walkingRoute = walk.copy(boardingIdentity = other), walkingDistanceMeters = 248,
                providerWalkingSeconds = 120, arrivals = eta(platform, 120))
            assertEquals(AutoGuidanceUnknownReason.WALKING_MISMATCH,
                monitoringStateWithSettings(state, request, now, true).assessment!!.unknownReason)
        }
    }

    @Test fun variantChangeCannotRenewAStaleWalkOrReplaceAnExactArrival() {
        val train = platform.copy(serviceVariant = "인천행")
        val input = AutoGuidanceInput(fix, GuidanceBoarding(train, end, true), walk, eta(platform, 120), true)
        assertEquals(AutoGuidanceUnknownReason.ARRIVAL_MISMATCH, calculateAutoGuidance(input, now).unknownReason)
        assertEquals(AutoGuidanceUnknownReason.WALKING_STALE, calculateAutoGuidance(
            input.copy(walkingRoute = walk.copy(fetchedAtEpochMillis = now - 120_001), arrivals = eta(train, 120)), now).unknownReason)
        val bus = platform.copy(authority = "seoul-bus")
        assertEquals(AutoGuidanceUnknownReason.WALKING_MISMATCH, calculateAutoGuidance(
            input.copy(boarding = GuidanceBoarding(bus, end, true), arrivals = eta(bus, 120),
                walkingRoute = walk.copy(boardingIdentity = bus.copy(serviceVariant = "other"))), now).unknownReason)
    }
}
