package com.stockvision.research;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Java is the only periodic trigger for research jobs. Each close bucket has a deterministic key
 * and durable state, so a restart or rapid repeat cannot create a second execution.
 */
@Component
public class ResearchJobScheduler {
    private static final Logger log = LoggerFactory.getLogger(ResearchJobScheduler.class);
    private final ResearchProperties properties;
    private final ResearchJobService jobs;
    private final ResearchScheduleState state;
    private final Clock clock;

    @Autowired
    public ResearchJobScheduler(ResearchProperties properties, ResearchJobService jobs, ResearchScheduleState state) {
        this(properties, jobs, state, Clock.systemUTC());
    }

    ResearchJobScheduler(ResearchProperties properties, ResearchJobService jobs, ResearchScheduleState state, Clock clock) {
        this.properties = properties;
        this.jobs = jobs;
        this.state = state;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "${coinscope.research.schedule-initial-delay-ms:20000}",
            fixedDelayString = "${coinscope.research.schedule-delay-ms:900000}",
            scheduler = "researchJobTaskScheduler")
    void scheduledTick() {
        Instant now = clock.instant();
        Instant closedAt = Instant.ofEpochMilli(ResearchJobService.latestClosedAtMillis(now));
        if (!properties.isScheduleEnabled()) {
            state.markClosed(closedAt, properties.getScheduleMaxCatchUpBuckets(), "SCHEDULE_DISABLED", now);
            return;
        }
        if (!properties.isJobsEnabled()) {
            state.markClosed(closedAt, properties.getScheduleMaxCatchUpBuckets(), "JOBS_DISABLED", now);
            return;
        }
        if (!properties.configured()) {
            state.markClosed(closedAt, properties.getScheduleMaxCatchUpBuckets(), "NOT_CONFIGURED", now);
            return;
        }
        runAt(now);
    }

    synchronized void runAt(Instant now) {
        long closedAtMillis = ResearchJobService.latestClosedAtMillis(now);
        Instant latest = Instant.ofEpochMilli(closedAtMillis);
        if (now.toEpochMilli() < closedAtMillis + properties.getCloseGraceMs()) {
            for (String market : ResearchMarkets.ALL) {
                state.beginWindow(market, latest, properties.getScheduleMaxCatchUpBuckets(),
                        properties.getScheduleMaxAttempts(), now);
            }
            return;
        }
        for (String market : ResearchMarkets.ALL) {
            List<ResearchScheduleState.Bucket> buckets = state.beginWindow(market, latest,
                    properties.getScheduleMaxCatchUpBuckets(), properties.getScheduleMaxAttempts(), now);
            for (ResearchScheduleState.Bucket bucket : buckets) {
                try {
                    state.attempt(market, bucket.closedAt(), now);
                    ResearchJobService.ScheduledTrigger trigger =
                            jobs.triggerScheduledAt(market, bucket.closedAt(), now);
                    record(market, trigger, now);
                } catch (RuntimeException exception) {
                    String reason = safe(exception);
                    state.pending(market, bucket.closedAt(), ResearchScheduleState.PENDING, reason, now);
                    log.warn("研究收盘任务执行异常：market={} closedAt={} reason={}",
                            market, bucket.closedAt(), reason);
                }
            }
        }
    }

    private void record(String market, ResearchJobService.ScheduledTrigger trigger, Instant now) {
        String jobId = trigger.job() == null ? null : trigger.job().path("jobId").asText(null);
        switch (trigger.action()) {
            case "SUBMITTED", "REUSED" -> {
                state.submitted(market, trigger.closedAt(), trigger.action(), now, jobId);
                log.info("研究收盘任务已触发：market={} closedAt={} action={} jobId={}",
                        market, trigger.closedAt(), trigger.action(), jobId);
            }
            case "SKIPPED" -> {
                state.skipped(market, trigger.closedAt(), safe(trigger.error()), now);
                log.info("研究收盘任务已跳过：market={} closedAt={} reason={}",
                        market, trigger.closedAt(), trigger.error());
            }
            case "PENDING", "PENDING_UNKNOWN" -> {
                state.pending(market, trigger.closedAt(),
                        "PENDING_UNKNOWN".equals(trigger.action())
                                ? ResearchScheduleState.PENDING_UNKNOWN : ResearchScheduleState.PENDING,
                        safe(trigger.error()), now);
                log.warn("研究收盘任务待补：market={} closedAt={} reason={}",
                        market, trigger.closedAt(), trigger.error());
            }
            default -> {
                state.failed(market, trigger.closedAt(), safe(trigger.error()), now);
                log.warn("研究收盘任务失败：market={} closedAt={} reason={}",
                        market, trigger.closedAt(), trigger.error());
            }
        }
    }

    private static String safe(String reason) {
        if (reason == null || reason.isBlank()) return "SCHEDULE_FAILED";
        return reason.length() > 300 ? reason.substring(0, 300) : reason;
    }

    private static String safe(RuntimeException exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) message = exception.getClass().getSimpleName();
        message = message.replaceAll("[\\r\\n\\t]+", " ").trim();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }
}
