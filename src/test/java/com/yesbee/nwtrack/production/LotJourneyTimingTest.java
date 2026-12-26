package com.yesbee.nwtrack.production;
import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
class LotJourneyTimingTest {
 private final OffsetDateTime start=OffsetDateTime.parse("2026-01-01T00:00:00Z");
 private LotJourneyService.Event event(String type,int seconds){return new LotJourneyService.Event(type+seconds,type,start.plusSeconds(seconds),"Operator",null,null,null,null,null,null,null,null,Map.of());}
 @Test void intervalsDoNotOverlapAndProcessingExcludesPauses(){var events=List.of(event("PRODUCTION_RELEASED",0),event("TROLLEY_LINKED",10),event("REQUESTED",20),event("ACCEPTED",40),event("ARRIVED",50),event("STORAGE_IN",60),event("STORAGE_OUT",90),event("PROCESS_CHOSEN",100),event("PROCESS_STARTED",110),event("PROCESS_PAUSED",130),event("PROCESS_RESUMED",150),event("PROCESS_FINISHED",180),event("TROLLEY_LINKED",190),event("FINAL_UNLOADING",200));var result=LotJourneyService.timing(events,start.plusSeconds(210),null,null);assertThat(result.cycleSeconds()).isEqualTo(200);assertThat(result.categories().get("PROCESSING")).isEqualTo(50);assertThat(result.categories().get("PAUSED")).isEqualTo(20);assertThat(result.categories().values().stream().mapToLong(Long::longValue).sum()).isEqualTo(200);assertThat(result.intervals().stream().mapToLong(LotJourneyService.Interval::seconds).sum()).isEqualTo(200);}
 @Test void dispatchToCombinedReceiptIsTransitWithoutInventingSeparateAcceptance(){var result=LotJourneyService.timing(List.of(event("LOT_CREATED",0),event("DISPATCHED",10),event("RECEIVED_COMBINED",40),event("PROCESS_STARTED",50)),start.plusSeconds(80),null,null);assertThat(result.cycleSeconds()).isNull();assertThat(result.categories().get("TRANSPORT_RELATED")).isZero();assertThat(result.categories().get("TRANSIT")).isEqualTo(30);assertThat(result.unmeasuredSeconds()).isEqualTo(20);assertThat(result.intervals().getLast().running()).isTrue();assertThat(result.missingEvents()).contains("Separate acceptance","Separate arrival scan","Final unloading confirmation");}

 @Test void transitContinuesThroughAcceptanceUntilArrival(){var result=LotJourneyService.timing(List.of(event("PRODUCTION_RELEASED",0),event("DISPATCHED",10),event("ACCEPTED",20),event("ARRIVED",40),event("PROCESS_STARTED",50)),start.plusSeconds(80),null,null);assertThat(result.categories().get("TRANSIT")).isEqualTo(30);assertThat(result.categories().get("TRANSPORT_RELATED")).isZero();assertThat(result.categories().get("ARRIVAL_WAITING")).isEqualTo(10);assertThat(result.unmeasuredSeconds()).isZero();assertThat(result.intervals().stream().mapToLong(LotJourneyService.Interval::seconds).sum()).isEqualTo(80);}
 @Test void dispatchedLotKeepsRunningTransitThroughTrolleyReplacement(){var result=LotJourneyService.timing(List.of(event("PRODUCTION_RELEASED",0),event("DISPATCHED",10),event("TROLLEY_LINKED",20)),start.plusSeconds(50),null,null);assertThat(result.categories().get("TRANSIT")).isEqualTo(40);assertThat(result.intervals().getLast().category()).isEqualTo("TRANSIT");assertThat(result.intervals().getLast().running()).isTrue();}
 @Test void cancellationAndManualRemovalDoNotCountAsProcessingAfterResume(){
  var events=List.of(event("PRODUCTION_RELEASED",0),event("PROCESS_STARTED",10),event("CANCELLED",20),event("MACHINE_RELEASED",30),event("REMOVAL_CONFIRMED",30),event("PRODUCTION_RESUMED",60),event("PROCESS_RESUMED",70),event("PROCESS_FINISHED",90));
  var result=LotJourneyService.timing(events,start.plusSeconds(100),null,null);
  assertThat(result.categories().get("PROCESSING")).isEqualTo(30);
  assertThat(result.categories().get("SUSPENDED")).isEqualTo(40);
  assertThat(result.intervals().stream().mapToLong(LotJourneyService.Interval::seconds).sum()).isEqualTo(100);
 }
}
