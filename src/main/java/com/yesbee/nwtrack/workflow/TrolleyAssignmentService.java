package com.yesbee.nwtrack.workflow;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Releases assignments inside the caller's lot-locked workflow transaction. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class TrolleyAssignmentService {
    private final JdbcTemplate jdbc;

    public TrolleyAssignmentService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void releaseActive(UUID lotId, UUID actorId) {
        var assignments = jdbc.queryForList("""
                select id,trolley_id from lot_trolley_assignments
                where lot_id=? and released_at is null for update
                """, lotId);
        for (var assignment : assignments) {
            UUID trolleyId = (UUID) assignment.get("trolley_id");
            jdbc.queryForObject("select id from trolleys where id=? for update", UUID.class, trolleyId);
            jdbc.update("update lot_trolley_assignments set released_at=now(),released_by=? where id=?",
                    actorId, assignment.get("id"));
            jdbc.update("""
                    update trolleys set status=case when active then 'AVAILABLE' else 'INACTIVE' end,
                    version=version+1 where id=?
                    """, trolleyId);
        }
    }
}
