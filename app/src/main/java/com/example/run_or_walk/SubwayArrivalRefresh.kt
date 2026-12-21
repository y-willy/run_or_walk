package com.example.run_or_walk

import kotlinx.coroutines.CancellationException

/** Poll from the request start, including a request already made before screen re-entry. */
internal fun arrivalPollDelay(started: Long, previous: Long?, elapsed: Long): Long {
    val anchor = previous?.takeIf { started - it in 0L until 30_000L } ?: started
    return (30_000L - (elapsed - anchor)).coerceAtLeast(1_000L)
}

/** A station response belongs to the selection that requested it. A timetable result can
 * change the suggested train while HTTP is pending without changing that selection.
 */
internal suspend fun JourneyScreenState.refreshStationArrivals(
    station: OfficialSubwayStation, place: JourneyPlace, started: Long, force: Boolean,
    now: () -> Long, stillActive: () -> Boolean,
    fetch: suspend (OfficialSubwayStation) -> List<OfficialSubwayArrival>
) {
    if (!force && lastArrivalPollElapsedMillis?.let { started - it in 0L until 30_000L } == true) return
    val generation = beginLiveRequest()
    fun active() = acceptsLiveResponse(generation) && selectedStation == station && boarding == place && stillActive()
    try {
        val rows = fetch(station)
        if (!active()) return
        val at = now()
        lastArrivalPollElapsedMillis = started
        arrivalOptions = rows
        arrivalResponseAtEpochMillis = rows.mapNotNull {
            it.gatewayFetchedAtEpochMillis ?: it.snapshot.receivedAtEpochMillis
        }.maxOrNull() ?: at
        liveRetryAtEpochMillis = null
        arrivalRequestFailed = false

        val binding = confirmedServiceIdentity
        val choice = subwayChoice
        val refreshed = when {
            choice != null -> rows.firstOrNull(choice::matches)
            binding != null -> chooseMatchingSubwayArrival(binding, rows, at)
            else -> chooseMatchingSubwayArrival(resolveAutomaticSubwayIdentity(subwayDirectionRoute, rows, at), rows, at)
        }
        if (refreshed != null) {
            selectedArrival = refreshed
            liveError = null
            if (binding == null) {
                confirmedServiceIdentity = refreshed.identity
                detailsExpanded = false
                status = "승차역·호선·방향이 유일하게 일치해 실시간 차량을 연결했어요."
            }
        } else {
            // An empty response may arrive after the offline analysis. Empty -> empty
            // won't restart the Compose analysis, so keep a current independent schedule.
            val schedule = timetableAnalysis?.takeIf {
                choice == null && rows.isEmpty() && it.stationStopId == station.stopId &&
                    it.routeId == station.routeId && it.requestedRoute == subwayDirectionRoute &&
                    it.matchingArrivals.isEmpty() &&
                    it.estimates.all { row -> row.estimate.source == OfficialTimetableEstimateSource.OFFICIAL_TIMETABLE_SCHEDULE }
            }?.let { selectTimetableEvidence(it, at) }
            if (schedule != null && schedule.identity == binding) {
                selectedArrival = timetableAnalysis?.estimates?.firstOrNull { it.estimate == schedule.first }?.arrival
                liveError = null
                return
            }
            if (binding != null || rows.isEmpty()) clearMissingSubwayArrival()
            liveError = when {
                rows.isEmpty() -> "도착 예정 차량이 없어요."
                else -> subwayArrivalDiagnosticSummary(rows, at)
                    ?: if (binding != null) "선택한 방향의 열차 정보가 없어요. 다른 방향을 확인하거나 다음 갱신을 기다려 주세요." else null
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (active()) {
            arrivalRequestFailed = true
            liveRetryAtEpochMillis = (error as? SeoulSubwayApiException)?.retryAfterEpochMillis
            liveError = (error as? SeoulSubwayApiException)?.message
                ?: "실시간 도착정보를 가져오지 못했어요. 네트워크 연결을 확인해 주세요."
        }
    } finally {
        if (acceptsLiveResponse(generation)) liveLoading = false
    }
}
