package com.yesbee.nwtrack.notification;

import com.yesbee.nwtrack.shared.ActorResolver;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/notification-delivery")
@PreAuthorize("hasAnyRole('NW','ADMIN_IT')")
public class NotificationRecoveryController {
    private final JdbcTemplate jdbc;
    private final NotificationRetryWorker worker;
    private final ActorResolver actors;

    public NotificationRecoveryController(JdbcTemplate jdbc, NotificationRetryWorker worker, ActorResolver actors) {
        this.jdbc = jdbc;
        this.worker = worker;
        this.actors = actors;
    }

    @GetMapping("/{queue}/failures")
    public ApiPage<Map<String, Object>> failures(@PathVariable NotificationRetryWorker.Queue queue) {
        String table = switch (queue) { case OUTBOX -> "outbox_events"; case DELIVERY -> "notification_deliveries"; };
        return Pages.query(jdbc, "select id,event_type,attempt_count,last_error,failed_at from " + table
                + " where failed_at is not null order by failed_at,id");
    }

    @PostMapping("/{queue}/{id}/retry")
    public Map<String, Object> retry(@PathVariable NotificationRetryWorker.Queue queue, @PathVariable UUID id,
            @Valid @RequestBody RetryRequest request, @AuthenticationPrincipal Jwt jwt) {
        worker.requeue(queue, id, actors.id(jwt), request.reason());
        return Map.of("id", id, "status", "QUEUED");
    }

    public record RetryRequest(@NotBlank @Size(max = 500) String reason) {}
}
