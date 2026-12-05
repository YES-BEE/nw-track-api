package com.yesbee.nwtrack.config;

import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Comparator;

/** Preserve both histories produced by the earlier migration-number collision. */
@Configuration
public class LegacyFlywayMigrationStrategy {
    @Bean
    FlywayMigrationStrategy compatibleFlywayMigration() {
        return LegacyFlywayMigrationStrategy::migrate;
    }

    public static void migrate(Flyway flyway) {
        try {
            if (!hasStationHistory(flyway)) {
                flyway.migrate();
                return;
            }
            Path directory = Files.createTempDirectory("nwtrack-flyway-");
            try {
                var resolver = new PathMatchingResourcePatternResolver();
                for (Resource resource : resolver.getResources("classpath*:db/migration/*.sql")) {
                    String name = resource.getFilename();
                    if (name == null || name.startsWith("V12__") || name.startsWith("V13__")) continue;
                    try (var input = resource.getInputStream()) { Files.copy(input, directory.resolve(name)); }
                }
                for (Resource resource : resolver.getResources("classpath*:db/legacy-station-history/*.sql")) {
                    String name = resource.getFilename();
                    if (name == null) throw new IllegalStateException("Historical migration has no filename");
                    try (var input = resource.getInputStream()) { Files.copy(input, directory.resolve(name)); }
                }
                Flyway.configure().configuration(flyway.getConfiguration())
                        .locations("filesystem:" + directory.toAbsolutePath()).load().migrate();
            } finally {
                try (var paths = Files.walk(directory)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not validate the database migration history", e);
        }
    }

    private static boolean hasStationHistory(Flyway flyway) throws SQLException {
        var config = flyway.getConfiguration();
        try (Connection connection = config.getDataSource().getConnection()) {
            String schema = config.getDefaultSchema();
            if (schema == null || schema.isBlank()) schema = connection.getSchema();
            if (schema == null || schema.isBlank()) schema = "public";
            String table = config.getTable();
            try (var tables = connection.getMetaData().getTables(null, schema, table, new String[]{"TABLE"})) {
                if (!tables.next()) return false;
            }
            String qualified = '"' + schema.replace("\"", "\"\"") + "\".\"" + table.replace("\"", "\"\"") + '"';
            try (var statement = connection.prepareStatement("select script,checksum,success from " + qualified + " where version=?")) {
                statement.setString(1, "12");
                try (var row = statement.executeQuery()) {
                    return row.next() && row.getBoolean("success")
                            && "V12__style_configurator_pad.sql".equals(row.getString("script"))
                            && row.getInt("checksum") == 240268509;
                }
            }
        }
    }
}
