package com.yesbee.nwtrack.production;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
class LotAllocationServiceTest {
 private final LotAllocationService service=new LotAllocationService();
 private BigDecimal d(String value){return new BigDecimal(value);}
 private LotAllocationService.Request request(String total,String target,String mode){return new LotAllocationService.Request("KG",d(total),d(target),mode,null);}
 @Test void remainderMatchesTheFactoryExample(){var p=service.validated(request("1030","100","FULL_REMAINDER"));assertThat(p.lotCount()).isEqualTo(11);assertThat(p.quantities().getLast()).isEqualByComparingTo("30");assertThat(p.allocatedQuantity()).isEqualByComparingTo("1030");}
 @Test void equalDistributionAllocatesEveryHundredthExactly(){var p=service.validated(request("550","100","EQUAL"));assertThat(p.quantities()).containsExactly(d("91.67"),d("91.67"),d("91.67"),d("91.67"),d("91.66"),d("91.66"));}
 @Test void redistributionIsNotACapacityConstraint(){var p=service.validated(request("550","100","REDISTRIBUTE"));assertThat(p.lotCount()).isEqualTo(5);assertThat(p.quantities()).allSatisfy(q->assertThat(q).isEqualByComparingTo("110"));}
 @Test void piecesNeverBecomeFractional(){var p=service.validated(new LotAllocationService.Request("PIECES",d("10"),d("3"),"EQUAL",null));assertThat(p.quantities()).containsExactly(d("3"),d("3"),d("2"),d("2"));assertThatThrownBy(()->service.preview(new LotAllocationService.Request("PIECES",d("10.1"),d("3"),"EQUAL",null))).isInstanceOf(IllegalArgumentException.class);}
 @Test void manualPreviewShowsDifferenceButCommitRequiresExactTotal(){var r=new LotAllocationService.Request("KG",d("100"),d("50"),"MANUAL",List.of(d("50"),d("49.99")));assertThat(service.preview(r).unallocatedQuantity()).isEqualByComparingTo("0.01");assertThatThrownBy(()->service.validated(r)).isInstanceOf(IllegalArgumentException.class);}
 @Test void invalidScaleZeroAndUnboundedCountsAreRefused(){for(var r:List.of(request("1.001","1","EQUAL"),request("0","100","EQUAL"),request("2000","1","FULL_REMAINDER")))assertThatThrownBy(()->service.preview(r)).isInstanceOf(IllegalArgumentException.class);}
}
