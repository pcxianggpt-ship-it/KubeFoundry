package io.kubefactory.job;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class EventServiceTest {
    @Test
    void pagesReplayOutsidePublishLockAndQueuesLiveEventsBehindItsFixedBoundary() throws Exception {
        JobRepository jobs = mock(JobRepository.class);
        JobEventRepository repository = mock(JobEventRepository.class);
        Job job = mock(Job.class);
        when(job.getId()).thenReturn(5L);
        when(jobs.findById(5L)).thenReturn(java.util.Optional.of(job));
        List<JobEvent> history = new java.util.ArrayList<>();
        for (long id = 1; id <= 205; id++) {
            JobEvent event = new JobEvent(job, "step.status", Map.of("status", "running"));
            ReflectionTestUtils.setField(event, "id", id);
            history.add(event);
        }
        when(repository.findFirstByJobIdOrderByIdDesc(5)).thenReturn(java.util.Optional.of(history.get(204)));
        when(repository.findTop100ByJobIdAndIdGreaterThanOrderById(eq(5L), anyLong())).thenAnswer(call -> {
            long cursor = call.getArgument(1);
            return history.stream().filter(event -> event.getId() > cursor).limit(100).toList();
        });
        when(repository.saveAndFlush(any())).thenAnswer(call -> {
            JobEvent event = call.getArgument(0);
            ReflectionTestUtils.setField(event, "id", 206L);
            return event;
        });
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        List<EventService.EventEnvelope> received = new CopyOnWriteArrayList<>();
        // Exercise the actual Spring lifecycle: early sends buffer until initialize binds
        // an HTTP handler. The handler then blocks as a real slow network write would.
        Class<?> handlerType = Class.forName(
                "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter$Handler");
        Object handler = java.lang.reflect.Proxy.newProxyInstance(handlerType.getClassLoader(),
                new Class<?>[] {handlerType}, (proxy, method, arguments) -> {
                    if (method.getName().equals("send")) {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout");
                        for (Object argument : arguments) {
                            if (argument instanceof java.util.Set<?> values) {
                                for (Object value : values) {
                                    var data = (org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType) value;
                                    if (data.getData() instanceof EventService.EventEnvelope envelope) received.add(envelope);
                                }
                            } else if (argument instanceof EventService.EventEnvelope envelope) received.add(envelope);
                        }
                    } else if (method.getName().equals("complete")) completed.countDown();
                    return null;
                });
        var initializer = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (EventService events = new EventService(jobs, repository, 60_000)) {
            SseEmitter emitter = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> events.subscribe(5, 0));
            assertThat(ReflectionTestUtils.getField(emitter, "handler")).isNull();
            var initialized = initializer.submit(() -> ReflectionTestUtils.invokeMethod(emitter, "initialize", handler));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
                events.publishLog(5, Map.of("entries", List.of(Map.of("id", "5:install:30:0", "message", "live"))));
                events.publish(5, "job.status", Map.of("status", "success"));
            });
            release.countDown();
            initialized.get(3, TimeUnit.SECONDS);
            assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(received).extracting(EventService.EventEnvelope::id)
                    .containsExactlyElementsOf(java.util.stream.Stream.concat(
                            java.util.stream.LongStream.rangeClosed(1, 205).boxed(),
                            java.util.stream.Stream.of(0L, 206L)).toList());
        } finally { release.countDown(); initializer.shutdownNow(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"success", "partial_success"})
    void slowSubscriberCannotBlockPublishAndTransientLogsDoNotPersistOrAdvanceCursor(String terminalStatus) throws Exception {
        JobRepository jobs = mock(JobRepository.class);
        JobEventRepository repository = mock(JobEventRepository.class);
        Job job = mock(Job.class);
        when(job.getId()).thenReturn(5L);
        when(jobs.findById(5L)).thenReturn(java.util.Optional.of(job));
        when(repository.findTop100ByJobIdAndIdGreaterThanOrderById(anyLong(), anyLong())).thenReturn(List.of());
        when(repository.saveAndFlush(any())).thenAnswer(invocation -> {
            JobEvent event = invocation.getArgument(0);
            ReflectionTestUtils.setField(event, "id", 7L);
            return event;
        });
        BlockingEmitter emitter = new BlockingEmitter();
        try (EventService events = new EventService(jobs, repository, 60_000) {
            @Override protected SseEmitter createEmitter() { return emitter; }
        }) {
            events.subscribe(5, 0);
            events.publishLog(5, Map.of("entries", List.of(Map.of("id", "5:install:30:0", "message", "ready"))));
            assertThat(emitter.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
                events.publishLog(5, Map.of("entries", List.of(Map.of("id", "5:install:30:6", "message", "tail"))));
                events.publish(5, "job.status", Map.of("status", terminalStatus));
            });
            verify(repository, times(1)).saveAndFlush(any());
            emitter.release.countDown();
            assertThat(emitter.completed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(emitter.envelopes).extracting(EventService.EventEnvelope::eventType)
                    .containsExactly("log", "log", "job.status");
            assertThat(emitter.envelopes).extracting(EventService.EventEnvelope::id).containsExactly(0L, 0L, 7L);
        } finally { emitter.release.countDown(); }
    }

    @Test
    void overflowingSubscriberDisconnectsWhileTerminalStatusRemainsDurable() throws Exception {
        JobRepository jobs = mock(JobRepository.class);
        JobEventRepository repository = mock(JobEventRepository.class);
        Job job = mock(Job.class);
        when(job.getId()).thenReturn(5L);
        when(jobs.findById(5L)).thenReturn(java.util.Optional.of(job));
        when(repository.findTop100ByJobIdAndIdGreaterThanOrderById(anyLong(), anyLong())).thenReturn(List.of());
        when(repository.saveAndFlush(any())).thenAnswer(invocation -> {
            JobEvent event = invocation.getArgument(0);
            ReflectionTestUtils.setField(event, "id", 9L);
            return event;
        });
        BlockingEmitter emitter = new BlockingEmitter();
        try (EventService events = new EventService(jobs, repository, 60_000) {
            @Override protected SseEmitter createEmitter() { return emitter; }
        }) {
            events.subscribe(5, 0);
            events.publishLog(5, Map.of("entries", List.of()));
            assertThat(emitter.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
                for (int index = 0; index < 1000; index++) events.publishLog(5, Map.of("entries", List.of()));
                events.publish(5, "job.status", Map.of("status", "failed"));
            });
            verify(repository).saveAndFlush(any());
            emitter.release.countDown();
            assertThat(emitter.completed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(emitter.failed).isTrue();
        } finally { emitter.release.countDown(); }
    }

    private static final class BlockingEmitter extends SseEmitter {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch completed = new CountDownLatch(1);
        final List<EventService.EventEnvelope> envelopes = new CopyOnWriteArrayList<>();
        volatile boolean failed;
        @Override public void send(SseEventBuilder builder) throws IOException {
            entered.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout"); }
            catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IOException(exception); }
            builder.build().forEach(item -> {
                if (item.getData() instanceof EventService.EventEnvelope envelope) envelopes.add(envelope);
            });
        }
        @Override public void complete() { completed.countDown(); }
        @Override public void completeWithError(Throwable exception) { failed = true; completed.countDown(); }
    }
}
