package ch.sthomas.stddivelogger.analytics.maps;

import ch.sthomas.stddivelogger.data.service.MapsImportKind;
import ch.sthomas.stddivelogger.data.service.MapsImportRunStore;

import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "maps.import.kubernetes.enabled", havingValue = "true")
public class MapsImportJobLauncher {
    private static final Logger LOG = LoggerFactory.getLogger(MapsImportJobLauncher.class);
    private static final DateTimeFormatter NAME_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final KubernetesClient kubernetes;
    private final MapsImportProperties properties;
    private final MapsImportJobFactory factory;
    private final MapsImportStateCalculator stateCalculator;
    private final MapsImportRunStore runs;

    /**
     * Sources waiting for their turn: one import Job at a time, since two at once starved the node
     * of memory (2026-12-20). In memory only; a restart drops the queue until the next weekly run
     * or a configuration change.
     */
    private final Set<MapsImportKind> pending = EnumSet.noneOf(MapsImportKind.class);

    public MapsImportJobLauncher(
            final KubernetesClient kubernetes,
            final MapsImportProperties properties,
            final MapsImportJobFactory factory,
            final MapsImportStateCalculator stateCalculator,
            final MapsImportRunStore runs) {
        this.kubernetes = kubernetes;
        this.properties = properties;
        this.factory = factory;
        this.stateCalculator = stateCalculator;
        this.runs = runs;
    }

    /** Queues an import for every boundary source that has no active Job and starts the first. */
    public synchronized void launchConfiguredImport() {
        for (final MapsImportKind kind : MapsImportKind.values()) {
            if (!hasActiveImport(kind)) pending.add(kind);
        }
        launchNextPending();
    }

    /**
     * Queues an import for every source whose configuration changed and starts the first.
     *
     * @return whether any import was queued
     */
    public synchronized boolean launchIfStateChanged() {
        boolean queued = false;
        for (final MapsImportKind kind : MapsImportKind.values()) {
            final String state = stateCalculator.calculate(kind);
            if (state.equals(runs.latestRunState(kind)) || hasActiveImport(kind)) continue;
            queued |= pending.add(kind);
        }
        launchNextPending();
        return queued;
    }

    /** Starts the next queued import once no import Job is active. */
    synchronized void launchNextPending() {
        if (pending.isEmpty() || importJobs().stream().anyMatch(MapsImportJobLauncher::isActive)) {
            return;
        }
        final MapsImportKind kind = pending.iterator().next();
        pending.remove(kind);
        launchConfiguredImport(kind, stateCalculator.calculate(kind));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void launchChangedImportOnStartup() {
        try {
            if (launchIfStateChanged()) {
                LOG.info("Maps import configuration state changed; queued a replacement import");
            }
        } catch (RuntimeException exception) {
            // Import orchestration must never make the analytics service or the last-known-good
            // boundary data unavailable.
            LOG.error("Could not evaluate or launch the startup maps import", exception);
        }
    }

    private long launchConfiguredImport(final MapsImportKind kind, final String state) {
        if (hasActiveImport(kind)) {
            throw new IllegalStateException(
                    "A " + kind + " boundary import Kubernetes Job is already active");
        }

        final Instant sourceTimestamp = Instant.now();
        final String jobName =
                "maps-import-"
                        + kind.name().toLowerCase(Locale.ROOT)
                        + "-"
                        + NAME_TIME.format(sourceTimestamp)
                        + "-"
                        + UUID.randomUUID().toString().substring(0, 6);
        final String checksum = properties.getSourceChecksum().trim();
        final long runId =
                runs.plan(
                        kind,
                        sourceUrl(kind),
                        kind == MapsImportKind.OSM && !checksum.isEmpty() ? checksum : null,
                        sourceTimestamp,
                        jobName,
                        state);
        final Job job =
                switch (kind) {
                    case OSM ->
                            factory.createOsmImport(
                                    jobName,
                                    runId,
                                    properties.getSourceUrl(),
                                    checksum,
                                    properties.getDatabaseSecretName());
                    case CGAZ ->
                            factory.createCgazImport(
                                    jobName,
                                    runId,
                                    properties.getCgazAdm0Url(),
                                    properties.getCgazAdm1Url(),
                                    properties.getDatabaseSecretName());
                };
        try {
            submit(job);
            runs.markSubmitted(runId);
            return runId;
        } catch (RuntimeException exception) {
            runs.markFailed(runId, exception.getClass().getSimpleName());
            throw exception;
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void reconcile() {
        importJobs().forEach(this::reconcile);
        launchNextPending();
    }

    /** Every boundary import Job in the namespace, of any source. */
    List<Job> importJobs() {
        return kubernetes
                .batch()
                .v1()
                .jobs()
                .inNamespace(properties.getNamespace())
                .withLabels(MapsImportJobFactory.LABELS)
                .list()
                .getItems();
    }

    void submit(final Job job) {
        kubernetes
                .batch()
                .v1()
                .jobs()
                .inNamespace(properties.getNamespace())
                .resource(job)
                .create();
    }

    /** CGAZ downloads both levels in one Job, so both URLs together are the run's source. */
    private String sourceUrl(final MapsImportKind kind) {
        return switch (kind) {
            case OSM -> properties.getSourceUrl();
            case CGAZ -> properties.getCgazAdm0Url() + " " + properties.getCgazAdm1Url();
        };
    }

    private boolean hasActiveImport(final MapsImportKind kind) {
        return importJobs().stream()
                .filter(job ->
                        kind.name()
                                .equals(
                                        job.getMetadata()
                                                .getLabels()
                                                .get(MapsImportJobFactory.KIND_LABEL)))
                .anyMatch(MapsImportJobLauncher::isActive);
    }

    private void reconcile(final Job job) {
        final String runIdValue =
                job.getMetadata().getAnnotations().get("std-dive-logger/import-run-id");
        if (runIdValue == null) return;
        final long runId = Long.parseLong(runIdValue);
        if (hasTrueCondition(job, "Failed")) {
            runs.markFailed(runId, "KubernetesJobFailed");
        } else if (isActive(job)) {
            runs.markRunning(runId);
        } else {
            promote(runId, kindOf(job));
            deleteIfRetentionElapsed(job);
        }
    }

    /**
     * Promotes the staged boundaries of a completed Job. The promotion is idempotent, so the
     * repeated reconciliations of a completed Job that lingers until its TTL are no-ops.
     */
    private void promote(final long runId, final MapsImportKind kind) {
        // Retrying a promotion that crashed the database would crash it again every 30s.
        if (!runs.startPromotionAttempt(runId)) return;
        try {
            if (runs.promote(runId, kind)) {
                LOG.info("Promoted the staged {} boundaries of maps import run {}", kind, runId);
            }
        } catch (RuntimeException exception) {
            LOG.error(
                    "Could not promote the staged boundaries of maps import run {}",
                    runId,
                    exception);
            runs.markFailed(runId, "BoundaryPromotionFailed");
        }
    }

    /**
     * Completed Jobs only need {@link MapsImportJobFactory#COMPLETED_RETENTION}; the Job's own TTL
     * is the longer failed-Job retention, since Kubernetes applies it to both outcomes alike. Runs
     * after the promotion attempt, so a Job is never removed before its run was promoted.
     */
    private void deleteIfRetentionElapsed(final Job job) {
        final String completionTime = job.getStatus().getCompletionTime();
        if (completionTime == null
                || Instant.parse(completionTime)
                        .plus(MapsImportJobFactory.COMPLETED_RETENTION)
                        .isAfter(Instant.now())) {
            return;
        }
        kubernetes
                .batch()
                .v1()
                .jobs()
                .inNamespace(properties.getNamespace())
                .withName(job.getMetadata().getName())
                .withPropagationPolicy(DeletionPropagation.BACKGROUND)
                .delete();
        LOG.info("Deleted completed maps import Job {}", job.getMetadata().getName());
    }

    /**
     * Jobs from before the CGAZ source existed carry no source label and are all osm2pgsql runs.
     */
    private static MapsImportKind kindOf(final Job job) {
        final String label = job.getMetadata().getLabels().get(MapsImportJobFactory.KIND_LABEL);
        return label == null ? MapsImportKind.OSM : MapsImportKind.valueOf(label);
    }

    private static boolean isActive(final Job job) {
        return !hasTrueCondition(job, "Complete") && !hasTrueCondition(job, "Failed");
    }

    private static boolean hasTrueCondition(final Job job, final String type) {
        return job.getStatus() != null
                && job.getStatus().getConditions() != null
                && job.getStatus().getConditions().stream()
                        .anyMatch(condition ->
                                type.equals(condition.getType())
                                        && "True".equals(condition.getStatus()));
    }
}
