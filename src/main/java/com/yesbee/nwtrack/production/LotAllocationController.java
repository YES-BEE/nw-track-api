package com.yesbee.nwtrack.production;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/v1/lot-allocations")
public class LotAllocationController {
 private final LotAllocationService service;
 public LotAllocationController(LotAllocationService service){this.service=service;}
 @PostMapping("/preview") public LotAllocationService.Preview preview(@RequestBody LotAllocationService.Request request){return service.preview(request);}
}
