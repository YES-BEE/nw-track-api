package com.yesbee.nwtrack.dashboard;

import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.yesbee.nwtrack.dashboard.StationDisplay.*;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class StationDisplayService {
    private static final Pages.Options INITIAL_PAGE = new Pages.Options(0, 4, "");
    private final StationDisplayRepository repository;

    public StationDisplayService(StationDisplayRepository repository) {
        this.repository = repository;
    }

    public Overview overview(UUID stationId, UUID styleId) {
        Station station = repository.station(stationId);
        StyleScope scope = repository.scope(styleId);
        var snapshot = repository.snapshot();
        Summary summary = repository.summary(stationId, styleId, snapshot);
        var queues = new Queues(
                repository.lots(stationId, styleId, Queue.INCOMING, false, INITIAL_PAGE, snapshot),
                repository.lots(stationId, styleId, Queue.CURRENT, false, INITIAL_PAGE, snapshot),
                repository.lots(stationId, styleId, Queue.READY_TO_DISPATCH, false, INITIAL_PAGE, snapshot));
        return new Overview(station, scope, summary,
                repository.alerts(stationId, styleId, snapshot, summary.delayedLotCount()), queues, snapshot, 5);
    }

    public ApiPage<Lot> lots(UUID stationId, UUID styleId, Queue queue, boolean delayed, Pages.Options options) {
        repository.station(stationId);
        repository.scope(styleId);
        return repository.lots(stationId, styleId, queue, delayed, options, repository.snapshot());
    }
}
