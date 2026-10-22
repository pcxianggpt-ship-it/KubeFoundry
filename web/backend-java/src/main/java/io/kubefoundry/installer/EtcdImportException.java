package io.kubefoundry.installer;

/** 面向用户的快照导入校验错误，不携带快照内容或远端原始输出。 */
public class EtcdImportException extends IllegalArgumentException {
    public EtcdImportException(String message) { super(message); }
}
