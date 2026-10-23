package io.kubefactory.installer;

/** 用户确认后集群或组件条件发生变化，需要刷新部署清单。 */
public class ComponentDeploymentConflictException extends RuntimeException {
    public ComponentDeploymentConflictException(String message) { super(message); }
}
