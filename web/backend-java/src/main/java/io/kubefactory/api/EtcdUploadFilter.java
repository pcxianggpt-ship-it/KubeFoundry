package io.kubefactory.api;

import io.kubefactory.installer.EtcdImportStorage;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.file.Files;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

/** 在 Servlet multipart 落盘前限制并发与空间，避免只在控制器里检查已经来不及。 */
@Order(-100)
public class EtcdUploadFilter extends OncePerRequestFilter {
    private final EtcdImportStorage storage;
    private long reserved;
    private int uploading;
    public EtcdUploadFilter(EtcdImportStorage storage) { this.storage = storage; }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getContentType() == null || !request.getContentType().toLowerCase(java.util.Locale.ROOT).startsWith("multipart/");
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        long size = request.getContentLengthLong() > 0 ? Math.min(request.getContentLengthLong(), storage.limit() + 1_048_576) : storage.limit();
        long needed = size * 2 + 16_777_216;
        synchronized (this) {
            if (uploading >= 2 || Files.getFileStore(storage.spool()).getUsableSpace() - reserved < needed) {
                response.setStatus(429);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":\"ETCD_UPLOAD_BUSY\",\"message\":\"正在上传其他快照或管理端空间不足，请稍后重试\"}");
                return;
            }
            uploading++; reserved += needed;
        }
        try { chain.doFilter(request, response); }
        finally { synchronized (this) { uploading--; reserved -= needed; } }
    }
}
