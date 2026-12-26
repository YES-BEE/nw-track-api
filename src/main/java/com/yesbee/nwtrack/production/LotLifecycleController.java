package com.yesbee.nwtrack.production;
import com.yesbee.nwtrack.shared.ActorResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.util.*;
@RestController @RequestMapping("/api/v1/lots/{id}")
public class LotLifecycleController {
    private final LotLifecycleService service;private final ProductionController production;private final ActorResolver actors;
    public LotLifecycleController(LotLifecycleService service,ProductionController production,ActorResolver actors){this.service=service;this.production=production;this.actors=actors;}
    @GetMapping("/administration") public Map<String,Object> administration(@PathVariable UUID id){return service.administration(id);}
    @PostMapping("/confirm-removal") public Map<String,Object> removal(@PathVariable UUID id,@Valid @RequestBody Removal r,@AuthenticationPrincipal Jwt jwt){service.confirmRemoval(id,r.resourceIds(),r.version(),r.reason(),actors.id(jwt));return production.lot(id);}
    @PostMapping("/resume-production") public Map<String,Object> resume(@PathVariable UUID id,@Valid @RequestBody Resume r,@AuthenticationPrincipal Jwt jwt){service.resume(id,r.version(),r.styleVersion(),r.quantity(),r.confirmed(),r.reason(),actors.id(jwt));return production.lot(id);}
    public record Removal(@NotEmpty List<@NotNull UUID> resourceIds,@NotNull @Min(0) Long version,@NotBlank @Size(max=500) String reason){}
    public record Resume(@NotNull @Min(0) Long version,@NotNull @Min(0) Long styleVersion,@Positive BigDecimal quantity,@NotNull @AssertTrue Boolean confirmed,@NotBlank @Size(max=500) String reason){}
}
