package com.stockvision.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Re-reads persisted research events from the 20B service and forwards them as SSE. Browser
 * reconnects with ?after=N (or Last-Event-ID) and receives only events above that sequence.
 */
@Component
public class ResearchJobEventStreamer {
    private static final Logger log = LoggerFactory.getLogger(ResearchJobEventStreamer.class);
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final ResearchJobService jobs;
    private final ResearchProperties properties;
    private final ObjectMapper mapper;
    private final TaskScheduler scheduler;
    private final ConcurrentMap<String, AtomicInteger> active = new ConcurrentHashMap<>();

    public ResearchJobEventStreamer(ResearchJobService jobs, ResearchProperties properties, ObjectMapper mapper,
            @Qualifier("researchEventScheduler") TaskScheduler scheduler) {
        this.jobs = jobs;
        this.properties = properties;
        this.mapper = mapper;
        this.scheduler = scheduler;
    }

    public SseEmitter open(ResearchPrincipal actor, String jobId, long after) {
        // Validate ownership and existence before the response is committed as text/event-stream.
        jobs.streamContext(actor, jobId);
        AtomicInteger counter = active.computeIfAbsent(actor.username(), key -> new AtomicInteger());
        if (counter.incrementAndGet() > properties.getMaxStreamsPerPrincipal()) {
            counter.decrementAndGet();
            removeIfIdle(actor.username(), counter);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "同一账号的研究事件连接过多，请稍后重试。");
        }
        SseEmitter emitter = new SseEmitter(properties.getEventStreamTimeoutMs());
        Stream stream = new Stream(actor, jobId, after, emitter, counter);
        emitter.onCompletion(stream::close);
        emitter.onTimeout(stream::close);
        emitter.onError(error -> stream.close());
        stream.future = scheduler.scheduleWithFixedDelay(stream::poll, Duration.ofMillis(properties.getEventPollMs()));
        return emitter;
    }

    private void removeIfIdle(String username, AtomicInteger counter) {
        active.computeIfPresent(username, (key, value) -> value.get() <= 0 ? null : value);
    }

    private final class Stream {
        private final ResearchPrincipal actor;
        private final String jobId;
        private final SseEmitter emitter;
        private final AtomicInteger counter;
        private final AtomicLong cursor;
        private final AtomicLong lastHeartbeat = new AtomicLong(System.currentTimeMillis());
        private final AtomicBoolean closed = new AtomicBoolean();
        private int consecutiveFailures;
        private volatile ScheduledFuture<?> future;

        private Stream(ResearchPrincipal actor, String jobId, long after, SseEmitter emitter, AtomicInteger counter) {
            this.actor = actor;
            this.jobId = jobId;
            this.emitter = emitter;
            this.counter = counter;
            this.cursor = new AtomicLong(Math.max(0, after));
        }

        private synchronized void poll() {
            if (closed.get()) return;
            try {
                JsonNode batch = jobs.events(actor, jobId, cursor.get(), properties.getMaxEventsPerBatch());
                consecutiveFailures = 0;
                for (JsonNode event : batch.path("events")) {
                    long sequence = event.path("sequence").asLong(-1);
                    if (sequence <= cursor.get()) continue;
                    if (sequence != cursor.get() + 1) {
                        throw new EventOrderException();
                    }
                    emitter.send(SseEmitter.event().id(Long.toString(sequence)).name("job")
                            .data(mapper.writeValueAsString(event), MediaType.APPLICATION_JSON));
                    cursor.set(sequence);
                }
                heartbeatIfDue();
                boolean terminal = batch.path("terminal").asBoolean(false);
                boolean hasMore = batch.path("hasMore").asBoolean(batch.path("pageSize").asLong(0)
                        >= properties.getMaxEventsPerBatch());
                if (terminal && !hasMore) {
                    close();
                }
            } catch (EventOrderException exception) {
                sendFailure("EVENT_ORDER_INVALID", "研究事件顺序无效，请重新建立事件流。");
                close();
            } catch (ResponseStatusException exception) {
                int status = exception.getStatusCode().value();
                if (status == HttpStatus.FORBIDDEN.value() || status == HttpStatus.NOT_FOUND.value()) {
                    sendFailure(status == HttpStatus.FORBIDDEN.value() ? "ACCESS_DENIED" : "JOB_NOT_FOUND",
                            exception.getReason() == null ? "研究任务不可访问。" : exception.getReason());
                    close();
                } else {
                    degrade(exception);
                }
            } catch (Exception exception) {
                degrade(exception);
            }
        }

        private void degrade(Exception failure) {
            consecutiveFailures++;
            try {
                heartbeatIfDue();
            } catch (Exception ignored) {
                close();
                return;
            }
            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                sendFailure("STREAM_UNAVAILABLE", "研究服务暂时不可用，请改用只读任务状态查询。");
                close();
            } else {
                log.debug("研究事件流短暂失败 job={} attempt={}：{}", jobId, consecutiveFailures, failure.getMessage());
            }
        }

        private void heartbeatIfDue() {
            long now = System.currentTimeMillis();
            if (now - lastHeartbeat.get() < properties.getEventHeartbeatMs()) return;
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
                lastHeartbeat.set(now);
            } catch (Exception exception) {
                close();
            }
        }

        private void sendFailure(String code, String message) {
            try {
                emitter.send(SseEmitter.event().name("error").data(
                        mapper.writeValueAsString(mapper.createObjectNode().put("code", code).put("message", message)),
                        MediaType.APPLICATION_JSON));
            } catch (Exception ignored) {
                // The connection is already gone; completion below releases the slot.
            }
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) return;
            ScheduledFuture<?> scheduled = future;
            if (scheduled != null) scheduled.cancel(false);
            int remaining = counter.decrementAndGet();
            if (remaining <= 0) removeIfIdle(actor.username(), counter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // Timeout/error callbacks may have completed the emitter already.
            }
        }
    }

    private static final class EventOrderException extends RuntimeException { }
}
