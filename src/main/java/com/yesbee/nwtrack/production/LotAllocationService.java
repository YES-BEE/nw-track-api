package com.yesbee.nwtrack.production;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.stereotype.Service;

/** Quantities are calculated in integral minor units; no binary floating point. */
@Service
public class LotAllocationService {
    public static final BigDecimal MAX=new BigDecimal("2147483647");
    public record Request(String quantityUnit,BigDecimal totalQuantity,BigDecimal targetLotSize,String mode,List<BigDecimal> quantities) {}
    public record Preview(String quantityUnit,BigDecimal totalQuantity,BigDecimal targetLotSize,String mode,List<BigDecimal> quantities,int lotCount,BigDecimal allocatedQuantity,BigDecimal unallocatedQuantity,boolean valid) {}
    public static void unit(String unit){if(!Set.of("KG","PIECES").contains(unit==null?"":unit))throw new IllegalArgumentException("Choose kg or pieces");}
    public static BigDecimal quantity(BigDecimal value,String unit,boolean zero){
        if(value==null||value.compareTo(MAX)>0||value.signum()<(zero?0:1))throw new IllegalArgumentException("Quantity must be "+(zero?"non-negative":"positive")+" and at most "+MAX);
        int scale="KG".equals(unit)?2:0;
        if(value.stripTrailingZeros().scale()>scale)throw new IllegalArgumentException("KG".equals(unit)?"kg quantities allow at most two decimals":"Pieces must be whole numbers; confirm a unit before using decimals");
        return value.setScale(scale,RoundingMode.UNNECESSARY);
    }
    public Preview preview(Request request){
        if(request==null)throw new IllegalArgumentException("Allocation is required");
        unit(request.quantityUnit());String unit=request.quantityUnit();int scale="KG".equals(unit)?2:0;
        BigDecimal total=quantity(request.totalQuantity(),unit,false),target=quantity(request.targetLotSize(),unit,false);
        String mode=Objects.requireNonNullElse(request.mode(),"FULL_REMAINDER");List<BigDecimal> values=new ArrayList<>();
        long incoming=total.movePointRight(scale).longValueExact(),size=target.movePointRight(scale).longValueExact();
        if("MANUAL".equals(mode)){
            if(request.quantities()==null||request.quantities().isEmpty()||request.quantities().size()>1000)throw new IllegalArgumentException("Allocate between 1 and 1000 lots");
            for(BigDecimal value:request.quantities())values.add(quantity(value,unit,false));
        }else{
            if(!Set.of("FULL_REMAINDER","EQUAL","REDISTRIBUTE").contains(mode))throw new IllegalArgumentException("Unknown allocation mode");
            long count="REDISTRIBUTE".equals(mode)?Math.max(1,incoming/size):(incoming+size-1)/size;
            if(count>1000)throw new IllegalArgumentException("At most 1000 lots can be allocated at once");
            if("FULL_REMAINDER".equals(mode)){
                for(long left=incoming;left>0;left-=Math.min(left,size))values.add(BigDecimal.valueOf(Math.min(left,size),scale));
            }else{
                long base=incoming/count,remainder=incoming%count;
                for(int i=0;i<count;i++)values.add(BigDecimal.valueOf(base+(i<remainder?1:0),scale));
            }
        }
        BigDecimal allocated=values.stream().reduce(BigDecimal.ZERO,BigDecimal::add),difference=total.subtract(allocated);
        return new Preview(unit,total,target,mode,List.copyOf(values),values.size(),allocated,difference,difference.signum()==0);
    }
    public Preview validated(Request request){var result=preview(request);if(!result.valid())throw new IllegalArgumentException("Lot quantities must add up exactly to the incoming quantity");return result;}
}
