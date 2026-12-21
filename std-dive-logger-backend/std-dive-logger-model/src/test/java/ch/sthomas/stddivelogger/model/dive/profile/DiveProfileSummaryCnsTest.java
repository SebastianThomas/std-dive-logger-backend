package ch.sthomas.stddivelogger.model.dive.profile;

import static org.assertj.core.api.Assertions.assertThat;

import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurement;
import ch.sthomas.stddivelogger.model.dive.profile.measurement.DiveMeasurementWithId;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Start / end CNS out of a profile's samples - see {@link DiveProfile#getSummary}. */
class DiveProfileSummaryCnsTest {

    private static final Instant START = Instant.parse("2026-06-01T09:00:00Z");

    private static DiveProfileSummary summaryOf(final @Nullable Double... cns) {
        final var measurements = new ArrayList<DiveMeasurementWithId>();
        for (var i = 0; i < cns.length; i++) {
            measurements.add(
                    new DiveMeasurementWithId(
                            new DiveMeasurement(
                                    START.plusSeconds(60L * i),
                                    null,
                                    10,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    cns[i],
                                    null,
                                    null),
                            i));
        }
        return DiveProfile.getSummary(
                START, START.plusSeconds(60L * (cns.length - 1)), measurements, List.of());
    }

    @Test
    void aSingleEndOfDiveTotalIsNotAlsoTheStart() {
        final var summary = summaryOf(null, null, 8.0);

        assertThat(summary.startCNS()).isNull();
        assertThat(summary.endCNS()).isEqualTo(8.0);
    }

    @Test
    void aSeriesGivesItsFirstAndLastReading() {
        final var summary = summaryOf(null, 3.0, 5.0, null);

        assertThat(summary.startCNS()).isEqualTo(3.0);
        assertThat(summary.endCNS()).isEqualTo(5.0);
    }
}
