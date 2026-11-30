package ch.sthomas.stddivelogger.data.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.sthomas.stddivelogger.model.dive.home.CadenceTrend;
import ch.sthomas.stddivelogger.model.dive.home.DepthTrend;
import ch.sthomas.stddivelogger.model.dive.home.DiverActivityStats;
import ch.sthomas.stddivelogger.model.dive.home.HomeMonthlyCount;
import ch.sthomas.stddivelogger.model.dive.home.NudgeLevel;

import org.hibernate.cfg.MappingSettings;
import org.hibernate.type.descriptor.java.spi.UnknownBasicJavaType;
import org.hibernate.type.format.FormatMapper;
import org.hibernate.type.format.jackson.Jackson3JsonFormatMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class HibernateJsonConfigurationTest {

    private static final UnknownBasicJavaType<DiverActivityStats> STATS_TYPE =
            new UnknownBasicJavaType<>(DiverActivityStats.class);

    private final FormatMapper mapper = new Jackson3JsonFormatMapper();

    @Test
    void pinsHibernatesJsonFormatMapperToJackson3() {
        final Map<String, Object> properties = new HashMap<>();
        new HibernateJsonConfiguration().jackson3JsonFormatMapper().customize(properties);
        assertThat(properties).containsEntry(MappingSettings.JSON_FORMAT_MAPPER, "jackson3");
    }

    @Test
    void roundTripsStatsWithAnInstant() {
        final DiverActivityStats stats = statsWithNextDiveBy(Instant.parse("2026-12-15T08:30:00Z"));
        final String json = mapper.toString(stats, STATS_TYPE, null);
        assertThat(mapper.fromString(json, STATS_TYPE, null)).isEqualTo(stats);
    }

    /** Cached blobs already in the DB may hold the Instant as epoch seconds or as ISO-8601. */
    @ParameterizedTest
    @ValueSource(strings = {"1797323400.000000000", "\"2026-12-15T08:30:00Z\""})
    void readsExistingBlobsInEitherInstantFormat(final String expectedNextDiveBy) {
        final String json =
                """
                {"divesByMonth":[{"month":"2026-11","count":3}],"recentDivesPerMonth":2.5,\
                "recentDivesPerYear":30,"eraStartMonth":"2025-01","eraPrecededByPause":false,\
                "typicalIntervalDays":12,"daysSinceLastDive":4,"expectedNextDiveBy":%s,\
                "overdue":false,"cadenceTrend":"STEADY","nudgeLevel":"NONE",\
                "currentMonthStreak":3,"longestMonthStreak":5,"busiestMonthShare":0.0,\
                "depthTrend":"UNKNOWN","distinctSites":4,"newSitesThisYear":2,\
                "divesThisYear":30,"divesByThisPointLastYear":20}\
                """
                        .formatted(expectedNextDiveBy);

        final DiverActivityStats stats = mapper.fromString(json, STATS_TYPE, null);

        assertThat(stats.expectedNextDiveBy()).isEqualTo(Instant.parse("2026-12-15T08:30:00Z"));
        assertThat(stats.divesByMonth()).containsExactly(new HomeMonthlyCount("2026-11", 3));
    }

    private static DiverActivityStats statsWithNextDiveBy(final Instant expectedNextDiveBy) {
        return new DiverActivityStats(
                List.of(new HomeMonthlyCount("2026-11", 3)),
                2.5,
                30,
                "2025-01",
                false,
                12,
                4,
                expectedNextDiveBy,
                false,
                12,
                CadenceTrend.STEADY,
                25,
                NudgeLevel.NONE,
                3,
                5,
                null,
                0,
                DepthTrend.UNKNOWN,
                null,
                null,
                4,
                2,
                30,
                20,
                null,
                null,
                null);
    }
}
