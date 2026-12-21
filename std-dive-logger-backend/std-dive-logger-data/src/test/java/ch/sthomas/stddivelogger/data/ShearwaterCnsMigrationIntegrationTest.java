package ch.sthomas.stddivelogger.data;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** V0_4_27 turns only Shearwater's fractional CNS into percent, in samples and deco settings. */
@Testcontainers
class ShearwaterCnsMigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer postgres =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgis/postgis:18-3.6")
                            .asCompatibleSubstituteFor("postgres"));

    private static void migrateTo(final String version) {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration/postgresql")
                .target(version)
                .load()
                .migrate();
    }

    private static List<String> column(final Statement stmt, final String sql) throws Exception {
        final var values = new ArrayList<String>();
        try (final var rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    @Test
    void convertsOnlyShearwatersFractions() throws Exception {
        migrateTo("0.4.26");
        try (final var conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                final var stmt = conn.createStatement()) {
            // Profile 1: database import; 2: Shearwater XML (already percent); 3: another maker.
            stmt.execute(
                    """
                    INSERT INTO t_users (email, password, name, verified, created_at, updated_at)
                    VALUES ('t@example.com', 'x', 'Tester', true, now(), now());
                    INSERT INTO t_dive_site (name, location)
                    VALUES ('Site', ST_SetSRID(ST_MakePoint(10.0, 45.0), 4326));
                    INSERT INTO t_computer_manufacturer (name) VALUES ('Shearwater'), ('Suunto');
                    INSERT INTO t_dive_computer
                        (fk_user_id, fk_manufacturer_id, serial_number, custom_identifier)
                    VALUES (1, 1, 'A', 'Perdix'), (1, 1, 'B', 'Petrel'), (1, 2, 'C', 'EON');
                    INSERT INTO t_dives (dive_number, dive_site, fk_diver_id) VALUES (1, 1, 1);
                    INSERT INTO t_dive_profiles
                        (fk_dive_id, fk_dive_computer, dive_profile_start, dive_profile_end,
                         deco_settings)
                    SELECT 1, n, '2026-01-01T10:00:00Z', '2026-01-01T10:30:00Z', s::jsonb
                    FROM (VALUES (1, '{"startCns": 0.0, "endCns": 0.07, "gfLow": 50}'),
                                 (2, '{"startCns": null, "endCns": 2.0}'),
                                 (3, '{"startCns": 0.0, "endCns": 0.9}')) v(n, s)
                    ORDER BY n;
                    INSERT INTO t_dive_measurements (fk_dive_profile_id, depth, elapsed, cns)
                    VALUES (1, 10, '1 min', 0), (1, 10, '2 min', 0.07), (1, 10, '3 min', NULL),
                           (2, 10, '1 min', 2), (3, 10, '1 min', 0.9);
                    """);

            migrateTo("0.4.27");

            assertThat(
                            column(
                                    stmt,
                                    "SELECT cns FROM t_dive_measurements"
                                            + " ORDER BY fk_dive_profile_id, elapsed"))
                    .containsExactly("0", "7", null, "2", "0.9");
            assertThat(
                            column(
                                    stmt,
                                    "SELECT concat_ws('|', deco_settings->>'startCns',"
                                            + " deco_settings->>'endCns', deco_settings->>'gfLow')"
                                            + " FROM t_dive_profiles ORDER BY fk_dive_computer"))
                    .containsExactly("0.0|7|50", "2.0", "0.0|0.9");
        }
    }
}
