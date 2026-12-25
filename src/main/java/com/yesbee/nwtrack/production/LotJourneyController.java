package com.yesbee.nwtrack.production;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/v1/lots")
public class LotJourneyController {
 private final LotJourneyService service;
 public LotJourneyController(LotJourneyService service){this.service=service;}
 @GetMapping("/{id}/journey") public LotJourneyService.Journey journey(@PathVariable UUID id){return service.journey(id);}
}
