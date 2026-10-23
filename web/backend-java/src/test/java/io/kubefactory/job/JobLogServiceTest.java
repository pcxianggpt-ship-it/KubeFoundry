package io.kubefactory.job;

import io.kubefactory.cluster.Node;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JobLogServiceTest {

    @TempDir
    Path tempDirectory;

    @Test
    void readsOnlyJobLogFilesAndRedactsSensitiveValues() throws Exception {
        long jobId = 5L;
        Path log = tempDirectory.resolve("jobs/5/logs/install/cp-1.log");
        Files.createDirectories(log.getParent());
        Files.writeString(log, "ready\ntoken: abc123\n--password value\n", StandardCharsets.UTF_8);

        JobLogService service = service(jobId, log);
        List<JobLogService.LogEntry> entries = service.list(jobId);

        assertThat(entries).extracting(JobLogService.LogEntry::message)
                .containsExactly("ready", "token: [REDACTED]", "--password [REDACTED]")
                .doesNotContain("abc123", "value");
    }

    @Test
    void ignoresPersistedPathsOutsideTheJobLogDirectory() throws Exception {
        Path outside = tempDirectory.resolve("outside.log");
        Files.writeString(outside, "must-not-leak", StandardCharsets.UTF_8);

        assertThat(service(6L, outside).list(6L)).isEmpty();
    }

    @Test
    void removesPrivateKeyMarkersAndJsonSecrets() {
        String privateKeyMarker = "-----BEGIN " + "PRIVATE KEY-----";
        assertThat(JobLogService.sanitize(privateKeyMarker)).isEqualTo("[REDACTED]");
        assertThat(JobLogService.sanitize("{\"password\":\"secret-value\"}"))
                .doesNotContain("secret-value")
                .contains("[REDACTED]");
        assertThat(JobLogService.sanitize("password=\"two words\" --token 'token with spaces'"))
                .doesNotContain("two", "words", "with", "spaces");
    }

    @Test
    void runningFallbackAndTailSnapshotShareStableUtf8OffsetIdsWithLiveRecords() throws Exception {
        Path path = tempDirectory.resolve("jobs/5/logs/install/cp-1.log");
        JobService jobs = mock(JobService.class);
        JobStep step = mock(JobStep.class);
        JobStepNode item = mock(JobStepNode.class);
        Node node = mock(Node.class);
        when(jobs.get(5L)).thenReturn(mock(Job.class));
        when(jobs.listSteps(5L)).thenReturn(List.of(step));
        when(step.getId()).thenReturn(12L);
        when(step.getStepKey()).thenReturn("install");
        when(step.getName()).thenReturn("安装");
        when(jobs.listStepNodes(12L)).thenReturn(List.of(item));
        when(item.getNode()).thenReturn(node);
        when(node.getId()).thenReturn(30L);
        when(node.getHostname()).thenReturn("cp-1");
        var live = new java.util.ArrayList<JobLogService.LogEntry>();
        JobLogService service = new JobLogService(jobs, tempDirectory.toString());
        try {
            try (StreamingJobLog writer = new StreamingJobLog(path, StreamingJobLogTest.context(), live::addAll)) {
                for (int index = 0; index < 2500; index++) writer.accept("stdout", "中文第" + index + "行\n");
                writer.endCommand();
                assertThat(service.list(5L)).extracting(JobLogService.LogEntry::id)
                        .containsExactlyElementsOf(live.subList(500, 2500).stream().map(JobLogService.LogEntry::id).toList());
            }
            List<String> firstIds = service.list(5L).stream().map(JobLogService.LogEntry::id).toList();
            assertThat(service.list(5L)).extracting(JobLogService.LogEntry::id).containsExactlyElementsOf(firstIds);
        } finally { service.close(); }
    }

    @Test
    void tailByteWindowKeepsOriginalOffsetsBeyondTwoMiB() throws Exception {
        Path path = tempDirectory.resolve("jobs/5/logs/install/cp-1.log");
        JobLogService service = service(5, path);
        List<JobLogService.LogEntry> live = new java.util.ArrayList<>();
        try {
            try (StreamingJobLog writer = new StreamingJobLog(path,
                    new JobLogService.LogContext(5, null, 30, "cp-1", 12, "安装", "", ""), live::addAll)) {
                for (int index = 0; index < 2500; index++) writer.accept("stdout", "中文".repeat(200) + index + "\n");
            }
            List<JobLogService.LogEntry> snapshot = service.list(5);
            assertThat(snapshot.size()).isBetween(1000, 2000);
            assertThat(snapshot).extracting(JobLogService.LogEntry::id)
                    .containsExactlyElementsOf(live.subList(live.size() - snapshot.size(), live.size()).stream()
                            .map(JobLogService.LogEntry::id).toList());
        } finally { service.close(); }
    }

    private JobLogService service(long jobId, Path logPath) {
        JobService jobs = mock(JobService.class);
        JobStep step = mock(JobStep.class);
        JobStepNode item = mock(JobStepNode.class);
        Node node = mock(Node.class);
        when(jobs.get(jobId)).thenReturn(mock(Job.class));
        when(jobs.listSteps(jobId)).thenReturn(List.of(step));
        when(step.getId()).thenReturn(12L);
        when(step.getName()).thenReturn("安装 containerd");
        when(jobs.listStepNodes(12L)).thenReturn(List.of(item));
        when(item.getId()).thenReturn(20L);
        when(item.getLogPath()).thenReturn(logPath.toString());
        when(item.getNode()).thenReturn(node);
        when(node.getId()).thenReturn(30L);
        when(node.getHostname()).thenReturn("cp-1");
        return new JobLogService(jobs, tempDirectory.toString());
    }
}
