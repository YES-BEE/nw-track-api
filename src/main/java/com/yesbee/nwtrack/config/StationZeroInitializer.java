package com.yesbee.nwtrack.config;

import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Required preparation setup, independent of accounts and recipe processes. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StationZeroInitializer implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    public StationZeroInitializer(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @Override @Transactional
    public void run(ApplicationArguments args) {
        // Serialize bootstrap instances and configuration writes while reserving the system station.
        jdbc.execute("lock table stations in share row exclusive mode");
        if(Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from stations where is_station_zero)",Boolean.class))) return;
        // Keep any existing production station with code S0 unchanged.
        String code=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from stations where lower(code)='s0')",Boolean.class))
            ? "PREPARATION-S0-"+UUID.randomUUID().toString().replace("-","") : "S0";
        jdbc.update("insert into stations(code,name,is_station_zero,active) values (?,'Station 0',true,true)",code);
    }
}
