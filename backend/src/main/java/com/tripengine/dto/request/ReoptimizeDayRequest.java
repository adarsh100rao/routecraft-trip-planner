package com.tripengine.dto.request;

import com.tripengine.domain.enums.TripPace;

import java.util.List;
import java.util.UUID;

public record ReoptimizeDayRequest(
        List<UUID> excludePoiIds,
        List<UUID> lockedStopIds,
        Integer dayBudgetOverride,
        TripPace paceOverride
) {
    public ReoptimizeDayRequest(List<UUID> excludePoiIds, List<UUID> lockedStopIds, Integer dayBudgetOverride) {
        this(excludePoiIds, lockedStopIds, dayBudgetOverride, null);
    }
}
