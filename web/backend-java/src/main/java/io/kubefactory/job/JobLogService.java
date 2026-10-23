package io.kubefactory.job;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class JobLogService {
    private static final int MAX_LOG_BYTES = 2 * 1024 * 1024;
    private static final int MAX_LOG_LINES = 2_000;
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)(password|passwd|passphrase|token|secret|credential|private[_ -]?key)"
                    + "([\\\"']?\\s*[:=]\\s*[\\\"']?)([^\\s,\\\"'}]+)");
    private static final Pattern SENSITIVE_ARGUMENT = Pattern.compile(
            "(?i)(--?(?:password|passwd|passphrase|token|secret|credential)\\s+)\\S+");
    private static final Pattern QUOTED_ASSIGNMENT = Pattern.compile(
            "(?i)(password|passwd|passphrase|token|secret|credential|private[_ -]?key)"
                    + "([\\\"']?\\s*[:=]\\s*)([\\\"'])(.*?)\\3");
    private static final Pattern QUOTED_ARGUMENT = Pattern.compile(
            "(?i)(--?(?:password|passwd|passphrase|token|secret|credential)\\s+)([\\\"'])(.*?)\\2");
    private final JobService jobs;
    private final Path dataDirectory;
    private final EventService events;
    private final Map<StreamingJobLog, Path> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService flusher = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "kf-log-flush");
        thread.setDaemon(true);
        return thread;
    });

    public JobLogService(JobService jobs, String dataDirectory) {
        this(jobs, dataDirectory, null);
    }

    @Autowired
    public JobLogService(JobService jobs, @Value("${kubefactory.data-dir:data}") String dataDirectory,
            EventService events) {
        this.jobs = jobs;
        this.dataDirectory = Path.of(dataDirectory).toAbsolutePath().normalize();
        this.events = events;
        flusher.scheduleAtFixedRate(() -> active.keySet().forEach(StreamingJobLog::flushEvents),
                200, 200, TimeUnit.MILLISECONDS);
    }

    public StreamingJobLog open(long jobId, String stepKey, long nodeId, String hostname, Path path)
            throws IOException {
        JobStep step = jobs.listSteps(jobId).stream()
                .filter(item -> stepKey.equals(item.getStepKey())).findFirst().orElse(null);
        LogContext context = new LogContext(jobId, stepKey, nodeId, hostname,
                step == null ? 0 : step.getId(), step == null ? stepKey : step.getName(),
                step == null ? "" : step.getStageKey(), step == null ? "" : step.getStageName());
        StreamingJobLog writer = new StreamingJobLog(path, context, entries -> {
            if (events != null) events.publishLog(jobId, Map.of("entries", entries));
        });
        active.put(writer, path.toAbsolutePath().normalize());
        return writer;
    }

    public void release(StreamingJobLog writer) throws IOException {
        if (writer == null) return;
        try { writer.close(); } finally { active.remove(writer); }
    }

    @PreDestroy
    public void close() {
        flusher.shutdownNow();
        for (StreamingJobLog writer : active.keySet()) {
            try { writer.close(); } catch (IOException ignored) { }
        }
        active.clear();
    }

    public List<LogEntry> list(long jobId) {
        jobs.get(jobId);
        List<LogEntry> result = new ArrayList<>();
        for (JobStep step : jobs.listSteps(jobId)) {
            for (JobStepNode item : jobs.listStepNodes(step.getId())) append(result, jobId, step, item);
        }
        return result;
    }

    private void append(List<LogEntry> target, long jobId, JobStep step, JobStepNode item) {
        String storedPath = item.getLogPath();
        if (storedPath == null || storedPath.isBlank()) {
            if (step.getStepKey() == null || item.getNode().getHostname() == null) return;
            storedPath = dataDirectory.resolve("jobs").resolve(Long.toString(jobId)).resolve("logs")
                    .resolve(step.getStepKey()).resolve(item.getNode().getHostname() + ".log").toString();
        }
        Path candidate = safeLogPath(jobId, storedPath);
        if (candidate == null) return;
        LogContext context = new LogContext(jobId, step.getStepKey(), item.getNode().getId(),
                item.getNode().getHostname(), step.getId(), step.getName(), step.getStageKey(), step.getStageName());
        target.addAll(readLog(candidate, context));
    }

    private List<LogEntry> readLog(Path candidate, LogContext context) {
        try {
            long size = Files.size(candidate);
            int readSize = (int) Math.min(size, MAX_LOG_BYTES);
            long start = size - readSize;
            byte[] bytes;
            try (InputStream input = Files.newInputStream(candidate)) {
                input.skipNBytes(start);
                bytes = input.readNBytes(readSize);
            }
            List<LogEntry> entries = new ArrayList<>();
            int beginning = 0;
            if (start > 0) {
                while (beginning < bytes.length && bytes[beginning++] != '\n') { }
            }
            String createdAt = lastModified(candidate);
            for (int index = beginning; index < bytes.length; index++) {
                if (bytes[index] != '\n') continue;
                String message = sanitize(new String(bytes, beginning, index - beginning, StandardCharsets.UTF_8).stripTrailing());
                if (!message.isBlank()) entries.add(context.entry(start + beginning, createdAt, message, "combined"));
                beginning = index + 1;
            }
            // Live records become visible atomically at a newline; a partial final write is
            // picked up in the next snapshot. Retain completed legacy logs without final LF.
            if (beginning < bytes.length && !active.containsValue(candidate.toAbsolutePath().normalize())) {
                String message = sanitize(new String(bytes, beginning, bytes.length - beginning, StandardCharsets.UTF_8));
                if (!message.isBlank()) entries.add(context.entry(start + beginning, createdAt, message, "combined"));
            }
            return entries.subList(Math.max(0, entries.size() - MAX_LOG_LINES), entries.size());
        } catch (IOException exception) {
            return List.of();
        }
    }

    private Path safeLogPath(long jobId, String storedPath) {
        if (storedPath == null || storedPath.isBlank()) return null;
        Path root = dataDirectory.resolve("jobs").resolve(Long.toString(jobId)).resolve("logs").normalize();
        Path candidate;
        try { candidate = Path.of(storedPath); } catch (RuntimeException exception) { return null; }
        if (!candidate.isAbsolute()) candidate = dataDirectory.resolve(candidate);
        candidate = candidate.toAbsolutePath().normalize();
        if (!candidate.startsWith(root)) return null;
        try {
            if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return null;
            Path realRoot = root.toRealPath();
            Path realCandidate = candidate.toRealPath();
            return realCandidate.startsWith(realRoot) ? realCandidate : null;
        } catch (IOException exception) { return null; }
    }

    private String lastModified(Path path) {
        try { return Files.getLastModifiedTime(path).toInstant().toString(); }
        catch (IOException exception) { return Instant.EPOCH.toString(); }
    }

    public static String sanitize(String line) {
        if (line == null) return "";
        if (line.toUpperCase(Locale.ROOT).contains("PRIVATE KEY")) return "[REDACTED]";
        String sanitized = QUOTED_ASSIGNMENT.matcher(line).replaceAll("$1$2$3[REDACTED]$3");
        sanitized = QUOTED_ARGUMENT.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = SENSITIVE_ASSIGNMENT.matcher(sanitized).replaceAll("$1$2[REDACTED]");
        return SENSITIVE_ARGUMENT.matcher(sanitized).replaceAll("$1[REDACTED]");
    }

    public record LogContext(long jobId, String stepKey, long nodeId, String hostname,
            long stepId, String stepName, String stageKey, String stageName) {
        public LogEntry entry(long offset, String createdAt, String message, String stream) {
            return new LogEntry(jobId + ":" + stepKey + ":" + nodeId + ":" + offset,
                    stepId, stepName, nodeId, hostname, createdAt, message,
                    stepId, stepKey, stageKey, stageName, stream);
        }
    }

    public record LogEntry(String id,
            @JsonProperty("stage_id") long stageId,
            @JsonProperty("stage_name") String stageName,
            @JsonProperty("node_id") long nodeId, String hostname,
            @JsonProperty("created_at") String createdAt, String message,
            @JsonProperty("step_id") long stepId,
            @JsonProperty("step_key") String stepKey,
            @JsonProperty("stage_key") String stageKey,
            @JsonProperty("deployment_stage_name") String deploymentStageName, String stream) { }
}
