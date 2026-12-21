package ch.sthomas.stddivelogger.analytics.maps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.sthomas.stddivelogger.data.service.MapsImportKind;
import ch.sthomas.stddivelogger.data.service.MapsImportRunStore;

import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

class MapsImportJobLauncherTest {

    private final List<Job> jobs = new ArrayList<>();
    private final MapsImportRunStore runs = mock(MapsImportRunStore.class);
    private MapsImportJobLauncher launcher;

    @BeforeEach
    void setUp() {
        final var stateCalculator = mock(MapsImportStateCalculator.class);
        when(stateCalculator.calculate(any())).thenAnswer(call -> "state-" + call.getArgument(0));
        final var runIds = new AtomicLong();
        when(runs.plan(any(), anyString(), any(), any(), anyString(), anyString()))
                .thenAnswer(call -> runIds.incrementAndGet());
        when(runs.startPromotionAttempt(anyLong())).thenReturn(false);
        launcher =
                new MapsImportJobLauncher(
                        mock(KubernetesClient.class),
                        new MapsImportProperties(),
                        new MapsImportJobFactory(),
                        stateCalculator,
                        runs) {
                    @Override
                    List<Job> importJobs() {
                        return List.copyOf(jobs);
                    }

                    @Override
                    void submit(final Job job) {
                        jobs.add(job);
                    }
                };
    }

    @Test
    void launchesTheSourcesOneAfterTheOther() {
        launcher.launchConfiguredImport();
        assertThat(kinds()).containsExactly(MapsImportKind.OSM.name());

        launcher.reconcile();
        assertThat(kinds()).as("CGAZ waits while OSM runs").hasSize(1);

        complete(jobs.getFirst());
        launcher.reconcile();
        assertThat(kinds()).containsExactly(MapsImportKind.OSM.name(), MapsImportKind.CGAZ.name());
    }

    @Test
    void queuesOnlySourcesWithoutAnActiveJob() {
        jobs.add(new MapsImportJobFactory().createOsmImport("running-osm", 99, "url", "", "db"));

        launcher.launchConfiguredImport();
        assertThat(jobs).as("CGAZ waits for the running OSM import").hasSize(1);

        complete(jobs.getFirst());
        launcher.reconcile();
        launcher.reconcile();
        assertThat(kinds()).containsExactly(MapsImportKind.OSM.name(), MapsImportKind.CGAZ.name());
    }

    private List<String> kinds() {
        return jobs.stream()
                .map(job -> job.getMetadata().getLabels().get(MapsImportJobFactory.KIND_LABEL))
                .toList();
    }

    private void complete(final Job job) {
        jobs.set(
                jobs.indexOf(job),
                new JobBuilder(job)
                        .withStatus(
                                new JobStatusBuilder()
                                        .addNewCondition()
                                        .withType("Complete")
                                        .withStatus("True")
                                        .endCondition()
                                        .build())
                        .build());
    }
}
