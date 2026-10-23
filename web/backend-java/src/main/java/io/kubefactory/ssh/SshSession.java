package io.kubefactory.ssh;

import java.io.IOException;
import org.apache.sshd.client.session.ClientSession;

public final class SshSession implements AutoCloseable {

    private final ClientSession delegate;
    private volatile String loginUid;
    private volatile boolean rootContext;
    private volatile String workDirectory = "";

    SshSession(ClientSession delegate) {
        this.delegate = delegate;
    }

    ClientSession delegate() {
        return delegate;
    }

    void rootContext(String uid) { loginUid = uid; rootContext = true; }
    void clearRootContext() { rootContext = false; loginUid = null; }
    public boolean hasRootContext() { return rootContext; }
    public boolean usesSudo() { return rootContext && !"0".equals(loginUid); }
    public String loginUid() { return loginUid; }

    public void workDirectory(String directory) {
        workDirectory = SshService.normalizeRemoteDirectory(directory);
    }

    String workDirectory() { return workDirectory; }

    String command(String command) {
        if (!rootContext) return command;
        String inner = "test \"$(/usr/bin/id -u)\" = 0 || exit 77; "
                + "export KF_SSH_LOGIN_UID=" + loginUid
                + " KF_SSH_PRIVILEGE_MODE=" + (usesSudo() ? "sudo" : "root") + "; "
                + "exec /bin/bash -p -c " + AuthorizedKeysService.shellQuote(command);
        return (usesSudo() ? "sudo -n -k -H -u root -- " : "")
                + "/bin/bash -p -c " + AuthorizedKeysService.shellQuote(inner);
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
