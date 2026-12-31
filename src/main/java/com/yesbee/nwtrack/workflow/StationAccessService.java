package com.yesbee.nwtrack.workflow;

import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.UUID;

@Service
public class StationAccessService {
    private final JdbcTemplate jdbc; private final AccessPolicy access;
    public StationAccessService(JdbcTemplate jdbc,AccessPolicy access){this.jdbc=jdbc;this.access=access;}
    public void assertCanOperateCurrentLotStation(UUID actor,UUID lot){
        if(jdbc.queryForObject("select count(*) from lots where id=? and status='READY'",Integer.class,lot)>0){
            assertCanLoadAtStationZero(actor);return;
        }
        UUID station=jdbc.queryForObject("select sv.station_id from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id join lots l on l.id=sv.lot_id where l.id=? and lr.sequence_no=coalesce(l.current_route_sequence,1)",UUID.class,lot);assertCanOperate(actor,station);}
    public void assertCanLoadAtStationZero(UUID actor){
        if(access.global(actor))return;
        var stations=jdbc.queryForList("select id from stations where is_station_zero and active",UUID.class);
        if(stations.isEmpty())throw new BusinessRuleException("STATION_ZERO_UNAVAILABLE","Station 0 preparation setup is missing or inactive. Ask an administrator to restore it.");
        access.station(actor,stations.getFirst(),true);
    }
    public void assertCanOperate(UUID actor,UUID station){access.station(actor,station,true);}
    public void assertCanExecute(UUID actor,UUID execution){access.execution(actor,execution);}
}
