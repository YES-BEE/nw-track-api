package com.yesbee.nwtrack.notification;

import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import com.yesbee.nwtrack.shared.LotStatusFilter;
import org.springframework.util.MultiValueMap;

import com.yesbee.nwtrack.shared.ActorResolver;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.auth.PadWorkflows;
import java.util.UUID;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;

@RestController @RequestMapping("/api/v1/notifications") @Tag(name="Notifications")
public class NotificationController {
    private final JdbcTemplate jdbc;private final ActorResolver actors;private final ObjectMapper json;private final AccessPolicy access;
    public NotificationController(JdbcTemplate jdbc,ActorResolver actors,ObjectMapper json,AccessPolicy access){this.jdbc=jdbc;this.actors=actors;this.json=json;this.access=access;}
    @GetMapping public ApiPage<Map<String,Object>> mine(@AuthenticationPrincipal Jwt jwt,@RequestParam MultiValueMap<String,String> parameters,@RequestParam(required=false) String processStatus){
        LotStatusFilter filter=LotStatusFilter.parse(parameters.get("status"));
        if(processStatus!=null&&!"PAUSED".equals(processStatus))throw new IllegalArgumentException("processStatus must be PAUSED when supplied");
        UUID actor=actors.id(jwt);
        boolean currentWork="PAD".equals(access.clientType())
            && ("PROCESS_MANAGER".equals(access.role())||PadWorkflows.PROCESS.equals(access.padWorkflow(actor)));
        String source=currentWork?CurrentWorkFeed.source(actor):"notifications";
        List<Object> args=new ArrayList<>();args.add(actor);args.addAll(filter.values());
        String paused=processStatus==null?"":" and "+CurrentWorkFeed.pausedScope(actor);
        return Pages.query(jdbc,"select n.id,n.event_type,"+NotificationService.livePayload(true)+" payload,n.created_at,n.delivered_at from "+source+" n "+NotificationService.LIVE_JOIN+NotificationService.LIVE_COLUMNS+" where n.recipient_user_id=? and "+filter.predicate("l.status")+(currentWork?" and (l.status<>'CANCELLED' or "+CurrentWorkFeed.cancelledScope(actor)+")":"")+paused+" order by n.created_at desc,n.id",args.toArray()).map(row->{try{row.put("payload",json.readValue(row.get("payload").toString(),new TypeReference<Map<String,Object>>(){}));return row;}catch(JsonProcessingException e){throw new IllegalStateException(e);}});
    }
}
