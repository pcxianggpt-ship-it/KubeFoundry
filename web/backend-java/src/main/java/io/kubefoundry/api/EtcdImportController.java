package io.kubefoundry.api;

import io.kubefoundry.installer.EtcdImportService;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/clusters/{clusterId}/etcd-imports")
public class EtcdImportController {
    private final EtcdImportService imports;
    public EtcdImportController(EtcdImportService imports) { this.imports = imports; }
    @GetMapping public List<EtcdImportService.View> list(@PathVariable long clusterId) { return imports.list(clusterId); }
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<EtcdImportService.Accepted> upload(@PathVariable long clusterId,
            @RequestPart("file") MultipartFile file) throws Exception {
        return ResponseEntity.accepted().body(imports.start(clusterId, file));
    }
}
