package com.yesbee.nwtrack.dashboard;

import com.yesbee.nwtrack.shared.ApiPage;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Public contracts for the station display. Quantities and lot counts are distinct. */
public final class StationDisplay {
    private StationDisplay() {}

    public enum Queue { INCOMING, CURRENT, READY_TO_DISPATCH }
    public record Station(UUID id, String code, String name) {}
    public record StyleScope(UUID styleId, String styleNumber, String productReference, String label) {}
    public record UnitTotal(String quantityUnit, BigDecimal targetQuantity, BigDecimal completedQuantity, BigDecimal skippedQuantity, BigDecimal pendingQuantity) {}
    public record Summary(BigDecimal targetQuantity, BigDecimal completedQuantity, BigDecimal skippedQuantity,
                          BigDecimal pendingQuantity, long unknownQuantityLotCount, long inProcessLotCount,
                          long delayedLotCount, List<UnitTotal> quantityTotals) {}
    public record Location(String type, UUID id, String code, String name) {}
    public record Machine(UUID id, String name) {}
    public record Process(UUID executionId, UUID processId, String code, String name, String status) {}
    public record Timing(Long plannedDurationSeconds, Long activeElapsedSeconds, Long delaySeconds,
                         BigDecimal elapsedPlannedPercent, Long waitingSeconds) {}
    public record Lot(UUID lotId, UUID visitId, String lotNumber, UUID styleId, String styleNumber,
                      BigDecimal quantity, String quantityUnit, String lotStatus, Queue queue, String workStatus, String stationOutcome,
                      Location location, Process process, List<Machine> activeMachines,
                      Station previousStation, Station nextStation, Timing timing, OffsetDateTime etaAt) {}
    public record DelayedLot(UUID lotId, String lotNumber, long delaySeconds) {}
    public record Alerts(long delayedLotCount, List<DelayedLot> delayedLots, boolean truncated) {}
    public record Queues(ApiPage<Lot> incoming, ApiPage<Lot> current, ApiPage<Lot> readyToDispatch) {}
    public record Overview(Station station, StyleScope scope, Summary summary, Alerts alerts,
                           Queues queues, OffsetDateTime snapshotAt, int refreshIntervalSeconds) {}
}
