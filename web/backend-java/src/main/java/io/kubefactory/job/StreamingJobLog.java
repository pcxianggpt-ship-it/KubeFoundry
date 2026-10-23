package io.kubefactory.job;

import io.kubefactory.ssh.SshService;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Bounded line assembly: untrusted fragments never reach disk or events before redaction. */
public final class StreamingJobLog implements SshService.OutputListener, Closeable {
    private static final int MAX_LINE_CHARS = 16 * 1024;
    private static final int MAX_BATCH_BYTES = 16 * 1024;
    private static final long MAX_FILE_BYTES = 128L * 1024 * 1024;
    private final OutputStream output;
    private final JobLogService.LogContext context;
    private final Consumer<List<JobLogService.LogEntry>> publisher;
    private final Map<String, Line> streams = new HashMap<>();
    private final List<JobLogService.LogEntry> pending = new ArrayList<>();
    private final List<String> secrets = new ArrayList<>();
    private long offset;
    private int batchBytes;
    private boolean closed;
    private boolean capped;

    public StreamingJobLog(Path path, JobLogService.LogContext context,
            Consumer<List<JobLogService.LogEntry>> publisher) throws IOException {
        Files.createDirectories(path.getParent());
        this.offset = Files.exists(path) ? Files.size(path) : 0;
        this.output = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        this.context = context;
        this.publisher = publisher;
    }

    public synchronized void protect(String secret) {
        if (secret != null && !secret.isEmpty()) secrets.add(secret);
    }

    public synchronized String sanitizeCapture(String text) {
        String result = JobLogService.sanitize(text);
        for (String secret : secrets) {
            result = result.replace(secret, "[REDACTED]");
            // The compatibility capture is bounded; its last byte may cut a bare secret.
            for (int length = Math.min(secret.length() - 1, result.length()); length > 0; length--) {
                if (result.endsWith(secret.substring(0, length))) {
                    result = result.substring(0, result.length() - length) + "[REDACTED]";
                    break;
                }
            }
        }
        return result;
    }

    @Override public synchronized void accept(String stream, String text) throws IOException {
        if (closed || capped) return;
        Line state = streams.computeIfAbsent(stream, ignored -> new Line());
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (value == '\n' || value == '\r') {
                if (value == '\n' && state.carriageReturn) { state.carriageReturn = false; continue; }
                emit(stream, state);
                state.carriageReturn = value == '\r';
            } else {
                state.carriageReturn = false;
                state.marker.append(value);
                if (state.marker.length() > 128) state.marker.delete(0, state.marker.length() - 128);
                if (value == '-' && state.marker.toString().endsWith("-----")) {
                    String marker = state.marker.toString().toUpperCase(java.util.Locale.ROOT);
                    if (marker.contains("PRIVATE KEY-----")) {
                        if (marker.contains("BEGIN ")) { state.privateKey = true; state.keyLine = true; }
                        else if (marker.contains("END ")) { state.privateKey = false; state.keyLine = true; }
                    }
                }
                if (state.text.length() < MAX_LINE_CHARS) state.text.append(value);
                else state.oversized = true;
            }
        }
    }

    /** Flush trailing non-newline text at each command boundary, including timeout. */
    public synchronized void endCommand() throws IOException {
        for (var entry : streams.entrySet()) {
            if (!entry.getValue().text.isEmpty() || entry.getValue().oversized) emit(entry.getKey(), entry.getValue());
        }
        flushEvents();
    }

    private void emit(String stream, Line state) throws IOException {
        String raw = state.text.toString();
        state.text.setLength(0);
        String upper = raw.toUpperCase(java.util.Locale.ROOT);
        boolean keyLine = state.privateKey || state.keyLine || upper.contains("PRIVATE KEY");
        if (upper.contains("BEGIN") && upper.contains("PRIVATE KEY")) state.privateKey = true;
        if (upper.contains("END") && upper.contains("PRIVATE KEY")) state.privateKey = false;
        state.marker.setLength(0);
        state.keyLine = false;
        String message = state.oversized ? "[REDACTED: oversized log line]"
                : keyLine ? "[REDACTED]" : JobLogService.sanitize(raw);
        state.oversized = false;
        for (String secret : secrets) message = message.replace(secret, "[REDACTED]");
        if (capped || message.isBlank()) return;
        if (offset >= MAX_FILE_BYTES) { message = "[日志达到 128 MiB 上限，后续输出已省略]"; capped = true; }
        byte[] bytes = (message + "\n").getBytes(StandardCharsets.UTF_8);
        if (batchBytes + bytes.length > MAX_BATCH_BYTES) flushEvents();
        JobLogService.LogEntry record = context.entry(offset, Instant.now().toString(), message, stream);
        output.write(bytes);
        output.flush();
        offset += bytes.length;
        pending.add(record);
        batchBytes += bytes.length;
        if (batchBytes >= MAX_BATCH_BYTES || pending.size() >= 100) flushEvents();
    }

    public synchronized void flushEvents() {
        if (pending.isEmpty()) return;
        List<JobLogService.LogEntry> batch = List.copyOf(pending);
        pending.clear();
        batchBytes = 0;
        publisher.accept(batch);
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        try { endCommand(); } finally { closed = true; output.close(); secrets.clear(); }
    }

    private static final class Line {
        final StringBuilder text = new StringBuilder();
        final StringBuilder marker = new StringBuilder();
        boolean oversized;
        boolean carriageReturn;
        boolean privateKey;
        boolean keyLine;
    }
}
