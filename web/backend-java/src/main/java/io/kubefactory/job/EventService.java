package io.kubefactory.job;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class EventService implements AutoCloseable {

    private static final Set<String> TERMINAL_STATUSES =
            Set.of("success", "partial_success", "failed", "interrupted", "canceled");

    private final JobRepository jobs;
    private final JobEventRepository events;
    private final Map<Long, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final Object[] jobLocks = java.util.stream.IntStream.range(0, 128)
            .mapToObj(ignored -> new Object()).toArray();
    private final ScheduledExecutorService heartbeatScheduler;
    private final Map<SseEmitter, Delivery> deliveries = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor senders = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), task -> {
                Thread thread = new Thread(task, "kf-sse-send");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    public EventService(
            JobRepository jobs,
            JobEventRepository events,
            @Value("${kubefactory.jobs.heartbeat-ms:15000}") long heartbeatMilliseconds) {
        if (heartbeatMilliseconds < 1) throw new IllegalArgumentException("SSE 心跳间隔必须大于 0");
        this.jobs = jobs;
        this.events = events;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "kf-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        };
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(factory);
        heartbeatScheduler.scheduleAtFixedRate(
                this::sendHeartbeats,
                heartbeatMilliseconds,
                heartbeatMilliseconds,
                TimeUnit.MILLISECONDS);
    }

    public JobEvent publish(long jobId, String eventType, Map<String, Object> payload) {
        if (eventType == null || eventType.isBlank()) throw new IllegalArgumentException("事件类型不能为空");
        if (payload == null) throw new IllegalArgumentException("事件内容不能为空");
        synchronized (lockFor(jobId)) {
            Job job = requireJob(jobId);
            JobEvent event = events.saveAndFlush(new JobEvent(job, eventType, payload));
            boolean terminal = isTerminal(event);
            for (SseEmitter emitter : subscribers.getOrDefault(jobId, new CopyOnWriteArrayList<>())) {
                Delivery delivery = deliveries.get(emitter);
                if (delivery != null) delivery.offer(new Outbound(Long.toString(event.getId()),
                        event.getType(), EventEnvelope.from(event), terminal));
            }
            if (terminal) subscribers.remove(jobId);
            return event;
        }
    }

    /** Logs live in bounded files. Transient batches do not advance the durable SSE cursor;
     * every new subscription merges a log snapshot to recover disconnect/overflow gaps. */
    public void publishLog(long jobId, Map<String, Object> payload) {
        synchronized (lockFor(jobId)) {
            EventEnvelope envelope = new EventEnvelope(0, jobId, "log", Map.copyOf(payload), LocalDateTime.now());
            for (SseEmitter emitter : subscribers.getOrDefault(jobId, new CopyOnWriteArrayList<>())) {
                Delivery delivery = deliveries.get(emitter);
                if (delivery != null) delivery.offer(new Outbound(null, "log", envelope, false));
            }
        }
    }

    public List<JobEvent> eventsAfter(long jobId, long afterId) {
        requireJob(jobId);
        return events.findTop100ByJobIdAndIdGreaterThanOrderById(jobId, afterId);
    }

    public SseEmitter subscribe(long jobId, long afterId) {
        if (afterId < 0) throw new IllegalArgumentException("最后事件 ID 不能小于 0");
        SseEmitter emitter = createEmitter();
        synchronized (lockFor(jobId)) {
            requireJob(jobId);
            // Freeze the replay boundary and register atomically. Delivery reads one page at
            // a time outside this lock; live events queue behind that fixed boundary.
            long replayThrough = events.findFirstByJobIdOrderByIdDesc(jobId)
                    .map(JobEvent::getId).orElse(0L);
            CopyOnWriteArrayList<SseEmitter> jobSubscribers =
                    subscribers.computeIfAbsent(jobId, ignored -> new CopyOnWriteArrayList<>());
            if (deliveries.size() >= 128) {
                if (jobSubscribers.isEmpty()) subscribers.remove(jobId, jobSubscribers);
                emitter.completeWithError(new IllegalStateException("实时订阅数量达到上限，请重连"));
                return emitter;
            }
            Delivery delivery = new Delivery(jobId, emitter, afterId, replayThrough);
            deliveries.put(emitter, delivery);
            jobSubscribers.add(emitter);
            Runnable cleanup = () -> removeSubscriber(jobId, emitter);
            emitter.onCompletion(cleanup);
            emitter.onTimeout(cleanup);
            emitter.onError(ignored -> cleanup.run());
            delivery.schedule();
            return emitter;
        }
    }

    protected SseEmitter createEmitter() { return new SseEmitter(0L); }

    private void sendHeartbeats() {
        subscribers.forEach((jobId, emitters) -> emitters.forEach(emitter -> {
            Delivery delivery = deliveries.get(emitter);
            if (delivery != null) delivery.offer(new Outbound(null, null, null, false));
        }));
    }

    private void removeSubscriber(long jobId, SseEmitter emitter) {
        Delivery delivery = deliveries.remove(emitter);
        if (delivery != null) delivery.stopped.set(true);
        CopyOnWriteArrayList<SseEmitter> emitters = subscribers.get(jobId);
        if (emitters == null) return;
        emitters.remove(emitter);
        if (emitters.isEmpty()) subscribers.remove(jobId, emitters);
    }

    private Job requireJob(long jobId) {
        return jobs.findById(jobId)
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }

    private Object lockFor(long jobId) {
        return jobLocks[Math.floorMod(jobId, jobLocks.length)];
    }

    private static boolean isTerminal(JobEvent event) {
        Object status = event.getPayload().get("status");
        return "job.status".equals(event.getType())
                && status instanceof String value
                && TERMINAL_STATUSES.contains(value);
    }

    @Override
    @PreDestroy
    public void close() {
        heartbeatScheduler.shutdownNow();
        senders.shutdownNow();
        subscribers.values().forEach(emitters -> emitters.forEach(SseEmitter::complete));
        subscribers.clear();
        deliveries.clear();
    }

    private record Outbound(String id, String type, EventEnvelope envelope, boolean terminal) { }

    /** Per-subscriber ordered, bounded queue. No network send occurs on an SSH callback. */
    private final class Delivery implements Runnable {
        private final long jobId;
        private final SseEmitter emitter;
        private final ArrayBlockingQueue<Outbound> queue = new ArrayBlockingQueue<>(64);
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private volatile boolean overflow;
        private long replayCursor;
        private final long replayThrough;

        private Delivery(long jobId, SseEmitter emitter, long replayCursor, long replayThrough) {
            this.jobId = jobId;
            this.emitter = emitter;
            this.replayCursor = replayCursor;
            this.replayThrough = replayThrough;
        }

        private void offer(Outbound event) {
            if (stopped.get()) return;
            if (!queue.offer(event)) {
                overflow = true;
                queue.clear();
            }
            schedule();
        }

        private void schedule() {
            if (!scheduled.compareAndSet(false, true)) return;
            try { senders.execute(this); }
            catch (java.util.concurrent.RejectedExecutionException rejected) {
                scheduled.set(false);
                overflow = true;
                queue.clear();
                // Heartbeats retry scheduling. Bound both in-flight sends and queued work.
            }
        }

        @Override public void run() {
            try {
                if (overflow) throw new IOException("实时客户端消费过慢，请重连并同步日志");
                // History never enters the bounded live queue. Keep only this database
                // page locally and send it before live delivery, without the publication lock.
                while (!stopped.get() && replayCursor < replayThrough) {
                    List<JobEvent> page = events.findTop100ByJobIdAndIdGreaterThanOrderById(jobId, replayCursor);
                    if (page.isEmpty()) throw new IOException("历史事件回放不完整，请重新同步任务状态");
                    boolean advanced = false;
                    for (JobEvent persisted : page) {
                        if (persisted.getId() > replayThrough) break;
                        if (persisted.getId() <= replayCursor) continue;
                        if (overflow) throw new IOException("实时客户端消费过慢，请重连并同步日志");
                        send(new Outbound(Long.toString(persisted.getId()), persisted.getType(),
                                EventEnvelope.from(persisted), isTerminal(persisted)));
                        replayCursor = persisted.getId();
                        advanced = true;
                        if (isTerminal(persisted)) { finish(); return; }
                    }
                    if (!advanced) throw new IOException("历史事件游标无进展");
                }
                Outbound event;
                while (!stopped.get() && (event = queue.poll()) != null) {
                    send(event);
                    if (overflow) throw new IOException("实时客户端消费过慢，请重连并同步日志");
                    if (event.terminal()) { finish(); return; }
                }
            } catch (IOException | RuntimeException exception) {
                try { emitter.completeWithError(exception); }
                finally { removeSubscriber(jobId, emitter); }
            } finally {
                scheduled.set(false);
                if (!stopped.get() && (!queue.isEmpty() || overflow || replayCursor < replayThrough)) schedule();
            }
        }

        private void send(Outbound event) throws IOException {
            var builder = SseEmitter.event();
            if (event.type() == null) builder.comment("heartbeat");
            else {
                builder.name(event.type()).data(event.envelope());
                if (event.id() != null) builder.id(event.id());
            }
            emitter.send(builder);
        }

        private void finish() {
            try { emitter.complete(); }
            finally { removeSubscriber(jobId, emitter); }
        }
    }

    public record EventEnvelope(
            long id,
            long jobId,
            String eventType,
            Map<String, Object> payload,
            LocalDateTime createdAt) {
        static EventEnvelope from(JobEvent event) {
            return new EventEnvelope(event.getId(), event.getJob().getId(), event.getType(),
                    event.getPayload(), event.getCreatedAt());
        }
    }
}
