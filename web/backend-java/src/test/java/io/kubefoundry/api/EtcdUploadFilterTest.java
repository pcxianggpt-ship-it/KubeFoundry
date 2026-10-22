package io.kubefoundry.api;

import io.kubefoundry.installer.EtcdImportStorage;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;
import static org.assertj.core.api.Assertions.*;

class EtcdUploadFilterTest {
    @TempDir Path directory;
    MockHttpServletRequest upload() {
        var request = new MockHttpServletRequest("POST", "/api/clusters/1/etcd-imports");
        request.setContentType("multipart/form-data; boundary=fixture");
        request.setContent(new byte[10]);
        return request;
    }
    @Test void rejectsTheThirdConcurrentUploadAndReleasesTheReservationAfterAFailure() throws Exception {
        var filter = new EtcdUploadFilter(new EtcdImportStorage(directory.toString(), 4096, 8192));
        var third = new MockHttpServletResponse();
        assertThatThrownBy(() -> filter.doFilter(upload(), new MockHttpServletResponse(), (firstRequest, firstResponse) -> {
            filter.doFilter(upload(), new MockHttpServletResponse(), (secondRequest, secondResponse) -> {
                filter.doFilter(upload(), third, (request, response) -> { throw new AssertionError("第三个上传不应到达解析器"); });
            });
            throw new jakarta.servlet.ServletException("fixture failure");
        })).isInstanceOf(jakarta.servlet.ServletException.class);
        assertThat(third.getStatus()).isEqualTo(429);
        assertThat(third.getContentAsString()).contains("ETCD_UPLOAD_BUSY");
        boolean[] accepted = { false };
        filter.doFilter(upload(), new MockHttpServletResponse(), (request, response) -> accepted[0] = true);
        assertThat(accepted[0]).isTrue();
    }
}
