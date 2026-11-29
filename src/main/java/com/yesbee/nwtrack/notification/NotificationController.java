package com.yesbee.nwtrack.notification;

import com.yesbee.nwtrack.shared.ActorResolver;
import com.yesbee.nwtrack.shared.ApiPage;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.util.MultiValueMap;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/notifications")
@Tag(name = "Notifications")
public class NotificationController {
    private final NotificationService notifications;
    private final ActorResolver actors;

    public NotificationController(NotificationService notifications, ActorResolver actors) {
        this.notifications = notifications;
        this.actors = actors;
    }

    @GetMapping
    @Parameter(name = "status", in = ParameterIn.QUERY, description = "Optional exact lot statuses, repeated or comma-separated. Case-sensitive; blank and invalid values return 400.", schema = @Schema(type = "string", example = "READY,DISPATCHED"))
    public ApiPage<Map<String, Object>> mine(@AuthenticationPrincipal Jwt jwt,
            @Parameter(hidden = true) @RequestParam MultiValueMap<String, String> parameters) {
        return notifications.mine(actors.id(jwt), parameters.get("status"));
    }
}
