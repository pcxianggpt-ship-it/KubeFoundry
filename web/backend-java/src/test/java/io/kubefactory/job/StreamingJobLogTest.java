package io.kubefactory.job;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class StreamingJobLogTest {
    @TempDir Path directory;

    @Test
    void redactsSplitAssignmentsLiteralsPrivateKeyAndOversizedLinesBeforeDiskOrEvents() throws Exception {
        Path path = directory.resolve("redacted.log");
        List<JobLogService.LogEntry> entries = new ArrayList<>();
        try (StreamingJobLog log = new StreamingJobLog(path, context(), entries::addAll)) {
            log.protect("literal-value");
            log.accept("stdout", "中文 ready\npass");
            assertThat(Files.readString(path)).isEqualTo("中文 ready\n");
            log.accept("stdout", "word=split-");
            log.accept("stdout", "value\n--token top-secret\nliteral-");
            log.accept("stdout", "value\n-----BEGIN PRIVATE KEY-----\nsecret-body\n-----END PRIVATE KEY-----\n");
            log.accept("stdout", "x".repeat(20_000) + "password=never-publish\n");
            log.accept("stdout", "x".repeat(20_000) + "-----BEGIN RSA PRIVATE KEY-----\n");
            log.accept("stdout", "hidden-private-body\n-----END RSA PRIVATE KEY-----\n");
            log.accept("stderr", "最后一行");
            log.endCommand();
        }
        String content = Files.readString(path);
        assertThat(content).contains("中文 ready", "password=[REDACTED]", "--token [REDACTED]", "最后一行\n")
                .doesNotContain("split-value", "top-secret", "literal-value", "secret-body", "never-publish", "hidden-private-body");
        assertThat(entries).extracting(JobLogService.LogEntry::message)
                .contains("最后一行", "[REDACTED: oversized log line]");
        long offset = 0;
        for (JobLogService.LogEntry entry : entries) {
            assertThat(entry.id()).isEqualTo("5:install:30:" + offset);
            offset += (entry.message() + "\n").getBytes(StandardCharsets.UTF_8).length;
        }
        assertThat(offset).isEqualTo(Files.size(path));
    }

    @Test
    void capsPendingLinesAndCaptureWithoutDroppingNormalFinalRecord() throws Exception {
        Path path = directory.resolve("many.log");
        List<Integer> batchSizes = new ArrayList<>();
        try (StreamingJobLog log = new StreamingJobLog(path, context(), entries -> batchSizes.add(entries.size()))) {
            log.accept("stdout", "normal\n".repeat(1000));
            log.accept("stderr", "tail");
        }
        assertThat(batchSizes).allMatch(size -> size <= 100);
        assertThat(Files.readString(path)).endsWith("tail\n");
    }

    static JobLogService.LogContext context() {
        return new JobLogService.LogContext(5, "install", 30, "cp-1", 12, "安装", "runtime", "运行时");
    }
}
