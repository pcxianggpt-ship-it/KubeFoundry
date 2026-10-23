package io.kubefactory.installer;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ComponentDeploymentServiceTest {
    private ComponentDeploymentService.Change change(String key, String action, String status, boolean enabled) {
        return new ComponentDeploymentService.Change(key, action, status, enabled, Map.of(), false);
    }
    private ComponentDeploymentService.Request request(ComponentDeploymentService.Change... changes) {
        return new ComponentDeploymentService.Request(1L, true, List.of(changes));
    }
    @Test void acceptsOneMixedDeploymentList() {
        assertThatCode(() -> ComponentDeploymentService.validateRequest(request(
                change("nfs", "install", "not_installed", true),
                change("traefik", "uninstall", "installed", false),
                change("prometheus", "reinstall", "failed", true)))).doesNotThrowAnyException();
    }
    @Test void rejectsUnconfirmedEmptyUnknownAndDuplicateLists() {
        assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(
                new ComponentDeploymentService.Request(1L, false, List.of()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(request())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(request(change("unknown", "install", "failed", true))))
                .isInstanceOf(IllegalArgumentException.class);
        var group = change("nfs", "install", "failed", true);
        assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(request(group, group)))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void rejectsInvalidActionStatusAndEnablement() {
        for (var change : List.of(change("nfs", "invalid", "failed", true),
                change("nfs", "install", "installing", true), change("nfs", "uninstall", "installed", true))) {
            assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(request(change)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void rejectsUnsupportedDestructiveDataRemoval() {
        for (String group : List.of("nfs", "prometheus")) {
            var change = new ComponentDeploymentService.Change(group, "reinstall", "installed", true, Map.of(), true);
            assertThatThrownBy(() -> ComponentDeploymentService.validateRequest(request(change)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
