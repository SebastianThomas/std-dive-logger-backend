package ch.sthomas.stddivelogger.ws.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import ch.sthomas.stddivelogger.data.repository.DiveComputerManufacturerRepository;
import ch.sthomas.stddivelogger.data.repository.DiveComputerRepository;
import ch.sthomas.stddivelogger.data.repository.DiveRepository;
import ch.sthomas.stddivelogger.data.repository.DiveSiteRepository;
import ch.sthomas.stddivelogger.data.repository.SuitRepository;
import ch.sthomas.stddivelogger.data.repository.TagDefinitionRepository;
import ch.sthomas.stddivelogger.data.repository.UserRepository;
import ch.sthomas.stddivelogger.data.service.StatsDataService;
import ch.sthomas.stddivelogger.model.dive.AutoDetectRule;
import ch.sthomas.stddivelogger.model.dive.conditions.Visibility;
import ch.sthomas.stddivelogger.model.dive.conditions.WaterType;
import ch.sthomas.stddivelogger.model.dive.gear.DiveConfiguration;
import ch.sthomas.stddivelogger.model.dive.gear.Suit;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurement;
import ch.sthomas.stddivelogger.model.dive.stats.DiveGasConsumption;
import ch.sthomas.stddivelogger.model.dive.stats.StatsBreakdownDimension;
import ch.sthomas.stddivelogger.model.dive.stats.StatsFilters;
import ch.sthomas.stddivelogger.model.dive.stats.StatsGranularity;
import ch.sthomas.stddivelogger.model.entity.DiveComputerEntity;
import ch.sthomas.stddivelogger.model.entity.DiveComputerManufacturerEntity;
import ch.sthomas.stddivelogger.model.entity.DiveConditionsEntity;
import ch.sthomas.stddivelogger.model.entity.DiveEntity;
import ch.sthomas.stddivelogger.model.entity.DiveMeasurementEntity;
import ch.sthomas.stddivelogger.model.entity.DiveProfileEntity;
import ch.sthomas.stddivelogger.model.entity.DiveSiteEntity;
import ch.sthomas.stddivelogger.model.entity.SuitEntity;
import ch.sthomas.stddivelogger.model.entity.UserEntity;
import ch.sthomas.stddivelogger.model.geometry.Location;
import ch.sthomas.stddivelogger.model.user.User;
import ch.sthomas.stddivelogger.ws.auth.TestJwtKeys;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Types;
import java.time.Instant;
import java.util.List;

/**
 * Regression coverage for a real bug in {@link StatsDataService#getTimeSeries}: {@link
 * DiveGasConsumption#EMPTY} persists {@code rmv_liters = 0} (a primitive {@code double}, not a
 * nullable column) for every dive that never had real gas-consumption data computed - the
 * overwhelming majority of casual OC dives, which don't track cylinder pressure. Averaging that raw
 * column meant every bucket's "average RMV" was pulled toward zero by dives that simply never had
 * an RMV value at all, not by any dive that genuinely breathed less gas. Fixed via {@code
 * NULLIF(gc.rmv_liters, 0)} in the shared {@code filtered_dives} CTE, since an RMV of exactly 0.0
 * l/min isn't a physically meaningful reading for an actual dive either.
 */
@org.junit.jupiter.api.Tag("slow")
@SpringBootTest(properties = "scheduling.enabled=false")
@Testcontainers
@Transactional
class StatsDataServiceTimeSeriesIntegrationTest {

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres =
            new PostgreSQLContainer(
                            DockerImageName.parse("postgis/postgis:18-3.6")
                                    .asCompatibleSubstituteFor("postgres"))
                    .withReuse(true);

    @DynamicPropertySource
    static void nonDatasourceProperties(final DynamicPropertyRegistry registry) {
        TestJwtKeys.register(registry);
        registry.add(
                "ch.sthomas.stddivelogger.ws.jwt-refresh-secret", () -> "test-jwt-refresh-secret");
        registry.add(
                "ch.sthomas.stddivelogger.storage.r2.base-url", () -> "http://localhost/unused");
        registry.add("ch.sthomas.stddivelogger.storage.r2.bucket", () -> "unused");
        registry.add("ch.sthomas.stddivelogger.storage.r2.account-id", () -> "unused");
        registry.add("ch.sthomas.stddivelogger.storage.r2.access-key", () -> "unused");
        registry.add("ch.sthomas.stddivelogger.storage.r2.secret-key", () -> "unused");
        registry.add("ch.sthomas.stddivelogger.email.address", () -> "test@test.ch");
        registry.add("ch.sthomas.stddivelogger.email.password", () -> "unused");
        registry.add("ch.sthomas.stddivelogger.email.host", () -> "localhost");
    }

    @Autowired private StatsDataService statsDataService;
    @Autowired private NamedParameterJdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private TagDefinitionRepository tagDefinitionRepository;
    @Autowired private SuitRepository suitRepository;
    @Autowired private DiveSiteRepository diveSiteRepository;
    @Autowired private DiveRepository diveRepository;
    @Autowired private DiveComputerRepository diveComputerRepository;
    @Autowired private DiveComputerManufacturerRepository diveComputerManufacturerRepository;

    private UserEntity userEntity;
    private User user;
    private SuitEntity suit;
    private DiveSiteEntity site;
    private DiveComputerEntity computer;

    private DiveEntity createDive(final int number, final Instant start, final double rmvLiters) {
        return createDive(number, start, rmvLiters, 0L);
    }

    private DiveEntity createDive(
            final int number, final Instant start, final double rmvLiters, final long ttsSeconds) {
        final var m0 =
                new DiveMeasurementEntity(
                        new DiveMeasurement(
                                start, null, 10.0, null, List.of(), null, null, null, null, null,
                                null, null, null),
                        null);
        final var m1 =
                new DiveMeasurementEntity(
                        new DiveMeasurement(
                                start.plusSeconds(60),
                                null,
                                12.0,
                                null,
                                List.of(),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                ttsSeconds > 0 ? java.time.Duration.ofSeconds(ttsSeconds) : null),
                        null);
        final var profile =
                new DiveProfileEntity(computer, start, start.plusSeconds(60), List.of(m0, m1));
        final var gasConsumption =
                rmvLiters > 0 ? new DiveGasConsumption(0, rmvLiters, 0) : DiveGasConsumption.EMPTY;
        final var dive =
                new DiveEntity(
                        number,
                        "stats-timeseries-it-dive-" + number,
                        "",
                        Visibility.EMPTY,
                        gasConsumption,
                        suit,
                        null,
                        null,
                        DiveConfiguration.createEmpty(user),
                        userEntity,
                        site,
                        List.of(profile),
                        List.of(),
                        cs -> {
                            throw new UnsupportedOperationException("no cylinders in this fixture");
                        });
        return diveRepository.save(dive);
    }

    /** Applies the built-in CCR tag (auto_detect_rule = CCR, seeded system-wide by V0_2_9). */
    private void markAsCcr(final DiveEntity dive) {
        final var ccrTag =
                tagDefinitionRepository.findAutoDetectTagsForUser(user.id()).stream()
                        .filter(t -> t.getAutoDetectRule() == AutoDetectRule.CCR)
                        .findFirst()
                        .orElseThrow();
        dive.setManualTags(List.of(ccrTag));
        diveRepository.save(dive);
    }

    @BeforeEach
    void setUp() {
        userEntity =
                userRepository.save(new UserEntity("stats-timeseries-it@test.ch", "hash", "IT"));
        user = userEntity.toRecord();
        suit = suitRepository.save(new SuitEntity(userEntity, Suit.createUnknown(user)));
        site =
                diveSiteRepository.save(
                        new DiveSiteEntity(
                                "Stats TimeSeries IT Site", new Location(47.0, 8.0).toPoint()));
        final var manufacturer =
                diveComputerManufacturerRepository.save(
                        new DiveComputerManufacturerEntity("Test Manufacturer TimeSeries"));
        computer =
                diveComputerRepository.save(
                        new DiveComputerEntity(
                                null, "STATS-TIMESERIES-IT-COMPUTER", manufacturer, userEntity));
    }

    @Test
    void averageRmvIgnoresDivesWithNoRealGasConsumptionDataInsteadOfTreatingThemAsZero() {
        // Same month bucket: one dive with a real RMV, one that never had gas consumption
        // tracked (persisted as DiveGasConsumption.EMPTY, i.e. rmv_liters = 0 at the DB level).
        createDive(1, Instant.parse("2026-03-05T10:00:00Z"), 18.0);
        createDive(2, Instant.parse("2026-03-20T10:00:00Z"), 0.0);

        final var series =
                statsDataService.getTimeSeries(
                        user, StatsGranularity.MONTH, StatsFilters.EMPTY, null);

        assertThat(series.points()).hasSize(1);
        final var bucket = series.points().getFirst();
        assertThat(bucket.diveCount()).isEqualTo(2L);
        // Not (18 + 0) / 2 = 9.0 - the dive with no real data must not drag the average down.
        assertThat(bucket.avgOcRmvLiters()).isEqualTo(18.0);
    }

    @Test
    void aCcrDivesRmvLandsInTheBailoutAverageNotTheOcAverage() {
        createDive(1, Instant.parse("2026-07-05T10:00:00Z"), 16.0); // plain OC dive
        final var ccrDive = createDive(2, Instant.parse("2026-07-20T10:00:00Z"), 9.0);
        markAsCcr(ccrDive);

        final var series =
                statsDataService.getTimeSeries(
                        user, StatsGranularity.MONTH, StatsFilters.EMPTY, null);

        assertThat(series.points()).hasSize(1);
        final var bucket = series.points().getFirst();
        assertThat(bucket.diveCount()).isEqualTo(2L);
        // The CCR dive's 9.0 is bailout RMV - kept out of the OC average entirely.
        assertThat(bucket.avgOcRmvLiters()).isEqualTo(16.0);
        assertThat(bucket.avgBailoutRmvLiters()).isEqualTo(9.0);
    }

    @Test
    void bucketComputesAvgAndMaxTtsFromEachDivesOwnPeakNotRawSamples() {
        // Same month bucket: one dive peaking at 400s TTS, one at 200s.
        createDive(1, Instant.parse("2026-05-05T10:00:00Z"), 0.0, 400L);
        createDive(2, Instant.parse("2026-05-20T10:00:00Z"), 0.0, 200L);

        final var series =
                statsDataService.getTimeSeries(
                        user, StatsGranularity.MONTH, StatsFilters.EMPTY, null);

        assertThat(series.points()).hasSize(1);
        final var bucket = series.points().getFirst();
        assertThat(bucket.diveCount()).isEqualTo(2L);
        assertThat(bucket.avgMaxTimeToSurfaceSeconds()).isEqualTo(300.0);
        assertThat(bucket.maxMaxTimeToSurfaceSeconds()).isEqualTo(400.0);
    }

    @Test
    void bucketTtsIsNullWhenNoDiveInTheBucketHasAnyTtsData() {
        createDive(1, Instant.parse("2026-06-05T10:00:00Z"), 0.0);
        createDive(2, Instant.parse("2026-06-20T10:00:00Z"), 0.0);

        final var series =
                statsDataService.getTimeSeries(
                        user, StatsGranularity.MONTH, StatsFilters.EMPTY, null);

        assertThat(series.points()).hasSize(1);
        final var bucket = series.points().getFirst();
        assertThat(bucket.avgMaxTimeToSurfaceSeconds()).isNull();
        assertThat(bucket.maxMaxTimeToSurfaceSeconds()).isNull();
    }

    @Test
    void averageRmvIsNullWhenNoDiveInTheBucketHasRealGasConsumptionData() {
        createDive(1, Instant.parse("2026-04-05T10:00:00Z"), 0.0);
        createDive(2, Instant.parse("2026-04-20T10:00:00Z"), 0.0);

        final var series =
                statsDataService.getTimeSeries(
                        user, StatsGranularity.MONTH, StatsFilters.EMPTY, null);

        assertThat(series.points()).hasSize(1);
        final var bucket = series.points().getFirst();
        assertThat(bucket.diveCount()).isEqualTo(2L);
        assertThat(bucket.avgOcRmvLiters()).isNull();
        assertThat(bucket.avgBailoutRmvLiters()).isNull();
    }

    @Test
    void waterTypeBreakdownSplitsABucketBySiteDefaultAndPerDiveOverride() {
        site.setWaterType(WaterType.FRESH);
        diveSiteRepository.save(site);
        createDive(1, Instant.parse("2026-08-05T10:00:00Z"), 20.0);
        final var seaDive = createDive(2, Instant.parse("2026-08-20T10:00:00Z"), 14.0);
        seaDive.setConditions(new DiveConditionsEntity(seaDive, WaterType.SALT, null));
        diveRepository.saveAndFlush(seaDive);

        final var series =
                statsDataService.getTimeSeries(
                        user,
                        StatsGranularity.MONTH,
                        StatsFilters.EMPTY,
                        StatsBreakdownDimension.WATER_TYPE);

        assertThat(series.breakdown())
                .extracting(p -> p.category(), p -> p.avgOcRmvLiters())
                .containsExactlyInAnyOrder(tuple("Fresh", 20.0), tuple("Salt", 14.0));
    }

    /**
     * A recording on its own computer: 65 one-minute samples at {@code po2}, with only the last
     * sample's / the dive report's CNS set. A null {@code po2} means analytics hasn't run yet.
     */
    private void addRecording(
            final DiveEntity dive,
            final int startOffsetMinutes,
            final @Nullable Double po2,
            final @Nullable Double lastSampleCns,
            final @Nullable String decoSettings) {
        diveRepository.saveAndFlush(dive);
        final var recorder =
                diveComputerRepository.saveAndFlush(
                        new DiveComputerEntity(
                                null,
                                "CNS-" + dive.getId() + "-" + startOffsetMinutes,
                                computer.getManufacturer(),
                                userEntity));
        final var params =
                new MapSqlParameterSource("dive", dive.getId())
                        .addValue("computer", recorder.getId())
                        .addValue("offset", startOffsetMinutes)
                        .addValue("po2", po2, Types.DOUBLE)
                        .addValue("cns", lastSampleCns, Types.DOUBLE)
                        .addValue("deco", decoSettings, Types.VARCHAR);
        final var profileId =
                jdbc.queryForObject(
                        """
                        INSERT INTO t_dive_profiles (fk_dive_id, fk_dive_computer,
                            dive_profile_start, dive_profile_end, deco_settings)
                        SELECT :dive, :computer, s, s + interval '65 min', CAST(:deco AS jsonb)
                        FROM (SELECT dive_start + make_interval(mins => :offset) AS s
                              FROM t_dive_summary WHERE fk_dive_id = :dive) x
                        RETURNING pk_dive_profile_id
                        """,
                        params,
                        Long.class);
        params.addValue("profile", profileId);
        jdbc.update(
                """
                INSERT INTO t_dive_measurements (fk_dive_profile_id, depth, elapsed, cns)
                SELECT :profile, 20, make_interval(mins => n), CASE WHEN n = 65 THEN :cns END
                FROM generate_series(0, 65) n
                """,
                params);
        if (po2 != null) {
            jdbc.update(
                    """
                    INSERT INTO t_dive_measurement_gas
                    SELECT pk_dive_measurement_id, :po2, :po2 / 3 FROM t_dive_measurements
                    WHERE fk_dive_profile_id = :profile
                    """,
                    params);
        }
    }

    private @Nullable Double averageEndCns() {
        final var points =
                statsDataService
                        .getTimeSeries(user, StatsGranularity.MONTH, StatsFilters.EMPTY, null)
                        .points();
        assertThat(points).hasSize(1);
        return points.getFirst().avgEndCns();
    }

    @Test
    void endCnsIsTheHighestRealisticOneNotTheComputerThatStoppedLast() {
        // A real dive: at ~1.2 bar for 65 min (~31 %) the Shearwater said 29, the Divesoft that
        // stopped last said 8.
        final var dive = createDive(1, Instant.parse("2026-12-13T08:00:00Z"), 0.0);
        addRecording(dive, 0, 1.2, 29.0, "{\"startCns\": 0, \"endCns\": 29}");
        addRecording(dive, 1, 1.2, 8.0, null);

        assertThat(averageEndCns()).isEqualTo(29.0);
    }

    @Test
    void anUnrealisticEndCnsIsLeftOutWhetherTooLowOrTooHigh() {
        final var tooLow = createDive(1, Instant.parse("2026-12-05T08:00:00Z"), 0.0);
        addRecording(tooLow, 0, 1.2, 8.0, null);
        assertThat(averageEndCns()).isNull();

        // 90 % is possible in 65 min, but not at 1.2 bar from a start of 0.
        final var tooHigh = createDive(2, Instant.parse("2026-12-06T08:00:00Z"), 0.0);
        addRecording(tooHigh, 0, 1.2, 90.0, "{\"startCns\": 0, \"endCns\": 90}");
        assertThat(averageEndCns()).isNull();

        // From a start of 50 it is, so residual CNS isn't mistaken for a glitch.
        final var residual = createDive(3, Instant.parse("2026-12-07T08:00:00Z"), 0.0);
        addRecording(residual, 0, 1.2, 90.0, "{\"startCns\": 50, \"endCns\": 90}");
        assertThat(averageEndCns()).isEqualTo(90.0);
    }

    @Test
    void withoutAPo2EstimateOnlyAnImpossibleEndCnsIsLeftOut() {
        final var dive = createDive(1, Instant.parse("2026-12-05T08:00:00Z"), 0.0);
        addRecording(dive, 0, null, 8.0, null);
        addRecording(dive, 1, null, 255.0, null);

        assertThat(averageEndCns()).isEqualTo(8.0);
    }

    @Test
    void endCnsFallsBackToTheComputersOwnDiveReport() {
        // Suunto logs CNS only there.
        final var dive = createDive(1, Instant.parse("2026-12-05T08:00:00Z"), 0.0);
        addRecording(dive, 0, 0.65, null, "{\"startCns\": 0, \"endCns\": 10.5}");

        assertThat(averageEndCns()).isEqualTo(10.5);
    }
}
