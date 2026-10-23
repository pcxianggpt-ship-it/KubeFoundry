package io.kubefactory.ssh;

public record SshCommandResult(int exitCode, String stdout, String stderr) {
}
