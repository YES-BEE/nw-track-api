package com.yesbee.nwtrack.storage;

import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.shared.ActorResolver;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.storage.StorageUnitRepository.StorageUnitView;
import com.yesbee.nwtrack.storage.StorageUnitService.UnitCommand;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/storage-units", "/api/v1/storage-locations"})
@PreAuthorize("isAuthenticated()")
public class StorageUnitController {
    private final StorageUnitRepository repository;
    private final StorageUnitService service;
    private final ActorResolver actors;
    private final AccessPolicy access;

    public StorageUnitController(StorageUnitRepository repository, StorageUnitService service,
                                 ActorResolver actors, AccessPolicy access) {
        this.repository = repository;
        this.service = service;
        this.actors = actors;
        this.access = access;
    }

    @GetMapping
    public ApiPage<StorageUnitView> list() { return repository.list(); }

    @GetMapping("/{id}")
    public StorageUnitView get(@PathVariable UUID id) { return repository.get(id); }

    @PostMapping
    public StorageUnitView create(@Valid @RequestBody UnitCommand command, @AuthenticationPrincipal Jwt jwt) {
        return repository.get(service.save(null, command, actors.id(jwt)));
    }

    @PutMapping("/{id}")
    public StorageUnitView update(@PathVariable UUID id, @Valid @RequestBody UnitCommand command,
                                  @AuthenticationPrincipal Jwt jwt) {
        return repository.get(service.save(id, command, actors.id(jwt)));
    }

    @PatchMapping("/{id}/status")
    public StorageUnitView status(@PathVariable UUID id, @Valid @RequestBody UnitStatus command) {
        service.status(id, command.active());
        return repository.get(id);
    }

    @DeleteMapping("/{id}")
    public StorageUnitView delete(@PathVariable UUID id) {
        service.status(id, false);
        return repository.get(id);
    }

    @GetMapping("/{id}/occupancies")
    public ApiPage<Map<String, Object>> occupancies(@PathVariable UUID id) {
        return repository.occupancies(id, access.lotPredicate("l.id"));
    }

    public record UnitStatus(@NotNull Boolean active) {}
}
