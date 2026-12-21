package ch.sthomas.stddivelogger.model.entity;

import ch.sthomas.stddivelogger.model.dive.profile.DecoStop;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurement;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurementWithId;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMode;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.Temperature;
import ch.sthomas.stddivelogger.model.entity.converter.DecoStopsToStringConverter;
import ch.sthomas.stddivelogger.model.entity.gas.GasEntity;
import ch.sthomas.stddivelogger.model.entity.gas.PO2Entity;

import jakarta.persistence.*;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Entity
@Table(name = "t_dive_measurements")
@SuppressWarnings("NullAway.Init")
public class DiveMeasurementEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "pk_dive_measurement_id", nullable = false)
    private Long id;

    @JdbcTypeCode(SqlTypes.INTERVAL_SECOND)
    @Column(name = "elapsed", nullable = false)
    private Duration elapsed;

    @Transient private @Nullable Instant unanchoredTime;

    @Column(name = "depth", nullable = false)
    private double depth;

    @Column(name = "temperature_celsius", nullable = true)
    private @Nullable Double temperatureCelsius;

    @OneToOne(
            cascade = CascadeType.ALL,
            fetch = FetchType.EAGER,
            optional = true,
            mappedBy = "measurement")
    private @Nullable PO2Entity po2;

    @Column(name = "rmv_liters", nullable = true)
    private @Nullable Double rmv;

    @Column(name = "n2", nullable = true)
    private @Nullable Double n2;

    @Column(name = "o2_tox", nullable = true)
    private @Nullable Double o2Tox;

    @Column(name = "cns", nullable = true)
    private @Nullable Double cns;

    @Enumerated(EnumType.STRING)
    @Column(name = "mode", nullable = true)
    private @Nullable DiveMode mode;

    @JdbcTypeCode(SqlTypes.JSON)
    @Convert(converter = DecoStopsToStringConverter.class)
    @Column(name = "deco_stops")
    private List<DecoStop> decoStops;

    @Column(name = "ndl_minutes", nullable = true)
    private @Nullable Integer ndlMinutes;

    @Column(name = "time_to_surface_seconds", nullable = true)
    private @Nullable Integer timeToSurfaceSeconds;

    @ManyToOne(cascade = CascadeType.PERSIST)
    @JoinColumn(name = "fk_gas_id")
    private @Nullable GasEntity gas;

    @JoinColumn(name = "fk_dive_profile_id")
    @ManyToOne(cascade = CascadeType.PERSIST, optional = false)
    private DiveProfileEntity profile;

    public DiveMeasurementEntity() {}

    public DiveMeasurementEntity(
            final DiveMeasurement diveMeasurement, @Nullable final GasEntity gas) {
        this.unanchoredTime = diveMeasurement.time();
        this.elapsed = Duration.ZERO;
        this.depth = diveMeasurement.depth();
        this.temperatureCelsius =
                Optional.ofNullable(diveMeasurement.temperature())
                        .map(Temperature::celsius)
                        .orElse(null);
        this.ndlMinutes =
                Optional.ofNullable(diveMeasurement.ndl())
                        .map(Duration::toMinutes)
                        .map(Long::intValue)
                        .orElse(null);
        this.timeToSurfaceSeconds =
                Optional.ofNullable(diveMeasurement.timeToSurface())
                        .map(Duration::toSeconds)
                        .map(Long::intValue)
                        .orElse(null);
        this.gas = gas;
        this.rmv = diveMeasurement.rmvLiters();
        this.n2 = diveMeasurement.n2();
        this.o2Tox = diveMeasurement.o2Tox();
        this.cns = diveMeasurement.cns();
        this.mode = diveMeasurement.mode();
        this.decoStops = Optional.ofNullable(diveMeasurement.deco()).orElse(List.of());
        this.po2 =
                Optional.ofNullable(diveMeasurement.po2())
                        .map(p -> new PO2Entity(p, this))
                        .orElse(null);
    }

    public DiveMeasurementEntity(
            final DiveMeasurementWithId diveMeasurementWithId, @Nullable final GasEntity gas) {
        this(diveMeasurementWithId.measurement(), gas);
        this.id = diveMeasurementWithId.id();
    }

    public DiveMeasurement toRecord() {
        return new DiveMeasurement(
                getTime(),
                Optional.ofNullable(temperatureCelsius)
                        .map(t -> new Temperature(t, Temperature.TemperatureUnit.CELSIUS))
                        .orElse(null),
                depth,
                Optional.ofNullable(ndlMinutes).map(Duration::ofMinutes).orElse(null),
                decoStops,
                Optional.ofNullable(gas).map(GasEntity::toRecord).orElse(null),
                Optional.ofNullable(po2).map(PO2Entity::toRecord).orElse(null),
                rmv,
                n2,
                o2Tox,
                cns,
                mode,
                Optional.ofNullable(timeToSurfaceSeconds).map(Duration::ofSeconds).orElse(null));
    }

    public DiveMeasurementWithId toRecordWithId() {
        // 0 until flushed - same not-yet-persisted case as DiveProfileEntity.toRecord above.
        return new DiveMeasurementWithId(toRecord(), id == null ? 0L : id);
    }

    public DiveMeasurementEntity setProfile(final DiveProfileEntity diveProfileEntity) {
        if (unanchoredTime != null) {
            elapsed = Duration.between(diveProfileEntity.getStart(), unanchoredTime);
            unanchoredTime = null;
        }
        this.profile = diveProfileEntity;
        return this;
    }

    public Long getId() {
        return id;
    }

    public List<DecoStop> getDecoStops() {
        return decoStops;
    }

    public double getDepth() {
        return depth;
    }

    public @Nullable DiveMode getMode() {
        return mode;
    }

    public @Nullable Integer getTimeToSurfaceSeconds() {
        return timeToSurfaceSeconds;
    }

    public Instant getTime() {
        return unanchoredTime != null ? unanchoredTime : profile.getStart().plus(elapsed);
    }

    public Duration getElapsed() {
        return elapsed;
    }

    public void rebase(final Duration delta) {
        elapsed = elapsed.plus(delta);
    }

    public @Nullable Duration getTimeToSurface() {
        return timeToSurfaceSeconds == null ? null : Duration.ofSeconds(timeToSurfaceSeconds);
    }
}
