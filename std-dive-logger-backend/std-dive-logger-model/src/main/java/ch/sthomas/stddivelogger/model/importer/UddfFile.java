package ch.sthomas.stddivelogger.model.importer;

import ch.sthomas.stddivelogger.model.dive.DiveNumber;
import ch.sthomas.stddivelogger.model.dive.conditions.Visibility;
import ch.sthomas.stddivelogger.model.dive.conditions.VisibilityFeeling;
import ch.sthomas.stddivelogger.model.dive.gear.CylinderRole;
import ch.sthomas.stddivelogger.model.dive.gear.DiveConfiguration;
import ch.sthomas.stddivelogger.model.dive.gear.DiveConfigurationCylinder;
import ch.sthomas.stddivelogger.model.dive.profile.DecoSettings;
import ch.sthomas.stddivelogger.model.dive.profile.DecoStop;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.CylinderSize;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.CylinderSizeUnit;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurement;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMode;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.Gas;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.PO2;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.Temperature;
import ch.sthomas.stddivelogger.model.dive.stats.DiveGasConsumption;
import ch.sthomas.stddivelogger.model.user.User;
import ch.sthomas.stddivelogger.utils.FileValidator;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonRootName;
import com.google.common.collect.MoreCollectors;
import com.vdurmont.semver4j.Semver;

import jakarta.validation.constraints.NotNull;

import org.apache.commons.lang3.builder.EqualsBuilder;
import org.apache.commons.lang3.builder.HashCodeBuilder;
import org.apache.commons.lang3.builder.ToStringBuilder;
import org.apache.commons.lang3.tuple.Pair;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.dataformat.xml.annotation.JacksonXmlElementWrapper;
import tools.jackson.dataformat.xml.annotation.JacksonXmlProperty;

import java.math.BigDecimal;
import java.text.MessageFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonRootName("uddf")
public record UddfFile(
        String version,
        UddfGenerator generator,
        UddfDiver diver,
        @JacksonXmlProperty(localName = "divesite") @Nullable UddfDiveSite diveSite,
        @JacksonXmlProperty(localName = "gasdefinitions") List<UddfGasMix> gasDefinitions,
        @JacksonXmlProperty(localName = "decomodel") Map<String, UddfDecoModel> decoModel,
        @JacksonXmlProperty(localName = "profiledata") @Nullable UddfProfileData profileData,
        @JacksonXmlProperty(localName = "tablegeneration") UddfTableGeneration tableGeneration) {
    private static final Logger logger = LoggerFactory.getLogger(UddfFile.class);
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final BigDecimal BD_NANOS_PER_SECOND =
            BigDecimal.valueOf((double) NANOS_PER_SECOND);

    public static boolean validate(final UddfFile uddfFile, final int entry) {
        final var version = new Semver(uddfFile.version, Semver.SemverType.LOOSE);
        if (version.isLowerThan("3.0.0") || version.isGreaterThanOrEqualTo("4.0.0")) {
            throw new IllegalArgumentException(
                    MessageFormat.format("UDDF file version {0} not supported", version));
        }

        if (uddfFile.profileData == null || uddfFile.profileData.repetitionGroup == null) {
            throw new IllegalArgumentException("Profile Data is null, cannot extract dive.");
        }
        if (entry > uddfFile.getEntries()) {
            throw new IllegalArgumentException(
                    MessageFormat.format(
                            "Failed to extract entry {0} from file, only has {1} entries",
                            entry, uddfFile.getEntries()));
        }
        if (uddfFile.profileData.repetitionGroup.get(entry).dive.samples.waypoint().size() <= 2) {
            logger.info(
                    "Repetition group {} has too few waypoints: {}, skipping.",
                    entry,
                    uddfFile.profileData.repetitionGroup.get(entry).dive.samples);
            return false;
        }
        return true;
    }

    // profileData is only @Nullable to model malformed/unexpected input during deserialization;
    // callers must invoke validate(this, entry) first, which rejects a null/incomplete
    // profileData before any of the methods below ever run.
    @SuppressWarnings("NullAway")
    public int getEntries() {
        return profileData.repetitionGroup.size();
    }

    @SuppressWarnings("NullAway")
    public Optional<DiveNumber> exportDiveNumber(final int entry) {
        return diveNumber(Objects.requireNonNull(profileData.repetitionGroup.get(entry).dive));
    }

    @SuppressWarnings("NullAway")
    public Instant exportStart(final int entry) {
        return getStart(Objects.requireNonNull(profileData.repetitionGroup.get(entry)).dive);
    }

    @SuppressWarnings("NullAway")
    public Instant exportEnd(final int entry) {
        return getEnd(Objects.requireNonNull(profileData.repetitionGroup.get(entry)).dive);
    }

    @SuppressWarnings("NullAway")
    public String exportNotes(final int entry) {
        return getNotes(profileData.repetitionGroup.get(entry).dive);
    }

    @SuppressWarnings("NullAway")
    public Optional<Visibility> exportVisibility(final int entry) {
        return getVisibility(profileData.repetitionGroup.get(entry).dive);
    }

    @SuppressWarnings("NullAway")
    public DiveGasConsumption exportGasConsumption(final int entry) {
        return getGasConsumption(profileData.repetitionGroup.get(entry).dive, gasDefinitions);
    }

    @SuppressWarnings("NullAway")
    public List<DiveMeasurement> exportMeasurements(final int entry) {
        return getMeasurements(profileData.repetitionGroup.get(entry).dive, gasDefinitions);
    }

    static Optional<DiveNumber> diveNumber(final UddfProfileDataDive dive) {
        final var number = dive.infoBeforeDive.divenumber;
        if (number == null || number.isBlank()) {
            return Optional.empty();
        }
        // Every branch below is best-effort: a divenumber this method can't confidently parse
        // (garbage text, an out-of-range/zero/negative value the DiveNumber record itself
        // rejects, an unexpected dotted shape) should fall back to "no guess" rather than let
        // NumberFormatException/IllegalArgumentException escape and fail the whole dive entry -
        // NumberFormatException is itself an IllegalArgumentException, so catching the latter
        // covers both the parse failures and DiveNumber's own validation in one place.
        try {
            if (number.startsWith("+") || number.startsWith("-")) {
                // Shearwater's UDDF export marks a dive's paired OC-bailout/CC companion profile
                // with a "+"- or "-"-prefixed divenumber referencing the same base number -
                // either sign means "attach to that dive" here, so both take the same fractional
                // path (the sign itself carries no extra meaning we act on).
                final var anyNonZeroFraction = 1;
                return Optional.of(
                        new DiveNumber(Integer.parseInt(number.substring(1)), anyNonZeroFraction));
            }
            return Optional.of(new DiveNumber(Integer.parseInt(number)));
        } catch (final IllegalArgumentException e) {
            if (number.contains(".")) {
                try {
                    return Optional.of(
                            new DiveNumber(
                                    Integer.parseInt(number.substring(0, number.indexOf('.'))),
                                    Integer.parseInt(number.substring(number.indexOf('.') + 2))));
                } catch (final IllegalArgumentException | StringIndexOutOfBoundsException e2) {
                    return Optional.empty();
                }
            }
            return Optional.empty();
        }
    }

    /** UDDF is SI throughout: pressures in Pa, volumes in m³. */
    private static final double PASCAL_PER_BAR = 100_000;

    private static final double LITERS_PER_CUBIC_METER = 1000;

    /**
     * Surface litres drawn from the tanks: Σ volume × pressure drop over tanks carrying both.
     * {@code breathingconsumptionvolume} is a rate (m³/s at an unstated pressure), not a total -
     * not used. {@link DiveGasConsumption#EMPTY} when the tanks became cylinders (see {@link
     * #getCylinders}), whose consumption is then calculated, or when no tank has a volume.
     */
    static DiveGasConsumption getGasConsumption(
            final UddfProfileDataDive dive, final List<UddfGasMix> gasDefinitions) {
        if (dive.tankdata == null || !getCylinders(dive, gasDefinitions).isEmpty()) {
            return DiveGasConsumption.EMPTY;
        }
        final var totalLiters =
                dive.tankdata.stream()
                        .map(UddfTankData::surfaceLitersUsed)
                        .filter(Objects::nonNull)
                        .mapToDouble(Double::doubleValue)
                        .sum();
        return totalLiters > 0
                ? new DiveGasConsumption(0, 0, totalLiters)
                : DiveGasConsumption.EMPTY;
    }

    @SuppressWarnings("NullAway")
    public DiveConfiguration exportConfiguration(final User user, final int entry) {
        final var empty = DiveConfiguration.createEmpty(user);
        return new DiveConfiguration(
                empty.suit(),
                empty.base(),
                empty.weight(),
                empty.weightFeeling(),
                getCylinders(profileData.repetitionGroup.get(entry).dive, gasDefinitions),
                empty.ccrUnit(),
                empty.secondaryCcrUnit(),
                empty.adHocSuitType());
    }

    /**
     * One OC cylinder per {@code tankdata} with a real start and end pressure - but only when its
     * gas is known, never guessed: the tank's own mix link, or, without one, the only gas breathed
     * all dive (a tank whose pressure dropped must have held it). A multi-gas dive's unlinked tanks
     * and any closed-circuit dive (diluent / O2 / bailout can't be told apart) yield none. Size is
     * {@code tankvolume}, else 0 L ("unknown"), like the Shearwater database import.
     */
    static List<DiveConfigurationCylinder> getCylinders(
            final UddfProfileDataDive dive, final List<UddfGasMix> gasDefinitions) {
        if (dive.tankdata == null) {
            return List.of();
        }
        final var measurements = getMeasurements(dive, gasDefinitions);
        if (measurements.stream().anyMatch(m -> m.mode() == DiveMode.CC)) {
            return List.of();
        }
        final var breathed =
                measurements.stream()
                        .map(DiveMeasurement::gas)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
        final var onlyGas = breathed.size() == 1 ? breathed.getFirst() : null;
        final var cylinders = new ArrayList<DiveConfigurationCylinder>();
        for (final var tank : dive.tankdata) {
            if (tank.pressureStart == null
                    || tank.pressureEnd == null
                    || tank.pressureStart <= 0
                    || tank.pressureEnd <= 0) {
                continue;
            }
            final var gas =
                    tank.linkedMix(gasDefinitions)
                            .map(mix -> new Gas(mix.o2, mix.he))
                            .orElse(tank.pressureDropped() ? onlyGas : null);
            if (gas == null) {
                continue;
            }
            final var liters =
                    tank.tankVolume != null && tank.tankVolume > 0
                            ? tank.tankVolume * LITERS_PER_CUBIC_METER
                            : 0;
            cylinders.add(
                    new DiveConfigurationCylinder(
                            0,
                            new CylinderSize(CylinderSizeUnit.LITER, liters),
                            null,
                            tank.pressureStart / PASCAL_PER_BAR,
                            tank.pressureEnd / PASCAL_PER_BAR,
                            "",
                            gas,
                            CylinderRole.OC,
                            List.of()));
        }
        return List.copyOf(cylinders);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfGenerator(
            String name,
            String type,
            UddfManufacturer manufacturer,
            String version,
            Instant datetime) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfManufacturer(String id, String name, UddfAddress address, UddfContact contact) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfAddress(
            String street, String city, String postcode, String country, String province) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfContact(String language, String phone, String fax, String email, String homepage) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfDiver(
            @JacksonXmlProperty(localName = "owner") UddfOwner owner, @Nullable UddfBuddy buddy) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfOwner(@Nullable UddfOwnerEquipment equipment) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfOwnerEquipment(
            @JacksonXmlProperty(localName = "divecomputer")
                    UddfOwnerEquipmentDiveComputer diveComputer) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfOwnerEquipmentDiveComputer(
            String id,
            String name,
            UddfManufacturer manufacturer,
            String model,
            @JacksonXmlProperty(localName = "serialnumber") String serialNumber,
            UddfNotes notes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfNotes(
            @JacksonXmlElementWrapper(useWrapping = false) @JacksonXmlProperty(localName = "para")
                    List<String> parameters) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfBuddy(
            String id, @JacksonXmlProperty(localName = "personal") UddfPersonal personal) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfPersonal(@Nullable String firstname, @Nullable String lastname) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfDiveSite(UddfSite site) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfSite(String id, UddfGeography geography) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfGeography(String location) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfGasMix(
            String id,
            String name,
            double o2,
            double he,
            @JacksonXmlProperty(localName = "maximumpo2") double maximumPO2) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfDecoModel(
            @JacksonXmlProperty(isAttribute = true) String id,
            @JacksonXmlProperty(localName = "gradientfactorhigh") Integer gfHigh,
            @JacksonXmlProperty(localName = "gradientfactorlow") Integer gfLow) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfTableGeneration(
            @JacksonXmlProperty(localName = "calculateprofile")
                    UddfTableGenerationCalculateProfile calculateProfile) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfTableGenerationCalculateProfile(UddfTableGenerationProfile profile) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfTableGenerationProfile(String id, int density, String decomodel) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UddfProfileData(
            @NotNull
                    @JacksonXmlProperty(localName = "repetitiongroup")
                    @JacksonXmlElementWrapper(useWrapping = false)
                    List<UddfProfileRepetitionGroup> repetitionGroup) {
        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof UddfProfileData(final var group))) return false;
            return new EqualsBuilder().append(repetitionGroup, group).isEquals();
        }

        @Override
        public int hashCode() {
            return new HashCodeBuilder(17, 37).append(repetitionGroup).toHashCode();
        }

        public UddfProfileRepetitionGroup getData(final int i) {
            return Objects.requireNonNull(repetitionGroup.get(i));
        }

        @Override
        public String toString() {
            return new ToStringBuilder(this).append("repetitionGroup", repetitionGroup).toString();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UddfProfileRepetitionGroup(
            @Nullable @JacksonXmlProperty(isAttribute = true) String id, UddfProfileDataDive dive) {
        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof UddfProfileRepetitionGroup(final var id1, final var dive1)))
                return false;
            return new EqualsBuilder().append(id, id1).append(dive, dive1).isEquals();
        }

        @Override
        public int hashCode() {
            return new HashCodeBuilder(17, 37).append(id).append(dive).toHashCode();
        }

        @Override
        public String toString() {
            return new ToStringBuilder(this).append("id", id).append("dive", dive).toString();
        }

        public boolean timeIsValid() {
            final var time = dive.infoBeforeDive.datetime;
            return FileValidator.timeIsValid(time);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfProfileDataDive(
            String id,
            Object applicationdata,
            @JacksonXmlProperty(localName = "informationbeforedive")
                    UddfInfoBeforeDive infoBeforeDive,
            @Nullable @JacksonXmlElementWrapper(useWrapping = false) List<UddfTankData> tankdata,
            UddfSamples samples,
            @JacksonXmlProperty(localName = "informationafterdive")
                    UddfInfoAfterDive infoAfterDive) {
        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o
                    instanceof
                    UddfProfileDataDive(
                            final var id1,
                            final var applicationdata1,
                            final var beforeDive,
                            final var _,
                            final var samples1,
                            final var afterDive))) return false;
            return new EqualsBuilder()
                    .append(id, id1)
                    .append(samples.waypoint.toArray(), samples1.waypoint.toArray())
                    .append(applicationdata, applicationdata1)
                    .append(infoAfterDive, afterDive)
                    .append(infoBeforeDive, beforeDive)
                    .isEquals();
        }

        @Override
        public int hashCode() {
            return new HashCodeBuilder(17, 37)
                    .append(id)
                    .append(samples.waypoint.size())
                    .toHashCode();
        }

        @Override
        public String toString() {
            return new ToStringBuilder(this)
                    .append("id", id)
                    .append("samples.size", samples.waypoint().size())
                    .append("applicationdata", applicationdata)
                    .append("infoBeforeDive", infoBeforeDive)
                    .append("infoAfterDive", infoAfterDive)
                    .toString();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfInfoBeforeDive(
            @JacksonXmlElementWrapper(useWrapping = false) List<Link> link,
            @Nullable String divenumber,
            Instant datetime,
            double airtemperature,
            SurfaceIntervalBeforeDive surfaceintervalbeforedive,
            EquipmentUsed equipmentused,
            double surfacepressure) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfInfoAfterDive(
            @JacksonXmlProperty(localName = "greatestdepth") double maxDepth,
            String visibility,
            @Nullable UddfNotes notes,
            @JacksonXmlProperty(localName = "anysymptoms") NotesContainer anySymptoms,
            @JacksonXmlProperty(localName = "diveduration") double duration,
            NotesContainer observations,
            @JacksonXmlProperty(localName = "averagedepth") double avgDepth) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record NotesContainer(UddfNotes notes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Link(@JacksonXmlProperty(isAttribute = true) String ref) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SurfaceIntervalBeforeDive(Integer passedtime) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EquipmentUsed(@JacksonXmlElementWrapper(useWrapping = false) List<Link> link) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfTankData(
            // Absent in Shearwater's export - it links no tank to a mix.
            @JacksonXmlProperty(localName = "link") @Nullable Link link,
            @JacksonXmlProperty(localName = "tankvolume") @Nullable Double tankVolume,
            @JacksonXmlProperty(localName = "tankpressurebegin") @Nullable Double pressureStart,
            @JacksonXmlProperty(localName = "tankpressureend") @Nullable Double pressureEnd,
            @JacksonXmlProperty(localName = "breathingconsumptionvolume")
                    @Nullable Double breathingVolume) {

        /** Volume × pressure drop, or null without a volume or a pressure drop. */
        @Nullable Double surfaceLitersUsed() {
            if (tankVolume == null
                    || tankVolume <= 0
                    || pressureStart == null
                    || pressureEnd == null
                    || pressureStart <= pressureEnd) {
                return null;
            }
            return tankVolume
                    * LITERS_PER_CUBIC_METER
                    * (pressureStart - pressureEnd)
                    / PASCAL_PER_BAR;
        }

        boolean pressureDropped() {
            return pressureStart != null && pressureEnd != null && pressureStart > pressureEnd;
        }

        Optional<UddfGasMix> linkedMix(final List<UddfGasMix> mixes) {
            if (link == null) {
                return Optional.empty();
            }
            return mixes.stream().filter(mix -> mix.id().equals(link.ref())).findFirst();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfSamples(@JacksonXmlElementWrapper(useWrapping = false) List<UddfSample> waypoint) {
        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof UddfSamples(final var waypoint1))) return false;
            logger.info("Comparing sizes: {}, {}", waypoint, waypoint1);
            if (waypoint.size() != waypoint1.size()) return false;
            var builder = new EqualsBuilder();
            for (var i = 0; i < waypoint.size(); i++) {
                builder = builder.append(waypoint.get(i), waypoint1.get(i));
            }
            return builder.isEquals();
        }

        @Override
        public int hashCode() {
            return new HashCodeBuilder(17, 37).append(waypoint.size()).toHashCode();
        }
    }

    /** <a href="https://www.streit.cc/extern/uddf_v321/en/waypoint.html">Waypoint Standard<a> */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfSample(
            @JacksonXmlProperty(localName = "batterychargecondition") double battery,
            @JacksonXmlProperty(localName = "calculatedpo2") @Nullable Double calcPO2,
            @Nullable Integer cns,
            @JacksonXmlElementWrapper(useWrapping = false)
                    @JacksonXmlProperty(localName = "decostop")
                    @Nullable List<UddfDecoStop> decoStop,
            double depth,
            @JacksonXmlProperty(localName = "divetime") double seconds,
            @JacksonXmlProperty(localName = "gradientfactor") int gf,
            @JacksonXmlProperty(localName = "heading") double compassHeading,
            @JacksonXmlProperty(localName = "measuredpo2") @Nullable Double measuredPO2,
            @JacksonXmlProperty(localName = "divemode") @Nullable UddfDiveMode diveMode,
            @JacksonXmlProperty(localName = "nodecotime") int ndl,
            @JacksonXmlProperty(localName = "otu") @Nullable Double otu,
            @JacksonXmlProperty(localName = "setpo2") @Nullable Double setPO2,
            @JacksonXmlProperty(localName = "remainingo2time") double remainingO2Seconds,
            @Nullable UddfSwitchMix switchmix,
            @JacksonXmlProperty(localName = "tankpressure") double tankPressure,
            @JacksonXmlProperty(localName = "temperature") double kelvin) {
        public Pair<DiveMeasurement, Gas> toRecord(
                final Instant start,
                final List<UddfGasMix> mixes,
                @Nullable final Gas previousGas,
                final @Nullable Double cnsWhenOmitted) {
            final var gas =
                    Optional.ofNullable(switchmix)
                            .flatMap(mix ->
                                    mixes.stream()
                                            .filter(candidate -> candidate.id().equals(mix.ref))
                                            .collect(MoreCollectors.toOptional()))
                            .map(mix -> new Gas(mix.o2, mix.he))
                            .orElse(previousGas);
            // RMV isn't in the UDDF waypoint schema - it only has a per-tank aggregate
            // (breathingconsumptionvolume, one figure for the whole dive), not a per-sample
            // reading. Deriving a true per-sample SAC/RMV would need the per-waypoint
            // tankPressure below plus the matching tank's volume from UddfTankData, tracked
            // across consecutive samples - a real feature, not a one-line fix, so left
            // unpopulated here rather than guessed at.
            final var po2 = PO2.fromOrNull(setPO2, measuredPO2, calcPO2);
            final var time = getDurationFromSeconds(seconds);
            final var temperature = importTemperature(kelvin);
            return Pair.of(
                    new DiveMeasurement(
                            start.plus(time),
                            temperature.orElse(null),
                            depth,
                            Duration.ofSeconds(ndl),
                            Optional.ofNullable(decoStop).stream()
                                    .flatMap(List::stream)
                                    .map(UddfDecoStop::toRecord)
                                    .toList(),
                            gas,
                            po2,
                            null,
                            // gf (gradient factor) has no matching field on DiveMeasurement - it
                            // was previously mis-stored here as n2, which is nitrogen loading, a
                            // completely different value. Left null until a real gf field exists.
                            null,
                            null,
                            cns != null ? Double.valueOf(cns) : cnsWhenOmitted,
                            toMode(diveMode),
                            // UDDF has no time-to-surface field. The decostop durations are the
                            // stop time, not TTS (which includes the ascent), so nothing is
                            // passed off as TTS here - see DiveMeasurement#timeToSurface.
                            null),
                    gas);
        }

        private static @Nullable DiveMode toMode(final @Nullable UddfDiveMode diveMode) {
            if (diveMode == null || diveMode.type() == null) {
                return null;
            }
            return switch (diveMode.type()) {
                case "closedcircuit" -> DiveMode.CC;
                case "opencircuit" -> DiveMode.OC;
                default -> null;
            };
        }

        private Optional<Temperature> importTemperature(final double temp) {
            if (temp == 0.0) {
                return Optional.empty();
            }
            if (temp <= 32) {
                return Optional.of(new Temperature(temp, Temperature.TemperatureUnit.CELSIUS));
            }
            if (temp <= 100) {
                return Optional.of(
                        new Temperature(temp, Temperature.TemperatureUnit.FAHRENHEIT).asCelsius());
            }
            return Optional.of(
                    new Temperature(temp, Temperature.TemperatureUnit.KELVIN).asCelsius());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfDecoStop(
            @JacksonXmlProperty(isAttribute = true) String kind,
            @JacksonXmlProperty(isAttribute = true) int decodepth,
            @JacksonXmlProperty(localName = "duration", isAttribute = true) String seconds) {
        public DecoStop toRecord() {
            return new DecoStop(kind, decodepth, Long.parseLong(seconds));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfSwitchMix(@JacksonXmlProperty(isAttribute = true) String ref) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UddfDiveMode(@JacksonXmlProperty(isAttribute = true) String type) {}

    public @Nullable String exportSite() {
        return Optional.ofNullable(diveSite)
                .map(UddfDiveSite::site)
                .map(UddfSite::geography)
                .map(UddfGeography::location)
                .orElse(null);
    }

    public @Nullable String exportBuddyString() {
        if (diver.buddy() == null) {
            return "";
        }
        final var firstName = diver.buddy().personal().firstname();
        final var lastName = diver.buddy().personal().lastname();
        if (firstName == null && lastName == null) {
            return null;
        }
        if (firstName == null) {
            return lastName;
        }
        if (lastName == null) {
            return firstName;
        }

        return firstName + " " + lastName;
    }

    static Instant getStart(final UddfProfileDataDive dive) {
        return dive.infoBeforeDive.datetime;
    }

    static Instant getEnd(final UddfProfileDataDive dive) {
        return getStart(dive).plus(getDurationFromSeconds(dive.infoAfterDive.duration));
    }

    public String exportDiveComputerManufacturer() {
        if (diver.owner.equipment == null) {
            return "Unknown Manufacturer";
        }

        return diver.owner.equipment.diveComputer.manufacturer.name;
    }

    public String exportDiveComputerName() {
        if (diver.owner.equipment == null) {
            return "Unknown Dive Computer";
        }
        return diver.owner.equipment.diveComputer.name;
    }

    /**
     * The file's {@code <decomodel>} (algorithm + gradient factors), the dive's surface pressure
     * and the device's CNS / OTU: the end figure is the series' maximum, as both only grow during a
     * dive. A series no waypoint carries (Shearwater exports no OTU) stays null, not 0.
     */
    public @Nullable DecoSettings exportDecoSettings(final int entry) {
        final var details = new DecoSettings.Details();
        String algorithm = null;
        Integer gfLow = null;
        Integer gfHigh = null;
        if (decoModel != null) {
            for (final var model : decoModel.entrySet()) {
                final var value = model.getValue();
                final var id = value != null && value.id() != null ? value.id() : null;
                algorithm = DecoSettings.normalize(id != null ? id : model.getKey());
                details.put("decomodel", id != null ? model.getKey() + ":" + id : model.getKey());
                if (value != null) {
                    gfLow = value.gfLow();
                    gfHigh = value.gfHigh();
                }
            }
        }
        final var data = profileData;
        if (data == null || data.repetitionGroup == null) {
            return null;
        }
        final var dive = Objects.requireNonNull(data.repetitionGroup.get(entry)).dive;
        final Double surfaceMbar =
                dive.infoBeforeDive != null && dive.infoBeforeDive.surfacepressure > 0
                        ? dive.infoBeforeDive.surfacepressure / 100.0
                        : null;
        final var waypoints = dive.samples.waypoint();
        Double startCns = null;
        Double endCns = null;
        Double startOtu = null;
        Double endOtu = null;
        if (waypoints.stream().anyMatch(w -> w.cns() != null)) {
            startCns = Optional.ofNullable(waypoints.getFirst().cns()).orElse(0).doubleValue();
            endCns = maxOf(waypoints.stream().map(UddfSample::cns));
        }
        if (waypoints.stream().anyMatch(w -> w.otu() != null)) {
            startOtu = Optional.ofNullable(waypoints.getFirst().otu()).orElse(0.0);
            endOtu = maxOf(waypoints.stream().map(UddfSample::otu));
        }
        String implementation = null;
        if (diver != null && diver.owner != null && diver.owner.equipment != null) {
            final var computer = diver.owner.equipment.diveComputer;
            if (computer != null) {
                implementation = computer.manufacturer != null ? computer.manufacturer.name : null;
                details.put("diveComputerModel", computer.model);
            }
        }
        if (generator != null) {
            details.put("generator", generator.name).put("generatorVersion", generator.version);
        }
        return new DecoSettings(
                algorithm,
                implementation,
                gfLow,
                gfHigh,
                null,
                surfaceMbar,
                null,
                startCns,
                endCns,
                startOtu,
                endOtu,
                null,
                null,
                null,
                details.build());
    }

    private static double maxOf(final Stream<? extends @Nullable Number> values) {
        return values.filter(Objects::nonNull).mapToDouble(Number::doubleValue).max().orElse(0);
    }

    public String exportDiveComputerSerialNumber() {
        if (diver.owner.equipment == null) {
            return "Unknown Dive Computer Serial Number";
        }
        return diver.owner.equipment.diveComputer.serialNumber;
    }

    static List<DiveMeasurement> getMeasurements(
            final UddfProfileDataDive dive, final List<UddfGasMix> gasDefinitions) {
        final var measurements = dive.samples.waypoint;
        final var list = new ArrayList<DiveMeasurement>(measurements.size());
        Gas previousGas = null;
        // Shearwater omits <cns> while it is still 0, so it reads 0 until the first reading - but
        // stays unknown on a dive that never reports CNS at all.
        Double cnsWhenOmitted = measurements.stream().anyMatch(m -> m.cns() != null) ? 0.0 : null;
        for (final var m : measurements) {
            if (m.cns() != null) {
                cnsWhenOmitted = null;
            }
            final var res = m.toRecord(getStart(dive), gasDefinitions, previousGas, cnsWhenOmitted);
            list.add(res.getLeft());
            previousGas = res.getRight();
        }
        return list;
    }

    public List<String> getBuddies() {
        final var buddies = exportBuddyString();
        if (buddies == null) {
            return List.of();
        }

        return getSeparator(buddies)
                .map(separator ->
                        Arrays.stream(buddies.trim().split(separator))
                                .map(String::trim)
                                .filter(String::isBlank)
                                .toList())
                .orElseGet(() -> List.of(buddies));
    }

    static String getNotes(final UddfProfileDataDive dive) {
        if (dive.infoAfterDive.notes() == null) {
            return "";
        }
        return String.join("\n", dive.infoAfterDive.notes().parameters());
    }

    static Optional<Visibility> getVisibility(final UddfProfileDataDive dive) {
        final var s = dive.infoAfterDive.visibility;
        if (s == null) {
            return Optional.empty();
        }
        final var string = s.trim();
        if (string.endsWith("m")) {
            try {
                return Optional.of(
                        new Visibility(
                                Double.parseDouble(string.substring(0, string.indexOf('m'))),
                                string,
                                null));
            } catch (final NumberFormatException e) {
                logger.info(
                        "String {} looks like a visibility in meters, but could not parse",
                        string,
                        e);
            } catch (final IllegalArgumentException e) {
                logger.info("String {} is an invalid visibility in meters", string, e);
            }
        }
        final var feeling = VisibilityFeeling.from(string);
        return Optional.of(new Visibility(null, string, feeling));
    }

    private Optional<String> getSeparator(final String s) {
        if (s.contains(",")) {
            return Optional.of(",");
        }
        if (s.contains("\n")) {
            return Optional.of("\n");
        }
        if (s.contains(";")) {
            return Optional.of(";");
        }
        return Optional.empty();
    }

    public static Duration getDurationFromSeconds(final double seconds) {
        return Duration.ofNanos(
                BigDecimal.valueOf(seconds).multiply(BD_NANOS_PER_SECOND).longValue());
    }
}
