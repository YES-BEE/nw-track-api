package com.yesbee.nwtrack.dashboard;

import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/displays/stations/{stationId}")
@PreAuthorize("isAuthenticated()")
@Tag(name = "Station displays", description = "Station quantities, independent queues and delay alerts")
public class StationDisplayController {
    private final StationDisplayService service;

    public StationDisplayController(StationDisplayService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    @Operation(summary = "Station overview", description = "All-time effective-route quantities, delay alerts and the first four lots of each queue in one consistent snapshot. Optional style filter applies to every section.")
    public StationDisplay.Overview overview(@PathVariable UUID stationId, @RequestParam(required = false) UUID styleId) {
        return service.overview(stationId, styleId);
    }

    @GetMapping("/lots")
    @Operation(summary = "Page a station queue", description = "Required queue: INCOMING, CURRENT or READY_TO_DISPATCH. Optional delayed=true selects only delayed current work. Search matches lot/style numbers literally. Counts cover all matches.")
    public ApiPage<StationDisplay.Lot> lots(@PathVariable UUID stationId, @RequestParam StationDisplay.Queue queue,
            @RequestParam(required = false) UUID styleId, @RequestParam(defaultValue = "false") boolean delayed) {
        return service.lots(stationId, styleId, queue, delayed, Pages.options());
    }
}
