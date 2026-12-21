package ch.sthomas.stddivelogger.ws.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.sthomas.stddivelogger.data.repository.DiveSiteRepository;
import ch.sthomas.stddivelogger.data.repository.UserRepository;
import ch.sthomas.stddivelogger.model.controller.dive.upload.DiveProfileUpload;
import ch.sthomas.stddivelogger.model.dive.AutoDetectRule;
import ch.sthomas.stddivelogger.model.dive.Dive;
import ch.sthomas.stddivelogger.model.dive.TagDefinition;
import ch.sthomas.stddivelogger.model.dive.gear.CcrMountPosition;
import ch.sthomas.stddivelogger.model.dive.gear.CcrUnit;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurement;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMode;
import ch.sthomas.stddivelogger.model.entity.DiveSiteEntity;
import ch.sthomas.stddivelogger.model.entity.UserEntity;
import ch.sthomas.stddivelogger.model.geometry.Location;
import ch.sthomas.stddivelogger.model.user.User;
import ch.sthomas.stddivelogger.service.DiveService;
import ch.sthomas.stddivelogger.ws.auth.TestJwtKeys;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The CCR unit from a paired computer and the CCR auto-tag, however a profile reaches a dive: a
 * later profile of a new dive, merging two dives, moving a profile - and closed-circuit samples tag
 * a dive even with no unit set.
 */
@org.junit.jupiter.api.Tag("slow")
@SpringBootTest(properties = "scheduling.enabled=false")
@Testcontainers
@Transactional
class CcrAutoDetectIntegrationTest {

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

    private static final Instant START = Instant.parse("2026-06-01T09:00:00Z");

    @Autowired private DiveService diveService;
    @Autowired private UserRepository userRepository;
    @Autowired private DiveSiteRepository diveSiteRepository;

    private User owner;
    private long siteId;
    private long ocComputerId;
    private long pairedComputerId;
    private long unpairedCcrComputerId;
    private CcrUnit unit;
    private int diveNumber = 1;

    @BeforeEach
    void setUp() {
        owner =
                userRepository
                        .save(new UserEntity("ccr-auto-detect-it@test.ch", "hash", "Owner"))
                        .toRecord();
        siteId =
                diveSiteRepository
                        .save(
                                new DiveSiteEntity(
                                        "CCR Auto Detect IT Site",
                                        new Location(47.0, 8.0).toPoint()))
                        .toRecord()
                        .id();
        unit = diveService.createCcrUnit(owner, "Liberty", "", false, CcrMountPosition.BACKMOUNT);
        ocComputerId =
                diveService.getOrCreateDiveComputer(owner, "Suunto", "SN-OC", "Bailout").id();
        pairedComputerId =
                diveService.getOrCreateDiveComputer(owner, "Divesoft", "SN-CCR", "Handset").id();
        diveService.updateDiveComputer(owner, pairedComputerId, "Handset", unit.id());
        unpairedCcrComputerId =
                diveService.getOrCreateDiveComputer(owner, "Shearwater", "SN-SW", "Petrel").id();
    }

    @Test
    void aNewDiveTakesTheUnitFromItsSecondProfilesPairedComputer() {
        final var dive =
                saveDive(
                        profile(ocComputerId, START, null),
                        profile(pairedComputerId, START.plusSeconds(5), null));

        assertThat(Objects.requireNonNull(ccrUnitOf(dive)).id()).isEqualTo(unit.id());
        assertThat(hasCcrTag(dive)).isTrue();
    }

    @Test
    void closedCircuitSamplesTagADiveWithNoUnit() {
        final var dive = saveDive(profile(unpairedCcrComputerId, START, DiveMode.CC));

        assertThat(ccrUnitOf(dive)).isNull();
        assertThat(hasCcrTag(dive)).isTrue();
    }

    @Test
    void mergingInADiveFromAPairedComputerSetsTheUnitAndTheTag() {
        final var base = saveDive(profile(ocComputerId, START, null));
        final var handset = saveDive(profile(pairedComputerId, START.plusSeconds(5), null));
        assertThat(hasCcrTag(base)).isFalse();

        diveService.mergeProfiles(owner, base.id(), handset.id(), false);

        final var merged = reload(base);
        assertThat(merged.profiles()).hasSize(2);
        assertThat(Objects.requireNonNull(ccrUnitOf(merged)).id()).isEqualTo(unit.id());
        assertThat(hasCcrTag(merged)).isTrue();
    }

    @Test
    void movingAClosedCircuitProfileMovesTheTagWithIt() {
        final var target = saveDive(profile(ocComputerId, START, null));
        final var source =
                saveDive(profile(unpairedCcrComputerId, START.plusSeconds(5), DiveMode.CC));
        assertThat(hasCcrTag(source)).isTrue();

        diveService.moveProfiles(owner, target.id(), List.of(source.profiles().getFirst().id()));

        assertThat(hasCcrTag(reload(target))).isTrue();
        assertThat(hasCcrTag(reload(source))).isFalse();
    }

    private Dive saveDive(final DiveProfileUpload... profiles) {
        final var result =
                diveService.saveDive(
                        owner,
                        Optional.of(diveNumber++),
                        "ccr-auto-detect",
                        "",
                        null,
                        null,
                        null,
                        siteId,
                        List.of(profiles),
                        List.of());
        assertThat(result.isException()).isFalse();
        return diveService.getDiveById(owner, result.value().id()).orElseThrow();
    }

    private Dive reload(final Dive dive) {
        return diveService.getDiveById(owner, dive.id()).orElseThrow();
    }

    private static @Nullable CcrUnit ccrUnitOf(final Dive dive) {
        return Objects.requireNonNull(dive.configuration()).ccrUnit();
    }

    private static boolean hasCcrTag(final Dive dive) {
        return dive.tags().stream()
                .map(TagDefinition::autoDetectRule)
                .anyMatch(rule -> rule == AutoDetectRule.CCR);
    }

    private static DiveProfileUpload profile(
            final long computerId, final Instant start, final @Nullable DiveMode mode) {
        final var end = start.plusSeconds(1800);
        return new DiveProfileUpload(
                computerId,
                start,
                end,
                List.of(
                        sample(start, 0.0, mode),
                        sample(start.plusSeconds(900), 20.0, mode),
                        sample(end, 0.0, mode)));
    }

    private static DiveMeasurement sample(
            final Instant time, final double depth, final @Nullable DiveMode mode) {
        return new DiveMeasurement(
                time, null, depth, null, null, null, null, null, null, null, null, mode, null);
    }
}
