package com.example.run_or_walk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.IdentityHashMap

data class LinkedSubwayTimetableEstimate(
    val arrival: OfficialSubwayArrival,
    val estimate: OfficialTimetableEstimate
)

data class SubwayTimetableAnalysis(
    val matchingArrivals: List<OfficialSubwayArrival>,
    val estimates: List<LinkedSubwayTimetableEstimate>,
    val directionVerified: Boolean,
    val message: String?,
    val stationStopId: String = "",
    val routeId: String = "",
    val requestedRoute: KakaoTransitChoice? = null
)

typealias OfficialTimetableTrainLoader = suspend (
    routeId: String,
    trainNo: String,
    serviceDate: LocalDate,
    dayType: OfficialServiceDayType,
    calendarSourceVersion: String,
    includeDecoratedTrainNumbers: Boolean
) -> OfficialTimetable?

/**
 * Realtime position matching can be inconclusive even when the published timetable
 * proves a unique direction and a future stopping service. Always try that independent
 * timetable path before reporting that no numeric arrival information is available.
 * A schedule-only result remains an estimate; it never becomes a realtime snapshot.
 */
internal suspend fun analyzeSubwayWithScheduleFallback(
    analyzer: SubwayTimetableAnalyzer,
    station: OfficialSubwayStation,
    route: KakaoTransitChoice?,
    arrivals: List<OfficialSubwayArrival>,
    nowEpochMillis: Long,
    days: List<OfficialTimetableCalendarDay>,
    selectedIdentity: OfficialBoardingIdentity? = null
): SubwayTimetableAnalysis? = withContext(Dispatchers.Default) {
    val current = days.firstOrNull() ?: return@withContext null
    suspend fun analyze(scheduleOnly: Boolean = false) = analyzer.analyze(station, route, arrivals,
        nowEpochMillis, current.serviceDate, current.dayType, current.sourceVersion,
        additionalServiceDays = days.drop(1), scheduleOnly = scheduleOnly,
        selectedDirectionId = selectedIdentity?.directionId)
    val live = try { analyze() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
    if (live != null && arrivals.isEmpty()) return@withContext live
    if (live != null && live.directionVerified && (live.estimates.isNotEmpty() ||
        live.matchingArrivals.any { it.snapshot.hasUsableOfficialEta(nowEpochMillis) })) return@withContext live
    // Incomplete live identity or timetable-candidate ambiguity must not suppress
    // verified published departure times for this boarding -> alighting segment.
    // Preserve observations that explicitly prove a train has already passed/arrived.
    val scheduled = analyze(scheduleOnly = true)
    if (!scheduled.directionVerified || scheduled.estimates.isEmpty()) return@withContext live ?: scheduled
    if (live == null) scheduled else live.copy(
        // The live rows failed direction verification. Do not promote them to
        // officially matched arrivals merely because a schedule is available.
        matchingArrivals = emptyList(), estimates = scheduled.estimates,
        directionVerified = true, message = scheduled.message)
}

/**
 * Bridges official position rows to the packaged official timetable. The loader is injectable;
 * production uses OfficialTimetableRepository, tests do not need Android or a network.
 */
class SubwayTimetableAnalyzer(
    private val loader: OfficialTimetableTrainLoader,
    private val stationLoader: OfficialTimetableTrainLoader? = null
) {
    constructor(repository: OfficialTimetableRepository) : this(
        { routeId, trainNo, serviceDate, dayType, version, decorated ->
            repository.timetableForTrain(routeId, trainNo, serviceDate, dayType, version, decorated)
        },
        { routeId, stopId, serviceDate, dayType, version, _ ->
            repository.timetableForStation(routeId, stopId, serviceDate, dayType, version)
        }
    )

    /** Station searches do not need a Kakao itinerary to turn official positions into ETA. */
    private suspend fun analyzeStation(station: OfficialSubwayStation, arrivals: List<OfficialSubwayArrival>,
        now: Long, day: OfficialTimetableCalendarDay, extraDays: List<OfficialTimetableCalendarDay>,
        policy: OfficialTimetableEstimationPolicy, scheduleOnly: Boolean, selectedDirection: String?): SubwayTimetableAnalysis {
        val tables = (listOf(day)+extraDays).mapNotNull {
            stationLoader?.invoke(station.routeId,station.stopId,it.serviceDate,it.dayType,it.sourceVersion,false)
        }.filter { it.identityAuthority == "seoul" && it.isStructurallyValid() }
        val rows = arrivals.filter { it.identity.authority == "seoul" && it.identity.stopId == station.stopId &&
            it.identity.routeId == station.routeId && (selectedDirection == null || it.identity.directionId == selectedDirection) }
        val linked = mutableListOf<LinkedSubwayTimetableEstimate>()
        val matched = mutableListOf<OfficialSubwayArrival>()
        // With no live rows, a selected official direction can still use the published schedule.
        val subjects: List<OfficialSubwayArrival?> = if (rows.isEmpty()) listOf(null) else rows
        for (row in subjects) {
            val trips = tables.flatMap { it.trips }.filter { trip ->
                trip.routeId == station.routeId && (selectedDirection == null || trip.directionId == selectedDirection) &&
                    (row == null || trip.directionId == row.identity.directionId && trainOperationMatches(row.trainType,trip.operationType))
            }
            val declared = row?.destinationName?.takeIf {
                it.isNotBlank() && timetableStationName(it) != timetableStationName(station.name)
            }
            val endpoints = if (declared != null && trips.any { trip ->
                val index = trip.stops.indexOfFirst { it.stopId == station.stopId }
                index >= 0 && trip.stops.drop(index+1).any { timetableStationName(it.stopName) == timetableStationName(declared) }
            }) listOf(declared) else trips.mapNotNull { trip ->
                val index = trip.stops.indexOfFirst { it.stopId == station.stopId }
                trip.stops.getOrNull(index+1)?.stopName?.takeIf { index >= 0 }
            }.distinct()
            val results = endpoints.map { endpoint ->
                val choice = KakaoTransitChoice(0,null,station.lineName,station.name,null,firstTransitType="SUBWAY",
                    officialBoardingStopId=station.stopId,firstLegStopNames=listOf(station.name,endpoint),alightingStopName=endpoint)
                analyze(station,choice,if (row == null) emptyList() else listOf(row),now,day.serviceDate,day.dayType,
                    day.sourceVersion,policy,extraDays,scheduleOnly)
            }
            matched += results.flatMap { it.matchingArrivals }
            val estimates = results.flatMap { it.estimates }.filter {
                (row == null || it.arrival.identity.directionId == row.identity.directionId) &&
                    (selectedDirection == null || it.arrival.identity.directionId == selectedDirection)
            }
            val positions = estimates.filter { it.estimate.source == OfficialTimetableEstimateSource.OFFICIAL_TIMETABLE_POSITION }
            val positionRanges = positions.groupBy { it.arrival.identity to (it.arrival.trainId to it.arrival.officialSlot) }
                .values.map { candidates ->
                    val first = candidates.minBy { it.estimate.earliestArrivalAtEpochMillis }
                    val numbers = candidates.flatMap { it.estimate.candidateTrainNumbers.ifEmpty { listOf(it.estimate.trainNo) } }.distinct().sorted()
                    first.copy(estimate=first.estimate.copy(
                        earliestArrivalAtEpochMillis=candidates.minOf { it.estimate.earliestArrivalAtEpochMillis },
                        latestArrivalAtEpochMillis=candidates.maxOf { it.estimate.latestArrivalAtEpochMillis },
                        validUntilEpochMillis=candidates.maxOf { it.estimate.validUntilEpochMillis },
                        candidateTrainNumbers=numbers.takeIf { it.size > 1 }.orEmpty(),
                        candidateServiceDates=candidates.flatMap { it.estimate.candidateServiceDates.ifEmpty { listOf(it.estimate.serviceDate) } }.distinct()))
                }
            linked += positionRanges.ifEmpty { estimates }
        }
        val estimates = linked.distinctBy { listOf(it.arrival.identity,it.arrival.trainId,it.arrival.officialSlot,
            it.estimate.trainNo,it.estimate.serviceDate,it.estimate.source,it.estimate.routePatternId) }
            .sortedBy { it.estimate.earliestArrivalAtEpochMillis }
        val actual = (matched + rows.filter { it.snapshot.hasUsableOfficialEta(now) }).distinct()
            .filter { it.identity.directionId in setOf("상행","하행","내선","외선") &&
                (selectedDirection == null || it.identity.directionId == selectedDirection) }
        val directions = (actual.map { it.identity.directionId } + estimates.map { it.arrival.identity.directionId }).distinct()
        return SubwayTimetableAnalysis(actual,estimates,directions.size == 1,
            if (estimates.isNotEmpty()) "공식 역·방향·정차 순서와 시간표로 도착시간을 계산했어요."
            else "이 역의 해당 운행일·방향에 사용할 공식 시간표가 없어요.",station.stopId,station.routeId,null)
    }

    suspend fun analyze(
        station: OfficialSubwayStation,
        route: KakaoTransitChoice?,
        arrivals: List<OfficialSubwayArrival>,
        nowEpochMillis: Long,
        serviceDate: LocalDate,
        dayType: OfficialServiceDayType,
        calendarSourceVersion: String,
        policy: OfficialTimetableEstimationPolicy = OfficialTimetableEstimationPolicy(),
        /** Previous service dates must also have explicit calendar evidence, especially at 24:xx. */
        additionalServiceDays: List<OfficialTimetableCalendarDay> = emptyList(),
        scheduleOnly: Boolean = false,
        selectedDirectionId: String? = null
    ): SubwayTimetableAnalysis {
        fun result(matching: List<OfficialSubwayArrival> = emptyList(),
            estimates: List<LinkedSubwayTimetableEstimate> = emptyList(),
            verified: Boolean = false, message: String?) =
            SubwayTimetableAnalysis(matching, estimates, verified, message,
                station.stopId, station.routeId, route)
        if (route == null) return analyzeStation(station,arrivals,nowEpochMillis,
            OfficialTimetableCalendarDay(serviceDate,dayType,calendarSourceVersion), additionalServiceDays,
            policy,scheduleOnly,selectedDirectionId)
        if (route.firstTransitType != "SUBWAY") {
            return result(message = "목적지나 하차역을 선택하면 공식 시간표로 진행 방향을 확인해요.")
        }
        if (resolveOfficialBoardingStation(listOf(station), route.boardingStopName, route.serviceName) == null ||
            (route.officialBoardingStopId != null && route.officialBoardingStopId != station.stopId)) {
            return result(message = "선택한 경로의 탑승역·호선과 공식 역 정보가 일치하지 않아요.")
        }
        val waypointNames = route.firstLegStopNames.map(::timetableStationName).filter(String::isNotBlank)
        val boardingName = timetableStationName(station.name)
        val endpoint = route.alightingStopName?.let(::timetableStationName)?.takeIf { it.isNotBlank() && it != boardingName }
            ?: waypointNames.lastOrNull()?.takeIf { it != boardingName }
            // Kakao sometimes returns only the next stop or omits the last stop
            // of the first leg. An explicit next stop is still a real downstream
            // direction witness; the timetable must prove its actual stop order.
            ?: route.nextStopName?.let(::timetableStationName)?.takeIf { it.isNotBlank() && it != boardingName }
        if (endpoint == null || endpoint == boardingName || !validTimetableText(calendarSourceVersion)) {
            return result(message = "첫 지하철 구간의 하차역을 확인해야 진행 방향을 판단할 수 있어요.")
        }
        val calendarDays = (listOf(OfficialTimetableCalendarDay(serviceDate, dayType, calendarSourceVersion)) +
            additionalServiceDays).distinct()
        if (calendarDays.distinctBy { it.serviceDate }.size != calendarDays.size) {
            return result(message = "운행일의 공식 요일·휴일 정보가 서로 달라 시간표를 대조할 수 없어요.")
        }
        val stationTables = mutableMapOf<OfficialTimetableCalendarDay, OfficialTimetable?>()
        suspend fun stationTable(day: OfficialTimetableCalendarDay): OfficialTimetable? {
            if (day !in stationTables) stationTables[day] = stationLoader?.invoke(station.routeId, station.stopId,
                day.serviceDate, day.dayType, day.sourceVersion, false)
            return stationTables[day]
        }
        for (day in calendarDays) stationTable(day)
        // The same station table can serve several live rows. Validate that exact
        // in-memory table once per analysis, without hashing every trip and stop.
        val validated = IdentityHashMap<OfficialTimetable, Boolean>()
        fun valid(table: OfficialTimetable) = validated.getOrPut(table) { table.isStructurallyValid() }
        // Kakao can omit intermediate stations or list transfers in a different format.
        // Use the publisher's actual boarding -> alighting calls when they prove ONE direction.
        // A missing waypoint only needs one full direction check per service day.
        val endpointDirections = mutableMapOf<OfficialTimetableCalendarDay, Set<String>>()
        fun verifiedRoutePath(trip: OfficialTimetableTrip, day: OfficialTimetableCalendarDay): Boolean {
            if (!provesBoardingPath(trip, station.stopId, endpoint, emptyList())) return false
            if (provesBoardingPath(trip, station.stopId, endpoint, waypointNames)) return true
            val directions = endpointDirections.getOrPut(day) {
                stationTables[day]?.trips.orEmpty().asSequence()
                    .filter { provesBoardingPath(it, station.stopId, endpoint, emptyList()) }
                    .map { it.directionId }.toSet()
            }
            return directions.singleOrNull() == trip.directionId
        }
        suspend fun scheduleFallback(): List<LinkedSubwayTimetableEstimate> {
            val exactPath = mutableListOf<LinkedSubwayTimetableEstimate>()
            val endpointPath = mutableListOf<LinkedSubwayTimetableEstimate>()
            for (day in calendarDays) {
                val table = stationTable(day) ?: continue
                if (!valid(table) || table.source.publishedAtEpochMillis > nowEpochMillis) continue
                for (trip in table.trips) {
                    val stop = trip.stops.singleOrNull { it.stopId == station.stopId } ?: continue
                    val at = stop.arrivalAtEpochMillis ?: stop.departureAtEpochMillis ?: continue
                    if (at <= nowEpochMillis || at - nowEpochMillis > 3_600_000L) continue
                    // The published boarding-to-alighting call sequence establishes direction.
                    // Kakao's displayed intermediate names are useful when they match, but a
                    // missing/abbreviated waypoint must not hide a published departure time.
                    if (!verifiedRoutePath(trip, day)) continue
                    if (arrivals.any { arrival -> arrival.trainId.isNotBlank() &&
                            decoratedTrainNumberMatches(arrival.trainId,trip.trainNo) &&
                            arrival.sourceReceivedAtEpochMillis?.let { nowEpochMillis-it in -60_000L..300_000L } == true &&
                            (arrival.arrivalCode in setOf("0","1","2") || positionBeyondBoarding(arrival,trip,station.stopId)) }) continue
                    val identity = OfficialBoardingIdentity("seoul", station.stopId, station.routeId,
                        trip.directionId, "schedule:${trip.routePatternId}")
                    val estimate = OfficialTimetableEstimate(identity, trip.trainNo, trip.serviceDate,
                        trip.dayType, trip.operationType, trip.routePatternId, "", stop.sequence,
                        at, at, at, 0, 0, table.source.publishedAtEpochMillis, nowEpochMillis, 0,
                        minOf(nowEpochMillis + 60_000L, at), table.source, day.sourceVersion,
                        OfficialTimetableEstimateSource.OFFICIAL_TIMETABLE_SCHEDULE)
                    // Explicit schedule record: never a reliable realtime snapshot or observed train.
                    val row = OfficialSubwayArrival(identity, trip.directionId, "${trip.stops.last().stopName}행",
                        trip.trainNo, RealtimeArrivalSnapshot(identity, 0, fetchedAtEpochMillis = 0,
                            validForMillis = 0, reliable = false, trustState = ArrivalTrustState.UNKNOWN),
                        statusMessage = estimate.label)
                    val candidate = LinkedSubwayTimetableEstimate(row, estimate)
                    endpointPath += candidate
                    if (provesBoardingPath(trip, station.stopId, endpoint, waypointNames)) exactPath += candidate
                }
            }
            // Prefer the complete provider path. If it cannot be reconciled with the
            // published stop names, use the verified endpoint path only when ONE
            // official travel direction remains. This is a timetable, not a train match.
            val selected = exactPath.ifEmpty { endpointPath }
            val sorted = selected.distinctBy { Triple(it.estimate.serviceDate, it.estimate.trainNo, it.estimate.routePatternId) }
                .sortedBy { it.estimate.earliestArrivalAtEpochMillis }
            // A branch/loop must be resolved by route waypoints, not by whichever train is first.
            return sorted.takeIf { it.map { row -> row.estimate.identity.directionId }.distinct().size == 1 }
                ?.take(6).orEmpty()
        }
        /**
         * A reported station/count plus a published call sequence can yield an ETA even
         * when TOPIS and the timetable use different train numbers. Match the route and
         * direction first, then keep the full observed-to-next-stop uncertainty window.
         * This is an estimate, never a fabricated official realtime countdown.
         */
        fun positionFallback(): List<LinkedSubwayTimetableEstimate> {
            if (scheduleOnly) return emptyList()
            val linked = mutableListOf<LinkedSubwayTimetableEstimate>()
            for (row in arrivals) {
                if (row.identity.stopId != station.stopId || row.identity.routeId != station.routeId ||
                    row.identity.authority != "seoul" || !row.identity.isComplete || row.snapshot.identity != row.identity ||
                    row.gatewayContract == SubwayGatewayContract.UNKNOWN ||
                    row.arrivalCode in setOf("0", "1", "2") ||
                    row.snapshot.hasUsableOfficialEta(nowEpochMillis)) continue
                if (row.sourceReceivedAtEpochMillis == null && row.gatewayFetchedAtEpochMillis == null) continue
                val received = row.gatewayFetchedAtEpochMillis ?: nowEpochMillis
                if (received > nowEpochMillis + 60_000L ||
                    row.sourceReceivedAtEpochMillis?.let { it > minOf(received,nowEpochMillis) + 60_000L } == true) continue
                val observed = minOf(row.sourceReceivedAtEpochMillis ?: nowEpochMillis,
                    row.gatewayFetchedAtEpochMillis ?: nowEpochMillis, nowEpochMillis)
                if (nowEpochMillis - observed !in 0L..policy.maxObservationAgeMillis) continue
                val names = listOfNotNull(row.reportedStationName,reportedTimetableStationName(row.officialArrivalMessage))
                    .filter(::validTimetableText).map(::timetableStationName).distinct()
                if (names.size > 1) continue
                val name = names.singleOrNull()
                val count = reportedTimetableStationCount(row.officialArrivalMessage)
                if (name == null && count == null) continue
                data class Candidate(val trip: OfficialTimetableTrip, val source: OfficialTimetableSource,
                    val day: OfficialTimetableCalendarDay, val first: Long, val last: Long,
                    val at: Long, val positionStopId: String)
                val candidates = mutableListOf<Candidate>()
                for (day in calendarDays) {
                    val table = stationTables[day] ?: continue
                    if (!valid(table) || table.identityAuthority != "seoul" ||
                        table.source.publishedAtEpochMillis > nowEpochMillis) continue
                    for (trip in table.trips) {
                        if (trip.routeId != station.routeId || trip.serviceDate != day.serviceDate || trip.dayType != day.dayType ||
                            trip.directionId != row.identity.directionId || !verifiedRoutePath(trip, day) ||
                            !declaredDestinationMatches(row.destinationName, trip, station.stopId) ||
                            !trainOperationMatches(row.trainType, trip.operationType)) continue
                        val targetIndex = trip.stops.indexOfFirst { it.stopId == station.stopId }
                        val positionIndex = if (name != null) trip.stops.indexOfFirst {
                            timetableStationName(it.stopName) == name
                        } else if (trip.operationType == OfficialTrainOperationType.LOCAL &&
                            row.trainType != "급행" && row.trainType != "특급") targetIndex - requireNotNull(count)
                            else -1
                        if (positionIndex !in 0 until targetIndex) continue
                        val stop = trip.stops[positionIndex]
                        val positionAt = stop.arrivalAtEpochMillis ?: stop.departureAtEpochMillis ?: continue
                        val targetAt = trip.stops[targetIndex].arrivalAtEpochMillis
                            ?: trip.stops[targetIndex].departureAtEpochMillis ?: continue
                        val nextAt = trip.stops.getOrNull(positionIndex + 1)?.arrivalAtEpochMillis
                            ?: trip.stops.getOrNull(positionIndex + 1)?.departureAtEpochMillis ?: positionAt
                        // Verify a train is actually scheduled around the received observation.
                        if (kotlin.math.abs(observed - positionAt) > 900_000L || nextAt < positionAt ||
                            targetAt <= positionAt) continue
                        val earliest = observed + (targetAt - nextAt).coerceAtLeast(0L)
                        val latest = observed + (targetAt - positionAt)
                        if (latest <= nowEpochMillis || earliest > nowEpochMillis + 3_600_000L) continue
                        candidates += Candidate(trip, table.source, day, earliest, latest, targetAt, stop.stopId)
                    }
                }
                val preferred = candidates.filter { decoratedTrainNumberMatches(row.trainId, it.trip.trainNo) }
                    .ifEmpty { candidates }
                // Do not pick an arbitrary train from a broad multi-branch/time interval.
                if (preferred.isEmpty() || preferred.map { it.trip.directionId }.distinct().size != 1 ||
                    preferred.maxOf { it.last } - preferred.minOf { it.first } > 600_000L) continue
                val base = preferred.minBy { it.first }
                val first = preferred.minOf { it.first }
                val last = preferred.maxOf { it.last }
                val trainNumbers = preferred.map { it.trip.trainNo }.distinct().sorted()
                val estimate = OfficialTimetableEstimate(row.identity,
                    trainNumbers.singleOrNull() ?: "position-slot:${row.officialSlot ?: 0}",
                    base.day.serviceDate, base.day.dayType,
                    preferred.map { it.trip.operationType }.distinct().singleOrNull() ?: OfficialTrainOperationType.OTHER,
                    preferred.map { it.trip.routePatternId }.distinct().singleOrNull() ?: "candidate-paths:${preferred.map { it.trip.routePatternId }.distinct().sorted().joinToString(",")}",
                    preferred.map { it.positionStopId }.distinct().singleOrNull().orEmpty(),
                    base.trip.stops.single { it.stopId == station.stopId }.sequence,
                    base.at, first, last, 0L, 0L, observed, minOf(nowEpochMillis,
                        row.gatewayFetchedAtEpochMillis ?: nowEpochMillis), nowEpochMillis - observed,
                    minOf(observed + policy.maxObservationAgeMillis, last), base.source,
                    base.day.sourceVersion, OfficialTimetableEstimateSource.OFFICIAL_TIMETABLE_POSITION,
                    candidateTrainNumbers = trainNumbers.takeIf { it.size > 1 }.orEmpty(),
                    originalSourceTimestampEpochMillis = row.sourceReceivedAtEpochMillis,
                    candidateServiceDates = preferred.map { it.day.serviceDate }.distinct())
                linked += LinkedSubwayTimetableEstimate(row, estimate)
            }
            return linked.sortedBy { it.estimate.earliestArrivalAtEpochMillis }.take(2)
        }
        val proofs = mutableListOf<ProvenTimetableArrival>()
        val realtimeMatches = mutableListOf<OfficialSubwayArrival>()
        for (arrival in arrivals.takeUnless { scheduleOnly }.orEmpty().distinctBy { Triple(it.identity, it.trainId, it.officialSlot) }) {
            if (arrival.identity.authority != "seoul" || arrival.identity.stopId != station.stopId ||
                arrival.identity.routeId != station.routeId || arrival.snapshot.identity != arrival.identity ||
                !arrival.identity.isComplete ||
                arrival.identity.directionId !in setOf("상행", "하행", "내선", "외선") ||
                arrival.gatewayContract == SubwayGatewayContract.UNKNOWN) continue
            val destination = arrival.destinationName ?: arrival.directionLabel.substringAfter(" · ", "")
                .takeIf { "행" in it }?.substringBefore("행")?.trim()
            val allCandidates = mutableListOf<ProvenTimetableArrival>()
            for (calendarDay in calendarDays) {
                val hasTrainNumber = validTimetableText(arrival.trainId)
                val exact = if (hasTrainNumber) loader(station.routeId, arrival.trainId, calendarDay.serviceDate,
                    calendarDay.dayType, calendarDay.sourceVersion, false)
                    else stationTable(calendarDay)
                val exactRows = exact?.trips.orEmpty().filter { it.trainNo == arrival.trainId }
                val table = if (!hasTrainNumber || exactRows.isNotEmpty()) exact else loader(station.routeId, arrival.trainId,
                    calendarDay.serviceDate, calendarDay.dayType, calendarDay.sourceVersion, true)
                if (table == null || !valid(table) || table.identityAuthority != "seoul") continue
                val candidates = table.trips.filter { trip ->
                    trip.routeId == station.routeId && trip.serviceDate == calendarDay.serviceDate &&
                        trip.dayType == calendarDay.dayType && trip.directionId == arrival.identity.directionId &&
                        (!hasTrainNumber || (if (exactRows.isNotEmpty()) trip.trainNo == arrival.trainId
                        else decoratedTrainNumberMatches(arrival.trainId, trip.trainNo))) &&
                        verifiedRoutePath(trip, calendarDay) &&
                        declaredDestinationMatches(destination, trip, station.stopId) &&
                        trainOperationMatches(arrival.trainType, trip.operationType)
                        && !positionBeyondBoarding(arrival,trip,station.stopId) && arrival.arrivalCode != "2"
                }
                allCandidates += candidates.map { ProvenTimetableArrival(arrival, table, it, calendarDay) }
            }
            // Realtime train numbers and publisher timetable numbers are not always the
            // same identity (for example, a reported 6196 may not be timetable K6196).
            // If there is no usable position estimate by number, anchor an explicitly
            // reported upstream station to actual timetable calls instead. Every candidate
            // still has to pass the route, direction, destination and timestamp checks in
            // estimatePosition; uncertainty is retained as an interval below.
            val canUsePosition = !arrival.snapshot.hasUsableOfficialEta(nowEpochMillis) &&
                arrival.arrivalCode !in setOf("0", "1", "2") &&
                arrival.gatewayContract != SubwayGatewayContract.UNKNOWN &&
                (validTimetableText(arrival.reportedStationName.orEmpty()) ||
                    reportedTimetableStationName(arrival.officialArrivalMessage) != null ||
                    reportedTimetableStationCount(arrival.officialArrivalMessage) != null) &&
                arrival.sourceReceivedAtEpochMillis?.let {
                    nowEpochMillis - it in 0L..policy.maxObservationAgeMillis
                } == true
            if (canUsePosition && allCandidates.none {
                    estimatePosition(it, station, nowEpochMillis, policy) != null
                }) {
                for (calendarDay in calendarDays) {
                    val table = stationTable(calendarDay) ?: continue
                    if (!valid(table) || table.identityAuthority != "seoul") continue
                    val stationCandidates = table.trips.asSequence().filter { trip ->
                        trip.routeId == station.routeId && trip.serviceDate == calendarDay.serviceDate &&
                            trip.dayType == calendarDay.dayType &&
                            trip.directionId == arrival.identity.directionId &&
                            verifiedRoutePath(trip, calendarDay) &&
                            declaredDestinationMatches(destination, trip, station.stopId) &&
                            trainOperationMatches(arrival.trainType, trip.operationType) &&
                            !positionBeyondBoarding(arrival, trip, station.stopId)
                    }.map { ProvenTimetableArrival(arrival, table, it, calendarDay) }
                        .filter { estimatePosition(it, station, nowEpochMillis, policy) != null }
                        .toList()
                    allCandidates += stationCandidates
                }
            }
            // A route/destination narrows a publisher-provided train record. It never turns a
            // repeated train number or unresolved branch into a choice by array order.
            proofs += allCandidates
            // A sound official ETA needs a proven destination direction, not a timetable
            // vehicle-ID match. Missing optional train numbers must not erase that ETA.
            if (allCandidates.size != 1 && arrival.snapshot.hasUsableOfficialEta(nowEpochMillis)) {
                val table = stationTable(calendarDays.first())
                if (table != null && valid(table) && table.trips.any { trip ->
                        trip.directionId == arrival.identity.directionId &&
                            verifiedRoutePath(trip, calendarDays.first()) &&
                            declaredDestinationMatches(destination, trip, station.stopId) &&
                            trainOperationMatches(arrival.trainType, trip.operationType) &&
                            !positionBeyondBoarding(arrival,trip,station.stopId)
                    }) realtimeMatches += arrival
            }
        }
        val matchingArrivals = (proofs.map { it.arrival } + realtimeMatches).distinct()
        if (matchingArrivals.isEmpty()) {
            val positioned = positionFallback()
            if (positioned.isNotEmpty()) return result(
                matching = positioned.map { it.arrival }, estimates = positioned,
                verified = true, message = positioned.first().estimate.label)
            val scheduled = scheduleFallback()
            if (scheduled.isNotEmpty()) return result(estimates = scheduled, verified = true,
                message = scheduled.first().estimate.label)
            return result(message = "공식 시간표에서 열차 번호·정차 경로·하차역을 함께 확인하지 못했어요.")
        }
        if (matchingArrivals.map { it.identity.directionId }.distinct().size != 1) {
            val scheduled = scheduleFallback()
            if (scheduled.isNotEmpty()) return result(estimates = scheduled, verified = true,
                message = scheduled.first().estimate.label)
            return result(message = "하차역에 도달하는 방향이 여러 개예요. 첫 구간의 경유역을 더 확인해 주세요.")
        }
        val estimates = proofs.groupBy { Triple(it.arrival.identity,it.arrival.trainId,it.arrival.officialSlot) }
            .values.mapNotNull { candidates ->
                val possibilities = candidates.mapNotNull { proof -> estimatePosition(proof, station, nowEpochMillis, policy) }
                    .distinctBy { listOf(it.serviceDate,it.trainNo,it.routePatternId,it.positionStopId) }
                if (possibilities.isEmpty()) return@mapNotNull null
                val first = possibilities.minBy { it.earliestArrivalAtEpochMillis }
                val arrival = candidates.first().arrival
                val names = possibilities.map { it.trainNo }.distinct().sorted()
                val paths = possibilities.map { it.routePatternId }.distinct().sorted()
                val combined = first.copy(
                    trainNo = if (names.size > 1)
                        "position-slot:${arrival.officialSlot}:${arrival.sourceReceivedAtEpochMillis}" else first.trainNo,
                    routePatternId = paths.singleOrNull() ?: "candidate-paths:${paths.joinToString(",")}",
                    operationType = possibilities.map { it.operationType }.distinct().singleOrNull() ?: OfficialTrainOperationType.OTHER,
                    positionStopId = possibilities.map { it.positionStopId }.distinct().singleOrNull().orEmpty(),
                    earliestArrivalAtEpochMillis = possibilities.minOf { it.earliestArrivalAtEpochMillis },
                    latestArrivalAtEpochMillis = possibilities.maxOf { it.latestArrivalAtEpochMillis },
                    validUntilEpochMillis = possibilities.maxOf { it.validUntilEpochMillis },
                    minimumObservedDelayMillis = possibilities.minOf { it.minimumObservedDelayMillis },
                    maximumObservedDelayMillis = possibilities.maxOf { it.maximumObservedDelayMillis },
                    candidateTrainNumbers = if (possibilities.size > 1) names else emptyList(),
                    candidateServiceDates = possibilities.map { it.serviceDate }.distinct().sorted())
                LinkedSubwayTimetableEstimate(arrival, combined)
            }.sortedBy { it.estimate.earliestArrivalAtEpochMillis }
        val message = when {
            estimates.isNotEmpty() -> estimates.first().estimate.label
            proofs.any { it.arrival.arrivalCode == "2" } -> "해당 열차는 탑승역을 출발했어요. 다음 열차 정보를 기다려 주세요."
            proofs.any { it.arrival.arrivalCode in setOf("0", "1") } -> "열차가 탑승역에 진입·도착 중이에요. 걷기 시간으로 탑승을 판단하지 않아요."
            else -> "진행 방향은 확인했어요. 현재 열차 위치와 시간표를 대조할 수 있는 관측을 기다려요."
        }
        val selectedEstimates = estimates.ifEmpty { positionFallback() }.ifEmpty { scheduleFallback() }
        return result(matchingArrivals, selectedEstimates, true,
            selectedEstimates.firstOrNull()?.estimate?.label ?: message)
    }
}

private data class ProvenTimetableArrival(
    val arrival: OfficialSubwayArrival,
    val table: OfficialTimetable,
    val trip: OfficialTimetableTrip,
    val day: OfficialTimetableCalendarDay
)

/** A complete named-position message is accepted; the bracketed count is never used as time. */
internal fun reportedTimetableStationName(message: String): String? =
    Regex("^(?:\\[)?[0-9]+(?:])?\\s*번째\\s*전역\\s*\\(([^()\\r\\n]+)\\)$").matchEntire(message.trim())
        ?.groupValues?.get(1)?.trim()?.takeIf(::validTimetableText)

private val stationWhitespace = Regex("\\s+")
private val stationAnnotation = Regex("\\([^()]*\\)")
private val trainNumberPattern = Regex("^(?:[KS])?([0-9]+)$")

private fun timetableStationName(value: String): String {
    val compact = if (value.any(Char::isWhitespace)) value.trim().replace(stationWhitespace, "") else value
    val name = (if ('(' in compact) compact.replace(stationAnnotation, "") else compact).removeSuffix("역")
    return when (name) { "서울" -> "서울"; "이수" -> "총신대입구"; else -> name }
}

private fun provesBoardingPath(trip: OfficialTimetableTrip, boardingId: String,
    endpoint: String, waypointNames: List<String>): Boolean {
    val boarding = trip.stops.withIndex().singleOrNull { it.value.stopId == boardingId } ?: return false
    val destination = trip.stops.withIndex().singleOrNull {
        timetableStationName(it.value.stopName) == endpoint
    } ?: return false
    if (destination.index <= boarding.index) return false
    if (waypointNames.isEmpty()) return true
    var previous = boarding.index - 1
    for (name in waypointNames) {
        val index = (boarding.index..destination.index).singleOrNull {
            timetableStationName(trip.stops[it].stopName) == name
        } ?: return false
        if (index <= previous) return false
        previous = index
    }
    return true
}

private fun declaredDestinationMatches(destination: String?, trip: OfficialTimetableTrip,
    boardingStopId: String): Boolean {
    if (destination.isNullOrBlank()) return true
    val boardingIndex = trip.stops.indexOfFirst { it.stopId == boardingStopId }
    if (boardingIndex < 0) return false
    val destinationName = timetableStationName(destination.removeSuffix("행"))
    // TOPIS can describe a train as a short-turn ending at an intermediate station
    // while the published base timetable lists its longer service. The common
    // upstream path remains usable, but only if this destination is AFTER boarding.
    return trip.stops.drop(boardingIndex + 1).any {
        timetableStationName(it.stopName) == destinationName
    }
}

private fun trainOperationMatches(trainType: String?, operation: OfficialTrainOperationType): Boolean = when (trainType) {
    "일반" -> operation !in setOf(OfficialTrainOperationType.EXPRESS, OfficialTrainOperationType.RAPID)
    "급행", "특급" -> operation != OfficialTrainOperationType.LOCAL
    else -> true
}

/** Explicit decoration grammar, followed by unique official path/destination matching above. */
private fun decoratedTrainNumberMatches(realtime: String, scheduled: String): Boolean {
    val liveDigits = trainNumberPattern.matchEntire(realtime)?.groupValues?.get(1) ?: return false
    val scheduleDigits = trainNumberPattern.matchEntire(scheduled)?.groupValues?.get(1) ?: return false
    return liveDigits.trimStart('0').ifEmpty { "0" } == scheduleDigits.trimStart('0').ifEmpty { "0" }
}

/** Named positions take priority. A station count resolves an actual call sequence, never a fixed minutes-per-stop value. */
internal fun reportedTimetableStationCount(message: String): Int? =
    Regex("(?:\\[)?([0-9]{1,3})(?:])?번째\\s*전역").find(message.trim())?.groupValues?.get(1)
        ?.toIntOrNull()?.takeIf { it in 1..100 }

private fun positionBeyondBoarding(arrival: OfficialSubwayArrival, trip: OfficialTimetableTrip, boardingId: String): Boolean {
    val target = trip.stops.withIndex().singleOrNull { it.value.stopId == boardingId } ?: return false
    val names = listOfNotNull(arrival.reportedStationName, reportedTimetableStationName(arrival.officialArrivalMessage))
        .map(::timetableStationName)
    return trip.stops.withIndex().filter { timetableStationName(it.value.stopName) in names }
        .singleOrNull()?.let { it.index > target.index } == true
}

private fun estimatePosition(proof: ProvenTimetableArrival, station: OfficialSubwayStation,
    now: Long, policy: OfficialTimetableEstimationPolicy): OfficialTimetableEstimate? {
    val arrival = proof.arrival
    if (arrival.arrivalCode in setOf("0", "1", "2")) return null
    val trip = proof.trip
    val target = trip.stops.withIndex().singleOrNull { it.value.stopId == station.stopId } ?: return null
    val names = listOfNotNull(arrival.reportedStationName, reportedTimetableStationName(arrival.officialArrivalMessage))
        .filter(::validTimetableText).map(::timetableStationName).distinct()
    if (names.size > 1) return null // Conflicting provider positions cannot identify one train.
    val position = if (names.isNotEmpty()) {
        // A publisher-supplied station name is evidence, not a hint. Never ignore a
        // conflicting named station and manufacture a different position from [N] stops.
        trip.stops.withIndex().singleOrNull {
            timetableStationName(it.value.stopName) in names && it.index < target.index
        }?.value ?: return null
    } else {
        if (trip.operationType != OfficialTrainOperationType.LOCAL && arrival.trainType != "일반") return null
        val count = reportedTimetableStationCount(arrival.officialArrivalMessage) ?: return null
        trip.stops.getOrNull(target.index-count) ?: return null
    }
    val original = arrival.sourceReceivedAtEpochMillis ?: return null
    val received = arrival.gatewayFetchedAtEpochMillis ?: return null
    if (original > received+60_000L || received > now+60_000L) return null
    val source = minOf(original,received,now)
    val receivedBasis = minOf(received,now)
    val contextualTrip = trip.copy(serviceVariant = arrival.identity.serviceVariant)
    val table = proof.table.copy(trips = listOf(contextualTrip))
    val observation = OfficialTrainPositionObservation("seoul", trip.trainNo, proof.day.serviceDate,
        proof.day.dayType, station.routeId, arrival.identity.directionId,arrival.identity.serviceVariant,
        position.stopId,position.stopName,OfficialTrainPositionKind.POSITION_REPORTED,source,receivedBasis,trip.routePatternId)
    return (estimateOfficialTimetableArrival(table,observation,arrival.identity,now,policy)
        as? OfficialTimetableEstimateResult.Estimated)?.estimate?.copy(originalSourceTimestampEpochMillis = original)
}
