package com.yesbee.nwtrack.production;

import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.workflow.LotProgressSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** Read-only lookup; it never resolves an arrival or writes an NFC/production event. */
@RestController @RequestMapping("/api/v1/lot-lookup")
public class LotLookupController {
 private final JdbcTemplate jdbc;private final AccessPolicy access;
 public LotLookupController(JdbcTemplate jdbc,AccessPolicy access){this.jdbc=jdbc;this.access=access;}
 @GetMapping @Transactional(readOnly=true) public Map<String,Object> lookup(@RequestParam(defaultValue="") String query){
  String text=query.trim();if(text.isEmpty())return Map.of("items",List.of());if(text.length()>200)throw new IllegalArgumentException("Search must be at most 200 characters");
  String pattern="%"+text.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
  var result=new ArrayList<Map<String,Object>>();String visibility=access.lotPredicate("l.id");
  for(var lot:jdbc.queryForList("select l.id,l.lot_number,l.quantity,l.quantity_unit,l.status,s.style_number from lots l join styles s on s.id=l.style_id where l.lot_number ilike ? and "+visibility+" order by l.lot_number,l.id limit 50",pattern)){
   var row=new LinkedHashMap<String,Object>();row.put("resourceType","LOT");row.put("resourceId",lot.get("id"));row.put("code",lot.get("lot_number"));row.put("active",!Set.of("CANCELLED","COMPLETED").contains(lot.get("status")));row.put("occupied",false);row.put("lotId",lot.get("id"));row.put("lotNumber",lot.get("lot_number"));row.put("styleNumber",lot.get("style_number"));row.put("quantity",lot.get("quantity"));row.put("quantityUnit",lot.get("quantity_unit"));row.put("lotStatus",lot.get("status"));result.add(row);
  }
  for(String type:List.of("TROLLEY","STORAGE")){
   boolean trolley=type.equals("TROLLEY");String table=trolley?"trolleys":"storage_locations",assignment=trolley?"lot_trolley_assignments":"storage_occupancies",asset=trolley?"trolley_id":"storage_location_id",open=trolley?"released_at":"retrieved_at";
   String sql="select r.id,r.code,r.active,a.lot_id occupied_lot_id,l.id visible_lot_id,l.lot_number,l.quantity,l.quantity_unit,l.status,s.style_number,"+
    "(select n.status from nfc_tags n where n."+asset+"=r.id and upper(n.uid)=upper(?) limit 1) tag_status "+
    "from "+table+" r left join "+assignment+" a on a."+asset+"=r.id and a."+open+" is null "+
    "left join lots l on l.id=a.lot_id and "+visibility+" left join styles s on s.id=l.style_id "+
    "where r.code ilike ? or exists(select 1 from nfc_tags n where n."+asset+"=r.id and upper(n.uid)=upper(?)) order by r.code,r.id limit 50";
   for(var record:jdbc.queryForList(sql,text,pattern,text)){
    var row=new LinkedHashMap<String,Object>();row.put("resourceType",type);row.put("resourceId",record.get("id"));row.put("code",record.get("code"));row.put("active",record.get("active"));row.put("occupied",record.get("occupied_lot_id")!=null);row.put("tagStatus",record.get("tag_status"));
    row.put("lotId",record.get("visible_lot_id"));row.put("lotNumber",record.get("lot_number"));row.put("styleNumber",record.get("style_number"));row.put("quantity",record.get("quantity"));row.put("quantityUnit",record.get("quantity_unit"));row.put("lotStatus",record.get("status"));result.add(row);
   }
  }
  for(var row:result)if(row.get("lotId")!=null){var detail=jdbc.queryForMap("select l.current_location_type,l.current_location_id,extract(epoch from(coalesce(l.completed_at,l.cancelled_at,transaction_timestamp())-l.created_at))::bigint recorded_elapsed_seconds,"+LotProgressSql.columns(true)+" from lots l "+LotProgressSql.JOIN+" where l.id=?",row.get("lotId"));row.put("details",detail);}
  return Map.of("items",result);
 }
}
