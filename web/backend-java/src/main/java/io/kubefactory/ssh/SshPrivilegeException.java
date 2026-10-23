package io.kubefactory.ssh;

import java.io.IOException;

public final class SshPrivilegeException extends IOException {
    public SshPrivilegeException(String message) { super(message); }
}